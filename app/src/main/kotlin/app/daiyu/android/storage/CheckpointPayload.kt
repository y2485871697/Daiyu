package app.daiyu.android.storage

import app.daiyu.android.diagnostics.HeapSite
import app.daiyu.android.diagnostics.heapSite
import app.daiyu.android.context.CheckpointPreservation

/** Single-use, private to a serialized commit. No changed byte is written into a
 * witness until its SQLite cursor has closed and its exact proof has been retired. */
internal class CheckpointPayload private constructor(
    private var source: ByteArray?, private val tail: ByteArray?, private val end: Int,
    val stream: LargeCheckpoint? = null,
    private var pending: (() -> ByteArray)? = null,
) {
    constructor(full: ByteArray) : this(full, null, full.size)
    constructor(stream: LargeCheckpoint) : this(null, null, stream.size, stream)
    // Ordinary binding only: no direct-column mode, scratch loan or wide receipt.
    constructor(size: Int, encode: () -> ByteArray) : this(null, null, size, pending = encode)
    val size = stream?.size ?: source?.size ?: end
    internal val deferred get() = pending != null
    internal val staged get() = tail != null
    internal var reusedWitness = false
        private set

    fun finish(cache: RuntimeCheckpointReuse, prior: Pair<RuntimeCheckpointStamp, CheckpointPreservation?>?): ByteArray {
        stream?.let { return it.finish() }
        pending?.let { encode ->
            pending = null
            return encode().also { check(it.size == size) }
        }
        val bytes = checkNotNull(source)
        source = null
        val suffix = tail ?: return bytes
        // A stale SQL row still goes through the store's strict reread/preservation.
        // The prefix was compared to the NEW encoding in full. Never borrow storage
        // on that fallback: copy the checked prefix to an independent array instead.
        reusedWitness = prior != null && cache.detachVerified(prior.first, prior.second, bytes)
        val start = end - suffix.size
        // detachVerified transfers ownership, not an optional-cache grant.
        cache.memory?.hold(size)
        val result = heapSite(if (reusedWitness) HeapSite.REUSE_VERIFIED_PREFIX else HeapSite.NEW_UNVERIFIED_COPY, size) {
            if (reusedWitness) bytes else ByteArray(size).also { bytes.copyInto(it, endIndex = start) }
        }
        suffix.copyInto(result, start)
        if (end < size) result.fill(0x20.toByte(), end)
        return result
    }

    /** Encode all bytes outside SQLite. Compare the long prefix as slabs arrive,
     * retaining only the last 64 KiB of logical JSON. An early difference switches
     * to ordinary full output in the SAME pass, including the current slab. */
    internal class Prefix(private val old: ByteArray, private val end: Int, private val memory: DmrCheckpoint? = null) {
        private val boundary = end - TAIL_BYTES
        private val slab = ByteArray(CheckpointJsonWriter.UTF8_CHUNK_CHARS)
        private var tail: ByteArray? = null
        private var full: ByteArray? = null
        private var offset = 0
        init { require(end in TAIL_BYTES..old.size) }

        private fun same(bytes: ByteArray, start: Int, count: Int): Boolean {
            if (count == slab.size && bytes.size == count && start == 0) {
                old.copyInto(slab, 0, offset, offset + count)
                return slab.contentEquals(bytes)
            }
            for (i in 0 until count) if (old[offset + i] != bytes[start + i]) return false
            return true
        }

        fun append(bytes: ByteArray, start: Int, length: Int) {
            check(length in 0..(end - offset))
            val prefix = minOf(length, (boundary - offset).coerceAtLeast(0))
            if (full == null && prefix > 0 && !same(bytes, start, prefix)) {
                memory?.hold(old.size)
                full = heapSite(HeapSite.NEW_PREFIX_FALLBACK, old.size) { ByteArray(old.size) }.also { old.copyInto(it, endIndex = offset) }
            }
            val output = full
            if (output != null) {
                bytes.copyInto(output, offset, start, start + length)
            } else if (length > prefix) {
                if (tail == null) memory?.hold(TAIL_BYTES)
                val suffix = tail ?: heapSite(HeapSite.NEW_TAIL, TAIL_BYTES) { ByteArray(TAIL_BYTES) }.also { tail = it }
                bytes.copyInto(suffix, offset + prefix - boundary, start + prefix, start + length)
            }
            offset += length
        }

        fun complete(): CheckpointPayload {
            check(offset == end)
            full?.let { bytes ->
                if (end < bytes.size) bytes.fill(0x20.toByte(), end)
                return CheckpointPayload(bytes)
            }
            return CheckpointPayload(old, checkNotNull(tail), end)
        }
    }

    companion object { internal const val TAIL_BYTES = 64 * 1024 }
}
