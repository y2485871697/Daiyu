package app.daiyu.android.model

import app.daiyu.android.domain.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MessagesProtocolCompatibilityTest {
    private fun frame(type: String, data: JSONObject = JSONObject()) = "data: ${data.put("type", type)}\n\n"
    private fun stream(blocks: List<JSONObject>, stopReason: String = "end_turn"): String = buildString {
        append(frame("message_start", JSONObject().put("message", JSONObject().put("id", "m").put("role", "assistant").put("content", JSONArray()))))
        blocks.forEachIndexed { i, block ->
            append(frame("content_block_start", JSONObject().put("index", i).put("content_block", block)))
            append(frame("content_block_stop", JSONObject().put("index", i)))
        }
        append(frame("message_delta", JSONObject().put("delta", JSONObject().put("stop_reason", stopReason))))
        append(frame("message_stop"))
    }
    @Test fun serverToolBlocksRemainWireOnlyAndNeverBecomeLocalToolCalls() {
        val blocks = listOf(JSONObject().put("type", "server_tool_use").put("id", "server-call").put("name", "web_search").put("input", JSONObject().put("query", "fixture")),
            JSONObject().put("type", "web_search_tool_result").put("tool_use_id", "server-call").put("content", JSONArray()),
            JSONObject().put("type", "text").put("text", "answer"))
        val events = mutableListOf<ModelEvent>()
        val saved = MessagesStream.read(stream(blocks).reader().buffered(), { false }, events::add)
        assertTrue(events.none { it is ModelEvent.ToolReady })
        assertEquals("answer", events.filterIsInstance<ModelEvent.TextFinal>().single().text)
        assertEquals("server_tool_use", JSONObject(saved).getJSONArray("content").getJSONObject(0).getString("type"))
        val owner = Message(MessageId("a"), ConversationId("c"), RunId("r"), "assistant", emptyList(), RunStatus.COMPLETED, protocolItems = listOf(saved))
        assertEquals(saved, MessagesRequest.history(listOf(owner)).getJSONObject(0).toString())
    }
    @Test fun unsignedThinkingStaysVisibleButIsNeverReplayed() {
        val blocks = listOf(JSONObject().put("type", "thinking").put("thinking", "relay thought"),
            JSONObject().put("type", "tool_use").put("id", "call").put("name", "lookup").put("input", JSONObject()))
        val events = mutableListOf<ModelEvent>()
        val saved = MessagesStream.read(stream(blocks, "tool_use").reader().buffered(), { false }, events::add)
        assertEquals("relay thought", events.filterIsInstance<ModelEvent.ReasoningFinal>().single().text)
        assertEquals("call", events.filterIsInstance<ModelEvent.ToolReady>().single().invocation.id.value)
        val content = JSONObject(saved).getJSONArray("content")
        assertEquals(listOf("tool_use"), (0 until content.length()).map { content.getJSONObject(it).getString("type") })
        val owner = Message(MessageId("a"), ConversationId("c"), RunId("r"), "assistant", emptyList(), RunStatus.COMPLETED, protocolItems = listOf(saved))
        assertEquals(saved, MessagesRequest.history(listOf(owner)).getJSONObject(0).toString())
        // A signed block is still replayed with its signature.
        val signed = MessagesStream.read(stream(listOf(JSONObject().put("type", "thinking").put("thinking", "t").put("signature", "sig"),
            JSONObject().put("type", "text").put("text", "a"))).reader().buffered(), { false }, {})
        assertEquals("sig", JSONObject(signed).getJSONArray("content").getJSONObject(0).getString("signature"))
    }
    @Test fun pauseTurnIsNotMisreportedAsCompletedAndCannotAuthorizeTools() {
        val events = mutableListOf<ModelEvent>()
        assertThrows(ModelRequestException::class.java) { MessagesStream.read(stream(listOf(JSONObject().put("type", "text").put("text", "partial")), "pause_turn").reader().buffered(), { false }, events::add) }
        assertTrue(events.none { it is ModelEvent.ToolReady || it is ModelEvent.TextFinal || it is ModelEvent.Usage })
    }
    @Test fun invalidServerResultIsNormalizedAndInactiveResponsePathIsIgnored() {
        val malformed = JSONObject().put("type", "web_search_tool_result").put("tool_use_id", "server")
        val failure = assertThrows(ModelRequestException::class.java) { MessagesStream.read(stream(listOf(malformed)).reader().buffered(), { false }, {}) }
        assertEquals(ModelFailure.PROTOCOL, failure.failure)
        val settings = app.daiyu.android.storage.ModelSettings("https://example.invalid/v1", "fixture", "synthetic", false,
            responsesPath = "/responses", protocol = ProviderProtocol.MESSAGES)
        assertEquals("https://example.invalid/v1/messages", MessagesRequest.endpoint(settings))
    }
    @Test fun protocolDiagnosticsIdentifyShapeAndValidationWithoutRetainingPayloads() {
        val canary = "PRIVATE_CONTENT_UNKNOWN_EVENT"
        val fixtures = listOf(
            "data: {invalid $canary}\n\n" to (ModelStreamStage.JSON_ENVELOPE to ModelStreamIssue.JSON_SHAPE),
            frame(canary) to (ModelStreamStage.UNKNOWN_EVENT to ModelStreamIssue.VALIDATION),
            // A message-only object is a provider rejection. Use a malformed envelope for JSON_SHAPE.
            frame("error", JSONObject().put("error", canary)) to
                (ModelStreamStage.ERROR to ModelStreamIssue.JSON_SHAPE))
        for ((wire, expected) in fixtures) {
            val trace = ProviderRequestTrace()
            val failure = trace.reader(wire.byteInputStream()).use { reader ->
                assertThrows(ModelRequestException::class.java) { MessagesStream.read(reader, { false }, {}) }
            }
            val diagnosed = providerTransportFailure(failure, false, trace) as ModelRequestException
            val transport = diagnosed.diagnostic!!.transport!!
            assertEquals(expected.first, transport.streamStage)
            assertEquals(expected.second, transport.streamIssue)
            assertEquals(ModelFailure.PROTOCOL, diagnosed.failure)
            assertFalse(transport.toString().contains(canary))
            assertFalse(diagnosed.detailedMessage.contains(canary))
            assertFalse(diagnosed.detailedMessage.contains("streamStage"))
        }
    }

    @Test fun closedProseCanFinishAtMessageStopWithoutStopReasonButNotAtEof() {
        val complete = stream(listOf(JSONObject().put("type", "text").put("text", "complete prose")))
        val wire = complete.replace(frame("message_delta", JSONObject().put("delta", JSONObject().put("stop_reason", "end_turn"))), "")
        val events = mutableListOf<ModelEvent>()
        var reason: String? = null
        val saved = MessagesStream.readWithStopReason(wire.reader().buffered(), { false }, events::add, { reason = it })
        assertEquals("end_turn", reason)
        assertTrue(saved.contains("complete prose"))
        assertEquals("complete prose", events.filterIsInstance<ModelEvent.TextFinal>().single().text)
        assertTrue(events.none { it is ModelEvent.ToolReady })
        for (invalid in listOf(wire.removeSuffix(frame("message_stop")),
            wire.replace(frame("content_block_stop", JSONObject().put("index", 0)), ""),
            wire.replace("complete prose", ""))) {
            val rejected = mutableListOf<ModelEvent>()
            assertThrows(ModelRequestException::class.java) {
                MessagesStream.read(invalid.reader().buffered(), { false }, rejected::add)
            }
            assertTrue(rejected.none { it is ModelEvent.TextFinal || it is ModelEvent.ToolReady || it is ModelEvent.Usage })
        }
    }

    @Test fun rejectedMessageStopsNameTheMissingConditionWithoutConfirmingOutput() {
        val text = JSONObject().put("type", "text").put("text", "PRIVATE_TEXT_CANARY")
        val complete = stream(listOf(text))
        val fixtures = listOf(
            stream(listOf(JSONObject().put("type", "tool_use").put("id", "call").put("name", "read")
                .put("input", JSONObject())), "tool_use")
                .replace(frame("message_delta", JSONObject().put("delta", JSONObject().put("stop_reason", "tool_use"))), "") to
                ModelStreamIssue.MISSING_STOP_REASON,
            stream(emptyList()) to ModelStreamIssue.EMPTY_RESPONSE,
            complete.replace(frame("content_block_stop", JSONObject().put("index", 0)), "")
                .replace(frame("message_delta", JSONObject().put("delta", JSONObject().put("stop_reason", "end_turn"))), "") to
                ModelStreamIssue.UNCLOSED_BLOCK,
            stream(listOf(text), "tool_use") to ModelStreamIssue.TOOL_STOP_MISMATCH)
        for ((wire, issue) in fixtures) {
            val trace = ProviderRequestTrace()
            val events = mutableListOf<ModelEvent>()
            val failure = trace.reader(wire.byteInputStream()).use { reader ->
                assertThrows(ModelRequestException::class.java) { MessagesStream.read(reader, { false }, events::add) }
            }
            val diagnosed = providerTransportFailure(failure, false, trace) as ModelRequestException
            assertEquals(ModelFailure.PROTOCOL, diagnosed.failure)
            assertEquals(ModelStreamStage.MESSAGE_STOP, diagnosed.diagnostic!!.transport!!.streamStage)
            assertEquals(issue, diagnosed.diagnostic!!.transport!!.streamIssue)
            assertFalse(diagnosed.detailedMessage.contains("PRIVATE_TEXT_CANARY"))
            assertTrue(events.none { it is ModelEvent.Usage || it is ModelEvent.ToolReady || it is ModelEvent.TextFinal })
        }
    }

}
