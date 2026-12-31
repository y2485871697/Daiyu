package app.daiyu.android.diagnostics

import app.daiyu.android.context.CheckpointIssue
import app.daiyu.android.domain.ModelFailure
import app.daiyu.android.domain.ModelRequestException
import org.json.JSONObject
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicLong

/** No conversation identifiers, wire data, exception strings or model output. */
internal class SummaryTrace private constructor(private val epoch: Long, private val batch: Long,
    private val selection: Selection?) {
    enum class Route { LOCAL_PROXY_ENDPOINT, LOOPBACK, OTHER, UNKNOWN }
    data class Selection(val automatic: Boolean?, val position: Int?, val switches: Int, val route: Route)
    enum class Phase { PREPARE, REPLAY, SINGLE, SHARD, MERGE, REPAIR }
    data class Part(val trace: SummaryTrace, val phase: Phase, val index: Int = 1,
        val count: Int = 1, val layer: Int = 0, val repair: Boolean = false)
    private val start = System.nanoTime()
    private var phase = Phase.PREPARE
    private var reusedParts = 0
    private var layer = 0
    private var count = 0
    private var expired: () -> Boolean = { false }

    // Only the coordinating thread updates the stage. Workers receive immutable part metadata.
    fun stage(phase: Phase, count: Int, layer: Int = 0, expired: () -> Boolean) {
        this.phase = phase
        this.count = count
        this.layer = layer
        this.expired = expired
    }

    fun reused(count: Int) { reusedParts += count }

    private fun record(event: String, phase: Phase, count: Int, layer: Int, elapsed: Long,
        failure: Throwable?, idleExpired: Boolean, fields: JSONObject.() -> Unit = {}) {
        try {
            val request = failure as? ModelRequestException
            val result = when (failure) {
                null -> "OK"
                is InterruptedException, is CancellationException -> "CANCELLED"
                else -> request?.failure?.name ?: "ERROR"
            }
            val row = JSONObject().put("time_ms", System.currentTimeMillis()).put("batch", batch)
                .put("event", event).put("phase", phase.name).put("parts", count).put("layer", layer)
                .put("elapsed_ms", elapsed).put("result", result).put("idle_expired", idleExpired)
            if (request?.failure == ModelFailure.TIMEOUT) row.put("timeout_source", when {
                idleExpired -> "LOCAL_IDLE"
                request.diagnostic?.httpStatus in setOf(408, 504) -> "HTTP"
                request.diagnostic?.transport != null -> "TRANSPORT"
                else -> "UNKNOWN"
            })
            selection?.let {
                row.put("route", it.route.name).put("switches", it.switches)
                it.position?.let { index -> row.put("priority", index) }
                it.automatic?.let { auto -> row.put("automatic", auto) }
            }
            row.fields()
            RuntimeDiagnostics.retainSummary(epoch, row)
        } catch (_: Exception) { /* A diagnostic must never change the outcome. */ }
    }

    // Transport may have succeeded even though the checkpoint failed validation.
    fun formatRejected(part: Part, attempt: Int, issue: CheckpointIssue) {
        record("SUMMARY_FORMAT", part.phase, part.count, part.layer,
            (System.nanoTime() - start) / 1_000_000, null, false) {
            put("result", "INVALID").put("reason", issue.reason.name)
            put("part", part.index).put("repair", part.repair).put("attempt", attempt)
            issue.section?.let { put("section", it) }
            issue.expected?.let { put("expected_section", it) }
            issue.line?.let { put("line", it) }
            issue.level?.let { put("level", it) }
            issue.expectedLevel?.let { put("expected_level", it) }
            issue.headingForm?.let { put("heading_form", it.name) }
        }
    }

    class Attempt(private val part: Part, private val number: Int, private val inputBytes: Long,
        private val shared: Boolean, private val start: Long = System.nanoTime(),
        private val level: app.daiyu.android.model.SummaryReasoningLevel? = null) {
        private var admitted = -1L
        private var opened = -1L
        private var dispatched = false
        @Volatile private var firstEvent = -1L
        @Volatile private var firstText = -1L
        @Volatile private var firstReasoning = -1L
        @Volatile private var lastProgress = -1L
        @Volatile private var terminal = false
        @Volatile private var watchdog = false
        private var original: ModelRequestException? = null
        private fun elapsed() = (System.nanoTime() - start) / 1_000_000
        fun admitted() { admitted = elapsed() }
        fun opened() { opened = elapsed() }
        // Entry into the provider delegate, not a claim that the server received any bytes.
        fun dispatch() { dispatched = true }
        fun event(text: Boolean, reasoning: Boolean, advanced: Boolean, completed: Boolean) {
            val now = elapsed()
            if (firstEvent < 0) firstEvent = now
            if (text && firstText < 0) firstText = now
            if (reasoning && firstReasoning < 0) firstReasoning = now
            if (advanced) lastProgress = now
            if (completed) terminal = true
        }
        fun transportFailure(caught: Exception) { original = caught as? ModelRequestException }
        fun watchdog() { watchdog = true }
        fun finish(failure: Throwable?, expired: Boolean) {
            val last = lastProgress
            val end = elapsed()
            part.trace.record("ATTEMPT", part.phase, part.count, part.layer, end, failure, expired) {
                put("part", part.index).put("repair", part.repair).put("attempt", number)
                put("input_bytes", inputBytes).put("shared_idle", shared).put("watchdog_fired", watchdog)
                put("admitted_ms", admitted).put("opened_ms", opened).put("first_event_ms", firstEvent)
                put("first_text_ms", firstText).put("first_reasoning_ms", firstReasoning)
                put("last_progress_ms", last).put("idle_ms", if (last < 0) end else end - last)
                put("terminal", terminal).put("provider_started", dispatched)
                level?.let { put("reasoning_level", it.name) }
                val error = original ?: (failure as? ModelRequestException)
                error?.let { put("underlying_failure", it.failure.name) }
                error?.diagnostic?.let { d ->
                    d.httpStatus?.let { put("http_status", it) }
                    put("reasoning_level_rejected", d.reasoningLevelRejected)
                    d.transport?.let { t ->
                        put("transport_phase", t.phase.name).put("transport_cause", t.cause.name)
                        put("headers_seen", t.responseHeadersSeen).put("sse_frames", t.sseFrames)
                        put("last_frame_age_ms", t.lastFrameAgeMs ?: -1)
                    }
                }
            }
        }
    }

    private fun finish(failure: Throwable?) = record("SUMMARY_END", phase, count, layer,
        (System.nanoTime() - start) / 1_000_000, failure, expired()) { put("reused_parts", reusedParts) }

    // Reduction happens after the model returns. Keep its correlation local to the input,
    // not the thread or last completed request (multiple conversations may finish together).
    class Batch(val epoch: Long, val id: Long) {
        // Written by OrderedSummary after draining the previous route. Each trace freezes its own copy.
        var selection: Selection? = null
        fun reduction(code: RuntimeDiagnostics.Code, before: Long, candidate: Long, target: Long?) {
            try {
                RuntimeDiagnostics.retainSummary(epoch, JSONObject().put("time_ms", System.currentTimeMillis())
                    .put("batch", id).put("event", "SUMMARY_REDUCTION").put("result", code.name)
                    .put("prefix_bytes", before).put("candidate_bytes", candidate)
                    .put("checkpoint_target_bytes", target ?: JSONObject.NULL))
            } catch (_: Exception) { /* Diagnostics never affect publication. */ }
        }
    }

    companion object {
        private val ids = AtomicLong(System.currentTimeMillis())
        fun newBatch(): Batch? = if (RuntimeDiagnostics.enabled)
            Batch(RuntimeDiagnostics.currentEpoch(), ids.incrementAndGet()) else null
        fun <T> measure(batch: Batch? = newBatch(), block: (SummaryTrace?) -> T): T {
            if (batch == null || !RuntimeDiagnostics.enabled) return block(null)
            val trace = SummaryTrace(batch.epoch, batch.id, batch.selection)
            var error: Throwable? = null
            try { return block(trace) }
            catch (failure: Throwable) { error = failure; throw failure }
            finally { trace.finish(error) }
        }
    }
}
