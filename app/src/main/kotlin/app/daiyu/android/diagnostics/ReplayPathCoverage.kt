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
        val from = maxOf(input, start)
        val until = minOf(stop, end)
        if (until <= from) return
        // Clipping the first span at input does not make it overlap another one.
        if (from < cursor) nested++
        val duration = until - maxOf(cursor, from)
        if (duration <= 0) return
        occupied[source] += duration
        total += duration
        cursor = until
    }
}

/** Only a row execution counts. A band opening alone never implies that a row ran.
 * Reset at each slice: a band that started elsewhere is not an observed opening. */
internal class ReplayBandRows {
    val counts = IntArray(4)
    var outside = 0
        private set
    private var until = Long.MIN_VALUE
    private var bucket = 3

    fun reset() {
        counts.fill(0)
        outside = 0
        until = Long.MIN_VALUE
        bucket = 3
    }

    fun open(index: Int, start: Long, stop: Long) {
        require(index in counts.indices && start <= stop)
        // Overlapping openings are ambiguous, not a second execution.
        bucket = if (start < until) 3 else index
        until = maxOf(until, stop)
    }

    fun executed(at: Long) {
        if (at < until) counts[bucket]++ else outside++
    }
}
