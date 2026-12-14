package app.daiyu.android.diagnostics

/** Separate from the layout ring so a long draw cannot evict the corresponding measurements.
 * Completed slices are ordered by end, not start. Nested costs are inclusive, never additive.
 * No content, identifiers, coordinates or references to composables. */
internal class ScrollDrawTiming {
    enum class Kind { COMPLETE_INK, PARTIAL_INK, WORKFLOW_INK, GEOMETRY }
    private val starts = LongArray(1024)
    private val ends = LongArray(starts.size)
    private val kinds = IntArray(starts.size)
    private var next = 0
    private var size = 0
    private var evictedEnd = Long.MIN_VALUE

    @Synchronized fun add(kind: Kind, start: Long, end: Long) {
        if (size == starts.size) evictedEnd = ends[next] else size++
        starts[next] = start
        ends[next] = end
        kinds[next] = kind.ordinal
        next = (next + 1) % starts.size
    }

    // Per-kind [overlapping calls, wall ns clipped to the frame], then a lost-prefix bit.
    @Synchronized fun sample(from: Long, until: Long): LongArray? {
        val partial = evictedEnd > from
        var result: LongArray? = null
        for (i in 0 until size) {
            val index = (next - 1 - i + starts.size) % starts.size
            if (ends[index] <= from) break
            val elapsed = minOf(until, ends[index]) - maxOf(from, starts[index])
            if (elapsed <= 0) continue
            val row = result ?: LongArray(Kind.entries.size * 2 + 1).also { result = it }
            val at = kinds[index] * 2
            row[at]++
            row[at + 1] += elapsed
        }
        if (!partial) return result
        return (result ?: LongArray(Kind.entries.size * 2 + 1)).also { it[it.lastIndex] = 1L }
    }

    companion object {
        inline fun timed(kind: Kind, work: () -> Unit) {
            val recorder = ScrollTextTiming.active?.draws
            if (recorder == null) { work(); return }
            val start = System.nanoTime()
            try { work() } finally { recorder.add(kind, start, System.nanoTime()) }
        }
    }
}
