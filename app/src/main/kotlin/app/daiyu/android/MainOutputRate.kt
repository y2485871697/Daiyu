package app.daiyu.android

import app.daiyu.android.domain.ModelEvent

/** One main run only. Providers normally publish usage at the end, so this is a
 * display estimate, never a usage receipt. Keep lengths and counts, not text. */
internal class MainOutputRate(private val nowMs: () -> Long = { android.os.SystemClock.elapsedRealtime() }) {
    private var request: String? = null
    private val body = mutableMapOf<String, Int>()
    private val reasoning = mutableMapOf<String, Int>()
    private class Bucket(val time: Long, var quarters: Long)
    private val window = ArrayDeque<Bucket>()
    private var started = 0L

    @Synchronized fun reset() {
        request = null
        body.clear()
        reasoning.clear()
        window.clear()
    }

    @Synchronized fun accept(requestId: String, event: ModelEvent) {
        if (request != requestId) {
            reset()
            request = requestId
        }
        when (event) {
            is ModelEvent.TextDelta -> append(body, event.itemId, event.text, false)
            // Responses streams the growing body as replacement TextFinal events.
            is ModelEvent.TextFinal -> append(body, event.itemId, event.text, true)
            is ModelEvent.ReasoningDelta -> append(reasoning, event.itemId, event.text, event.cumulative)
            is ModelEvent.ReasoningFinal -> append(reasoning, event.itemId, event.text, true)
            else -> Unit
        }
    }

    private fun append(lengths: MutableMap<String, Int>, id: String, text: String, cumulative: Boolean) {
        val previous = lengths[id] ?: 0
        val start = if (cumulative) previous else 0
        if (start >= text.length) return
        lengths[id] = previous + (text.length - start)
        // Accumulate fractional tokens across chunks: ~4 ASCII chars or one CJK character.
        var quarters = 0L
        for (i in start until text.length) quarters += when (text[i].code) {
            in 0..127 -> 1L
            in 0x3000..0x9fff, in 0xac00..0xd7af, in 0xff00..0xffef -> 4L
            else -> 2L
        }
        val now = nowMs()
        expire(now)
        if (window.isEmpty()) started = now
        val last = window.lastOrNull()
        if (last != null && now - last.time < 100L) last.quarters += quarters
        else window.addLast(Bucket(now, quarters))
    }

    private fun expire(now: Long) {
        while (window.isNotEmpty() && now - window.first().time >= WINDOW_MS) window.removeFirst()
    }

    @Synchronized fun tokensPerSecond(): Double {
        val now = nowMs()
        expire(now)
        if (window.isEmpty()) return 0.0
        val duration = (now - started).coerceIn(1_000L, WINDOW_MS)
        return window.sumOf { it.quarters } * 250.0 / duration
    }

    private companion object { const val WINDOW_MS = 2_000L }
}
