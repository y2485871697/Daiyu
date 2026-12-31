package app.daiyu.android.ui.screens.chat.conversation

/** Offsets in projected Markdown, never in the raw network buffer. A line plan
 * schedules work only: it is neither a draw acknowledgement nor a motor queue. */
internal class ReplyLinePacing {
    enum class Mode(val seconds: Double) { CHARACTER(.064), FAST(.050), LINE(.080), BATCH(.064) }
    private class Wrap(val length: Int, val ends: List<Int>)
    private val measured = java.util.TreeMap<Int, Wrap>()
    private var lastWidth = 22
    // A short suffix can straddle a wrap without a whole line of backlog.
    // Keep the FAST cadence, but paint that single glyph without a mask.
    val hasLineBacklog: Boolean get() = mode != Mode.FAST || ahead[1] - batchStart >= lastWidth
    private var cooldown = 0.0
    private var batchEnd = 0
    private val ahead = IntArray(10)
    // Read only when starting a BATCH; continuation across leaves uses the same plan.
    val firstLineEnd get() = ahead[0]
    val secondLineEnd get() = ahead[1]
    var batchStart = 0
        private set
    var mode = Mode.CHARACTER
        private set
    var pulseAt = 0
        private set

    // Reuse the renderer's locked word wraps. A hard break is handled by the
    // same scan below, including in code blocks and when no layout is mounted.
    fun measured(offset: Int, length: Int, wraps: List<Int>) {
        if (length <= 0) return
        measured[offset] = Wrap(length, wraps)
        wraps.firstOrNull()?.let { if (it in 4..256) lastWidth = it }
    }

    // Keep the sample on the same cursor as the cooldown. The foreground frame
    // loop is recreated after a route change; its first delta cannot see time
    // already spent waiting during handoff. Never mix absolute frame clocks.
    private var previousWake: Long? = null
    fun interval(seconds: Double, wake: Long): Double {
        val previous = previousWake
        previousWake = wake
        return if (previous == null) seconds else maxOf(seconds, (wake - previous) / 1e9)
    }

    fun reset() { batchEnd = 0; pulseAt = 0; cooldown = 0.0; previousWake = null }

    /** Look no further than the first ten pending lines. Native leaf stops
     * remain mandatory, even if a single batch spans several paragraphs. */
    fun next(text: String, bounds: MarkdownTextBoundaries, start: Int, limit: Int, leafLimit: Int,
        leaves: List<Int>, seconds: Double, detached: Boolean): Int {
        if (seconds <= 0 || start >= limit) return start
        if (batchEnd > start && batchEnd <= limit) return minOf(batchEnd, leafLimit)
        // A late frame can satisfy the current interval, never bank the excess.
        // Capping at 50ms made a 64/80ms batch wait a second slow frame.
        cooldown = (cooldown - seconds).coerceAtLeast(0.0)
        if (cooldown > .000001) return start
        var cursor = start
        var count = 0
        var leaf = leaves.binarySearch(start).let { if (it < 0) -it - 1 else it + 1 }
        while (cursor < limit && count < ahead.size) {
            while (leaf < leaves.size && leaves[leaf] <= cursor) leaf++
            val stop = minOf(limit, leaves.getOrNull(leaf) ?: limit)
            val entry = measured.floorEntry(cursor)
            val offset = entry?.key ?: 0
            val layout = entry?.value?.takeIf { cursor - offset < it.length }
            var end = stop
            if (layout != null) {
                val i = layout.ends.binarySearch(cursor - offset).let { if (it < 0) -it - 1 else it + 1 }
                val wrap = layout.ends.getOrNull(i)
                if (wrap != null) end = minOf(stop, offset + wrap)
                else if (detached && stop > offset + layout.length) end = minOf(stop, cursor + lastWidth)
            } else if (detached) {
                // No window in the background. Use the last observed span only
                // for the unseen suffix; an actual wrap always wins on return.
                end = minOf(stop, cursor + lastWidth)
            }
            for (i in cursor until end) if (text[i] == '\n') { end = i + 1; break }
            cursor = bounds.end(end).coerceAtMost(limit)
            if (cursor <= (if (count == 0) start else ahead[count - 1])) break
            ahead[count++] = cursor
        }
        mode = when {
            count >= 10 -> Mode.BATCH
            count >= 3 -> Mode.LINE
            count >= 2 -> Mode.FAST
            else -> Mode.CHARACTER
        }
        batchStart = start
        batchEnd = when (mode) {
            Mode.BATCH -> ahead[2]
            Mode.LINE -> ahead[0]
            else -> bounds.next(start).coerceAtMost(limit)
        }
        pulseAt = batchEnd
        cooldown = mode.seconds
        return minOf(leafLimit, batchEnd)
    }
}
