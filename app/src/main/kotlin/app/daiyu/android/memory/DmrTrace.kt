package app.daiyu.android.memory

/** Fixed-capacity numeric flight recorder. No identifiers, paths, strings or exceptions. */
internal enum class DmrEvent { HOLD, CACHE, CLOSE, COLLECT, MISS, RESIZE, OBSERVE, PRESSURE, TRIM, BLOCKING_GC, OVERFLOW, STATE }
internal enum class DmrReason { ACTIVE, CACHE, QUEUED, SLICE, QUESTION, FENCED, DEVICES, UNCONFIRMED, IMAGES }

internal class DmrTrace {
    var peak = 0L
    var peakTime = 0L
    val atPeak = LongArray(SUMMARY)
    var sequence = 0L
        private set
    private val events = LongArray(ROWS * WIDTH)
    private var cursor = 0
    fun append(kind: DmrEvent, area: Int, bytes: Long, owner: Long, heap: Long, pressure: Int, optional: Long) {
        events[cursor++] = ++sequence
        events[cursor++] = System.nanoTime()
        events[cursor++] = kind.ordinal.toLong()
        events[cursor++] = area.toLong()
        events[cursor++] = bytes
        events[cursor++] = owner
        events[cursor++] = heap
        events[cursor++] = pressure.toLong()
        events[cursor++] = optional
        if (cursor == events.size) cursor = 0
    }
    fun freeze(limit: Long, used: Long, pressure: Int, lost: Long, sampled: Long, holds: LongArray = LongArray(0)): DmrReport {
        val ring = LongArray(minOf(sequence, ROWS.toLong()).toInt() * WIDTH)
        val suffix = ring.size - cursor
        if (suffix > 0) events.copyInto(ring, 0, cursor, events.size)
        events.copyInto(ring, suffix, 0, cursor)
        return DmrReport(longArrayOf(System.nanoTime(), limit, used, pressure.toLong(), lost, peak, peakTime, sampled),
            LongArray(SUMMARY), atPeak.copyOf(), ring, holds)
    }
    companion object {
        const val ROWS = 128
        const val WIDTH = 9
        const val HOLD_WIDTH = 8
        const val HOLDS_PER_AREA = 3
        const val AREA_WIDTH = 9
        val SUMMARY = DmrArea.entries.size * AREA_WIDTH
    }
}

internal class DmrReport(val header: LongArray, val current: LongArray, val peak: LongArray, val events: LongArray,
    val holds: LongArray = LongArray(0))
