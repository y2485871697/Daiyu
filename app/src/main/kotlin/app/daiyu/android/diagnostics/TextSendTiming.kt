package app.daiyu.android.diagnostics

import android.os.Debug
import org.json.JSONObject

/** One synchronous plain-text preparation. No conversation, message or thread identifiers.
 * Never propagate to the runner or to concurrent sends. SQL intervals include reader callbacks;
 * their inclusive costs must not be added to the enclosing phase. */
internal class TextSendTiming private constructor(private val epoch: Long) {
    enum class Point {
        RESERVED, WORKER, PREPARE, PRESENTATION_READY, DRAFT_READY, SETTINGS_READY,
        CONTEXT_START, READ_TRANSACTION, ROWS_READY, FROZEN, REVISION_READY, EFFECTIVE_READY,
        CONTEXT_READY, REFERENCES_START, MODEL_READY, RESOURCES_READY, ACCEPTANCE_START,
        WRITE_TRANSACTION, VERIFY_START, VERIFY_ROWS, INSERT_START, COMMITTED, INSTALL_END, END
    }
    enum class Outcome { ACCEPTED, REJECTED, UNKNOWN, ABORTED }
    private val wall = System.currentTimeMillis()
    private val start = System.nanoTime()
    val wire = TextSendWire(epoch, wall, start)
    private val elapsed = LongArray(Point.entries.size) { -1 }
    private val cpu = LongArray(Point.entries.size) { -1 }
    private var baseCpu = -1L
    private var rows = -1
    private var verified = -1L
    private var verifying = false
    private class Reads {
        var count = 0L
        var bytes = 0L
        var total = 0L
        var longest = 0L
        fun add(size: Long, ns: Long) {
            count++; bytes += size; total += ns; longest = maxOf(longest, ns)
        }
        fun json() = JSONObject().put("count", count).put("bytes", bytes)
            .put("inclusive_us", total / 1000).put("max_us", longest / 1000)
    }
    private val read = Reads()
    private val verify = Reads()
    fun largeHistory(bytes: Long, durationNs: Long) {
        (if (verifying) verify else read).add(bytes, durationNs)
    }
    fun reached(point: Point) {
        if (elapsed[point.ordinal] >= 0) return
        elapsed[point.ordinal] = (System.nanoTime() - start) / 1000
        if (point == Point.VERIFY_ROWS) verifying = true
        if (point == Point.INSERT_START) verifying = false
        if (point < Point.WORKER) return
        try {
            val now = Debug.threadCpuTimeNanos()
            if (point == Point.WORKER) baseCpu = now
            if (baseCpu >= 0 && now >= baseCpu) cpu[point.ordinal] = (now - baseCpu) / 1000
        } catch (_: Throwable) { /* Optional counter, never a send condition. */ }
    }
    fun rowsReady(count: Int) { rows = count; reached(Point.ROWS_READY) }
    fun verifiedBytes(size: Long) { if (verifying) verified = size }
    fun enter() {
        try { local.set(this) } catch (_: Throwable) { return }
        reached(Point.WORKER)
    }
    fun finish(outcome: Outcome) {
        try {
            local.remove()
            if (!RuntimeDiagnostics.enabled || epoch != RuntimeDiagnostics.currentEpoch()) return
            reached(Point.END)
            fun points(values: LongArray) = JSONObject().apply {
                for (p in Point.entries) if (values[p.ordinal] >= 0) put(p.name, values[p.ordinal])
            }
            RuntimeDiagnostics.retainTextSend(epoch, JSONObject().put("time_ms", System.currentTimeMillis())
                .put("stage", "TEXT_SEND_PREPARE").put("code", outcome.name).put("started_at_ms", wall)
                .put("through_us", points(elapsed)).put("worker_cpu_through_us", points(cpu))
                .put("rows", rows).put("verified_bytes", verified)
                .put("large_history_outside_verify", read.json()).put("large_history_verify", verify.json()))
        } catch (_: Throwable) { /* Diagnostics must not change acceptance or cleanup. */ }
    }
    companion object {
        private val local = ThreadLocal<TextSendTiming>()
        fun current(): TextSendTiming? = if (RuntimeDiagnostics.enabled) local.get() else null
        fun begin(): TextSendTiming? = if (!RuntimeDiagnostics.enabled) null else try {
            TextSendTiming(RuntimeDiagnostics.currentEpoch())
        } catch (_: Throwable) { null }
    }
}

/** Only the timing origin crosses to the main model. Observe one POST attempt, not a
 * later retry, tool continuation or separate summary request. Missing events are unknown. */
class TextSendWire internal constructor(private val epoch: Long, private val wall: Long, private val start: Long) {
    private val claimed = java.util.concurrent.atomic.AtomicBoolean()
    private enum class Point { POST_START, BODY_SENT, HEADERS }
    internal fun claim(): TextSendWire? {
        if (!claimed.compareAndSet(false, true)) return null
        mark(Point.POST_START)
        return this
    }
    internal fun sent() = mark(Point.BODY_SENT)
    internal fun headers() = mark(Point.HEADERS)
    private fun mark(point: Point) {
        try {
            if (!RuntimeDiagnostics.enabled || epoch != RuntimeDiagnostics.currentEpoch()) return
            val us = (System.nanoTime() - start) / 1000
            RuntimeDiagnostics.retainTextWire(epoch, JSONObject().put("time_ms", System.currentTimeMillis())
                .put("stage", "TEXT_SEND_WIRE").put("code", point.name).put("started_at_ms", wall)
                .put("elapsed_us", us))
        } catch (_: Throwable) { /* Never propagate a tracing failure into transport. */ }
    }
}
