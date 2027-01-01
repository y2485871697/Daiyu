package app.daiyu.android.model

import app.daiyu.android.domain.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.io.StringReader
import java.net.HttpURLConnection
import java.net.URL
import java.nio.channels.ClosedChannelException
import java.security.MessageDigest
import java.util.Base64

class ModelWorkingSetTest {
    private val output = "a".repeat(8192) + "b".repeat(8191) + "</" +
        "中😀\n\t\u2028\"\\".repeat(4096) + "c".repeat(8192)

    @Test fun largeProtocolRowsBorrowOnlyExactReceiptsAndPublishDetachedSnapshots() {
        val id = "call_1"
        val tool = ToolInvocation(ToolCallId(id), "fixture", "{}")
        val blocks = listOf<MessageBlock>(MessageBlock.Tool(tool, output))
        val transcript = SessionTranscript(JSONArray())
        val expected = mutableListOf<String>()
        for (protocol in listOf(ProviderProtocol.RESPONSES, ProviderProtocol.MESSAGES,
                ProviderProtocol.CHAT_COMPLETIONS, ProviderProtocol.GEMINI)) {
            val row = when (protocol) {
                ProviderProtocol.RESPONSES -> JSONObject().put("type", "function_call_output").put("call_id", id).put("output", output)
                ProviderProtocol.MESSAGES -> MessagesRequest.message("user", JSONArray().put(MessagesRequest.result(id, output)))
                else -> NativeCompletionRequest.result(protocol, id, tool.name, output)
            }
            val raw = row.toString()
            assertEquals(raw.length.toLong(), ProtocolJson.length(row))
            assertEquals(raw, ProtocolJson.encode(row))
            val borrowed = checkNotNull(blocks.borrowReceipt(raw, protocol))
            val text = when (protocol) {
                ProviderProtocol.RESPONSES -> borrowed.getString("output")
                ProviderProtocol.MESSAGES -> borrowed.getJSONArray("content").getJSONObject(0).getString("content")
                ProviderProtocol.CHAT_COMPLETIONS -> borrowed.getString("content")
                else -> borrowed.getJSONArray("parts").getJSONObject(0).getJSONObject("functionResponse")
                    .getJSONObject("response").getString("output")
            }
            assertSame(output, text)
            assertNull(blocks.borrowReceipt(raw.replaceFirst("aaaa", "aaab"), protocol))
            assertNull(blocks.borrowReceipt(raw.dropLast(1) + ",\"extra\":true}", protocol))
            transcript.append(row)
            expected.add(raw)
        }
        transcript.requestRows().getJSONObject(0).put("output", "not the receipt")
        val first = transcript.protocolItems()
        transcript.append(JSONObject().put("type", "message"))
        assertEquals(expected, first)
        assertSame(first[0], transcript.protocolItems()[0])
    }

    @Test fun wireCopiesPreservePlatformNumbersOrderAndFrozenBytesWithoutCopyingText() {
        val original = JSONObject().put("n", -0.0).put("count", 1.0).put("x", 0.0000123)
            .put("input", JSONArray().put(JSONObject().put("output", output).put("other", JSONObject.NULL)))
        val reference = JSONObject(original.toString()).toString().toByteArray(Charsets.UTF_8)
        val copy = RequestBodyMerge.wireCopy(original)
        assertSame(output, copy.getJSONArray("input").getJSONObject(0).getString("output"))
        PreparedRequestBody.prepare(copy, emptyList()) { false }.use { body ->
            val sent = ByteArrayOutputStream()
            body.writeTo(sent) { false }
            assertArrayEquals(reference, sent.toByteArray())
            assertEquals(MessageDigest.getInstance("SHA-256").digest(reference).toHexString(), body.sha256)
        }
        copy.getJSONArray("input").getJSONObject(0).put("output", "detached")
        assertSame(output, original.getJSONArray("input").getJSONObject(0).getString("output"))
    }

    @Test fun deferredOneShotTransportClosesSpoolOnWriteOrCancellationNotAtSendRegistration() {
        val unused = object : HttpURLConnection(URL("https://example.invalid/")) {
            override fun connect() { error("unexpected connection") }
            override fun disconnect() = Unit
            override fun usingProxy() = false
        }
        for (cancel in listOf(false, true)) {
            var deferred: ((OutputStream) -> Unit)? = null
            val transport = object : ModelHttpConnection by LegacyModelConnection(unused) {
                override fun send(size: Long, write: (OutputStream) -> Unit) { deferred = write }
            }
            val request = JSONObject().put("text", output)
            PreparedRequestBody.prepare(request, emptyList()) { false }.use { body ->
                val sent = ByteArrayOutputStream()
                transport.send(body) { cancel }
                val write = checkNotNull(deferred)
                if (cancel) {
                    assertThrows(InterruptedException::class.java) { write(sent) }
                    assertEquals(0, sent.size())
                } else {
                    write(sent)
                    assertArrayEquals(request.toString().toByteArray(), sent.toByteArray())
                }
                assertThrows(ClosedChannelException::class.java) { body.writeTo(sent) { false } }
            }
        }
    }

    @Test fun terminalProjectionRequiresEveryBase64CharacterAndPaddingAcrossSurrogates() {
        val text = ("a".repeat(16383) + "😀中").repeat(3) + "!"
        val canonical = Base64.getEncoder().encodeToString(text.toByteArray())
        fun raw(code: String) = JSONObject().put("stdout", text).put("stdout_base64", code).toString()
        val projected = JSONObject(TerminalToolResultProjection.output("terminal_exec", raw(canonical)))
        assertEquals(text, projected.getString("stdout"))
        assertFalse(projected.has("stdout_base64"))
        for (code in listOf(canonical.dropLast(1), canonical + "=", canonical.replaceRange(2048, 2049, "!"))) {
            val receipt = raw(code)
            assertSame(receipt, TerminalToolResultProjection.output("terminal_exec", receipt))
        }
    }

    @Test fun spilledFramesPreserveUnitsEmptyFieldsAndExactLimits() {
        val large = "x".repeat(8191) + "😀" + "\u0000\u00ff界".repeat(25000)
        val events = mutableListOf<String>()
        val wire = "data: $large\r\ndata:\r\ndata: last\r\n\r\ndata: ok\n\n"
        SseReader.read(StringReader(wire).buffered(), null, large.length + 6) { events.add(it) }
        assertEquals(listOf("$large\n\nlast", "ok"), events)
        val failure = assertThrows(ModelRequestException::class.java) {
            SseReader.read(StringReader(wire.replace("last", "last!")).buffered(), null, large.length + 6) {
                error("oversized frame must not be published")
            }
        }
        assertEquals(ModelFailure.PROTOCOL, failure.failure)
    }

    private fun frame(type: String, sequence: Int, payload: JSONObject) =
        "data: ${payload.put("type", type).put("sequence_number", sequence)}\n\n"
    private fun created() = frame("response.created", 0, JSONObject().put("response", JSONObject().put("id", "resp_window")))
    private fun delta(seq: Int, text: String, slot: Int = 0, part: Any = 0) = frame("response.output_text.delta", seq,
        JSONObject().put("item_id", "m").put("output_index", slot).put("content_index", part).put("delta", text))

    @Test fun rejectionRollsBackOnlyTheSuffixAndLazyPrefixIsIncludedInTerminalAck() {
        val state = ResponsesStream.State(bufferDeltas = true, nanoTime = { 0 })
        var prefixCalls = 0
        val batches = mutableListOf<ModelEventBatch>()
        fun read(wire: String, reject: Long? = null) = state.readAcknowledged(StringReader(wire).buffered(), { false }, {
            prefixCalls++; listOf("{}")
        }) { batch ->
            batches.add(batch)
            if (batch.checkpoint.sequence == reject) ModelDeliveryAck.REJECTED else ModelDeliveryAck.ACCEPTED
        }
        val prefix = "a".repeat(512)
        val suffix = delta(2, "中") + delta(2, "duplicate") + delta(3, "😀")
        assertThrows(ModelDeliveryRejectedException::class.java) { read(created() + delta(1, prefix) + suffix, 3L) }
        assertEquals(1L, state.acknowledgedSequence)
        assertEquals(0, prefixCalls)
        val expected = prefix + "中😀"
        val message = JSONObject().put("type", "message").put("id", "m").put("role", "assistant")
            .put("content", JSONArray().put(JSONObject().put("type", "output_text").put("text", expected)))
        val terminal = frame("response.completed", 4, JSONObject().put("response", JSONObject().put("id", "resp_window")
            .put("status", "completed").put("output", JSONArray().put(message))))
        read(suffix + terminal)
        assertEquals(1, prefixCalls)
        assertEquals(listOf(0L, 1L, 3L, 3L, 4L), batches.map { it.checkpoint.sequence })
        batches.filter { it.checkpoint.sequence == 3L }.forEach {
            assertEquals(ModelEvent.TextFinal("m", expected), it.events.single())
            assertEquals(expected, JSONObject(it.checkpoint.decoderState).getJSONObject("parts").getJSONObject("m").getString("0"))
        }
        val output = batches.last().events.filterIsInstance<ModelEvent.ProtocolOutput>().single()
        assertEquals("{}", output.items.first())
        assertEquals(2, output.items.size)
    }

    @Test fun sameBatchKeyCannotBypassIndexTypeOrIdentityChecks() {
        for (invalid in listOf(delta(3, "bad", slot = 1), delta(3, "bad", part = "0"))) {
            val state = ResponsesStream.State(bufferDeltas = true, nanoTime = { 0 })
            val events = mutableListOf<ModelEvent>()
            val wire = created() + delta(1, "a") + delta(2, "b") + invalid
            val failure = assertThrows(ModelRequestException::class.java) {
                state.read(StringReader(wire).buffered(), { false }, events::add)
            }
            assertEquals(ModelFailure.PROTOCOL, failure.failure)
            assertEquals(listOf(ModelEvent.TextFinal("m", "ab")), events)
        }
    }

    @Test fun cumulativeReasoningCorrectionAndEarlierPartAreNotAppendOnly() {
        val wire = buildString {
            fun part(type: String, n: Int, index: Int, value: String) = frame("response.reasoning_summary_text.$type", n,
                JSONObject().put("item_id", "r").put("summary_index", index).put(if (type == "delta") "delta" else "text", value))
            append(part("delta", 1, 1, "a")); append(part("delta", 2, 1, "b"))
            append(part("done", 3, 1, "z")); append(part("delta", 4, 0, "x")); append(part("delta", 5, 0, "y"))
        }
        val events = mutableListOf<ModelEvent>()
        assertThrows(ModelRequestException::class.java) {
            ResponsesStream.State(bufferDeltas = true, nanoTime = { 0 }).read(StringReader(wire).buffered(), { false }, events::add)
        }
        assertEquals(listOf("ab", "z", "xz", "xyz"), events.filterIsInstance<ModelEvent.ReasoningDelta>().map { it.text })
    }
}
