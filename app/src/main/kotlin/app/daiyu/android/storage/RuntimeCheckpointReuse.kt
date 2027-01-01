package app.daiyu.android.storage

import app.daiyu.android.diagnostics.HeapSite
import app.daiyu.android.diagnostics.heapSite
import app.daiyu.android.context.CheckpointPreservation
import app.daiyu.android.diagnostics.CheckpointPressure
import app.daiyu.android.domain.Message
import app.daiyu.android.domain.runtime.ExecutionPhase
import app.daiyu.android.domain.runtime.RunCheckpoint

internal data class RuntimeCheckpointStamp(
    val message: String, val conversation: String, val run: String, val owner: String,
    val process: String, val revision: Long, val phase: String,
) {
    fun belongsTo(row: Message, owner: String?, process: String) = this.process == process &&
        this.owner == owner && message == row.id.value && conversation == row.conversationId.value &&
        run == row.runId.value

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
    private val maxBytes: Int = ChatCacheBudget.CHECKPOINT_BYTES,
    private val pressure: () -> CheckpointPressure? = { null },
) {
    // Only the serialized runtime writer may borrow working storage. Output
    // and restored SQL evidence have separate lifetimes and never trade roles.
    private var compact = false
    internal var memory: DmrCheckpoint? = null
        private set
    internal fun enablePacking(memory: DmrCheckpoint? = null) {
        check(entries.isEmpty())
        compact = true
        this.memory = memory
    }
    private class Packed(val stamp: RuntimeCheckpointStamp, val bytes: PackedSqlBytes, val facts: CheckpointPreservation,
        val ticket: DmrCheckpoint.Slot) {
        val range = DmrCheckpoint.Slot()
        var prefix: ProjectedHistoryPrefix? = null
        fun dropPrefix() { prefix = null; range.close() }
        fun release() { range.close(); ticket.close() }
        val charge: Int get() = bytes.charge + (prefix?.charge ?: 0)
    }
    private class Buffer(val array: ByteArray, val ticket: DmrCheckpoint.Slot) {
        val size get() = array.size
        fun take(): ByteArray { ticket.close(); return array }
    }
    private inline fun buffer(size: Int, create: () -> ByteArray): Buffer? {
        val ticket = DmrCheckpoint.Slot()
        if (!ticket.admit(memory, size.toLong())) return null
        return try { Buffer(create(), ticket) } catch (failure: Throwable) {
            ticket.close(); throw failure
        }
    }
    private val encoderTicket = DmrCheckpoint.Slot()
    private val packed = LinkedHashMap<String, Packed>()
    private var encoder: PackedSqlBytes.Encoder? = null
    private var scratch: Buffer? = null
    private var spare: Buffer? = null
    private var restored: Packed? = null
    // Second exact length for interleaved streams. No additional allocation on a
    // miss, no stamps or facts. Only keep arrays in slack above the full row grant.
    private var otherOutput: Buffer? = null
    private var otherRestore: Buffer? = null
    private fun dropOutput() { otherOutput?.ticket?.close(); otherOutput = null }
    private fun dropRestore() { otherRestore?.ticket?.close(); otherRestore = null }
    private fun discardOthers() { dropOutput(); dropRestore() }
    private val optionalBytes: Int get() = (otherOutput?.size ?: 0) + (otherRestore?.size ?: 0)
    private fun trimOthers() {
        if (otherOutput == null && otherRestore == null) return
        val mixed = entries.isNotEmpty() || retired.isNotEmpty()
        val room = maxBytes - retainedBytes - reserved - ROW_CREDIT_LIMIT
        if (!mixed && optionalBytes <= 2 * 1024 * 1024 && optionalBytes <= room) return
        val timing = pressure()
        timing?.rejectedBuffers(mixed, otherOutput?.size ?: 0, otherRestore?.size ?: 0, room)
        // Only a row-credit conflict may salvage one slot. Keep restore first:
        // the next projection reads its witness before requesting output. Never
        // trade roles, retain a new array or borrow any of the row allowance.
        if (!mixed && optionalBytes <= 2 * 1024 * 1024) {
            if ((otherRestore?.size ?: 0) in 1..room) {
                dropOutput()
                timing?.keptAlternate(true)
                return
            }
            if ((otherOutput?.size ?: 0) in 1..room) {
                dropRestore()
                timing?.keptAlternate(false)
                return
            }
        }
        discardOthers()
    }
    private val reserved: Int get() = if (!compact) 0 else packed.values.sumOf { it.charge } +
        (scratch?.size ?: 0) + (spare?.size ?: 0) + (if (encoder == null) 0 else 544 * 1024)
    internal fun availableForRows(): Int {
        if (!compact) return 0
        var remaining = maxBytes - retainedBytes - reserved - optionalBytes
        // Old large-buffer regime still owns all slack. Small links are
        // charged individually so one idle slot cannot revoke all row credit.
        for (slot in retired) {
            val bytes = slot.get()?.size ?: continue
            if (bytes >= 512 * 1024) return 0
            remaining -= bytes
        }
        return remaining.coerceIn(0, ROW_CREDIT_LIMIT)
    }
    private fun releaseBuffers() {
        discardOthers()
        scratch?.ticket?.close(); spare?.ticket?.close(); encoderTicket.close()
        scratch = null; spare = null; restored = null; encoder = null
    }
    private fun releasePacked() {
        releaseBuffers()
        packed.values.forEach { it.release() }
        packed.clear()
    }

    // Between commits only. At moderate pressure preserve the current exact
    // append candidate (avoids allocating its twin) and small hot proofs.
    internal fun trimForPressure(level: Int, current: String) {
        if (level == 0) return
        if (level >= 2) { clear(); return }
        releasePacked()
        dropWide()
        retired.clear(); scanMisses = 0
        val iterator = entries.values.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.stamp.message != current && entry.encoded.size >= HOT_MIN) {
                iterator.remove(); release(entry)
            }
        }
    }
    internal fun projectedHistory(next: RunCheckpoint, process: String): ProjectedHistoryPrefix.Plan? {
        if (!compact || (memory?.pressure() ?: 0) > 0) return null
        val id = next.message.id.value
        val candidate = packed[id]?.takeIf {
            val stamp = it.stamp
            stamp.process == process && stamp.owner == next.owner && stamp.revision == next.revision - 1 &&
                stamp.conversation == next.message.conversationId.value && stamp.run == next.message.runId.value
        }
        // Only build physical witnesses for proven packable checkpoints. This avoids
        // copying large or custom list views on isolated/non-packable histories.
        if (next.context == null && candidate == null) return null
        return ProjectedHistoryPrefix.plan(next, candidate?.prefix) { expectedPayload(id) }
    }
    private fun pack(checkpoint: RunCheckpoint, process: String, encoded: ByteArray,
        frame: PackedSqlBytes?, prefix: ProjectedHistoryPrefix?, previousProof: Packed?): Boolean {
        if (!compact || encoded.size !in (512 * 1024)..(4 * 1024 * 1024)) return false
        val limit = minOf(encoded.size / 3, 512 * 1024)
        val old = previousProof?.takeIf { prefix?.emittedFrom(it.prefix) == true }?.bytes
        val timing = pressure()
        val packStart = timing?.mark() ?: 0L
        val data = if (frame != null) frame else {
            val attempt = DmrCheckpoint.Slot()
            if (!attempt.admit(memory, limit.toLong())) return false
            try {
                if (!encoderTicket.admit(memory, 544L * 1024)) return false
                val codec = encoder ?: PackedSqlBytes.Encoder().also { encoder = it }
                prefix?.let {
                    codec.packHistory(encoded, limit, it.start, it.length, old, if (old != null) scratch?.array else null, timing)
                } ?: codec.pack(encoded, limit) ?: return false
            } finally {
                attempt.close()
                if (encoder == null) encoderTicket.close()
            }
        }
        timing?.packFinished(packStart, encoded.size, prefix?.length ?: 0, data.charge, data.deflated)
        check(data.size == encoded.size)
        val size = encoded.size
        val reserve = retainedBytes + 544 * 1024 + 2 * size + data.charge
        if (reserve > maxBytes) return false
        // Drop optional range metadata before displacing any payload proof for space.
        if (packed.values.sumOf { it.charge } > maxBytes - reserve)
            packed.values.forEach { it.dropPrefix() }
        while (packed.size >= 32 || packed.values.sumOf { it.charge } > maxBytes - reserve)
            packed.remove(packed.keys.first())?.release()
        val proof = Packed(RuntimeCheckpointStamp.of(checkpoint, process), data,
            CheckpointPreservation.capture(checkpoint), DmrCheckpoint.Slot())
        val prefixRoom = maxBytes - reserve - packed.values.sumOf { it.charge }
        val admitted = proof.ticket.publish(memory, data.charge.toLong()) { packed[checkpoint.message.id.value] = proof }
        if (!admitted) return false
        if (prefix != null && prefix.charge <= prefixRoom &&
            proof.range.admit(memory, prefix.charge.toLong())) proof.prefix = prefix
        retired.clear()
        if (scratch?.size != size) {
            if (scratch != null) timing?.lostScratch()
            scratch?.ticket?.close(); scratch = null
        }
        if (spare != null && spare?.size != size) {
            if (otherOutput != null) timing?.replacedBuffer(false)
            dropOutput()
            otherOutput = spare
            spare = null
        }
        spare?.ticket?.close(); spare = null
        spare = buffer(size) { encoded }
        trimOthers()
        if (data.segmented) timing?.historyFrame(data.sharesHistory(old), checkNotNull(prefix).length)
        return true
    }
    private class Entry(val stamp: RuntimeCheckpointStamp, val encoded: ByteArray, val facts: CheckpointPreservation,
        val linked: Boolean, val ticket: DmrCheckpoint.Slot)
    private fun release(entry: Entry) {
        entry.ticket.close()
        retainedBytes -= entry.encoded.size
    }
    private val entries = LinkedHashMap<String, Entry>()
    // At most one oversized receipt. Only the spelling recipe is charged,
    // never a payload-sized array. A weak row can only propose a fresh SQL
    // comparison; it is not the result of reading the current message.
    internal class Wide(val stamp: RuntimeCheckpointStamp, val recipe: LargeCheckpointRecipe,
        val facts: CheckpointPreservation, row: Message) {
        val hint = java.lang.ref.WeakReference(row)
    }
    private val wideTicket = DmrCheckpoint.Slot()
    private var wide: Wide? = null
    internal fun wideCandidate(id: String): Wide? = wide?.takeIf { it.stamp.message == id }
    private fun dropWide() {
        retainedBytes -= wide?.recipe?.charge ?: 0
        wide = null; wideTicket.close()
    }
    internal fun admitWide(checkpoint: RunCheckpoint, process: String, recipe: LargeCheckpointRecipe) {
        check(checkpoint.phase != ExecutionPhase.TERMINAL && checkpoint.message.status == app.daiyu.android.domain.RunStatus.RUNNING)
        dropWide()
        if (recipe.charge > maxBytes - retainedBytes - reserved - optionalBytes) return
        check(retired.isEmpty() && checkpoint.message.id.value !in entries && checkpoint.message.id.value !in packed)
        wideTicket.publish(memory, recipe.charge.toLong()) {
            wide = Wide(RuntimeCheckpointStamp.of(checkpoint, process), recipe, CheckpointPreservation.capture(checkpoint), checkpoint.message)
            retainedBytes += recipe.charge
        }
    }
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
    // Rollback drops this run’s proof and every scratch buffer, never another live proof.
    internal fun detachVerified(stamp: RuntimeCheckpointStamp, facts: CheckpointPreservation?, bytes: ByteArray): Boolean {
        val entry = entries[stamp.message] ?: return false
        if (entry.stamp != stamp || entry.facts !== facts || entry.encoded !== bytes ||
            entries.values.any { it !== entry && it.encoded === bytes }) return false
        entries.remove(stamp.message)
        release(entry)
        return true
    }

    internal fun observeOutput(size: Int, column: Boolean, reused: Boolean) {
        val counters = pressure() ?: return
        val bytes = when {
            column && reused -> counters.reusedColumnBytes
            column -> counters.freshColumnBytes
            reused -> counters.reusedPayloadBytes
            else -> counters.freshPayloadBytes
        }
        bytes.addAndGet(size.toLong())
    }

    internal fun takeRetired(size: Int): ByteArray? {
        pressure()?.lookupBuffer(false, size, spare?.size, otherOutput?.size)
        spare?.takeIf { it.size == size }?.let { spare = null; return it.take() }
        otherOutput?.takeIf { it.size == size }?.let { otherOutput = null; return it.take() }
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

    private fun retire(previous: ByteArray?, encoded: ByteArray, linked: Boolean) {
        var remaining = maxBytes - retainedBytes - reserved
        val candidate = previous?.takeIf { it.size == encoded.size &&
            (it.size >= 512 * 1024 || (compact && linked && it.size >= HOT_MIN)) &&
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

    // Keep the lease wrapper outside the inlined array probe. The Android
    // verifier must see a ByteArray result on both restore paths, not a Buffer?.
    private fun restoreBytes(size: Int, reuse: ByteArray?): ByteArray =
        heapSite(if (reuse == null) HeapSite.NEW_RESTORE else HeapSite.REUSE_RESTORE, size) {
            reuse ?: ByteArray(size)
        }

    private fun restoreBuffer(size: Int, recycled: Buffer?): Buffer? {
        if (recycled == null) return buffer(size) { restoreBytes(size, null) }
        restoreBytes(size, recycled.array)
        return recycled
    }

    fun expectedPayload(message: String): ByteArray {
        entries[message]?.let { return it.encoded }
        val candidate = packed[message] ?: return EMPTY
        if (restored === candidate) return checkNotNull(scratch).array
        restored = null
        val size = candidate.bytes.size
        pressure()?.lookupBuffer(true, size, scratch?.size, otherRestore?.size)
        if (scratch?.size != size) {
            val previous = scratch
            val recycled = otherRestore?.takeIf { it.size == size }
            if (recycled == null && otherRestore != null) pressure()?.replacedBuffer(true)
            if (recycled != null) otherRestore = null else dropRestore()
            scratch = null
            if (size > maxBytes - retainedBytes - reserved) {
                previous?.ticket?.close(); recycled?.ticket?.close()
                return EMPTY
            }
            retired.clear()
            otherRestore = previous
            scratch = restoreBuffer(size, recycled)
            if (scratch == null) { dropRestore(); return EMPTY }
            if (recycled == null) pressure()?.freshScratchBytes?.addAndGet(size.toLong())
            else pressure()?.reusedScratchBytes?.addAndGet(size.toLong())
            trimOthers()
        } else heapSite(HeapSite.REUSE_RESTORE, size) { pressure()?.reusedScratchBytes?.addAndGet(size.toLong()) }
        val out = checkNotNull(scratch).array
        val timing = pressure()
        val restoreStart = timing?.mark() ?: 0L
        candidate.bytes.restore(out, timing)
        timing?.restoredBytes(restoreStart)
        restored = candidate
        return out
    }

    fun preservation(stamp: RuntimeCheckpointStamp, exactPayload: Boolean): CheckpointPreservation? =
        entries[stamp.message]?.takeIf { exactPayload && it.stamp == stamp }?.facts
            ?: restored?.takeIf { exactPayload && it.stamp == stamp && packed[stamp.message] === it }?.facts

    internal fun exceedsBudget(size: Int) = size > maxBytes

    // Do not accept the discarded array here. Once the checkpoint SQL receipt has
    // closed, this particular allocation may already contain message column bytes.
    internal fun committedOversized(checkpoint: RunCheckpoint, size: Int) {
        check(exceedsBudget(size))
        val id = checkpoint.message.id.value
        if (wideCandidate(id) != null) dropWide()
        packed.remove(id)?.release()
        restored = null
        entries.remove(id)?.let(::release)
        dropWorkingBuffers()
    }

    private fun dropWorkingBuffers() {
        releaseBuffers()
        scanMisses = 0
        retired.clear()
    }

    /** Called only after the complete transaction has returned successfully. */
    fun committed(checkpoint: RunCheckpoint, process: String, encoded: ByteArray,
        frame: PackedSqlBytes? = null, prefix: ProjectedHistoryPrefix? = null, linked: Boolean = false) {
        val id = checkpoint.message.id.value
        if (wideCandidate(id) != null || retainedBytes + reserved > maxBytes - encoded.size) dropWide()
        val previousProof = packed.remove(id)?.also { it.release() }?.takeIf { it === restored }
        restored = null
        if (otherOutput?.array === encoded || otherRestore?.array === encoded) discardOthers()
        val previous = entries.remove(id)?.also(::release)?.encoded
        if (checkpoint.phase == ExecutionPhase.TERMINAL || encoded.size > maxBytes || (memory?.pressure() ?: 0) > 0) {
            dropWorkingBuffers()
            return
        }
        val hadEncoder = encoder != null
        if (pack(checkpoint, process, encoded, frame, prefix, previousProof)) {
            pressure()?.committedProof(encoded.size, true, 0)
            return
        }
        if (!hadEncoder) { encoder = null; encoderTicket.close() }
        discardOthers()
        if (retainedBytes + reserved > maxBytes - encoded.size) releasePacked()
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
        // A single larger response must not evict the entire linked cohort.
        // These entries still hold only their own exact hot bytes + stamp. The
        // same lease byte cap, packed reservation and SQL equality check apply.
        val mixedFrames = linked || entries.values.any { it.linked }
        val slots = if (compact && (mixedFrames || (encoded.size <= SMALL_LIMIT &&
            entries.values.all { it.encoded.size <= SMALL_LIMIT }))) SMALL_SLOTS else MAX_ENTRIES
        pressure()?.committedProof(encoded.size, false, slots)
        while (entries.size >= slots || retainedBytes > maxBytes - encoded.size) {
            // A full uniform set always has room after exactly one replacement.
            val victim = if (mixedFrames) {
                // Prefer a cold full payload over a linked proof: losing the latter
                // also entails a cold read of the separate history on the next miss.
                entries.entries.firstOrNull { !it.value.linked }?.key ?: entries.keys.first()
            } else if (scan) entries.keys.last() else entries.keys.first()
            val evicted = checkNotNull(entries.remove(victim)).also(::release).encoded
            if (reusable == null && evicted.size == encoded.size) reusable = evicted
        }
        val ticket = DmrCheckpoint.Slot()
        val admitted = ticket.publish(memory, encoded.size.toLong()) {
            entries[id] = Entry(RuntimeCheckpointStamp.of(checkpoint, process), encoded,
                CheckpointPreservation.capture(checkpoint), linked, ticket)
        }
        if (!admitted) { retired.clear(); return }
        retainedBytes += encoded.size
        retire(reusable, encoded, linked)
    }

    // On rollback even a detached, partly overwritten array is never reusable.
    // Keep other immutable publications; their next read must still prove SQL equality.
    internal fun discard(message: Message, owner: String?, process: String) {
        val id = message.id.value
        entries[id]?.takeIf { it.stamp.belongsTo(message, owner, process) }?.let {
            entries.remove(id)
            release(it)
        }
        if (packed[id]?.stamp?.belongsTo(message, owner, process) == true) packed.remove(id)?.release()
        if (wide?.stamp?.belongsTo(message, owner, process) == true) dropWide()
        releaseBuffers()
        scanMisses = 0
        retired.clear()
    }

    fun clear() {
        dropWide()
        releasePacked()
        scanMisses = 0
        retired.clear()
        entries.values.forEach { it.ticket.close() }
        entries.clear()
        retainedBytes = 0
    }

    companion object {
        private const val ROW_CREDIT_LIMIT = 10 * 1024 * 1024
        private const val MAX_ENTRIES = 4
        internal const val HOT_MIN = 8192
        private const val SMALL_LIMIT = 256 * 1024
        private const val SMALL_SLOTS = 20
        private val EMPTY = ByteArray(0)
    }
}
