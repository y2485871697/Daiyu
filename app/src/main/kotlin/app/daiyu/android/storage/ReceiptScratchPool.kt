package app.daiyu.android.storage

import app.daiyu.android.diagnostics.CheckpointPressure
import app.daiyu.android.diagnostics.HeapSite
import app.daiyu.android.diagnostics.heapSite
import app.daiyu.android.memory.Dmr
import app.daiyu.android.memory.DmrArea
import app.daiyu.android.memory.DmrLease

/** Reusable SQL comparison storage, never a witness. A trim does not touch a borrowed
 * array and a return from a pre-trim generation cannot repopulate the pool. */
internal class ReceiptScratchPool(private val limit: Int) {
    private class Idle(val bytes: ByteArray, val lease: DmrLease)
    private val idle = ArrayList<Idle>()
    private val owner = Dmr.owner()
    private var generation = 0L
    private var used = 0

    @Synchronized fun clear() {
        generation++
        for (entry in idle) entry.lease.close()
        idle.clear()
        used = 0
    }

    private fun take(size: Int, allowLarger: Boolean): ByteArray? {
        var i = idle.indexOfLast { it.bytes.size == size }
        if (i < 0 && allowLarger) {
            val slack = (size / 4).coerceIn(65536, 256 * 1024)
            for (k in idle.indices) if (idle[k].bytes.size in size..(size + slack) &&
                (i < 0 || idle[k].bytes.size < idle[i].bytes.size)) i = k
        }
        if (i < 0) return null
        val found = idle.removeAt(i)
        used -= found.bytes.size
        found.lease.close()
        return found.bytes
    }

    fun <T> use(size: Int, allowLarger: Boolean, observation: CheckpointPressure.HistoryWindow?, work: (ByteArray) -> T): T {
        observation?.requested?.addAndGet(size.toLong())
        val epoch: Long
        val recycled = synchronized(this) {
            val hit = take(size, allowLarger)
            if (idle.isNotEmpty() && Dmr.pressure() != 0) clear()
            epoch = generation
            hit
        }
        val loan = Dmr.track(DmrArea.RECEIPT, (recycled?.size ?: size).toLong(), owner)
        val raw = try {
            if (recycled != null) heapSite(HeapSite.REUSE_RECEIPT_SCRATCH, recycled.size) { recycled }
                else heapSite(HeapSite.NEW_RECEIPT_SCRATCH, size) { ByteArray(size) }
                    .also { observation?.allocated?.addAndGet(size.toLong()) }
        } catch (failure: Throwable) {
            loan.close()
            throw failure
        }
        if (raw.size > size) observation?.larger?.addAndGet(size.toLong())
        return try { work(raw) } finally {
            raw.fill(0)
            loan.close() // transfer only the now-empty capacity to an optional slot
            offer(raw, epoch, observation)
        }
    }

    @Synchronized private fun offer(raw: ByteArray, epoch: Long, observation: CheckpointPressure.HistoryWindow?) {
        if (epoch != generation || raw.size > limit) return
        if (Dmr.pressure() != 0) {
            if (idle.isNotEmpty()) clear()
            return
        }
        while (idle.isNotEmpty() && used > limit - raw.size) {
            val removed = idle.removeAt(0)
            removed.lease.close()
            used -= removed.bytes.size
            observation?.evicted?.addAndGet(removed.bytes.size.toLong())
        }
        if (idle.size >= 24) return
        val lease = Dmr.cache(DmrArea.RECEIPT, raw.size.toLong(), owner) ?: return
        idle.add(Idle(raw, lease))
        used += raw.size
    }
}
