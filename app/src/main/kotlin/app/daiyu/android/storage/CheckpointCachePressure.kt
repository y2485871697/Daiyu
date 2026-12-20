package app.daiyu.android.storage

/** Writer-confined. Reserve the last third of the Java heap for the actual payload,
 * database work and concurrent readers. Only a later operation may resume caching. */
internal class CheckpointCachePressure(
    heap: Long = Runtime.getRuntime().maxMemory(),
    private val usage: Usage = Usage {
        val rt = Runtime.getRuntime()
        rt.totalMemory() - rt.freeMemory()
    },
) {
    fun interface Usage { fun used(): Long }
    val stopAt = ChatCacheBudget.stopAt(heap)
    private val resumeAt = stopAt - heap / 8
    var used = 0L
        private set
    var paused = false
        private set

    fun inspect(pending: Int, boundary: Boolean): Boolean {
        if (paused && !boundary) return true
        used = usage.used()
        // Subtract pending first: include the cost of a new output buffer, not a loan.
        paused = used >= stopAt - pending || (paused && used > resumeAt)
        return paused
    }

    fun pause() { paused = true }
}
