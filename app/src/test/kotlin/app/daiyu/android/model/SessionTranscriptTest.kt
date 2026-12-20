package app.daiyu.android.model

import app.daiyu.android.model.reconnect.ModelRequestRetry
import app.daiyu.android.context.freezeContextMessages
import app.daiyu.android.domain.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SessionTranscriptTest {
    @Test fun frozenTinyContainersNeverBorrowMutableInput() {
        val text = MessageBlock.Text("t", "original")
        val parts = mutableListOf<MessageBlock>(text)
        val items = mutableListOf<String>()
        val segments = mutableListOf<MessageHistorySegment>()
        val row = Message(MessageId("u"), ConversationId("c"), RunId("r"), "user", parts,
            RunStatus.COMPLETED, protocolItems = items, historySegments = segments)
        val frozen = freezeContextMessages(listOf(row))
        parts.clear()
        items.add("late")
        segments.add(MessageHistorySegment(MessageId("u"), "user", listOf(text)))
        assertSame(frozen, freezeContextMessages(frozen))
        assertEquals(listOf(text), frozen.single().blocks)
        assertTrue(frozen.single().protocolItems.isEmpty())
        assertTrue(frozen.single().historySegments.isEmpty())
    }

    @Test fun customOptionsKeepExactlyOneDetachedHistoryAndDoNotMutateTranscript() {
        for ((protocol, field) in listOf(ProviderProtocol.RESPONSES to "input", ProviderProtocol.MESSAGES to "messages",
            ProviderProtocol.CHAT_COMPLETIONS to "messages", ProviderProtocol.GEMINI to "contents")) {
            val history = SessionTranscript(JSONArray("""[{"nested":[{"value":"initial"}]}]"""))
            val detached = history.requestRows()
            val body = JSONObject().put(field, detached)
            if (protocol != ProviderProtocol.GEMINI) body.put("model", "fixture").put("stream", true)
            if (protocol == ProviderProtocol.MESSAGES) body.put("max_tokens", 1024)
            val options = ProviderRequestOptions(if (protocol == ProviderProtocol.GEMINI)
                """{"generationConfig":{"temperature":0.5}}""" else """{"temperature":0.5}""")
            val expected = options.apply(body, protocol, false)
            val wire = options.applyToDetachedRequest(body, protocol, false)
            assertSame(body, wire)
            assertSame(detached, wire.getJSONArray(field))
            assertEquals(expected.toString(), wire.toString())
            detached.getJSONObject(0).getJSONArray("nested").getJSONObject(0).put("value", "wire")
            assertEquals("initial", history.sourceRows.getJSONObject(0).getJSONArray("nested").getJSONObject(0).getString("value"))
            assertEquals("initial", expected.getJSONArray(field).getJSONObject(0).getJSONArray("nested").getJSONObject(0).getString("value"))
            try {
                ProviderRequestOptions(JSONObject().put(field, JSONArray()).toString()).applyToDetachedRequest(body, protocol, false)
                fail("cannot override owned history")
            } catch (_: IllegalArgumentException) { assertSame(detached, body.getJSONArray(field)) }
        }
    }

    @Test fun orderedOverlaysDoNotBorrowContainersOrCarryFieldsAcrossTypeChanges() {
        val original = JSONObject("""{"a":{"old":true},"items":[{"id":1}]}""")
        val overlay = JSONObject("""{"a":{"new":2},"b":[1]}""")
        val result = RequestBodyMerge.merge(original, listOf(JSONObject().put("a", JSONObject.NULL), overlay,
            JSONObject("""{"a":{"more":3},"explicit":null}""")))
        assertFalse(result.getJSONObject("a").has("old"))
        assertEquals(2, result.getJSONObject("a").getInt("new"))
        assertEquals(3, result.getJSONObject("a").getInt("more"))
        assertTrue(result.has("explicit") && result.isNull("explicit"))
        result.getJSONArray("b").put(2)
        result.getJSONArray("items").getJSONObject(0).put("id", 9)
        assertEquals(1, overlay.getJSONArray("b").length())
        assertFalse(overlay.getJSONObject("a").has("more"))
        assertEquals(1, original.getJSONArray("items").getJSONObject(0).getInt("id"))
    }

    @Test fun detachedRequestsAndRepeatedRetryKeepTheOriginalBoundary() {
        val history = SessionTranscript(JSONArray("""[{"nested":[{"value":"initial"}]}]"""))
        val retry = ModelRequestRetry()
        history.requestRows().getJSONObject(0).getJSONArray("nested").getJSONObject(0).put("value", "wire")
        assertEquals("initial", history.sourceRows.getJSONObject(0).getJSONArray("nested").getJSONObject(0).getString("value"))
        history.append(JSONObject().put("id", "committed"))
        val original = history.protocolItems()
        var restores = 0
        history.capture(retry, emptyList()) { restores++ }
        repeat(2) {
            history.append(JSONObject().put("id", "partial"))
            retry.failed(Exception(), authenticationRetry = true)
            retry.replay { outputs ->
                assertEquals(2, history.sourceRows.length())
                assertEquals(original, history.protocolItems())
                history.capture(retry, outputs) { error("must not replace the original mark") }
            }
        }
        assertEquals(2, restores)
        assertEquals(1, original.size)
    }
}
