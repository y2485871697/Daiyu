package app.daiyu.android.storage

/** Writer-confined. Reserve the last third of the Java heap for the actual payload,
 * database work and concurrent readers. Only a later operation may resume caching. */
internal class CheckpointCachePressure(
    val heap: Long = Runtime.getRuntime().maxMemory(),
    private val usage: Usage = Live,
) {
    fun interface Usage { fun used(): Long }
    private object Live : Usage {
        private val runtime = Runtime.getRuntime()
        override fun used() = runtime.totalMemory() - runtime.freeMemory()
    }
    private var refreshAt = Long.MIN_VALUE
    private var sample = 0L

    // Share one sample across small writes, column passes and index trimming.
    // Large allocations and explicit/injected readings keep their original probes.
    internal fun sampledUsage(pending: Int = 0): Long {
        if (usage !== Live) return usage.used()
        val now = System.nanoTime()
        if (now >= refreshAt || pending >= 64 * 1024) {
            sample = usage.used()
            refreshAt = now + 200_000_000L
        }
        return sample
    }
    val stopAt = ChatCacheBudget.stopAt(heap)
    private val resumeAt = stopAt - heap / 8
    var used = 0L
        private set
    var paused = false
        private set

    fun inspect(pending: Int, boundary: Boolean): Boolean {
        if (paused && !boundary) return true
        used = sampledUsage(pending)
        // Subtract pending first: include the cost of a new output buffer, not a loan.
        paused = used >= stopAt - pending || (paused && used > resumeAt)
        return paused
    }

    fun pause() { paused = true }
}
