package app.daiyu.android.model

import app.daiyu.android.domain.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.StringReader

class ResponsesDeltaBatchTest {
    private fun wire(type: String, seq: Int, value: JSONObject = JSONObject()) =
        "data: ${value.put("type", type).put("sequence_number", seq)}\n\n"
    private fun created() = wire("response.created", 0, JSONObject().put("response", JSONObject().put("id", "resp_batch")))
    private fun delta(seq: Int, text: String = "x") = wire("response.output_text.delta", seq,
        JSONObject().put("item_id", "text").put("content_index", 0).put("delta", text))
    private fun read(state: ResponsesStream.State, source: String, sink: (ModelEventBatch) -> ModelDeliveryAck) =
        state.read(StringReader(source).buffered(), { false }, acknowledgedSink = sink)

    @Test fun fiveHundredTwelveSingleCharacterFramesHaveOneDeltaCommit() {
        val state = ResponsesStream.State(bufferDeltas = true, nanoTime = { 0 })
        val batches = mutableListOf<ModelEventBatch>()
        assertThrows(ModelRequestException::class.java) { read(state, created() + (1..512).joinToString("") { delta(it) }) {
            batches.add(it); ModelDeliveryAck.ACCEPTED
        } }
        assertEquals(listOf(0L, 512L), batches.map { it.checkpoint.sequence })
        assertEquals("x".repeat(512), (batches.last().events.single() as ModelEvent.TextFinal).text)
        assertEquals(512L, state.acknowledgedSequence)
    }
    @Test fun aRejectedWholeBatchRestoresTheLastCommittedDecoder() {
        val state = ResponsesStream.State(bufferDeltas = true, nanoTime = { 0 })
        assertThrows(ModelDeliveryRejectedException::class.java) {
            read(state, created() + delta(1, "a") + delta(2, "b")) {
                if (it.checkpoint.sequence == 0L) ModelDeliveryAck.ACCEPTED else ModelDeliveryAck.REJECTED
            }
        }
        assertEquals(0L, state.acknowledgedSequence); assertTrue(state.canResume)
        val batches = mutableListOf<ModelEventBatch>()
        assertThrows(ModelRequestException::class.java) { read(state, delta(1, "a") + delta(2, "b")) {
            batches.add(it); ModelDeliveryAck.ACCEPTED
        } }
        assertEquals("ab", (batches.single().events.single() as ModelEvent.TextFinal).text)
    }
    @Test fun anUnacknowledgedDuplicateSequenceIsNotAppendedTwice() {
        val state = ResponsesStream.State(bufferDeltas = true, nanoTime = { 0 }); val batches = mutableListOf<ModelEventBatch>()
        assertThrows(ModelRequestException::class.java) { read(state, created() + delta(1, "a") + delta(1, "a") + delta(2, "b")) {
            batches.add(it); ModelDeliveryAck.ACCEPTED
        } }
        assertEquals("ab", (batches.last().events.single() as ModelEvent.TextFinal).text)
    }
    @Test fun elapsedTimeAndDoneAreFlushBoundaries() {
        var now = 0L
        val state = ResponsesStream.State(bufferDeltas = true, nanoTime = { now.also { now += 250_000_000L } })
        val batches = mutableListOf<ModelEventBatch>()
        assertThrows(ModelRequestException::class.java) { read(state, created() + delta(1) + delta(2) + "data: [DONE]\n\n") {
            batches.add(it); ModelDeliveryAck.ACCEPTED
        } }
        assertEquals(listOf(0L, 1L, 2L), batches.map { it.checkpoint.sequence })
    }
    @Test fun uncertainCommitPoisonsAndIsNeverRetriedByTheErrorFlush() {
        val state = ResponsesStream.State(bufferDeltas = true, nanoTime = { 0 }); val failure = IllegalStateException("disk")
        var writes = 0
        val actual = assertThrows(IllegalStateException::class.java) { read(state, created() + delta(1)) {
            writes++; if (it.checkpoint.sequence > 0) throw failure else ModelDeliveryAck.ACCEPTED
        } }
        assertSame(failure, actual); assertEquals(2, writes); assertFalse(state.canResume)
    }
    @Test fun cancellationRollsBackBufferedDeltasWithoutLateDelivery() {
        val state = ResponsesStream.State(bufferDeltas = true, nanoTime = { 0 }); var calls = 0; var cancelled = false
        val first = created() + delta(1)
        val reader = object : java.io.BufferedReader(StringReader(first + delta(2))) {
            var characters = 0
            override fun read(): Int = super.read().also { if (++characters > first.length) cancelled = true }
        }
        assertThrows(InterruptedException::class.java) { state.read(reader, { cancelled }, acknowledgedSink = {
            calls++; ModelDeliveryAck.ACCEPTED
        }) }
        assertEquals(1, calls); assertEquals(0L, state.acknowledgedSequence)
    }

    @Test fun completeThoughtDeltaIsCommittedBeforeNextPartialFrameBlocks() {
        val first = created() + wire("response.reasoning_summary_text.delta", 1,
            JSONObject().put("item_id", "reason").put("summary_index", 0).put("delta", "live thought"))
        val partial = "data: {\"type\":\"response.reasoning_summary_text.delta\""
        val state = ResponsesStream.State(bufferDeltas = true, nanoTime = { 0 })
        val batches = mutableListOf<ModelEventBatch>()
        val reader = object : java.io.BufferedReader(StringReader("")) {
            var position = 0
            override fun ready() = position < first.length || position in (first.length + 1) until (first.length + partial.length)
            override fun read(): Int {
                if (position == first.length) {
                    assertEquals(listOf(0L, 1L), batches.map { it.checkpoint.sequence })
                    assertEquals("live thought", (batches.last().events.single() as ModelEvent.ReasoningDelta).text)
                }
                return (first + partial).getOrNull(position++)?.code ?: -1
            }
        }
        assertThrows(ModelRequestException::class.java) { state.read(reader, { false }, acknowledgedSink = {
            batches.add(it); ModelDeliveryAck.ACCEPTED
        }) }
        assertEquals(1L, state.acknowledgedSequence)
        assertEquals(2, batches.size)
    }

    @Test fun failureAtSparseReadBoundaryNeverRetriesAnUncertainDelivery() {
        val first = created() + delta(1)
        val reader = object : java.io.BufferedReader(StringReader(first)) {
            var position = 0
            override fun read() = super.read().also { position++ }
            override fun ready() = position < first.length
        }
        val failure = IllegalStateException("delivery failed")
        val state = ResponsesStream.State(bufferDeltas = true, nanoTime = { 0 })
        var writes = 0
        val actual = assertThrows(IllegalStateException::class.java) {
            state.read(reader, { false }, acknowledgedSink = {
                writes++
                if (it.checkpoint.sequence == 1L) throw failure
                ModelDeliveryAck.ACCEPTED
            })
        }
        assertSame(failure, actual)
        assertEquals(2, writes)
        assertFalse(state.canResume)
    }


    @Test fun bufferedRunsRespectCorrectionAndDoNotCoalesceInsertionBeforeALaterPart() {
        val state = ResponsesStream.State(bufferDeltas = true, nanoTime = { 0 })
        val delivered = mutableListOf<String>()
        fun part(seq: Int, content: Int, value: String) = wire("response.output_text.delta", seq,
            JSONObject().put("item_id", "text").put("content_index", content).put("delta", value))
        val frames = created() + delta(1, "甲") + delta(2, "🙂") + delta(3, "乙") + part(4, 2, "!") +
            part(5, 0, "x") + part(6, 0, "y") + wire("response.output_text.done", 7,
            JSONObject().put("item_id", "text").put("content_index", 0).put("text", "修正"))
        assertThrows(ModelRequestException::class.java) { read(state, frames) { batch ->
            batch.events.filterIsInstance<ModelEvent.TextFinal>().forEach { delivered += it.text }
            ModelDeliveryAck.ACCEPTED
        } }
        assertEquals(listOf("甲🙂乙", "甲🙂乙!", "甲🙂乙x!", "甲🙂乙xy!", "修正!"), delivered)
        assertEquals(7L, state.acknowledgedSequence)
    }

    @Test fun invalidIndexInBufferedRunCommitsOnlyValidPrefixAndPoisonsState() {
        val state = ResponsesStream.State(bufferDeltas = true, nanoTime = { 0 })
        val events = mutableListOf<ModelEvent>()
        val bad = wire("response.output_text.delta", 3, JSONObject().put("item_id", "text")
            .put("content_index", "0").put("delta", "invalid"))
        val failure = assertThrows(ModelRequestException::class.java) {
            read(state, created() + delta(1, "a") + delta(2, "b") + bad) {
                events.addAll(it.events); ModelDeliveryAck.ACCEPTED
            }
        }
        assertEquals(ModelFailure.PROTOCOL, failure.failure)
        assertEquals("ab", events.filterIsInstance<ModelEvent.TextFinal>().single().text)
        assertEquals(2L, state.acknowledgedSequence)
        assertFalse(state.canResume)
    }

    @Test fun bufferedThoughtKeepsCumulativeCheckpointAcrossRejectedResume() {
        fun thought(seq: Int, value: String) = wire("response.reasoning_summary_text.delta", seq,
            JSONObject().put("item_id", "r").put("output_index", 1).put("summary_index", 2).put("delta", value))
        val state = ResponsesStream.State(bufferDeltas = true, nanoTime = { 0 })
        val batches = mutableListOf<ModelEventBatch>()
        fun accept(batch: ModelEventBatch): ModelDeliveryAck { batches += batch; return ModelDeliveryAck.ACCEPTED }
        assertThrows(ModelRequestException::class.java) { read(state, created() + thought(1, "甲") + thought(2, "乙"), ::accept) }
        assertThrows(ModelDeliveryRejectedException::class.java) {
            read(state, thought(3, "不") + thought(4, "保留")) { ModelDeliveryAck.REJECTED }
        }
        assertEquals(2L, state.acknowledgedSequence)
        assertThrows(ModelRequestException::class.java) { read(state, thought(3, "丙") + thought(4, "丁"), ::accept) }
        val seen = batches.flatMap { it.events }.filterIsInstance<ModelEvent.ReasoningDelta>()
        assertEquals(listOf("甲乙", "甲乙丙丁"), seen.map { it.text })
        assertTrue(seen.all { it.cumulative })
        assertEquals(listOf(0L, 2L, 4L), batches.map { it.checkpoint.sequence })
        assertEquals(listOf("甲乙", "甲乙丙丁"), batches.drop(1).map {
            JSONObject(it.checkpoint.decoderState).getJSONObject("summaries").getJSONObject("r").getString("2")
        })
    }

    @Test fun rejectedSlotCannotAbsorbPriorContentOrChangeTheAcknowledgedPrefix() {
        val state = ResponsesStream.State(bufferDeltas = true, nanoTime = { 0 })
        val batches = mutableListOf<ModelEventBatch>()
        fun frame(seq: Int, slot: Int) = wire("response.output_text.delta", seq, JSONObject()
            .put("item_id", "t").put("output_index", slot).put("delta", seq.toString()))
        val failure = assertThrows(ModelRequestException::class.java) {
            read(state, created() + frame(1, 0) + frame(2, 0) + frame(3, 1)) {
                batches += it; ModelDeliveryAck.ACCEPTED
            }
        }
        assertEquals(ModelFailure.PROTOCOL, failure.failure)
        assertEquals(2L, batches.last().checkpoint.sequence)
        assertEquals("12", (batches.last().events.single() as ModelEvent.TextFinal).text)
        assertEquals("12", JSONObject(batches.last().checkpoint.decoderState).getJSONObject("parts").getJSONObject("t").getString("0"))
    }
}
