package app.daiyu.android.diagnostics

/** Post-drain only. Ordered spans are clipped to one UI slice; an enclosing invalidated
 * scope owns its nested time. This union is not additional to frame sites or CPU time. */
internal class ReplayPathCoverage(private val input: Long, private val end: Long) {
    private var last = Long.MIN_VALUE
    private var cursor = input
    val occupied = LongArray(ReplayFrameProbe.Source.entries.size)
    var total = 0L
        private set
    var nested = 0
        private set

    init { require(end >= input) }

    fun add(source: Int, start: Long, stop: Long) {
        require(stop >= start && start >= last)
        last = start
        if (stop <= input || start >= end || stop == start) return
        if (start < cursor) nested++
        val until = minOf(stop, end)
        val duration = until - maxOf(cursor, start)
        if (duration <= 0) return
        occupied[source] += duration
        total += duration
        cursor = until
    }
}
