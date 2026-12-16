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
    // Interleaved writers can need different lengths. At most one weak candidate per
    // length; live proofs always take priority within the same lease byte budget.
    private val retired = ArrayList<java.lang.ref.WeakReference<ByteArray>>(MAX_ENTRIES)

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
        val sameSize = previous != null && previous.size == encoded.size && encoded.size >= 512 * 1024
        if (sameSize && encoded.size > remaining) pressure()?.retireBudgetRejected()
        val eligible = sameSize && encoded.size <= remaining && entries.values.none { it.encoded === previous }
        if (eligible) remaining -= encoded.size
        var slots = MAX_ENTRIES - if (eligible) 1 else 0
        // A caller can recommit a previously retired buffer. Never hand a live proof to a writer.
        for (i in retired.lastIndex downTo 0) {
            val old = retired[i].get()
            if (old == null) pressure()?.retireReferenceCleared()
            if (old == null || old === encoded || old.size > remaining || slots == 0 ||
                (eligible && old.size == encoded.size)) retired.removeAt(i)
            else {
                remaining -= old.size
                slots--
            }
        }
        if (eligible) {
            retired.add(java.lang.ref.WeakReference(checkNotNull(previous)))
            pressure()?.retirePublished()
        }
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
            retired.clear()
            return
        }
        // Evict only after a successful commit. Reads and failed proofs never refresh an entry.
        while (entries.size >= MAX_ENTRIES || retainedBytes > maxBytes - encoded.size) {
            val oldest = entries.entries.iterator()
            retainedBytes -= oldest.next().value.encoded.size
            oldest.remove()
        }
        entries[id] = Entry(RuntimeCheckpointStamp.of(checkpoint, process), encoded, CheckpointPreservation.capture(checkpoint))
        retainedBytes += encoded.size
        retire(previous, encoded)
    }

    fun clear() {
        retired.clear()
        entries.clear()
        retainedBytes = 0
    }

    companion object {
        private const val MAX_ENTRIES = 4
        private val EMPTY = ByteArray(0)
    }
}
