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
internal class FrameWorkHistory(private val kinds: Int, capacity: Int) {
    private val starts = LongArray(capacity)
    private val ends = LongArray(capacity)
    private val types = IntArray(capacity)
    var count = 0
        private set
    var skipped = 0L
        private set
    private var firstOmittedStart = Long.MAX_VALUE

    fun add(kind: Int, start: Long, end: Long) {
        if (start < 0 || end <= start) return
        if (count == starts.size) {
            skipped++
            firstOmittedStart = minOf(firstOmittedStart, start)
            return
        }
        types[count] = kind
        starts[count] = start
        ends[count++] = end
    }

    // Pairs: starts inside the half-open slice and inclusive wall time clipped to it.
    // Cross-boundary work contributes time, not a second start. Null means lost evidence.
    fun sample(from: Long, until: Long): LongArray? {
        if (from < 0 || until < from || (until > from && until > firstOmittedStart)) return null
        val totals = LongArray(kinds * 2)
        if (until == from) return totals
        for (i in 0 until count) {
            val overlap = minOf(ends[i], until) - maxOf(starts[i], from)
            if (overlap <= 0) continue
            val at = types[i] * 2
            if (starts[i] >= from) totals[at]++
            totals[at + 1] += overlap
        }
        return totals
    }
}
