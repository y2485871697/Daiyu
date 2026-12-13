package app.daiyu.android.voice.duplex

/** SeedDuplex provides separate PCM and text events. Advance estimated Unicode character
 *  boundaries from locally played frames, never the number of frames received or queued. */
internal class DuplexCaptionClock {
    var text = ""; private set
    private var points = 0
    private var spokenPoints = 0
    private var played = 0L
    private var textComplete = false
    private var audioEnd: Long? = null
    private var anchorFrame = 0L
    private var anchorPoints = 0
    private var anchored = false
    private var finished = false
    private var liveCharactersPerSecond = 5

    val visible: Int get() = text.offsetByCodePoints(0, spokenPoints)

    fun reset() {
        text = ""; points = 0; spokenPoints = 0; played = 0; textComplete = false
        audioEnd = null; anchored = false; finished = false
    }

    fun updateText(projected: String, complete: Boolean) {
        // An authoritative final snapshot can revise the text. Keep the display index bounded.
        text = projected
        points = text.codePointCount(0, text.length)
        spokenPoints = minOf(spokenPoints, points)
        textComplete = complete
        liveCharactersPerSecond = if (text.count { it in 'a'..'z' || it in 'A'..'Z' } > points / 2) 13 else 5
        refresh()
    }

    fun played(frames: Long) {
        played = maxOf(played, frames)
        refresh()
    }

    fun endAudio(frames: Long) { audioEnd = frames; anchored = false; refresh() }
    fun extendAudio() { audioEnd = null; anchored = false; finished = false }
    fun finish() { finished = true; refresh() }

    private fun refresh() {
        val end = audioEnd
        if (finished || (end != null && played >= end)) {
            spokenPoints = points
            return
        }
        val estimated = if (end != null && textComplete) {
            if (!anchored) { anchorFrame = played; anchorPoints = spokenPoints; anchored = true }
            val base = minOf(anchorPoints, points)
            base + ((points - base).toLong() * (played - anchorFrame) / (end - anchorFrame)).toInt()
        } else {
            (played * liveCharactersPerSecond / DoubaoDuplexProtocol.OUTPUT_RATE).coerceAtMost(points.toLong()).toInt()
        }
        spokenPoints = maxOf(spokenPoints, estimated.coerceIn(0, points))
    }
}

/** Maps the unsigned native playback head to audible PCM frames, excluding threshold padding. */
internal class DuplexCaptionFrames {
    private val padding = ArrayDeque<LongRange>()
    private var playedPadding = 0L

    fun addPadding(start: Long, length: Int) {
        if (length <= 0) return
        val contiguous = padding.lastOrNull()?.takeIf { it.last + 1 == start }
        if (contiguous != null) padding.removeLast()
        padding.addLast((contiguous?.first ?: start) until (start + length))
    }

    fun playedPcm(written: Long, head: Int): Long {
        val pending = (written - (head.toLong() and 0xffffffffL)) and 0xffffffffL
        val played = (written - pending).coerceAtLeast(0)
        while (padding.firstOrNull()?.let { it.last < played } == true) {
            val finished = padding.removeFirst()
            playedPadding += finished.last + 1 - finished.first
        }
        val partial = padding.firstOrNull()?.let { (played - it.first).coerceAtLeast(0) } ?: 0
        return (played - playedPadding - partial).coerceAtLeast(0)
    }

    fun clear() { padding.clear(); playedPadding = 0 }
}
