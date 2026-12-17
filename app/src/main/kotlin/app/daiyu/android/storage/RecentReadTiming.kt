package app.daiyu.android.storage

/** One successful pane read. Filled synchronously by its worker, then read on the
 * main thread with the published snapshot. No row, owner, SQL or user text. */
internal class RecentReadTiming {
    private val start = System.nanoTime()
    private var previous = start
    val totalUs: Long get() = (previous - start) / 1_000
    var draftUs = 0L
    var conversationUs = 0L
    var openUs = 0L
    var beginUs = 0L
    var lookupUs = 0L
    var memoryHit = false
    var metadataUs = 0L
    var hitUs = 0L
    var rebuildUs = 0L
    var hits = 0
    var rebuilds = 0
    var finishUs = 0L
    var endUs = 0L

    fun lap(): Long {
        val now = System.nanoTime()
        val elapsed = now - previous
        previous = now
        return elapsed / 1_000
    }

    // Include all work on a row, including validation and assistant identity lookup.
    // Charge a failed cache lookup plus rebuild just once, on the rebuild side.
    fun row(hit: Boolean) {
        if (hit) { hits++; hitUs += lap() } else { rebuilds++; rebuildUs += lap() }
    }
}
