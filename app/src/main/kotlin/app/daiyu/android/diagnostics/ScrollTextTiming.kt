package app.daiyu.android.diagnostics

import android.os.Debug

/** Short, non-nested text measurements. The main thread writes; the frame worker reads by vsync. */
internal class ScrollTextTiming {
    enum class Part { PREPARE, CANDIDATE, NEXT_LINE, MEASURE, WORD_WRAP }
    enum class MeasurePath(val label: String) { INK_ONLY("ink_only"), CLEARANCE("clearance") }
    data class Measure(val path: MeasurePath, val startOffsetNs: Long, val wallNs: Long, val cpuNs: Long)
    data class FrameSample(val totals: LongArray, val longestMeasure: Measure?)

    private val starts = LongArray(512)
    private val ends = LongArray(starts.size)
    private val kinds = IntArray(starts.size)
    private val measurePaths = arrayOfNulls<MeasurePath>(starts.size)
    private val measureCpuNs = LongArray(starts.size)
    private var next = 0
    private var size = 0

    @Synchronized fun add(part: Part, start: Long, end: Long, path: MeasurePath? = null, cpuNs: Long = -1) {
        starts[next] = start; ends[next] = end; kinds[next] = part.ordinal
        measurePaths[next] = path; measureCpuNs[next] = cpuNs
        next = (next + 1) % starts.size
        if (size < starts.size) size++
    }
    // Only time intersecting this frame. A wrapped buffer may not cover its beginning.
    @Synchronized fun sample(from: Long, until: Long): FrameSample {
        val totals = LongArray(Part.entries.size + 1)
        if (size == starts.size && starts[next] > from) totals[totals.lastIndex] = 1
        var longest = -1
        var minOverlap = 4_000_000L
        for (i in 0 until size) {
            val index = (next - 1 - i + starts.size) % starts.size
            if (ends[index] <= from) break
            val amount = minOf(ends[index], until) - maxOf(starts[index], from)
            if (amount > 0) totals[kinds[index]] += amount
            if (amount >= minOverlap && measurePaths[index] != null) {
                longest = index
                minOverlap = amount
            }
        }
        // Report one call per frame. Wall and CPU describe the entire call, not the overlap.
        val measure = if (longest < 0) null else Measure(measurePaths[longest]!!, starts[longest] - from,
            ends[longest] - starts[longest], measureCpuNs[longest])
        return FrameSample(totals, measure)
    }

    companion object {
        @Volatile var active: ScrollTextTiming? = null
        inline fun <T> timedMeasure(path: MeasurePath, work: () -> T): T {
            val capture = active ?: return work()
            val cpuStart = Debug.threadCpuTimeNanos()
            val start = System.nanoTime()
            return try { work() } finally {
                val end = System.nanoTime()
                val cpuEnd = Debug.threadCpuTimeNanos()
                capture.add(Part.MEASURE, start, end, path, if (cpuStart > 0 && cpuEnd >= cpuStart) cpuEnd - cpuStart else -1)
            }
        }
        inline fun <T> timed(part: Part, work: () -> T): T {
            val capture = active ?: return work()
            val start = System.nanoTime()
            return try { work() } finally { capture.add(part, start, System.nanoTime()) }
        }
    }
}
