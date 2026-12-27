package app.daiyu.android.storage

/** One successful pane read. Filled synchronously by its worker, then read on the
 * main thread with the published snapshot. No row, owner, SQL or user text. */
internal class RecentReadTiming {
    private val start = System.nanoTime()
    private var previous = start
    val totalUs: Long get() = (previous - start) / 1_000
    // The read lap ends at endTransaction. Keep preparation and main-thread
    // publication separate; published samples may describe a reused timeline retry.
    var readOnly = false
    var dispatchUs = 0L
    var timelineUs = 0L
    var timelineVersionUs = 0L
    var timelineAnchorsUs = 0L
    var timelineQueryUs = 0L
    var markdownUs = 0L
    var receiptsUs = 0L
    var modelUs = 0L
    var preparedNs = 0L
    var prepareUs = 0L
    var returnUs = 0L
    var publishUs = 0L
    fun dispatched(atNs: Long) { dispatchUs = (start - atNs) / 1_000L }
    fun prepared() {
        preparedNs = System.nanoTime()
        prepareUs = (preparedNs - previous) / 1_000L
    }
    var draftUs = 0L
    var conversationUs = 0L
    var openUs = 0L
    var beginUs = 0L
    // Overlap within the same pool; the checkpoint span is nested in the service span.
    // No stack sampling, pool identifiers, locks or SQL retained after the wait.
    private class Wait(val pool: Any, val start: Long, val totals: LongArray)
    internal enum class Source { OTHER, OUTPUT_TIMES, PREVIEW, TIMELINE, HISTORY, ACTION, CHECKPOINT, USAGE, SCREENSHOT }
    private val totals = LongArray(3 + Source.entries.size)
    fun sources() = Source.entries.joinToString(" ") { "tx_${it.name}=${totals[it.ordinal + 3] / 1_000}" }
    var tracked = false
        private set
    val serviceUs get() = totals[0] / 1_000
    val checkpointUs get() = totals[1] / 1_000
    val archiveUs get() = totals[2] / 1_000
    fun begin(pool: Any, acquire: () -> Unit) {
        val sample = Wait(pool, System.nanoTime(), totals)
        tracked = waiting.compareAndSet(null, sample)
        try { acquire() } finally { if (tracked) waiting.compareAndSet(sample, null) }
    }
    companion object {
        private val waiting = java.util.concurrent.atomic.AtomicReference<Wait?>()
        // Only the first marker of the top-level transaction labels its lifetime.
        // The marker never holds a database, a row or a caller.
        private val source = ThreadLocal<Source>()
        fun startService() { source.set(Source.OTHER) }
        fun tag(kind: Source) {
            if (app.daiyu.android.diagnostics.ScrollTextTiming.replay != null && source.get() == Source.OTHER)
                source.set(kind)
        }
        fun endService(pool: Any, started: Long) {
            val kind = source.get() ?: Source.OTHER
            source.remove()
            val current = waiting.get() ?: return
            if (current.pool !== pool) return
            val elapsed = (System.nanoTime() - maxOf(current.start, started)).coerceAtLeast(0L)
            current.totals[0] += elapsed
            current.totals[kind.ordinal + 3] += elapsed
        }
        fun overlap(pool: Any, kind: Int, started: Long) {
            if (started == 0L) return
            val current = waiting.get() ?: return
            if (current.pool !== pool) return
            // Called before endTransaction, on the single writer. Commit not included.
            current.totals[kind] += (System.nanoTime() - maxOf(current.start, started)).coerceAtLeast(0L)
        }
    }
    var lookupUs = 0L
    var memoryHit = false
    var metadataUs = 0L
    var metadataCpuUs = 0L
    var scanUs = 0L
    var scanRows = 0
    var sizesUs = 0L
    var sizesRows = 0
    var admissionUs = 0L
    var selectedUs = 0L
    fun startAdmission() { subStart = System.nanoTime() }
    fun admitted() {
        val end = System.nanoTime()
        admissionUs = (end - subStart) / 1_000L
        subStart = end
    }
    fun selected() { selectedUs = (System.nanoTime() - subStart) / 1_000L }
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
