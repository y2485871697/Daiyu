package app.daiyu.android.diagnostics

import org.json.JSONArray
import org.json.JSONObject
import java.util.ArrayDeque
import java.util.concurrent.TimeUnit

/** Opt-in, process-local snapshots. Never retains a model event, payload or routing identity. */
internal class ModelStreamProgress(
    private val nanoTime: () -> Long = System::nanoTime,
    private val wallTime: () -> Long = System::currentTimeMillis,
) {
    enum class Point(val key: String, val latest: Boolean = false) {
        SENT("sent_ms"), HEADERS("headers_ms"), FIRST_FRAME("first_frame_ms"), LAST_FRAME("last_frame_ms", true),
        FIRST_REASONING("first_reasoning_ms"), LAST_REASONING("last_reasoning_ms", true),
        FIRST_TEXT_DECODED("first_text_decoded_ms"), FIRST_TEXT_DELIVERED("first_text_delivered_ms"),
        TERMINAL("terminal_ms"),
    }
    enum class Outcome { COMPLETED, INTERRUPTED, FAILED, RECORDING_STOPPED }

    inner class Request internal constructor(private val startedNs: Long, private val startedMs: Long) {
        private val times = LongArray(Point.entries.size) { -1L }
        private var frames = 0L
        private var ended = -1L
        private var outcome: Outcome? = null
        private fun elapsed() = TimeUnit.NANOSECONDS.toMillis(nanoTime() - startedNs).coerceAtLeast(0)

        @Synchronized fun mark(point: Point) {
            if (outcome == null && (point.latest || times[point.ordinal] < 0)) times[point.ordinal] = elapsed()
        }
        @Synchronized fun frame() {
            if (outcome != null) return
            val at = elapsed()
            if (frames++ == 0L) times[Point.FIRST_FRAME.ordinal] = at
            times[Point.LAST_FRAME.ordinal] = at
        }
        @Synchronized fun end(result: Outcome) {
            if (outcome != null) return
            ended = elapsed()
            outcome = result
        }
        @Synchronized internal fun json() = JSONObject().apply {
            put("started_at_ms", startedMs)
            put("elapsed_ms", if (ended < 0L) elapsed() else ended)
            put("outcome", outcome?.name ?: "ACTIVE")
            put("sse_frames", frames)
            Point.entries.forEach { point -> times[point.ordinal].takeIf { it >= 0 }?.let { put(point.key, it) } }
        }
    }

    private val requests = ArrayDeque<Request>()
    private var enabled = false
    @Synchronized fun setEnabled(value: Boolean) {
        enabled = value
        if (!value) requests.forEach { it.end(Outcome.RECORDING_STOPPED) }
    }
    @Synchronized fun begin(): Request? {
        if (!enabled) return null
        return Request(nanoTime(), wallTime()).also {
            if (requests.size == MAX_REQUESTS) requests.removeFirst().end(Outcome.RECORDING_STOPPED)
            requests.addLast(it)
        }
    }
    @Synchronized fun export(): JSONArray = JSONArray().apply { requests.forEach { put(it.json()) } }
    @Synchronized fun clear() {
        requests.forEach { it.end(Outcome.RECORDING_STOPPED) }
        requests.clear()
    }

    companion object { internal const val MAX_REQUESTS = 32 }
}
