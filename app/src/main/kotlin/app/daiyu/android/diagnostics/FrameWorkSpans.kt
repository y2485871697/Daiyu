package app.daiyu.android.diagnostics

/** Estimated clock bounds reconstructed from the components of one FrameMetrics row.
 * Not CPU scheduling evidence: a span in the first slice can belong to earlier work. */
internal class FrameUiRange(val intended: Long, val input: Long, val drawEnd: Long) {
    companion object {
        fun fromMetrics(vsync: Long, total: Long, delay: Long, input: Long, animation: Long,
            measure: Long, draw: Long): FrameUiRange? {
            if (vsync < 0 || total <= 0 || total > Long.MAX_VALUE - vsync) return null
            var cursor = 0L
            for (value in longArrayOf(delay, input, animation, measure, draw)) {
                if (value < 0 || value > total - cursor) return null
                cursor += value
            }
            return if (cursor == delay) null else FrameUiRange(vsync, vsync + delay, vsync + cursor)
        }
    }
}

/** Single writer, then read after drain. Primitive bounded storage, no row identifiers.
 * Append order is completion order, so the start of an omitted nested span can be earlier. */
internal class FrameWorkSpans(private val kinds: Int, capacity: Int = 1 shl 20, gapCapacity: Int = 0) {
    init { require(kinds in 1..256 && capacity > 0 && gapCapacity in 0..16) }
    // Eight bytes per common span, with nanosecond precision: signed 32-bit
    // start delta from an anchor, unsigned 24-bit duration, unsigned 8-bit kind.
    // Rebase on sparse timestamps. Long nested spans keep exact bounds in a
    // separate bounded column set instead of rounding or discarding them.
    private val packed = LongArray(capacity)
    private val auxiliary = minOf(capacity, 4096)
    private val anchorAt = IntArray(auxiliary)
    private val anchorNs = LongArray(auxiliary)
    private val wideStarts = LongArray(auxiliary)
    private val wideEnds = LongArray(auxiliary)
    private val wideKinds = ByteArray(auxiliary)
    private val gaps = LongArray(gapCapacity * 2)
    private var gapCount = 0
    private var gapStart = -1L
    val bufferBytes: Long get() = 8L * packed.size + 29L * auxiliary + 8L * gaps.size
    private var packedCount = 0
    private var wideCount = 0
    private var anchors = 0
    val count: Int get() = packedCount + wideCount
    var skipped = 0L
        private set
    private var firstOmittedStart = Long.MAX_VALUE

    // Open and close on the writer. An intentional pause does not exhaust the
    // buffer or invalidate later frames. A slice touching it is not zero work.
    fun pause(at: Long) {
        check(gapStart < 0 && gapCount < gaps.size / 2 && at >= 0 &&
            (gapCount == 0 || at >= gaps[gapCount * 2 - 1]))
        gapStart = at
    }

    fun resume(at: Long) {
        check(gapStart >= 0 && at >= gapStart)
        if (at > gapStart) {
            gaps[gapCount * 2] = gapStart
            gaps[gapCount * 2 + 1] = at
            gapCount++
        }
        gapStart = -1L
    }

    fun captureGaps(): LongArray {
        check(gapStart < 0)
        return gaps.copyOf(gapCount * 2)
    }

    fun intersectsGap(from: Long, until: Long): Boolean {
        check(gapStart < 0)
        if (until <= from) return false
        for (i in 0 until gapCount * 2 step 2) {
            if (gaps[i] >= until) break
            if (gaps[i + 1] > from) return true
        }
        return false
    }

    fun add(kind: Int, start: Long, end: Long) {
        if (start < 0 || end <= start || (gapStart >= 0 && start >= gapStart)) return
        require(kind in 0 until kinds)
        if (count == packed.size) { omit(start); return }
        val duration = end - start
        if (duration > DURATION_MASK) {
            if (wideCount == wideStarts.size) { omit(start); return }
            wideStarts[wideCount] = start
            wideEnds[wideCount] = end
            wideKinds[wideCount++] = kind.toByte()
            return
        }
        var offset = if (anchors == 0) Long.MIN_VALUE else start - anchorNs[anchors - 1]
        if (offset < Int.MIN_VALUE || offset > Int.MAX_VALUE) {
            if (anchors == anchorNs.size) { omit(start); return }
            anchorAt[anchors] = packedCount
            anchorNs[anchors++] = start
            offset = 0
        }
        packed[packedCount++] = (offset shl 32) or (duration shl 8) or kind.toLong()
    }

    private fun omit(start: Long) {
        skipped++
        firstOmittedStart = minOf(firstOmittedStart, start)
    }

    // Pairs: starts inside the half-open slice and inclusive wall time clipped to it.
    // Cross-boundary work contributes time, not a second start. Null means lost evidence.
    fun sample(from: Long, until: Long): LongArray? {
        if (from < 0 || until < from || (until > from && until > firstOmittedStart) ||
            intersectsGap(from, until)) return null
        val totals = LongArray(kinds * 2)
        if (until == from) return totals
        fun sum(kind: Int, start: Long, end: Long) {
            val overlap = minOf(end, until) - maxOf(start, from)
            if (overlap <= 0) return
            val at = kind * 2
            if (start >= from) totals[at]++
            totals[at + 1] += overlap
        }
        var anchor = 0
        for (i in 0 until packedCount) {
            if (anchor + 1 < anchors && i == anchorAt[anchor + 1]) anchor++
            val value = packed[i]
            val start = anchorNs[anchor] + (value shr 32)
            sum(value.toInt() and 0xff, start, start + ((value ushr 8) and DURATION_MASK))
        }
        for (i in 0 until wideCount) sum(wideKinds[i].toInt() and 0xff, wideStarts[i], wideEnds[i])
        return totals
    }

    private companion object { const val DURATION_MASK = 0xFF_FFFFL }
}
