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
    var metadataCpuUs = 0L
    var scanUs = 0L
    var scanRows = 0
    var sizesUs = 0L
    var sizesRows = 0
    private var metadataCpuStart = 0L
    private var subStart = 0L

    // These spans are nested inside metadataUs. Do not advance the outer lap clock.
    fun startMetadata() {
        metadataCpuStart = android.os.Debug.threadCpuTimeNanos()
        subStart = System.nanoTime()
    }
    fun scanned(count: Int) {
        scanUs = (System.nanoTime() - subStart) / 1_000L
        scanRows = count
    }
    fun startSizes() { subStart = System.nanoTime() }
    fun sized(count: Int) {
        sizesUs = (System.nanoTime() - subStart) / 1_000L
        sizesRows = count
    }
    fun finishMetadata() {
        val end = android.os.Debug.threadCpuTimeNanos()
        metadataCpuUs = if (metadataCpuStart > 0L && end >= metadataCpuStart) (end - metadataCpuStart) / 1_000L else -1L
        metadataUs += lap()
    }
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
