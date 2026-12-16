package app.daiyu.android.storage

import app.daiyu.android.context.CheckpointPreservation
import app.daiyu.android.diagnostics.CheckpointPressure
import app.daiyu.android.domain.runtime.ExecutionPhase
import app.daiyu.android.domain.runtime.RunCheckpoint

internal data class RuntimeCheckpointStamp(
    val message: String, val conversation: String, val run: String, val owner: String,
    val process: String, val revision: Long, val phase: String,
) {
    companion object {
        fun of(checkpoint: RunCheckpoint, process: String) = RuntimeCheckpointStamp(
            checkpoint.message.id.value, checkpoint.message.conversationId.value, checkpoint.message.runId.value,
            checkpoint.owner, process, checkpoint.revision, checkpoint.phase.name,
        )
    }
}

/** Lease-local, in commit order. Interleaved runs share one byte budget, not one slot.
 * SQLiteRuntimeStore serializes commits and proves exact payload equality inside the transaction.
 */
internal class RuntimeCheckpointReuse(
    private val maxBytes: Int = 16 * 1024 * 1024,
    private val pressure: () -> CheckpointPressure? = { null },
) {
    private class Entry(val stamp: RuntimeCheckpointStamp, val encoded: ByteArray, val facts: CheckpointPreservation)
    private val entries = LinkedHashMap<String, Entry>()
    private var retainedBytes = 0
    // Count only full-cache misses with identical large buckets. No extra stamps or data.
    private var scanMisses = 0
    // Interleaved writers can need different lengths. At most one weak candidate per
    // length; live proofs always take priority within the same lease byte budget.
    private val retired = ArrayList<java.lang.ref.WeakReference<ByteArray>>(MAX_ENTRIES)

    // A second buffer of this length would not fit even with no other retired
    // arrays. Never make space by evicting a live proof or increasing the budget.
    internal fun appendCandidate(next: RunCheckpoint, process: String): ByteArray? {
        if (next.phase == ExecutionPhase.TERMINAL || next.message.status != app.daiyu.android.domain.RunStatus.RUNNING ||
            next.revision <= 1L) return null
        val entry = entries[next.message.id.value] ?: return null
        val bytes = entry.encoded
        if (bytes.size < 2 * 1024 * 1024 || bytes.size <= maxBytes - retainedBytes) return null
        val stamp = entry.stamp
        if (stamp.process != process || stamp.owner != next.owner || stamp.revision != next.revision - 1 ||
            stamp.conversation != next.message.conversationId.value || stamp.run != next.message.runId.value) return null
        return bytes
    }

    // Called only after the prior row and running message have passed all checks.
    // Losing an entry on rollback is safe: the store clears all caches on failure.
    internal fun detachVerified(stamp: RuntimeCheckpointStamp, facts: CheckpointPreservation?, bytes: ByteArray): Boolean {
        val entry = entries[stamp.message] ?: return false
        if (entry.stamp != stamp || entry.facts !== facts || entry.encoded !== bytes ||
            entries.values.any { it !== entry && it.encoded === bytes }) return false
        entries.remove(stamp.message)
        retainedBytes -= bytes.size
        return true
    }

    internal fun takeRetired(size: Int): ByteArray? {
        for (i in retired.lastIndex downTo 0) {
            val candidate = retired[i].get()
            if (candidate == null) {
                retired.removeAt(i)
                pressure()?.retireReferenceCleared()
            } else if (candidate.size == size) {
                retired.removeAt(i)
                pressure()?.retireReused()
                return candidate
            }
        }
        if (retired.isNotEmpty()) pressure()?.retireLengthMiss()
        return null
    }

    private fun retire(previous: ByteArray?, encoded: ByteArray) {
        var remaining = maxBytes - retainedBytes
        val candidate = previous?.takeIf { it.size == encoded.size && it.size >= 512 * 1024 &&
            entries.values.none { live -> live.encoded === it } }
        // Only keep lengths still in use. Sorted largest first: a smaller, newer
        // buffer must not repeatedly displace a more expensive active size class.
        // Remove stale references before inserting; at most one slot per active length.
        for (i in retired.lastIndex downTo 0) {
            val old = retired[i].get()
            if (old == null) pressure()?.retireReferenceCleared()
            if (old == null || old === encoded || (candidate != null && old.size == candidate.size) ||
                entries.values.none { it.encoded.size == old.size }) retired.removeAt(i)
        }
        fun insert(buffer: ByteArray, at: Int): Int {
            if (buffer.size > remaining) {
                pressure()?.retireBudgetRejected()
                return at
            }
            retired.add(at, java.lang.ref.WeakReference(buffer))
            remaining -= buffer.size
            pressure()?.retirePublished()
            return at + 1
        }
        var pending = candidate
        var index = 0
        while (index < retired.size) {
            val old = retired[index].get()
            if (old == null) {
                retired.removeAt(index)
                pressure()?.retireReferenceCleared()
                continue
            }
            if (pending != null && pending.size > old.size) {
                index = insert(pending, index)
                pending = null
            }
            if (old.size > remaining) retired.removeAt(index)
            else {
                remaining -= old.size
                index++
            }
        }
        if (pending != null) insert(pending, index)
    }

    fun expectedPayload(message: String): ByteArray = entries[message]?.encoded ?: EMPTY

    fun preservation(stamp: RuntimeCheckpointStamp, exactPayload: Boolean): CheckpointPreservation? =
        entries[stamp.message]?.takeIf { exactPayload && it.stamp == stamp }?.facts

    /** Called only after the complete transaction has returned successfully. */
    fun committed(checkpoint: RunCheckpoint, process: String, encoded: ByteArray) {
        val id = checkpoint.message.id.value
        val previous = entries.remove(id)?.encoded
        if (previous != null) retainedBytes -= previous.size
        if (checkpoint.phase == ExecutionPhase.TERMINAL || encoded.size > maxBytes) {
            scanMisses = 0
            retired.clear()
            return
        }
        // Evict only after a successful commit. Reads and failed proofs never refresh an entry.
        // At capacity a cold insertion can displace an equally sized proof even
        // though it has no previous row in the cache. Only recycle its byte storage,
        // never its stamp/facts. retire() excludes aliases of every surviving proof.
        // A whole pass of cold replacements with no intervening hit suggests a scan.
        // In that case keep the older slots long enough for a rotating writer to return.
        // Force a full FIFO pass again after at most three more cache widths of misses.
        // Ordinary updates, unequal sizes and byte pressure always evict oldest first.
        val uniform = encoded.size >= 512 * 1024 && entries.size + (if (previous == null) 0 else 1) == MAX_ENTRIES &&
            entries.values.all { it.encoded.size == encoded.size } && (previous == null || previous.size == encoded.size)
        val scan = uniform && previous == null && scanMisses >= MAX_ENTRIES
        scanMisses = when {
            !uniform -> 0
            previous != null -> if (scanMisses > MAX_ENTRIES) scanMisses else 0
            else -> (scanMisses + 1) % (4 * MAX_ENTRIES)
        }
        var reusable = previous
        while (entries.size >= MAX_ENTRIES || retainedBytes > maxBytes - encoded.size) {
            // A full uniform set always has room after exactly one replacement.
            val victim = if (scan) entries.keys.last() else entries.keys.first()
            val evicted = checkNotNull(entries.remove(victim)).encoded
            if (reusable == null && evicted.size == encoded.size) reusable = evicted
            retainedBytes -= evicted.size
        }
        entries[id] = Entry(RuntimeCheckpointStamp.of(checkpoint, process), encoded, CheckpointPreservation.capture(checkpoint))
        retainedBytes += encoded.size
        retire(reusable, encoded)
    }

    fun clear() {
        scanMisses = 0
        retired.clear()
        entries.clear()
        retainedBytes = 0
    }

    companion object {
        private const val MAX_ENTRIES = 4
        private val EMPTY = ByteArray(0)
    }
}
