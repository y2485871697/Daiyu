package app.daiyu.android.storage

/** Heap admission for history reads. Wire-format and recovery limits remain independent. */
internal class HistoryMemoryBudget(private val maxHeap: Long, usedHeap: Long) {
    init { require(maxHeap > 0 && usedHeap in 0..maxHeap) }

    val pageBytes = minOf(16 * MIB, maxHeap / 16)
    val retainedWindowBytes = 2 * pageBytes
    val retainedRowBytes = pageBytes
    val legacyCheckpointBytes = pageBytes
    val usageBytes = minOf(8 * MIB, pageBytes)
    val usageCheckpointBytes = minOf(2 * MIB, usageBytes)
    val mutationBytes = minOf(maxHeap / 6, (maxHeap - usedHeap - maxHeap / 8).coerceAtLeast(0) / 3)
    // Retained, decoded objects (including UTF-16), not their encoded SQL columns.
    // Leave at least half of the available working set for send and commit verification.
    val editRetainedBytes = minOf(maxHeap / 4, (maxHeap - usedHeap - maxHeap / 8).coerceAtLeast(0) / 2)
    val actionRowBytes = minOf(64 * MIB, maxHeap / 8)

    companion object {
        private const val MIB = 1024L * 1024
        fun current(): HistoryMemoryBudget {
            val runtime = Runtime.getRuntime()
            val max = runtime.maxMemory()
            return HistoryMemoryBudget(max, (runtime.totalMemory() - runtime.freeMemory()).coerceIn(0, max))
        }
    }
}
