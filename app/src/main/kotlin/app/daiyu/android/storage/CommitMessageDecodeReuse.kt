package app.daiyu.android.storage

import android.database.sqlite.SQLiteDatabase
import app.daiyu.android.domain.Message
import app.daiyu.android.domain.MessageBlock
import app.daiyu.android.domain.MessageHistorySegment
import app.daiyu.android.domain.RunStatus
import app.daiyu.android.diagnostics.RuntimeDiagnostics
import java.io.Closeable
import java.util.Collections

// Cursor reads keep their original limit. Only a closed private UPDATE with
// two proven byte arrays can use the remaining space in the rotation.
private const val COMPACT_CHARGE = SQLiteText.CHUNK_BYTES / 4
private const val PRIVATE_PAIR_BYTES = 384 * 1024

/** 从 SQL 读出的完整原值，用于精确匹配缓存。 */
internal data class StoredMessageColumns(
    val messageId: String,
    val conversationId: String,
    val runId: String,
    val role: String,
    val status: String,
    val createdAt: Long?,
    val blocks: String,
    val error: String?,
    val protocol: String,
    val history: String,
    val historyWitness: ByteArray? = null,
    // Replaces (never supplements) the raw blocks string for a proven large
    // running column. A distinct ByteArray is a miss even for equal content.
    val blocksWitness: ByteArray? = null,
    // Cursor BLOBs or private UPDATE buffers proven byte-for-byte by SQL.
    // Not streamed or packed. Only a private writer can retire its own pair;
    // ownership is attached to the cache entry, not these copyable fields.
    // Their presence replaces the corresponding string in a compact running row.
    val compactBody: ByteArray? = null,
    val compactHistory: ByteArray? = null,
    // Only compactWritten sets this after checking eligibility. Neither the
    // general cursor nor a mixed string/byte key may widen its admission.
    val extendedPair: Boolean = false,
) {
    // Charge one unit per retained UTF-16 code unit or byte of a streamed SQL witness.
    val characterCount: Long get() = messageId.length.toLong() + conversationId.length + runId.length +
        role.length + status.length + blocks.length + (error?.length ?: 0) + protocol.length + history.length +
        (historyWitness?.size ?: 0) + (blocksWitness?.size ?: 0) +
        (compactBody?.size ?: 0) + (compactHistory?.size ?: 0)
}

/** 当前存储租约内的有界解析缓存，失败与终态仅撤销本轮，租约释放时全部清空。
 * 查找使用刚从 SQL 确认的完整列值，逐项精确比较；解析图与调用方隔离。
 * 仅复用解析结果，每次仍执行完整校验，包括外部视频校验。
 */
internal class CommitMessageDecodeReuse(
    private val maxCharacters: Long = 20L * 1024 * 1024,
    private val maxEntries: Int = 8,
) : Closeable {
    init { require(maxCharacters >= 0 && maxEntries >= 0) }
    private var memory: DmrCheckpoint? = null
    private class Entry(val columns: StoredMessageColumns, val message: Message, val generation: Int,
        val privatePair: Boolean = false, val ticket: DmrCheckpoint.Slot = DmrCheckpoint.Slot())
    private fun release(entry: Entry): StoredMessageColumns {
        entry.ticket.close()
        characters -= entry.columns.characterCount
        return entry.columns
    }
    private val entries = ArrayList<Entry>()
    internal val historyReceipts = ScreenHistoryReceiptReuse()
    internal val textReads = SQLiteVerifiedTextReuse()
    private var characters = 0L
    // Private store only. Packed evidence holds no caller lists or writer buffers.
    // Budget in the same units as StoredMessageColumns, charging the single
    // shared text too. Ten MiB move from the payload cache for rotating rows.
    internal class PackedRow(val fields: StoredMessageColumns, val message: Message,
        val history: PackedSqlBytes, val body: PackedSqlBytes, val charge: Long,
        val spelling: CheckpointJsonWriter.Spelling?)
    // Only the writer mutates the index. Standalone WAL readers can take a single
    // immutable value, never a working entry, mutable list, or reusable byte array.
    private class Publication(val row: PackedRow, val ticket: DmrCheckpoint.Slot)
    private val packedRows = Collections.synchronizedMap(LinkedHashMap<String, Publication>())
    // Writer-confined lookup. Off-monitor readers must use withPublishedRow.
    internal fun publishedRow(id: String): PackedRow? = packedRows[id]?.row

    // Pin accounting only while scanning an immutable publication. Serialize
    // the share with removal; run no comparison or caller code under the map lock.
    internal fun <T> withPublishedRow(id: String, read: (PackedRow) -> T): T? {
        val row: PackedRow
        val lease: app.daiyu.android.memory.DmrLease?
        synchronized(packedRows) {
            val current = packedRows[id] ?: return null
            row = current.row
            lease = current.ticket.share()
        }
        return try { read(row) } finally { lease?.close() }
    }

    private val packerTicket = DmrCheckpoint.Slot()
    private val recycleTicket = DmrCheckpoint.Slot()
    private val receiptTicket = DmrCheckpoint.Slot()
    private val rawTicket = DmrCheckpoint.Slot()
    private var packer: PackedSqlBytes.Encoder? = null
    private var packing = false
    private class Prefix(val id: String, val proof: CheckpointJsonWriter.Accepted,
        val pages: PackedSqlBytes)
    private var prefix: Prefix? = null
    private var bodySpan: CheckpointJsonWriter.Spelling? = null
    private var ownedSpelling: CheckpointJsonWriter.Spelling? = null
    private var ownedHistory: ByteArray? = null
    private var ownedBody: ByteArray? = null
    private var recycleHistory: ByteArray? = null
    private var recycleBody: ByteArray? = null
    private var packedCost = 0L
    private var credit = 0L
    private val budget get() = maxCharacters + credit
    // These are optional secondary indexes, not the packed proof and not live session state.
    // Count aliases conservatively; the charge is not a measurement of live heap.
    internal fun trimSecondaryIndexes(writer: CheckpointJsonWriter, used: Long, capacity: Long): Long {
        val limit = minOf(16L * 1024 * 1024, capacity / 32).let {
            if (used >= capacity / 2) it / 4 else it
        }
        val receipts = historyReceipts.retainedCharacters * 2L
        val raw = textReads.retainedCharacters * 2L
        val charge = writer.optionalTextBytes + receipts + raw
        if (charge > limit) {
            if (raw > 0) textReads.clear()
            if (receipts > limit / 2) historyReceipts.clear()
            writer.trimOptionalText(limit - historyReceipts.retainedCharacters * 2L)
        }
        accountIndexes()
        return charge
    }

    // External validators populate these two indexes during the operation. Only
    // carry their actual contents into the next operation with a matching grant.
    private fun accountIndexes() {
        if (!receiptTicket.admit(memory, 2L * historyReceipts.retainedCharacters)) historyReceipts.clear()
        if (!rawTicket.admit(memory, 2L * textReads.retainedCharacters)) textReads.clear()
    }

    internal fun trimForPressure(level: Int, current: String) {
        if (level == 0) return
        if (level >= 2) { clear(); return }
        releaseScratch()
        clearPacked()
        for (i in entries.lastIndex downTo 0) {
            val c = entries[i].columns
            if (c.messageId != current && c.characterCount >= 64 * 1024) release(entries.removeAt(i))
        }
        textReads.clear(); historyReceipts.clear()
        accountIndexes()
    }

    internal fun limitPacking(bytes: Int) {
        credit = bytes.toLong()
        makeSpace(0L)
    }
    private val extra get() = packedCost + (if (packer == null) 0L else 544L * 1024) +
        (recycleHistory?.size ?: 0) + (recycleBody?.size ?: 0)
    private var smallSlots = maxEntries
    internal fun enablePacking(rotatingRows: Boolean = false, memory: DmrCheckpoint? = null) {
        check(entries.isEmpty())
        this.memory = memory
        packing = true
        smallSlots = if (rotatingRows && maxEntries == 8) 40 else maxEntries
    }
    private fun removePacked(id: String) {
        val old = packedRows.remove(id) ?: return
        packedCost -= old.row.charge
        old.ticket.close()
    }
    private fun clearPacked() {
        // Only the serialized writer mutates the map. Close outside its monitor.
        while (packedRows.isNotEmpty()) removePacked(packedRows.keys.first())
    }
    private fun dropRecycle() {
        recycleHistory = null; recycleBody = null; recycleTicket.close()
    }
    private fun makeSpace(need: Long) {
        while (packedRows.isNotEmpty() && characters + extra + need > budget) removePacked(packedRows.keys.first())
        if (characters + extra + need > budget) {
            dropRecycle(); packer = null; packerTicket.close()
        }
    }
    // A successful commit must still provide the exact checkpoint buffer. Only
    // its physically emitted prefix may share pages; the surrounding envelope,
    // current suffix and every padding byte are copied from that buffer.
    internal fun packPayload(id: String, encoded: ByteArray, copied: CheckpointJsonWriter.Spelling?): PackedSqlBytes? {
        val prior = prefix ?: return null
        if (id != prior.id || copied == null || encoded.size !in (512 * 1024)..(4 * 1024 * 1024)) return null
        val limit = minOf(encoded.size / 3, 512 * 1024)
        if (memory?.speculate(limit.toLong()) == false) return null
        return prior.pages.reframe(prior.proof, copied, encoded, limit)
    }
    // Called only by the private store AFTER its database transaction succeeded.
    internal fun committed(id: String) {
        if (!packing) return
        removePacked(id)
        val spelling = ownedSpelling
        val previous = prefix
        val span = bodySpan
        prefix = null; bodySpan = null
        historyReceipts.forgetPrefix()
        ownedSpelling = null
        val h = ownedHistory; val b = ownedBody
        ownedHistory = null; ownedBody = null
        if (h == null || b == null || h.size > 4 * 1024 * 1024 || b.size > 4 * 1024 * 1024) return
        val entry = entries.firstOrNull { it.columns.messageId == id &&
            it.columns.historyWitness === h && it.columns.blocksWitness === b } ?: return
        val message = entry.message
        val text = message.blocks.singleOrNull() as? MessageBlock.Text ?: return
        val segment = message.historySegments.singleOrNull() ?: return
        if (segment.blocks.singleOrNull() !== text || message.protocolItems.isNotEmpty() ||
            segment.protocolItems.isNotEmpty() || segment.reportedReasoning.isNotEmpty() ||
            message.reportedReasoning.isNotEmpty() || message.error != null) return
        val fields = entry.columns.copy(historyWitness = null, blocksWitness = null)
        if (fields.characterCount > 4096) return
        val attempt = DmrCheckpoint.Slot()
        if (!attempt.admit(memory, 2L * 512 * 1024)) return
        try {
            if (!packerTicket.admit(memory, 544L * 1024)) return
            val codec = packer ?: PackedSqlBytes.Encoder()
            // The SQL proof and independent canonical checks of both NEW columns
            // have already completed. A missing span always uses ordinary packing.
            fun pack(raw: ByteArray, current: CheckpointJsonWriter.Spelling?): PackedSqlBytes? {
                if (previous != null && previous.id == id && previous.proof.next === text.text &&
                    current != null) {
                    previous.pages.reframe(previous.proof, current, raw, 512 * 1024)?.let { return it }
                }
                return codec.pack(raw, 512 * 1024)
            }
            val history = pack(h, spelling) ?: return
            val body = pack(b, span) ?: return
            val charge = fields.characterCount + history.charge + body.charge + text.text.length + 1024L
            entries.remove(entry); release(entry)
            if (recycleTicket.admit(memory, h.size.toLong() + b.size)) {
                recycleHistory = h; recycleBody = b
            } else dropRecycle()
            packer = codec
            makeSpace(charge)
            if (characters + extra + charge > budget) return
            if (packedRows.size >= 32) removePacked(packedRows.keys.first())
            val ticket = DmrCheckpoint.Slot()
            val row = PackedRow(fields, message, history, body, charge, spelling?.takeIf { it.source === text.text })
            ticket.publish(memory, charge + text.text.length + fields.characterCount) {
                packedRows[id] = Publication(row, ticket)
                packedCost += charge
            }
        } finally {
            attempt.close()
            if (packer == null) packerTicket.close()
        }
    }
    // Unpack a single candidate before the first read. Both reads must still
    // pass verifiedHistory's complete SQL equality and the scalar checks.
    internal fun prepare(id: String, writer: CheckpointJsonWriter? = null, next: Message? = null,
        checked: CheckpointJsonWriter.PrefixCheck? = null) {
        prefix = null; bodySpan = null
        historyReceipts.forgetPrefix()
        // Keep the previous immutable publication visible to readers whose WAL
        // snapshot already predates this commit. It stays fully charged, is
        // eligible for ordinary eviction, and is never used without fresh SQL.
        val row = publishedRow(id) ?: return
        val oldHistory = recycleHistory?.takeIf { it.size == row.history.size }
        val oldBody = recycleBody?.takeIf { it.size == row.body.size }
        dropRecycle()
        val ticket = DmrCheckpoint.Slot()
        val cost = row.fields.characterCount + row.history.size + row.body.size
        if (!ticket.admit(memory, 2L * cost)) return
        var retained = false
        try {
            val h = oldHistory ?: ByteArray(row.history.size)
            val b = oldBody ?: ByteArray(row.body.size)
            row.history.restore(h); row.body.restore(b)
            val fields = row.fields.copy(historyWitness = h, blocksWitness = b)
            // Prefer dropping our own publication over evicting other hot rows.
            if (characters + extra + fields.characterCount > budget) removePacked(id)
            if (!reserve(fields, fields.characterCount)) return
            entries.add(Entry(fields, row.message, decodeCount, ticket = ticket))
            retained = true
            characters += fields.characterCount
            ownedHistory = h; ownedBody = b
            ownedSpelling = row.spelling
            if (writer != null && next != null && next.id.value == id && row.spelling != null) {
                val text = next.blocks.singleOrNull() as? MessageBlock.Text ?: return
                writer.beginAppend(text.text, row.spelling, h, checked)
                CheckpointJsonWriter.Accepted.from(writer)?.let { proof ->
                    historyReceipts.rememberPrefix(proof)
                    prefix = Prefix(id, proof, row.history)
                }
            }
        } finally { if (!retained) ticket.close() }
    }
    // A history-only write previously allocated a fresh column on every delta,
    // then lost private ownership for all subsequent deltas. Only detach a pair
    // from the exact validated second read. Once removed, its old history is
    // disposable; the untouched body is NOT lent to the writer. It remains a
    // candidate for a fresh post-trigger comparison, not a proof.
    internal fun detachHistory(prior: Message, writer: CheckpointJsonWriter): ByteArray? {
        if (!packing || smallSlots <= maxEntries) return null
        val index = entries.indexOfFirst { it.privatePair && it.message === prior && it.columns.messageId == prior.id.value }
        if (index < 0) return null
        val old = release(entries.removeAt(index))
        memory?.hold(checkNotNull(old.compactBody).size)
        writer.lendHistory(checkNotNull(old.compactHistory))
        return checkNotNull(old.compactBody)
    }

    // Retire BOTH pieces of evidence after the second cursor has closed.
    // A failed verification never grants ownership of a caller's array.
    internal fun retirePair(id: String, writer: CheckpointJsonWriter, prior: Message? = null) {
        if (!packing) return
        // Only the second, fresh SQL read can supply this exact snapshot. A hit
        // does not itself transfer ownership. Forget the entire key BEFORE the
        // writer can overwrite either binding, even if encoding later fails.
        if (prior != null && smallSlots > maxEntries) {
            val index = entries.indexOfFirst { it.privatePair && it.message === prior && it.columns.messageId == id }
            if (index >= 0) {
                val retired = release(entries.removeAt(index))
                writer.lendColumns(checkNotNull(retired.compactHistory), checkNotNull(retired.compactBody))
                return
            }
        }
        val h = ownedHistory ?: return
        val b = ownedBody ?: return
        val entry = entries.firstOrNull { it.columns.messageId == id &&
            it.columns.historyWitness === h && it.columns.blocksWitness === b } ?: return
        entries.remove(entry); release(entry)
        ownedHistory = null; ownedBody = null
        ownedSpelling = null
        writer.lendColumns(h, b)
    }

    private var closed = false
    internal var oversizedProofs: Int = 0
        private set
    internal fun recordOversizedProof() { oversizedProofs++ }
    internal var decodeCount: Int = 0
        private set
    internal val retainedCharacters: Long get() = characters + extra
    internal val retainedEntries: Int get() = entries.size

    internal var stoppedHits = 0L
        private set
    internal var boundHistoryHits = 0L
        private set
    internal var blocksHits = 0L
        private set

    // Borrow the raw string already charged to the decoded entry. Never add it to the
    // independent text cache: a growing reply must not evict stable protocol/history.
    internal fun verifiedBlocks(db: SQLiteDatabase, id: String): String? {
        check(!closed && db.inTransaction())
        val candidate = entries.firstOrNull { it.columns.messageId == id }?.columns?.blocks ?: return null
        if (candidate.length < 64 * 1024) return null
        val same = RuntimeDiagnostics.measure(RuntimeDiagnostics.Stage.SQL_TEXT_PROOF) {
            db.compileStatement("SELECT CAST(blocks AS BLOB)=CAST(? AS BLOB) FROM messages WHERE id=?").use {
                it.bindString(1, candidate)
                it.bindString(2, id)
                it.simpleQueryForLong() == 1L
            }
        }
        if (!same) return null
        blocksHits++
        RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.SQL_TEXT_READ, RuntimeDiagnostics.Code.BLOCKS_VERIFIED,
            size = candidate.length.toLong())
        return candidate
    }

    internal var boundBlocksHits = 0L
        private set

    // Only the private, non-recycled array bound by this UPDATE is eligible. Keep
    // the original JSON decode and all validations. Never retain the input array.
    internal fun readBoundBlocks(db: SQLiteDatabase, id: String, bytes: ByteArray): String? =
        if (proveBlocks(db, id, bytes)) SQLiteText.decodeBoundUtf8(bytes) else null

    internal fun copyBoundBlocks(db: SQLiteDatabase, id: String, bytes: ByteArray): ByteArray? {
        if (bytes.size < SQLiteText.CHUNK_BYTES || bytes.size.toLong() > historyWitnessLimit) return null
        if (memory?.speculate(bytes.size.toLong()) == false) return null
        val copy = bytes.copyOf()
        return copy.takeIf { proveBlocks(db, id, it) }
    }

    private fun proveBlocks(db: SQLiteDatabase, id: String, bytes: ByteArray): Boolean {
        check(!closed && db.inTransaction())
        if (bytes.size < 64 * 1024 || bytes.size.toLong() > boundLimit) return false
        val same = RuntimeDiagnostics.measure(RuntimeDiagnostics.Stage.SQL_TEXT_PROOF) {
            db.compileStatement("SELECT CAST(blocks AS BLOB)=? FROM messages WHERE id=?").use {
                it.bindBlob(1, bytes)
                it.bindString(2, id)
                it.simpleQueryForLong() == 1L
            }
        }
        if (!same) return false
        boundBlocksHits++
        RuntimeDiagnostics.checkpointPressure?.boundBlocks(bytes.size)
        return true
    }

    internal data class VerifiedHistory(val witness: ByteArray, val segments: List<MessageHistorySegment>,
        val blocks: ByteArray?)

    // Only the two prior reads of one live reply. Never reuse the first query
    // across a trigger, infer a post-write result, or borrow a caller's message.
    internal fun compactPrior(db: SQLiteDatabase, conversation: String, id: String,
        point: RuntimeRowRead.Point): Message? {
        if (!packing || point == RuntimeRowRead.Point.AFTER_MESSAGE) return null
        check(!closed && db.inTransaction())
        val measure = if (point == RuntimeRowRead.Point.BEFORE) RuntimeDiagnostics.checkpointPressure else null
        val entry = entries.firstOrNull { it.columns.messageId == id } ?: run {
            measure?.priorNoEntry?.incrementAndGet()
            return null
        }
        val c = entry.columns
        if (!c.smallRunning() || c.conversationId != conversation) {
            measure?.priorIneligible?.incrementAndGet()
            return null
        }
        if (c.characterCount > 128 * 1024) measure?.priorByteRange?.incrementAndGet()
        if (CheckpointInterrupt.shouldCancel()) throw java.util.concurrent.CancellationException()
        val matches = matchesAssistant(db, c)
        if (!matches) {
            measure?.priorSqlChanged?.incrementAndGet()
            return null
        }
        MessageHistoryCodec.validate(entry.message, historyReceipts)
        app.daiyu.android.domain.MessageImages.validate(entry.message)
        RuntimeDiagnostics.checkpointPressure?.let {
            it.observedRuntimeRow(point.ordinal, true)
            if (c.extendedPair) it.extendedRow(point.ordinal)
            if (c.compactBody != null || c.compactHistory != null) it.compactByteHits.incrementAndGet()
            if (point == RuntimeRowRead.Point.BEFORE) it.compactBefore.incrementAndGet()
            else it.compactAfter.incrementAndGet()
        }
        RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.MESSAGE_DECODE, RuntimeDiagnostics.Code.CACHE_HIT)
        return entry.message
    }

    // A non-null list describes a STOPPED update. Use exactly the
    // columns selected by compactRunningColumns, including for cursor strings
    // (whose character count is not a byte count) and streamed witnesses.
    // Trim only the expected value; even one extra byte in SQL must miss.
    private fun matchesAssistant(db: SQLiteDatabase, c: StoredMessageColumns,
        trimmed: List<String>? = null, newHistory: ByteArray? = null): Boolean {
        val status = if (trimmed == null) "RUNNING" else "STOPPED"
        fun expected(name: String) = if (trimmed != null && name in trimmed)
            "CAST(rtrim(CAST(? AS TEXT),' ') AS BLOB)" else "CAST(? AS BLOB)"
        val body = c.compactBody ?: c.blocksWitness
        val history = newHistory ?: c.compactHistory ?: c.historyWitness
        return db.compileStatement("SELECT EXISTS(SELECT 1 FROM messages WHERE id=? AND conversation_id=? " +
            "AND run_id=? AND role='assistant' AND status='$status' AND error IS NULL " +
            "AND typeof(created_at) IN ('integer','null') AND created_at IS ? " +
            "AND CAST(blocks AS BLOB)=${expected("blocks")} AND CAST(protocol AS BLOB)=CAST(? AS BLOB) " +
            "AND CAST(history_segments AS BLOB)=${expected("history_segments")})").use { q ->
            q.bindString(1, c.messageId); q.bindString(2, c.conversationId); q.bindString(3, c.runId)
            if (c.createdAt == null) q.bindNull(4) else q.bindLong(4, c.createdAt)
            if (body == null) q.bindString(5, c.blocks) else q.bindBlob(5, body)
            q.bindString(6, c.protocol)
            if (history == null) q.bindString(7, c.history) else q.bindBlob(7, history)
            q.simpleQueryForLong() == 1L
        }
    }

    // This is a lookup, not a larger admission budget. Never publish a terminal
    // key or return the writer's proposed message. The fresh SELECT is after
    // statement close, so even an AFTER UPDATE trigger must pass every check.
    internal fun stoppedRow(db: SQLiteDatabase, written: Message, trimmed: List<String>,
        newHistory: ByteArray? = null, candidate: RuntimeRowRead.Written? = null): Message? {
        if (!packing || written.status != RunStatus.STOPPED || written.error != null ||
            written.role != Message.ASSISTANT_ROLE || !db.inTransaction()) return null
        check(!closed)
        val row = entries.firstOrNull { it.columns.messageId == written.id.value } ?: return null
        val c = row.columns
        if (c.role != Message.ASSISTANT_ROLE || c.status != RunStatus.RUNNING.name || c.error != null ||
            c.conversationId != written.conversationId.value || c.runId != written.runId.value ||
            c.createdAt != written.createdAt) return null
        if (CheckpointInterrupt.shouldCancel()) throw java.util.concurrent.CancellationException()
        if (newHistory != null && ("history_segments" in trimmed || candidate?.history == null)) return null
        if (!matchesAssistant(db, c, trimmed, newHistory)) return null
        if (CheckpointInterrupt.shouldCancel()) throw java.util.concurrent.CancellationException()
        // finishReasoning may have frozen a final duration. Reuse ONLY the old
        // body and protocol in that case. Independently check the new tree's
        // exact spelling against the just-proved binding and decode it anew.
        val segments = if (newHistory == null) row.message.historySegments else {
            val proof = candidate ?: return null
            val tree = proof.history ?: return null
            if (!proof.writer.matchesColumn(tree, newHistory)) return null
            MessageHistoryCodec.decode(tree, historyReceipts)
        }
        val stopped = row.message.copy(status = RunStatus.STOPPED, historySegments = segments)
        if (stopped != written) return null
        MessageHistoryCodec.validate(stopped, historyReceipts)
        app.daiyu.android.domain.MessageImages.validate(stopped)
        if (CheckpointInterrupt.shouldCancel()) throw java.util.concurrent.CancellationException()
        stoppedHits++
        RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.MESSAGE_DECODE, RuntimeDiagnostics.Code.CACHE_HIT)
        return stopped
    }

    // Only restored, private, single-text pairs. One fresh statement per read
    // compares all scalars and both full columns; a trigger between reads cannot
    // reuse the previous result. Anything else falls back to the general decoder.
    internal fun runningRow(db: SQLiteDatabase, conversation: String, id: String): Message? {
        if (!packing || ownedHistory == null || ownedBody == null) return null
        check(!closed && db.inTransaction())
        val entry = entries.firstOrNull { it.columns.messageId == id } ?: return null
        val c = entry.columns
        val body = c.blocksWitness ?: return null
        val history = c.historyWitness ?: return null
        if (history !== ownedHistory || body !== ownedBody || c.error != null || c.protocol != "[]" ||
            c.role != Message.ASSISTANT_ROLE || c.status != app.daiyu.android.domain.RunStatus.RUNNING.name ||
            c.conversationId != conversation || c.blocks.isNotEmpty() || c.history.isNotEmpty()) return null
        if (!sameRunning(db, c, body, history)) return null
        MessageHistoryCodec.validate(entry.message, historyReceipts)
        app.daiyu.android.domain.MessageImages.validate(entry.message)
        blocksHits++
        RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.MESSAGE_DECODE, RuntimeDiagnostics.Code.CACHE_HIT)
        return entry.message
    }

    internal fun sameRunning(db: SQLiteDatabase, c: StoredMessageColumns, body: ByteArray, history: ByteArray): Boolean {
        check(!closed && db.inTransaction())
        return RuntimeDiagnostics.measure(RuntimeDiagnostics.Stage.SQL_TEXT_PROOF) {
            val sql = "SELECT EXISTS(SELECT 1 FROM messages WHERE id=? AND conversation_id=? AND run_id=? " +
                "AND role='assistant' AND CAST(blocks AS BLOB)=?5 AND status='RUNNING' AND error IS NULL " +
                "AND CAST(protocol AS BLOB)=x'5b5d' AND created_at IS ?4 AND typeof(created_at) IN ('integer','null') " +
                "AND CAST(history_segments AS BLOB)=?6)"
            // One scoped binding per proof, not a reset across writes. A trigger
            // between reads must be visible even on the same writer connection.
            if (android.os.Build.VERSION.SDK_INT >= 35 && body.size >= SQLiteText.CHUNK_BYTES &&
                history.size >= SQLiteText.CHUNK_BYTES) {
                return@measure db.createRawStatement(sql).use { q ->
                    q.bindText(1, c.messageId); q.bindText(2, c.conversationId); q.bindText(3, c.runId)
                    if (c.createdAt == null) q.bindNull(4) else q.bindLong(4, c.createdAt)
                    q.bindBlob(5, body); q.bindBlob(6, history)
                    check(q.step())
                    q.getColumnInt(0) == 1
                }
            }
            db.compileStatement(sql).use {
                it.bindString(1, c.messageId); it.bindString(2, c.conversationId); it.bindString(3, c.runId)
                if (c.createdAt == null) it.bindNull(4) else it.bindLong(4, c.createdAt)
                it.bindBlob(5, body); it.bindBlob(6, history)
                it.simpleQueryForLong() == 1L
            }
        }
    }

    // Only the private UPDATE may transfer its closed statement's buffers. A
    // history-only UPDATE may also propose the last private body, never a prior
    // SQL result. Prove BOTH complete BLOBs again after all triggers, including
    // any padding. A miss leaves the ordinary cursor and both decoders intact.
    internal fun compactWritten(db: SQLiteDatabase, message: Message, changedBody: ByteArray?,
        history: ByteArray, candidate: RuntimeRowRead.Written,
        encodeBlocks: (List<MessageBlock>) -> org.json.JSONArray): StoredMessageColumns? {
        if (!packing || message.role != Message.ASSISTANT_ROLE || message.error != null ||
            message.status != app.daiyu.android.domain.RunStatus.RUNNING || message.protocolItems.isNotEmpty() ||
            history.size >= PRIVATE_PAIR_BYTES) return null
        check(!closed && db.inTransaction())
        val tree = candidate.history ?: return null
        val previous = if (changedBody == null) entries.firstOrNull {
            it.columns.messageId == message.id.value && it.columns.conversationId == message.conversationId.value &&
                it.columns.runId == message.runId.value && it.columns.smallRunning()
        } ?: return null else null
        val body = changedBody ?: previous?.columns?.compactBody ?: return null
        val bytes = body.size.toLong() + history.size
        if (bytes > PRIVATE_PAIR_BYTES) return null
        val extended = bytes + ChatHistoryPayload.ROW_OVERHEAD + 2L +
            message.runId.value.toByteArray().size >= COMPACT_CHARGE
        // Size alone does not bound the number of objects in a decoded graph.
        // Only normal-sized lists can borrow unused space from the other slots.
        if (extended && (smallSlots <= maxEntries || message.historySegments.size > 32 ||
            message.blocks.size.toLong() + message.reportedReasoning.size + message.historySegments.sumOf {
                it.blocks.size.toLong() + it.protocolItems.size + it.reportedReasoning.size
            } > 256L)) return null
        val c = StoredMessageColumns(message.id.value, message.conversationId.value, message.runId.value,
            message.role, message.status.name, message.createdAt, "", null, "[]", "",
            compactBody = body, compactHistory = history, extendedPair = extended)
        if (!c.smallRunning()) return null
        if (CheckpointInterrupt.shouldCancel()) throw java.util.concurrent.CancellationException()
        if (!sameRunning(db, c, body, history)) return null
        val blocks = if (previous != null) encodeBlocks(previous.message.blocks) else candidate.body ?: return null
        if (!candidate.writer.matchesColumn(blocks, body) || !candidate.writer.matchesColumn(tree, history)) return null
        candidate.body = blocks
        RuntimeDiagnostics.checkpointPressure?.let {
            it.observedRuntimeRow(RuntimeRowRead.Point.AFTER_MESSAGE.ordinal, true)
            it.compactBound.incrementAndGet()
            if (extended) it.extendedRow(RuntimeRowRead.Point.AFTER_MESSAGE.ordinal)
            if (previous != null) it.compactUnchangedBody.incrementAndGet()
            it.compactBoundBytes.addAndGet(body.size.toLong() + history.size)
        }
        return c
    }

    // Full post-UPDATE proof. Unlike a restored row, this still decodes BOTH
    // canonical arrays and validates the new immutable graph before retention.
    internal fun writtenRow(db: SQLiteDatabase, message: Message, body: ByteArray, history: ByteArray,
        writer: CheckpointJsonWriter, encodeBlocks: (List<MessageBlock>) -> org.json.JSONArray): Message? {
        if (!packing || message.status != app.daiyu.android.domain.RunStatus.RUNNING ||
            message.role != Message.ASSISTANT_ROLE || message.error != null || message.protocolItems.isNotEmpty() ||
            message.reportedReasoning.isNotEmpty()) return null
        check(!closed && db.inTransaction())
        val limit = boundLimit
        if (body.size.toLong() !in SQLiteText.CHUNK_BYTES.toLong()..limit ||
            history.size.toLong() !in SQLiteText.CHUNK_BYTES.toLong()..limit ||
            body.size.toLong() + history.size > maxCharacters) return null
        val text = message.blocks.singleOrNull() as? MessageBlock.Text ?: return null
        val part = message.historySegments.singleOrNull() ?: return null
        if (part.blocks.singleOrNull() !== text || part.messageId != message.id || part.role != message.role ||
            part.protocolItems.isNotEmpty() || part.reportedReasoning.isNotEmpty()) return null
        val c = StoredMessageColumns(message.id.value, message.conversationId.value, message.runId.value,
            message.role, message.status.name, message.createdAt, "", null, "[]", "", history, body)
        val probe = RuntimeDiagnostics.checkpointPressure
        val start = probe?.mark() ?: 0L
        if (!sameRunning(db, c, body, history)) return null
        val sqlEnd = probe?.mark() ?: 0L
        val blocks = encodeBlocks(listOf(text))
        var verifiedBody: CheckpointJsonWriter.Spelling? = null
        if (!writer.matchesColumn(blocks, body, text.text) { verifiedBody = it }) return null
        val bodyEnd = probe?.mark() ?: 0L
        val array = MessageHistoryCodec.encode(listOf(MessageHistorySegment(part.messageId, part.role,
            listOf(text), createdAt = part.createdAt)), historyReceipts)
        var spelling: CheckpointJsonWriter.Spelling? = null
        if (!writer.matchesColumn(array, history, text.text) { spelling = it }) return null
        probe?.verifiedPair(start, sqlEnd, bodyEnd)
        val result = read(c, {
            Message(message.id, message.conversationId, message.runId, message.role,
                app.daiyu.android.context.ArchiveCodec.decodeBlocks(blocks), message.status,
                historySegments = MessageHistoryCodec.decode(array, historyReceipts), createdAt = c.createdAt)
        }, {
            MessageHistoryCodec.validate(it, historyReceipts)
            app.daiyu.android.domain.MessageImages.validate(it)
        })
        ownedHistory = history; ownedBody = body; ownedSpelling = spelling; bodySpan = verifiedBody
        boundHistoryHits++; boundBlocksHits++; pairHits++
        RuntimeDiagnostics.checkpointPressure?.let { it.transferredBlock(body.size); it.boundBlocks(body.size) }
        RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.SQL_TEXT_READ, RuntimeDiagnostics.Code.HISTORY_BOUND_VERIFIED,
            size = history.size.toLong())
        return result
    }

    internal fun verifiedHistory(db: SQLiteDatabase, id: String): VerifiedHistory? {
        check(!closed && db.inTransaction())
        val entry = entries.firstOrNull { it.columns.messageId == id } ?: return null
        val witness = entry.columns.historyWitness ?: return null
        val blocks = entry.columns.blocksWitness
        val same = RuntimeDiagnostics.measure(RuntimeDiagnostics.Stage.SQL_TEXT_PROOF) {
            val extra = if (blocks == null) "" else " AND CAST(blocks AS BLOB)=?"
            db.compileStatement("SELECT CAST(history_segments AS BLOB)=?$extra FROM messages WHERE id=?").use {
                it.bindBlob(1, witness)
                if (blocks != null) it.bindBlob(2, blocks)
                it.bindString(if (blocks != null) 3 else 2, id)
                it.simpleQueryForLong() == 1L
            }
        }
        if (same) {
            if (blocks != null) blocksHits++
            return VerifiedHistory(witness, entry.message.historySegments, blocks)
        }
        entries.remove(entry)
        release(entry)
        return null
    }

    internal class BoundPair(val history: SQLiteText.Streamed<List<MessageHistorySegment>>, val blocks: ByteArray,
        val spelling: CheckpointJsonWriter.Spelling? = null,
        // Borrowed only through the current read, never part of a retained entry.
        val verified: RuntimeRowRead.Written? = null)
    internal var verifiedTreePairs = 0L
        private set
    internal var coldPairHits = 0L
        private set
    internal fun hasRow(id: String) = entries.any { it.columns.messageId == id }
    internal var pairHits = 0L
        private set

    // Both inputs are the fresh non-recycled columns of this UPDATE. Retain
    // only the same private block copy and history witness as the separate
    // proofs. On either mismatch the normal independent SQL reads still run.
    internal fun readBoundPair(db: SQLiteDatabase, id: String, history: ByteArray, blocks: ByteArray,
        textHint: String? = null): BoundPair? = checkedPair(db, id, history, blocks, textHint, false)

    // Only the fresh, non-recycled running column of the private UPDATE path.
    // The SQL statement has closed, no writer cache owns its output, and neither
    // the caller's domain objects nor the checkpoint cache have an array alias.
    // Never transfer an externally supplied buffer through this entry point.
    internal fun takeWrittenPair(db: SQLiteDatabase, id: String, history: ByteArray, blocks: ByteArray,
        textHint: String?, writer: CheckpointJsonWriter? = null, segment: MessageHistorySegment? = null,
        written: RuntimeRowRead.Written? = null): BoundPair? =
        checkedPair(db, id, history, blocks, textHint, true, writer, segment, written)

    private fun checkedPair(db: SQLiteDatabase, id: String, history: ByteArray, blocks: ByteArray,
        textHint: String?, owned: Boolean, writer: CheckpointJsonWriter? = null,
        segment: MessageHistorySegment? = null, written: RuntimeRowRead.Written? = null): BoundPair? {
        check(!closed && db.inTransaction())
        val limit = boundLimit
        if (history.size < SQLiteText.CHUNK_BYTES || blocks.size < SQLiteText.CHUNK_BYTES ||
            history.size.toLong() > limit || blocks.size.toLong() > limit ||
            history.size.toLong() + blocks.size > maxCharacters) return null
        if (!owned && memory?.speculate(blocks.size.toLong()) == false) return null
        val witness = if (owned) blocks else blocks.copyOf()
        // Rebuild a private single-text candidate, not the caller's lists. It never
        // participates in the proof of the independent owner column.
        val block = segment?.blocks?.singleOrNull() as? MessageBlock.Text
        val candidate = if (owned && writer != null && segment != null && block != null &&
            block.text === textHint && segment.role == Message.ASSISTANT_ROLE && segment.messageId.value == id &&
            segment.protocolItems.isEmpty() && segment.reportedReasoning.isEmpty()) {
            val single = MessageHistorySegment(segment.messageId, segment.role, listOf(block), createdAt = segment.createdAt)
            MessageHistoryCodec.encode(listOf(single), historyReceipts)
        } else null
        val pair = provePair(db, id, history, witness, textHint, cold = false, writer = writer,
            canonical = candidate, written = if (owned && candidate == null) written else null) ?: return null
        if (owned && packing) {
            ownedHistory = history; ownedBody = witness; ownedSpelling = pair.spelling
        }
        if (owned) RuntimeDiagnostics.checkpointPressure?.transferredBlock(witness.size)
        return pair
    }

    // The candidate arrays here are freshly allocated by the column writer, not
    // a checkpoint payload, retired buffer or caller-owned array. Never trust
    // checkpoint contents as a substitute for the independently stored message.
    internal fun coldPair(db: SQLiteDatabase, id: String, historySize: Long, prior: Message,
        writer: CheckpointJsonWriter, encodeBlocks: (List<MessageBlock>) -> org.json.JSONArray): BoundPair? {
        check(!closed && db.inTransaction())
        val limit = boundLimit
        if (historySize !in SQLiteText.CHUNK_BYTES.toLong()..limit || hasRow(id) ||
            prior.id.value != id || prior.status != app.daiyu.android.domain.RunStatus.RUNNING ||
            prior.role != Message.ASSISTANT_ROLE) return null
        val segment = prior.historySegments.singleOrNull() ?: return null
        val text = prior.blocks.singleOrNull() as? MessageBlock.Text ?: return null
        if (segment.messageId != prior.id || segment.role != prior.role || segment.blocks != prior.blocks ||
            segment.protocolItems.isNotEmpty() || segment.reportedReasoning.isNotEmpty() ||
            text.itemId.length !in 1..200 || text.text.length !in SQLiteText.CHUNK_BYTES..limit.toInt()) return null
        if (CheckpointInterrupt.shouldCancel()) throw java.util.concurrent.CancellationException()
        // This speculative pair is only a proposed spelling. Denial falls back
        // to the independent SQL decoder, never a hit on the incoming message.
        if ((memory?.pressure() ?: 0) > 0) return null
        val candidate = MessageHistoryCodec.encode(prior.historySegments, historyReceipts)
        val history = writer.proposedColumn(candidate, historySize..historySize) ?: return null
        val window = SQLiteText.CHUNK_BYTES.toLong()..minOf(limit, maxCharacters - historySize)
        val body = writer.proposedColumn(encodeBlocks(prior.blocks), window) ?: return null
        return provePair(db, id, history, body, text.text, cold = true, writer = writer, canonical = candidate)
    }

    private fun provePair(db: SQLiteDatabase, id: String, history: ByteArray, copy: ByteArray,
        textHint: String?, cold: Boolean, writer: CheckpointJsonWriter? = null,
        canonical: org.json.JSONArray? = null, written: RuntimeRowRead.Written? = null): BoundPair? {
        val same = RuntimeDiagnostics.measure(RuntimeDiagnostics.Stage.SQL_TEXT_PROOF) {
            db.compileStatement("SELECT CAST(history_segments AS BLOB)=? AND CAST(blocks AS BLOB)=? FROM messages WHERE id=?").use {
                it.bindBlob(1, history)
                it.bindBlob(2, copy)
                it.bindString(3, id)
                it.simpleQueryForLong() == 1L
            }
        }
        if (!same) return null
        // Both origins require the complete SQL proof AND a non-replacing
        // canonical byte match. Decode fresh with the same segment validator.
        // Multi-block writes already constructed both private trees. Prove both
        // against the complete post-trigger BLOBs *before* using either. Never
        // reuse the proposed Message or skip the history / owner validators.
        val trees = written?.takeIf { source ->
            !cold && writer === source.writer && source.body?.let { source.writer.matchesColumn(it, copy) } == true &&
                source.history?.let { source.writer.matchesColumn(it, history) } == true
        }
        var spelling: CheckpointJsonWriter.Spelling? = null
        val tree = trees?.history ?: canonical?.takeIf { writer != null && writer.matchesColumn(it, history,
            if (packing && !cold) textHint else null, { span -> spelling = span }) }
        val decoded = if (tree != null) {
            if (!cold) {
                boundHistoryHits++
                RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.SQL_TEXT_READ, RuntimeDiagnostics.Code.HISTORY_BOUND_VERIFIED,
                    size = history.size.toLong())
            }
            SQLiteText.Streamed(MessageHistoryCodec.decode(tree, historyReceipts), history)
        } else decodeProvenHistory(history, textHint)
        if (cold) {
            coldPairHits++
            RuntimeDiagnostics.checkpointPressure?.coldPair()
        } else {
            boundBlocksHits++
            pairHits++
            RuntimeDiagnostics.checkpointPressure?.boundBlocks(copy.size)
        }
        if (trees != null) verifiedTreePairs++
        return BoundPair(decoded, copy, spelling, trees)
    }

    // Only the post-UPDATE validation can supply the writer-owned, non-recycled array.
    // A trigger can replace the column even at equal length. Prove the entire blob before
    // reading it, then run the normal strict history decoder, not the caller's object graph.
    internal fun readBoundHistory(db: SQLiteDatabase, id: String, bytes: ByteArray):
        SQLiteText.Streamed<List<MessageHistorySegment>>? {
        check(!closed && db.inTransaction())
        if (bytes.size < SQLiteText.CHUNK_BYTES || bytes.size.toLong() > boundLimit) return null
        val same = RuntimeDiagnostics.measure(RuntimeDiagnostics.Stage.SQL_TEXT_PROOF) {
            db.compileStatement("SELECT CAST(history_segments AS BLOB)=? FROM messages WHERE id=?").use {
                it.bindBlob(1, bytes)
                it.bindString(2, id)
                it.simpleQueryForLong() == 1L
            }
        }
        if (!same) return null
        return decodeProvenHistory(bytes)
    }

    private fun decodeProvenHistory(bytes: ByteArray, textHint: String? = null): SQLiteText.Streamed<List<MessageHistorySegment>> {
        val decoder = Charsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
        val source = object : java.io.ByteArrayInputStream(bytes) {
            override fun read(target: ByteArray, off: Int, len: Int): Int {
                if (CheckpointInterrupt.shouldCancel()) throw java.util.concurrent.CancellationException()
                return super.read(target, off, len)
            }
        }
        val segments = java.io.InputStreamReader(source, decoder).use { reader ->
            MessageHistoryCodec.read(reader, historyReceipts, HistoryStringReader.Scratch(textHint)).also { check(reader.read() == -1) }
        }
        boundHistoryHits++
        RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.SQL_TEXT_READ, RuntimeDiagnostics.Code.HISTORY_BOUND_VERIFIED,
            size = bytes.size.toLong())
        return SQLiteText.Streamed(segments, bytes)
    }

    internal companion object { const val MAX_WITNESS_BYTES = 8L * SQLiteText.CHUNK_BYTES }
    // SQL readers can omit the additional witness under pressure. Already-bound
    // bytes still qualify for exact in-place verification and strict decoding.
    private val boundLimit by lazy(LazyThreadSafetyMode.NONE) {
        // pageBytes depends on the VM limit, not the live heap reading.
        minOf(maxCharacters, MAX_WITNESS_BYTES, HistoryMemoryBudget.current().pageBytes)
    }
    internal val rowCachePaused: Boolean get() = (memory?.pressure() ?: 0) > 0
    internal val historyWitnessLimit: Long get() = if (rowCachePaused) 0L else boundLimit

    internal fun readUncached(id: String, decode: () -> Message, validate: (Message) -> Unit): Message {
        check(!closed)
        entries.firstOrNull { it.columns.messageId == id }?.let {
            entries.remove(it)
            release(it)
        }
        decodeCount++
        return try { snapshot(decode()).also(validate) } catch (failure: Throwable) {
            discardFailedRead()
            throw failure
        }
    }

    private fun StoredMessageColumns.smallRunning() = role == Message.ASSISTANT_ROLE &&
        status == app.daiyu.android.domain.RunStatus.RUNNING.name && error == null &&
        blocksWitness == null && historyWitness == null &&
        when {
            extendedPair -> smallSlots > maxEntries && protocol == "[]" && blocks.isEmpty() && history.isEmpty() &&
                compactBody != null && compactHistory != null &&
                compactBody.size.toLong() + compactHistory.size <= PRIVATE_PAIR_BYTES &&
                characterCount - compactBody.size - compactHistory.size <= 4096L
            compactBody != null || compactHistory != null -> characterCount <= COMPACT_CHARGE
            else -> characterCount <= 128 * 1024
        }

    private fun StoredMessageColumns.smallUser() = role == "user" && historyWitness == null &&
        characterCount < 64 * 1024

    // A validation scan visits the small user row immediately before the assistant.
    // At the slot limit avoid throwing away a recent streamed history just to retain
    // that user row. Never protect on byte pressure or beyond 32 further decodes.
    // When live data already takes most of the heap, keep the current SQL pair
    // for the second read, not a rotation of old megabyte pairs plus their texts.
    // This only evicts; never changes witness budgets or grants a hit.
    internal fun trimPairs(used: Long, capacity: Long) {
        if (used < capacity - capacity / 4) return
        val iterator = entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            val row = entry.columns
            if (row.historyWitness != null && row.blocksWitness != null &&
                row.blocksWitness.size >= SQLiteText.CHUNK_BYTES) {
                iterator.remove()
                release(entry)
            }
        }
    }

    private fun StoredMessageColumns.rotating() = smallUser() || smallRunning()

    // Across the entire rotation (including short users), never retain more
    // keys than before: 40 x 256 Ki units. Streamed pairs still pay separately
    // against the same overall limit. Skip the scan below the shared ceiling.
    private fun makeRotationSpace(size: Long) {
        val room = smallSlots.toLong() * COMPACT_CHARGE - size
        if (characters <= room) return
        var used = entries.sumOf { if (it.columns.rotating()) it.columns.characterCount else 0L }
        if (used <= room) return
        val iterator = entries.iterator()
        while (used > room && iterator.hasNext()) {
            val entry = iterator.next()
            val old = entry.columns
            if (old.rotating()) {
                iterator.remove()
                used -= old.characterCount
                release(entry)
            }
        }
    }

    private fun reserve(columns: StoredMessageColumns, size: Long): Boolean {
        if (columns.historyWitness != null && columns.blocksWitness != null &&
            columns.blocksWitness.size >= SQLiteText.CHUNK_BYTES && entries.isNotEmpty()) {
            val gate = memory?.gate
            if (gate != null) trimPairs(gate.sampledUsage(), gate.heap)
            else {
                val runtime = Runtime.getRuntime()
                trimPairs(runtime.totalMemory() - runtime.freeMemory(), runtime.maxMemory())
            }
        }
        if (maxEntries == 0 || size > maxCharacters || rowCachePaused) return false
        makeSpace(size)
        while (entries.isNotEmpty() && characters > minOf(maxCharacters, budget - extra) - size) {
            release(entries.removeAt(0))
        }
        if (smallSlots > maxEntries && columns.rotating()) makeRotationSpace(size)
        if (entries.size < maxEntries) return true
        // Extra slots for bounded live messages and their users, never for large
        // graphs. The byte/character admission above still applies to all slots.
        if (smallSlots > maxEntries) {
            if (columns.rotating()) {
                if (entries.size < smallSlots) return true
            } else {
                val cold = entries.indexOfFirst { !it.columns.rotating() }
                if (cold >= 0) {
                    release(entries.removeAt(cold))
                    return true
                }
            }
        }
        val first = entries.first()
        var victim = 0
        if (first.columns.historyWitness != null && decodeCount - first.generation in 0 until 32 &&
            (columns.historyWitness != null || columns.smallUser())) {
            val small = entries.indexOfFirst { it.columns.smallUser() }
            if (small >= 0) victim = small
            else if (columns.smallUser()) return false
        }
        release(entries.removeAt(victim))
        return true
    }

    fun read(columns: StoredMessageColumns, decode: () -> Message, validate: (Message) -> Unit): Message =
        readRow(columns, null, null, decode, validate)

    // The database passes both closed UPDATE bindings only for its own post-write
    // read, or one binding plus the detached, re-proven private body. Cursor
    // blobs, caller keys and SQL fallbacks may never become mutable loans.
    internal fun readRow(columns: StoredMessageColumns, writtenBody: ByteArray?, writtenHistory: ByteArray?,
        decode: () -> Message, validate: (Message) -> Unit): Message {
        check(!closed) { "Message decode context already closed" }
        val hit = entries.firstOrNull { it.columns == columns }
        if (hit != null) {
            try { validate(hit.message) } catch (failure: Throwable) {
                entries.remove(hit)
                release(hit)
                discardFailedRead()
                throw failure
            }
            remember(columns)
            RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.MESSAGE_DECODE, RuntimeDiagnostics.Code.CACHE_HIT)
            return hit.message
        }
        // A changed SQL row supersedes this message's old graph, even when the new row bypasses caching.
        val superseded = entries.iterator()
        while (superseded.hasNext()) {
            val entry = superseded.next()
            if (entry.columns.messageId == columns.messageId) {
                release(entry)
                superseded.remove()
            }
        }
        val size = columns.characterCount
        val retain = reserve(columns, size)
        RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.MESSAGE_DECODE,
            if (retain) RuntimeDiagnostics.Code.CACHE_MISS else RuntimeDiagnostics.Code.CACHE_BYPASS, size = size)
        decodeCount++
        val message = try {
            RuntimeDiagnostics.measure(RuntimeDiagnostics.Stage.MESSAGE_DECODE, size = size) {
                snapshot(decode()).also(validate)
            }
        } catch (failure: Throwable) {
            discardFailedRead()
            throw failure
        } // Never retain a partially decoded or unverified database read.
        remember(columns)
        if (retain) {
            val privatePair = smallSlots > maxEntries && writtenBody != null && writtenHistory != null &&
                writtenBody !== writtenHistory && columns.compactBody === writtenBody &&
                columns.compactHistory === writtenHistory && columns.smallRunning()
            // Budget units count either code units or witness bytes. Allow an
            // extra unit for the immutable decoded leaves beside byte witnesses.
            val entry = Entry(columns, message, decodeCount, privatePair)
            entry.ticket.publish(memory, 2L * size) {
                entries.add(entry)
                characters += size
            }
        }
        return message
    }

    private fun remember(columns: StoredMessageColumns) {
        if (rowCachePaused) return
        textReads.remember(columns)
        if (!rawTicket.admit(memory, 2L * textReads.retainedCharacters)) textReads.clear()
    }

    // Scope the secondary validation indexes too. They may outlive a primary
    // entry evicted by the byte budget. Never keep the caller's message graph.
    private var conversation: String? = null
    private var run: String? = null
    internal fun begin(message: Message) {
        check(!closed)
        conversation = message.conversationId.value
        run = message.runId.value
        historyReceipts.bind(message.conversationId.value, message.runId.value)
    }

    private fun discardFailedRead() {
        val c = conversation
        val r = run
        if (c != null && r != null) {
            historyReceipts.retire(c, r)
            textReads.retire(c, r)
        } else {
            historyReceipts.clear()
            textReads.clear()
        }
        accountIndexes()
    }

    private fun releaseScratch() {
        prefix = null; bodySpan = null; ownedSpelling = null
        dropRecycle(); ownedHistory = null; ownedBody = null
        packer = null; packerTicket.close()
    }

    internal fun retire(message: Message) {
        val c = message.conversationId.value
        val r = message.runId.value
        // Includes user/supplement rows of this run, not the next run in this conversation.
        for (i in entries.lastIndex downTo 0) {
            val fields = entries[i].columns
            if (fields.conversationId == c && fields.runId == r)
                release(entries.removeAt(i))
        }
        val id = message.id.value
        val row = publishedRow(id)?.fields
        if (row != null && row.conversationId == c && row.runId == r) removePacked(id)
        historyReceipts.retire(c, r)
        textReads.retire(c, r)
        accountIndexes()
        if (conversation == c && run == r) { conversation = null; run = null }
        releaseScratch()
    }

    fun clear() {
        conversation = null; run = null
        releaseScratch()
        clearPacked(); credit = 0L
        textReads.clear(); rawTicket.close()
        historyReceipts.clear(); receiptTicket.close()
        entries.forEach { it.ticket.close() }
        entries.clear()
        characters = 0
    }

    override fun close() {
        clear()
        closed = true
    }

    private fun <T> frozen(values: List<T>): List<T> = when (values.size) {
        0 -> emptyList()
        1 -> Collections.singletonList(values[0])
        else -> Collections.unmodifiableList(ArrayList(values))
    }

    // Never borrow a caller-owned collection, even for a single segment. Only
    // the final list of snapshots is needed; no intermediate map + array copy.
    private fun frozenSegments(values: List<MessageHistorySegment>): List<MessageHistorySegment> {
        fun copy(segment: MessageHistorySegment) = segment.copy(
            blocks = frozen(segment.blocks), protocolItems = frozen(segment.protocolItems),
            reportedReasoning = frozen(segment.reportedReasoning),
        )
        return when (values.size) {
            0 -> emptyList()
            1 -> Collections.singletonList(copy(values[0]))
            else -> Collections.unmodifiableList(values.mapTo(ArrayList<MessageHistorySegment>(values.size), ::copy))
        }
    }

    private fun snapshot(message: Message): Message = withMatchingLargeLeaves(message) { blocks, protocol ->
        message.copy(
            blocks = frozen(blocks ?: message.blocks),
            protocolItems = frozen(protocol ?: message.protocolItems),
            reportedReasoning = frozen(message.reportedReasoning),
            historySegments = frozenSegments(message.historySegments),
        )
    }
}

private const val LARGE_LEAF_CHARS = 64 * 1024

private fun MessageBlock.largeBody(): String? = when (this) {
    is MessageBlock.Text -> text
    is MessageBlock.Tool -> result
    else -> null
}?.takeIf { it.length >= LARGE_LEAF_CHARS }

// Compare independently decoded SQL values, never the input to a write. Each list
// must match in full; neither match proves the other or reduces the row's charge.
private inline fun withMatchingLargeLeaves(message: Message,
    build: (List<MessageBlock>?, List<String>?) -> Message): Message {
    val owner = message.historySegments.singleOrNull()?.takeIf {
        it.role == Message.ASSISTANT_ROLE && it.role == message.role && it.messageId == message.id
    }
    val blocks = owner?.blocks?.takeIf { values ->
        values.size == message.blocks.size && values.any { it.largeBody() != null } &&
            values.all { it is MessageBlock.Text || it is MessageBlock.Tool } && values == message.blocks
    }
    val protocol = owner?.protocolItems?.takeIf { values ->
        values.size == message.protocolItems.size && values.any { it.length >= LARGE_LEAF_CHARS } &&
            values == message.protocolItems
    }
    return build(blocks, protocol)
}

// Only for a freshly validated history row. LegacySearchDisplay keys projections
// by block identity, and equal bodies can have different protocol witnesses.
internal fun shareTerminalHistoryLeaves(message: Message): Message {
    if (message.status == RunStatus.RUNNING) return message
    return withMatchingLargeLeaves(message) { blocks, protocol ->
        if (blocks == null && protocol == null) return message
        val body = if (blocks == null) message.blocks else message.blocks.mapIndexed { index, block ->
            val shared = blocks[index].largeBody() ?: return@mapIndexed block
            when (block) {
                is MessageBlock.Text -> block.copy(text = shared)
                is MessageBlock.Tool -> block.copy(result = shared)
                else -> block
            }
        }
        message.copy(blocks = body, protocolItems = protocol?.let { ArrayList(it) } ?: message.protocolItems)
    }
}
