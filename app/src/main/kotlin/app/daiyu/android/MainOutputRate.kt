package app.daiyu.android

import app.daiyu.android.domain.ModelEvent
import java.util.Locale

/** Controller-local, bounded and non-persistent. No message content or credentials. */
internal class MainOutputCalibrations {
    data class Key(val provider: String, val model: String, val configuration: String, val effort: String)
    private val entries = LinkedHashMap<Key, OutputScale>(32, .75f, true)

    @Synchronized fun forModel(key: Key): OutputScale = entries.getOrPut(key) {
        if (entries.size >= 32) entries.remove(entries.keys.first())
        OutputScale()
    }
}

internal class OutputScale {
    @Volatile var factor = 1.0
        private set

    @Synchronized fun learn(tokens: Long, quarters: Long) {
        // Small samples and large discrepancies (e.g. hidden reasoning) make poor predictors.
        if (tokens < 16 || quarters < 64) return
        val observed = tokens * 4.0 / quarters
        if (observed in 0.5..2.0) factor += (observed - factor) * 0.25
    }
}

/** One main run. The rolling estimate and the request-wide receipt have separate clocks.
 * Neither is written back to accounting. Keep lengths and counts, not text. */
internal class MainOutputRate(
    private val scale: OutputScale = OutputScale(),
    private val nowMs: () -> Long = { android.os.SystemClock.elapsedRealtime() },
) {
    private var request: String? = null
    private val body = mutableMapOf<String, Int>()
    private val reasoning = mutableMapOf<String, Int>()
    private val otherOutput = mutableMapOf<String, Int>()
    private class Bucket(val time: Long, var quarters: Long)
    private val window = ArrayDeque<Bucket>()
    private var started = 0L
    private var firstOutput = 0L
    private var lastOutput = 0L
    private var totalQuarters = 0L
    private var factor = 1.0
    private data class Receipt(val tokens: Long, val perSecond: Double)
    private var receipt: Receipt? = null
    private var comparable = true

    private fun reset() {
        request = null
        body.clear()
        reasoning.clear()
        otherOutput.clear()
        window.clear()
        totalQuarters = 0L
        receipt = null
        comparable = true
    }

    // Learn exactly once, only after successful request completion. New requests, failures
    // and abandoned retries must not train the shared model from a partial snapshot.
    @Synchronized fun complete() {
        if (comparable) receipt?.let { scale.learn(it.tokens, totalQuarters) }
        reset()
    }

    @Synchronized fun accept(requestId: String, event: ModelEvent, interrupted: Boolean = false) {
        if (request != requestId) {
            reset()
            request = requestId
            factor = scale.factor
        }
        if (interrupted) comparable = false
        when (event) {
            is ModelEvent.TextDelta -> append(body, event.itemId, event.text, false)
            // Responses streams the growing body as replacement TextFinal events.
            is ModelEvent.TextFinal -> append(body, event.itemId, event.text, true)
            is ModelEvent.ReasoningDelta -> append(reasoning, event.itemId, event.text, event.cumulative)
            is ModelEvent.ReasoningFinal -> append(reasoning, event.itemId, event.text, true)
            is ModelEvent.OutputDelta -> append(otherOutput, event.itemId, event.text, event.cumulative)
            // A receipt replaces, rather than adds to, earlier snapshots (including null).
            is ModelEvent.Usage -> {
                // Exclude both prefill and any trailing wait for the usage frame.
                val elapsed = lastOutput - firstOutput
                receipt = event.outputTokens?.takeIf { comparable && it > 0 && totalQuarters > 0 && elapsed >= 200L }
                    ?.let { Receipt(it, it * 1_000.0 / elapsed) }
            }
            is ModelEvent.ToolReady, is ModelEvent.NativeSearch -> comparable = false
            else -> Unit
        }
    }

    private fun append(lengths: MutableMap<String, Int>, id: String, text: String, cumulative: Boolean) {
        val previous = lengths[id] ?: 0
        val start = if (cumulative) previous else 0
        if (start > text.length) comparable = false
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
        if (totalQuarters == 0L) firstOutput = now
        lastOutput = now
        totalQuarters += quarters
        receipt = null // a previous receipt no longer covers the growing output
        expire(now)
        if (window.isEmpty()) started = now
        val last = window.lastOrNull()
        if (last != null && now - last.time < 100L) last.quarters += quarters
        else window.addLast(Bucket(now, quarters))
    }

    private fun expire(now: Long) {
        while (window.isNotEmpty() && now - window.first().time >= WINDOW_MS) window.removeFirst()
    }

    fun label(): String {
        val speed: Double
        val measured: Boolean
        synchronized(this) {
            val now = nowMs()
            expire(now)
            if (window.isEmpty()) return "0t/s"
            val average = receipt?.perSecond?.takeIf { comparable }
            measured = average != null
            speed = average ?: (window.sumOf { it.quarters } * 250.0 * factor /
                (now - started).coerceIn(1_000L, WINDOW_MS))
        }
        return String.format(Locale.ROOT, if (measured) "%.1ft/s" else "≈%.1ft/s", speed)
    }

    private companion object { const val WINDOW_MS = 2_000L }
}
