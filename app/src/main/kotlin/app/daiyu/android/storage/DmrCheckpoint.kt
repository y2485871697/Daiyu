package app.daiyu.android.storage

import app.daiyu.android.memory.Dmr
import app.daiyu.android.memory.DmrArea
import app.daiyu.android.memory.DmrLease
import java.io.Closeable

/** One serialized writer (or one private initial-frame preparation). No DB or domain
 * references in the ledger. A grant never confers permission to overwrite a witness.
 * Standalone codecs with no cache owner use observe, not an uncloseable lease. */
internal class DmrCheckpoint(
    private val admission: Admission = Admission { bytes, owner -> Dmr.cache(DmrArea.CHECKPOINT, bytes, owner) },
) : Closeable {
    fun interface Admission { fun request(bytes: Long, owner: Long): DmrLease? }
    val gate = CheckpointCachePressure()
    private val owner = Dmr.owner()
    private var binding: DmrLease? = null
    private var bytes = 0L
    private val temporary = ArrayList<DmrLease>()

    // DMR may tighten the local heap gate, never override its resume threshold.
    fun pressure() = maxOf(Dmr.pressure(), if (gate.paused) 1 else 0)
    fun cache(size: Long) = if (gate.paused) null else admission.request(size, owner)

    // Required bindings, including loans detached from an optional cache. Keep them
    // through the transaction, not just the encoder call. An in-place range rewrite
    // of an already accounted binding does not create another array.
    fun hold(size: Int) {
        bytes += size
        val current = binding
        if (current == null) binding = Dmr.track(DmrArea.CHECKPOINT, bytes, owner)
        else current.resize(bytes)
    }

    // Speculative copies may only survive until the next handoff. Publication always
    // makes its own admission against the actual retained size after SQL verification.
    fun speculate(size: Long): Boolean {
        val lease = cache(size) ?: return false
        try { temporary.add(lease) } catch (failure: Throwable) {
            lease.close(); throw failure
        }
        return true
    }

    // The store keeps the owner, never the previous transaction's charges.
    fun finishBindings() {
        binding?.close(); binding = null; bytes = 0
        for (i in temporary.indices) temporary[i].close()
        temporary.clear()
    }

    override fun close() = finishBindings()

    /** Replace, never resize, optional credit. A null owner means a standalone,
     * caller-budgeted cache, not a failed process admission. */
    internal class Slot : Closeable {
        private var lease: DmrLease? = null
        private var size = 0L

        fun admit(memory: DmrCheckpoint?, bytes: Long): Boolean {
            if (bytes == size) return true
            close()
            if (memory != null && bytes > 0) {
                lease = memory.cache(bytes) ?: return false
                size = bytes
            }
            return true
        }

        fun share(): DmrLease? = lease?.share()

        inline fun publish(memory: DmrCheckpoint?, bytes: Long, crossinline install: () -> Unit): Boolean {
            if (!admit(memory, bytes)) return false
            try { install() } catch (failure: Throwable) {
                close(); throw failure
            }
            return true
        }

        override fun close() {
            lease?.close(); lease = null; size = 0
        }
    }
}
