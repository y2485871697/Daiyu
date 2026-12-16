package app.daiyu.android.diagnostics

import org.json.JSONObject
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Process-wide, one instance per enabled diagnostic epoch. No task references or new events.
 * Counts are observations, not lock ownership, successful commits or physical disk writes.
 */
internal class CheckpointPressure {
    private val pending = AtomicInteger()
    private val waitUs = AtomicLong()
    private val admissions = AtomicLong()
    private val proven = AtomicLong()
    private val absent = AtomicLong()
    private val mismatch = AtomicLong()
    private val retireBudget = AtomicLong()
    private val retireAdded = AtomicLong()
    private val retireCleared = AtomicLong()
    private val retireOtherSize = AtomicLong()
    private val retireHit = AtomicLong()
    private val boundBlocksBytes = AtomicLong()
    private val historyReadBytes = AtomicLong()

    fun boundBlocks(bytes: Int) { boundBlocksBytes.addAndGet(bytes.toLong()) }
    fun historyReread(bytes: Long) { historyReadBytes.addAndGet(bytes) }

    // Lifecycle counters, not mutually exclusive reasons for a single allocation.
    fun retireBudgetRejected() { retireBudget.incrementAndGet() }
    fun retirePublished() { retireAdded.incrementAndGet() }
    fun retireReferenceCleared() { retireCleared.incrementAndGet() }
    fun retireLengthMiss() { retireOtherSize.incrementAndGet() }
    fun retireReused() { retireHit.incrementAndGet() }

    fun entering() { pending.incrementAndGet() }
    fun acquired(elapsedNs: Long) {
        pending.decrementAndGet()
        waitUs.addAndGet(elapsedNs.coerceAtLeast(0) / 1_000L)
        admissions.incrementAndGet()
    }

    // Only count existing, identity-checked rows. The fallback may itself stall or fail.
    fun prior(reusable: Boolean, hasCandidate: Boolean) {
        when {
            reusable -> proven
            !hasCandidate -> absent
            else -> mismatch
        }.incrementAndGet()
    }

    fun appendTo(row: JSONObject) {
        row.put("cp_pending", pending.get()).put("cp_admitted_total", admissions.get())
            .put("cp_wait_us_total", waitUs.get()).put("cp_proven_total", proven.get())
            .put("cp_absent_total", absent.get()).put("cp_mismatch_total", mismatch.get())
            .put("cp_retire_budget_total", retireBudget.get()).put("cp_retire_added_total", retireAdded.get())
            .put("cp_retire_cleared_total", retireCleared.get()).put("cp_retire_other_size_total", retireOtherSize.get())
            .put("cp_retire_hit_total", retireHit.get())
            .put("cp_bound_blocks_bytes_total", boundBlocksBytes.get())
            .put("cp_history_read_bytes_total", historyReadBytes.get())
    }
}

/** Same reentrant store monitor with diagnostics on or off. Start before monitor entry,
 * outside the existing transaction timer. Do not include work or log I/O in wait time.
 */
internal inline fun <T> withCheckpointMonitor(monitor: Any, pressure: CheckpointPressure?, work: () -> T): T {
    val started = if (pressure == null) 0L else {
        pressure.entering()
        System.nanoTime()
    }
    return synchronized(monitor) {
        pressure?.acquired(System.nanoTime() - started)
        work()
    }
}
