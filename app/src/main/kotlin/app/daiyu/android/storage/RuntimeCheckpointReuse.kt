package app.daiyu.android.storage

import app.daiyu.android.context.CheckpointPreservation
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
internal class RuntimeCheckpointReuse(private val maxBytes: Int = 16 * 1024 * 1024) {
    private class Entry(val stamp: RuntimeCheckpointStamp, val encoded: ByteArray, val facts: CheckpointPreservation)
    private val entries = LinkedHashMap<String, Entry>()
    private var retainedBytes = 0
    // A retired payload is never a proof. Keep at most one weak candidate inside the
    // existing budget, so a GC can reclaim it even if the next run is delayed.
    private var retired: java.lang.ref.WeakReference<ByteArray>? = null

    internal fun takeRetired(size: Int): ByteArray? {
        val buffer = retired?.get()
        retired = null
        return buffer?.takeIf { it.size == size }
    }

    fun expectedPayload(message: String): ByteArray = entries[message]?.encoded ?: EMPTY

    fun preservation(stamp: RuntimeCheckpointStamp, exactPayload: Boolean): CheckpointPreservation? =
        entries[stamp.message]?.takeIf { exactPayload && it.stamp == stamp }?.facts

    /** Called only after the complete transaction has returned successfully. */
    fun committed(checkpoint: RunCheckpoint, process: String, encoded: ByteArray) {
        val id = checkpoint.message.id.value
        retired = null
        val previous = entries.remove(id)?.encoded
        if (previous != null) retainedBytes -= previous.size
        if (checkpoint.phase == ExecutionPhase.TERMINAL || encoded.size > maxBytes) return
        // Evict only after a successful commit. Reads and failed proofs never refresh an entry.
        while (entries.size >= MAX_ENTRIES || retainedBytes > maxBytes - encoded.size) {
            val oldest = entries.entries.iterator()
            retainedBytes -= oldest.next().value.encoded.size
            oldest.remove()
        }
        entries[id] = Entry(RuntimeCheckpointStamp.of(checkpoint, process), encoded, CheckpointPreservation.capture(checkpoint))
        retainedBytes += encoded.size
        if (previous != null && previous.size == encoded.size && encoded.size >= 512 * 1024 &&
            previous.size <= maxBytes - retainedBytes && entries.values.none { it.encoded === previous }) {
            retired = java.lang.ref.WeakReference(previous)
        }
    }

    fun clear() {
        retired = null
        entries.clear()
        retainedBytes = 0
    }

    companion object {
        private const val MAX_ENTRIES = 4
        private val EMPTY = ByteArray(0)
    }
}
