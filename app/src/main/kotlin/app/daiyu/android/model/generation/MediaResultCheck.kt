package app.daiyu.android.model.generation

import app.daiyu.android.domain.Message
import app.daiyu.android.references.MessageQuote
import kotlin.math.abs

/** Only the frozen choice, never the request, prompt, result URL or local file. */
internal class MediaResultRegistry {
    private val choices = linkedMapOf<String, Pair<Boolean, MediaOption>>()

    @Synchronized fun accepted(reply: Message, selection: MediaSelection) {
        val key = MessageQuote.turnKey(reply.conversationId.value, reply.runId.value, reply.id.value, 0)
        choices[key] = selection.target.video to selection.option
        if (choices.size > 128) choices.remove(choices.keys.first())
    }

    @Synchronized fun option(turnKey: String?, video: Boolean): MediaOption? =
        turnKey?.let { choices[it] }?.takeIf { it.first == video }?.second

    companion object { val chat = MediaResultRegistry() }
}

/** Null means no proven discrepancy, not a positive verification. Dimensions are coded pixels. */
internal fun MediaOption.resultWarning(width: Int, height: Int, rotation: Int?, durationMs: Long? = null): String? {
    val differences = mutableListOf<String>()
    if (width > 0 && height > 0) {
        val swap = when (rotation) {
            90, 270 -> true
            0, 180 -> false
            else -> null
        }
        val w = if (swap == true) height else width
        val h = if (swap == true) width else height
        // If orientation could not be read, both display orientations must disagree.
        fun possible(matches: (Int, Int) -> Boolean) = matches(w, h) || (swap == null && matches(h, w))
        val pixels = (size ?: resolution).replace('×', 'x').positivePair('x')
        if (pixels != null) {
            // A fixed size already covers the ratio derived from it.
            if (!possible { x, y -> pixels.first == x && pixels.second == y })
                differences += "尺寸 ${pixels.first}×${pixels.second}，实际 ${w}×${h}"
        } else {
            val geometry = mutableListOf<String>()
            val expected = preset?.ratio ?: ratio
            expected.positivePair(':')?.let { (a, b) ->
                // Allow rounded dimensions and encoder alignment, including near-16:9 presets.
                if (!possible { x, y -> abs(x.toDouble() * b / y / a - 1.0) <= 0.03 })
                    geometry += "画幅 $expected"
            }
            // K is a publisher tier, not a pixel contract. For p allow either edge and padding.
            val lines = resolution.takeIf { it.endsWith('p', ignoreCase = true) }?.dropLast(1)?.toIntOrNull()
            if (lines != null && lines > 0 && minOf(abs(w - lines), abs(h - lines)) > maxOf(16, lines / 20))
                geometry += "分辨率 $resolution"
            if (geometry.isNotEmpty()) differences += geometry.joinToString("、") + "，实际 ${w}×${h}"
        }
    }
    if (duration != null && duration > 0 && durationMs != null && durationMs > 0 &&
        abs(durationMs - duration * 1000L) > 500L) {
        differences += "时长 ${duration} 秒，实际 ${durationMs / 1000.0} 秒"
    }
    return if (differences.isEmpty()) null else "与所选参数不符：" + differences.joinToString("；")
}

private fun String.positivePair(separator: Char): Pair<Int, Int>? {
    val split = indexOf(separator)
    if (split <= 0) return null
    val a = substring(0, split).toIntOrNull() ?: return null
    val b = substring(split + 1).toIntOrNull() ?: return null
    return if (a > 0 && b > 0) a to b else null
}
