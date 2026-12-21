package app.daiyu.android.model.generation

import app.daiyu.android.domain.*
import app.daiyu.android.model.NativeCompletionStream
import app.daiyu.android.model.ProviderProtocol
import app.daiyu.android.model.ProviderRequestTrace
import app.daiyu.android.model.ResponsesStream
import app.daiyu.android.model.providerTransportFailure
import org.junit.Assert.*
import org.junit.Test

/** A termination label is evidence about a failed exchange, never a new permission to retry. */
class LookupStreamSignalTest {
    private fun failure(wire: String, native: Boolean = false, summary: Boolean = false): ModelRequestException {
        val trace = ProviderRequestTrace()
        trace.headersReceived(200)
        val events = mutableListOf<ModelEvent>()
        val thrown = assertThrows(ModelRequestException::class.java) {
            trace.reader(wire.byteInputStream()).use { reader ->
                if (native) ResponsesStream.readBuffered(reader, { false }, { events.add(it) }, lookupSources = true)
                else NativeCompletionStream.read(ProviderProtocol.CHAT_COMPLETIONS, reader, { false },
                    { events.add(it) }, null, summary)
            }
        }
        assertFalse(events.any { it is ModelEvent.TextFinal || it is ModelEvent.ToolReady })
        return providerTransportFailure(thrown, false, trace) as ModelRequestException
    }
    private fun chat(finish: String, delta: String = "{}") =
        """data: {"choices":[{"index":0,"delta":$delta,"finish_reason":"$finish"}]}""" + "\n\n"
    private fun responses(reason: String) =
        """data: {"type":"response.incomplete","response":{"status":"incomplete","incomplete_details":$reason}}""" + "\n\n"

    private fun signal(failure: ModelRequestException, expected: ModelIncompleteSignal, summaryLimit: Boolean = false) {
        assertEquals(ModelFailure.INCOMPLETE, failure.failure)
        val diagnostic = requireNotNull(failure.diagnostic)
        val stream = requireNotNull(diagnostic.transport)
        assertEquals(expected, stream.incompleteSignal)
        assertEquals(summaryLimit, diagnostic.confirmedOutputLimit)
        assertTrue(stream.responseHeadersSeen)
        assertEquals(1L, stream.sseFrames)
        assertFalse(stream.completionReceived || stream.eofSeen || stream.partialFrame)
        assertFalse(diagnostic.toString().contains("private-sentinel"))
    }

    @Test fun chatOutputCapDoesNotGrantSummaryPermission() {
        signal(failure(chat("length")), ModelIncompleteSignal.OUTPUT_LIMIT)
        signal(failure(chat("length"), summary = true), ModelIncompleteSignal.OUTPUT_LIMIT, true)
    }
    @Test fun chatFilterRefusalAndUnrecognizedFinishRemainDistinct() {
        signal(failure(chat("content_filter")), ModelIncompleteSignal.CONTENT_FILTER)
        signal(failure(chat("stop", """{"refusal":"private-sentinel"}""")), ModelIncompleteSignal.REFUSAL_FIELD)
        signal(failure(chat("private-sentinel")), ModelIncompleteSignal.OTHER)
    }
    @Test fun responsesClassifiesOnlyClosedIncompleteSignals() {
        for ((details, expected) in listOf(
            """{"reason":"max_output_tokens"}""" to ModelIncompleteSignal.OUTPUT_LIMIT,
            """{"reason":"content_filter"}""" to ModelIncompleteSignal.CONTENT_FILTER,
            """{"reason":"private-sentinel"}""" to ModelIncompleteSignal.OTHER,
            "{}" to ModelIncompleteSignal.UNSPECIFIED,
        )) signal(failure(responses(details), native = true), expected)
    }
    @Test fun missingEndAndPartialFramesDoNotImplyAnExplicitStop() {
        for ((wire, partial) in listOf(chat("stop", """{"content":"sample"}""") to false,
                chat("length").trimEnd() to true)) {
            val failure = failure(wire)
            assertEquals(ModelFailure.NETWORK, failure.failure)
            val trace = requireNotNull(failure.diagnostic?.transport)
            assertTrue(trace.eofSeen)
            assertEquals(partial, trace.partialFrame)
            assertNull(trace.incompleteSignal)
        }
    }
    @Test fun successfulStreamAndEmptyRefusalDoNotProduceFailureSignals() {
        val trace = ProviderRequestTrace()
        val wire = chat("stop", """{"refusal":"","content":"ok"}""") + "data: [DONE]\n\n"
        trace.reader(wire.byteInputStream()).use { reader ->
            NativeCompletionStream.read(ProviderProtocol.CHAT_COMPLETIONS, reader, { false }) {}
        }
        assertNull(trace.incompleteSignal)
    }
}
