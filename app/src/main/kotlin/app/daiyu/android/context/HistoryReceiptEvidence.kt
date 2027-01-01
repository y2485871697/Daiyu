package app.daiyu.android.context

import app.daiyu.android.diagnostics.HeapSite
import app.daiyu.android.diagnostics.heapSite
import android.database.sqlite.SQLiteCursor
import android.database.sqlite.SQLiteDatabase
import android.os.CancellationSignal
import app.daiyu.android.memory.Dmr
import app.daiyu.android.memory.DmrArea
import app.daiyu.android.memory.DmrLease
import app.daiyu.android.storage.ReceiptScratchPool
import app.daiyu.android.diagnostics.RuntimeDiagnostics
import app.daiyu.android.domain.*
import app.daiyu.android.storage.CommitMessageDecodeReuse
import app.daiyu.android.storage.MessageHistoryCodec
import app.daiyu.android.storage.PackedSqlBytes
import app.daiyu.android.storage.SQLiteText
import app.daiyu.android.storage.ScreenHistoryReceiptReuse

/** Pure, already-validated single-tool receipts and frozen single-text rows. No media handles, videos,
 * commands or runtime checkpoints. Every reuse proves all three independent SQL
 * columns from this transaction. No database access under the cache monitor. */
internal class HistoryReceiptEvidence(private val db: SQLiteDatabase, private val signal: CancellationSignal?) : java.io.Closeable {
    private class Entry(val row: Message, val proofs: ScreenHistoryReceiptReuse,
        val columns: List<PackedSqlBytes>, val cost: Int, val lease: DmrLease)
    // A clear retires the store, not just its keys. A late WAL reader must
    // not publish its old pending entries into a newly attached generation.
    private val generation = synchronized(lock) { stores.getOrPut(db) { Store() } }
    private val pending = ArrayList<Entry>()
    private var pendingCost = 0
    private val codec by lazy(LazyThreadSafetyMode.NONE) { PackedSqlBytes.Encoder() }
    private fun cancelled() {
        signal?.throwIfCanceled()
        if (app.daiyu.android.storage.CheckpointInterrupt.shouldCancel()) throw java.util.concurrent.CancellationException()
    }
    fun reuse(owner: ConversationId, id: MessageId, run: RunId, role: String, status: RunStatus, time: Long?): Message? {
        if (role != Message.ASSISTANT_ROLE || !db.inTransaction()) return null
        if (status == RunStatus.RUNNING) return running(owner, id, run, time)
        if (status != RunStatus.COMPLETED) return null
        val entry: Entry
        val pin = synchronized(lock) {
            entry = stores[db]?.rows?.get(id) ?: return null
            entry.lease.share()
        }
        return pin.use { verified(entry, owner, id, run, role, status, time) }
    }

    private fun verified(entry: Entry, owner: ConversationId, id: MessageId, run: RunId, role: String,
        status: RunStatus, time: Long?): Message? {
        val row = entry.row
        if (row.id != id || row.conversationId != owner || row.runId != run || row.role != role ||
            row.status != status || row.createdAt != time) return null
        if (!proveColumns(entry, id, owner)) return null
        cancelled()
        // Receipt reuse is a local mutable memo. Do not share counters across readers.
        val receipts = entry.proofs.compactCopy(row.historySegments.single()) ?: return null
        validateReceipt(row, receipts)
        cancelled()
        RuntimeDiagnostics.checkpointPressure?.historyWindow?.receiptHits?.incrementAndGet()
        return row
    }

    // One seek through the overflow chain. Never wait for extra buffers: a
    // cancellable read, a large triple or contention takes the one-column path.
    private fun proveColumns(entry: Entry, id: MessageId, owner: ConversationId): Boolean {
        cancelled()
        val columns = entry.columns
        val total = columns.sumOf { it.size }
        // SQLiteRawStatement binds each BLOB immediately. Use a single loan
        // across all three columns and pass each exact logical byte count.
        // Reserve all three native copies, but avoid three exact Java loans
        // even with plenty of headroom: receipt lengths vary across rows.
        val largest = columns.maxOf { it.size }
        if (android.os.Build.VERSION.SDK_INT >= 35 && signal == null && total <= 6 * 1024 * 1024 &&
            app.daiyu.android.storage.HistoryMemoryBudget.current().mutationBytes >= largest &&
            combined.tryAcquire(total)) {
            try {
                return buffer(largest, allowLarger = true) { scratch ->
                    db.createRawStatement(COMPARE_RECEIPT).use { query ->
                        query.bindText(1, id.value); query.bindText(2, owner.value)
                        columns.forEachIndexed { i, bytes ->
                            cancelled()
                            bytes.restorePrefix(scratch)
                            query.bindBlob(3 + i, scratch, 0, bytes.size)
                        }
                        cancelled()
                        check(query.step())
                        query.getColumnInt(0) == 1
                    }
                }
            } finally { combined.release(total) }
        }
        if (signal == null && total <= 6 * 1024 * 1024 &&
            app.daiyu.android.storage.HistoryMemoryBudget.current().mutationBytes >= total &&
            combined.tryAcquire(total)) {
            try {
                return buffer(columns[0].size) { blocks ->
                    columns[0].restore(blocks)
                    cancelled()
                    buffer(columns[1].size) { protocol ->
                        columns[1].restore(protocol)
                        cancelled()
                        buffer(columns[2].size) { history ->
                            columns[2].restore(history)
                            cancelled()
                            db.compileStatement(COMPARE_RECEIPT).use { statement ->
                                statement.bindString(1, id.value); statement.bindString(2, owner.value)
                                statement.bindBlob(3, blocks); statement.bindBlob(4, protocol); statement.bindBlob(5, history)
                                statement.simpleQueryForLong() == 1L
                            }
                        }
                    }
                }
            } finally { combined.release(total) }
        }
        for ((i, bytes) in entry.columns.withIndex()) {
            cancelled()
            val sql = "SELECT error IS NULL AND CAST(${names[i]} AS BLOB)=? FROM messages WHERE id=? AND conversation_id=?"
            val same = if (android.os.Build.VERSION.SDK_INT >= 35 && signal == null) {
                // Contention on the combined loan must not block a reader. Keep one
                // column in flight, with the exact byte length even on a larger loan.
                RuntimeDiagnostics.checkpointPressure?.historyWindow?.single?.incrementAndGet()
                buffer(bytes.size, allowLarger = true) { raw ->
                    bytes.restorePrefix(raw)
                    cancelled()
                    db.createRawStatement(sql).use { query ->
                        query.bindBlob(1, raw, 0, bytes.size)
                        query.bindText(2, id.value); query.bindText(3, owner.value)
                        query.step() && query.getColumnInt(0) == 1
                    }
                }
            } else buffer(bytes.size) { raw ->
                bytes.restore(raw)
                db.rawQueryWithFactory({ _, driver, table, q ->
                    q.bindBlob(1, raw); q.bindString(2, id.value); q.bindString(3, owner.value)
                    SQLiteCursor(driver, table, q)
                }, sql, null, "messages", signal).use { it.moveToFirst() && it.getInt(0) == 1 }
            }
            if (!same) return false
        }
        return true
    }

    // Only opt-in standalone reads. Use the key cursor's transaction and verify
    // all fields again, even if the writer moved on since the snapshot began.
    // No access to the writer's scratch, mutable validation memo or checkpoint.
    private fun running(owner: ConversationId, id: MessageId, run: RunId, time: Long?): Message? {
        val writer = synchronized(lock) { stores[db]?.writer?.get() } ?: return null
        // Keep the exact immutable generation charged until the last SQL read and
        // validation finish, even if the writer replaces it in the meantime.
        return writer.withPublishedRow(id.value) { pair -> verifyRunning(owner, id, run, time, pair) }
    }

    private fun verifyRunning(owner: ConversationId, id: MessageId, run: RunId, time: Long?,
        pair: CommitMessageDecodeReuse.PackedRow): Message? {
        val row = pair.message
        val c = pair.fields
        if (row.id != id || row.conversationId != owner || row.runId != run || row.createdAt != time ||
            row.role != Message.ASSISTANT_ROLE || row.status != RunStatus.RUNNING || row.error != null ||
            c.messageId != id.value || c.conversationId != owner.value || c.runId != run.value ||
            c.role != row.role || c.status != row.status.name || c.createdAt != time || c.error != null ||
            c.protocol != "[]" || c.blocks.isNotEmpty() || c.history.isNotEmpty()) return null
        cancelled()
        val sql = "SELECT EXISTS(SELECT 1 FROM messages WHERE id=? AND conversation_id=? AND run_id=? " +
            "AND role='assistant' AND status='RUNNING' AND error IS NULL AND created_at IS ? " +
            "AND typeof(created_at) IN ('integer','null') AND CAST(protocol AS BLOB)=x'5b5d' " +
            "AND CAST(blocks AS BLOB)=? AND CAST(history_segments AS BLOB)=?)"
        val size = maxOf(pair.body.size, pair.history.size)
        val total = pair.body.size + pair.history.size
        val same = if (android.os.Build.VERSION.SDK_INT >= 35 && signal == null &&
            total <= 6 * 1024 * 1024 && combined.tryAcquire(total)) {
            try {
                buffer(size, allowLarger = true) { bytes ->
                    db.createRawStatement(sql).use { query ->
                        query.bindText(1, id.value); query.bindText(2, owner.value); query.bindText(3, run.value)
                        if (time == null) query.bindNull(4) else query.bindLong(4, time)
                        pair.body.restorePrefix(bytes)
                        query.bindBlob(5, bytes, 0, pair.body.size)
                        cancelled()
                        pair.history.restorePrefix(bytes)
                        query.bindBlob(6, bytes, 0, pair.history.size)
                        cancelled()
                        check(query.step())
                        query.getColumnInt(0) == 1
                    }
                }
            } finally { combined.release(total) }
        } else buffer(pair.body.size) { body ->
            pair.body.restore(body)
            cancelled()
            buffer(pair.history.size) { history ->
                pair.history.restore(history)
                cancelled()
                db.rawQueryWithFactory({ _, driver, table, q ->
                    q.bindString(1, id.value); q.bindString(2, owner.value); q.bindString(3, run.value)
                    if (time == null) q.bindNull(4) else q.bindLong(4, time)
                    q.bindBlob(5, body); q.bindBlob(6, history)
                    SQLiteCursor(driver, table, q)
                }, sql, null, "messages", signal).use { it.moveToFirst() && it.getInt(0) == 1 }
            }
        }
        cancelled()
        if (!same) return null
        MessageHistoryCodec.validate(row)
        MessageImages.validate(row)
        RuntimeDiagnostics.checkpointPressure?.historyWindow?.runningHits?.incrementAndGet()
        return row
    }

    // Private to one ordered read of one row. Never publish on its own:
    // retain still requires the decoded row, receipt and all three lengths.
    internal inner class Capture(private val id: MessageId) {
        private val matched = arrayOfNulls<PackedSqlBytes>(3)
        fun begin() = codec.MatchedColumn()
        // A synchronous loan only. The caller never owns the array after the
        // comparison, even on cancellation or an early mismatch.
        fun compareSlab(work: (ByteArray) -> Boolean) = buffer(SQLiteText.CHUNK_BYTES, work = work)

        fun readHistory(receipts: ScreenHistoryReceiptReuse,
            scratch: app.daiyu.android.storage.HistoryStringReader.Scratch,
            proof: ContextMessageColumns.Proof = ContextMessageColumns.Proof()): List<MessageHistorySegment> {
            matched[2] = null
            check(signal == null && db.inTransaction())
            if (android.os.Build.VERSION.SDK_INT >= 35) {
                cancelled()
                val length = db.compileStatement("SELECT coalesce(length(CAST(history_segments AS BLOB)),0) " +
                    "FROM messages WHERE id=?").use { it.bindString(1, id.value); it.simpleQueryForLong() }
                if (length in SQLiteText.CHUNK_BYTES.toLong()..4L * SQLiteText.CHUNK_BYTES) {
                    val field = SQLiteText.diagnosticField("messages", "history_segments")
                    RuntimeDiagnostics.checkpointPressure?.visitProbe?.field(field.toInt(), length)
                    val result = RuntimeDiagnostics.measure(RuntimeDiagnostics.Stage.SQL_TEXT_LARGE_READ,
                        revision = field, size = length) {
                        db.createRawStatement("SELECT CAST(history_segments AS BLOB) FROM messages WHERE id=?").use { query ->
                            query.bindText(1, id.value)
                            check(query.step() && query.getColumnLength(0).toLong() == length)
                            val slab = proof.stored
                            SQLiteText.readHistorySlab(length.toInt(), slab, begin(), ::cancelled,
                                { offset, count -> query.readColumnBlob(0, slab, 0, count, offset) }) {
                                MessageHistoryCodec.read(it, receipts, scratch)
                            }
                        }
                    }
                    cancelled()
                    RuntimeDiagnostics.checkpointPressure?.historyWindow?.streamed?.addAndGet(length)
                    matched[2] = result.foldedHistory
                    return result.value
                }
            }
            val result = requireNotNull(SQLiteText.readStream(db, "messages", "history_segments", "id",
                id.value, witnessLimit = 0, beginHistory = ::begin) { MessageHistoryCodec.read(it, receipts, scratch) })
            cancelled()
            matched[2] = result.foldedHistory
            return result.value
        }
        fun completed(column: String, bytes: PackedSqlBytes) {
            matched[names.indexOf(column)] = bytes
        }
        fun get(key: MessageId, index: Int, length: Int): PackedSqlBytes? =
            if (key == id) matched[index]?.takeIf { it.size == length } else null
    }

    fun capture(id: MessageId): Capture? = if (signal == null &&
        pendingCost < 4 * 1024 * 1024 && pending.size < 48) Capture(id) else null

    fun retain(row: Message, proof: ScreenHistoryReceiptReuse, capture: Capture? = null): Message {
        RuntimeDiagnostics.checkpointPressure?.historyWindow?.cold?.incrementAndGet()
        if (row.status != RunStatus.COMPLETED || row.error != null || !db.inTransaction()) return row
        if (pendingCost >= 4 * 1024 * 1024 || pending.size >= 48) return row
        val protocol = row.protocolItems as? SharedReceiptProtocol ?: return row
        // Offer just the most recently admitted immutable leaves of this read.
        // Keep the existing per-row charge even if the physical bytes are shared.
        val value = protocol.packed(row, codec, pending.lastOrNull()?.row) ?: return row
        val receipts = proof.compactCopy(value.historySegments.single()) ?: return row
        val id = row.id.value
        val lengths = db.rawQuery("SELECT length(CAST(blocks AS BLOB)),length(CAST(protocol AS BLOB))," +
            "length(CAST(history_segments AS BLOB)) FROM messages WHERE id=?", arrayOf(id), signal).use { c ->
            if (!c.moveToFirst()) return row
            List(3) { c.getLong(it) }
        }
        if (lengths.any { it !in 32768L..4194304L }) return value
        val columns = collectColumns(row, lengths, capture) ?: return value
        val cost = columns.sumOf { it.charge } + (value.protocolItems as SharedReceiptProtocol).charge + 16384
        if (pendingCost + cost <= 4 * 1024 * 1024 && pending.size < 48) {
            val lease = Dmr.cache(DmrArea.RECEIPT, cost.toLong()) ?: return value
            pending.add(Entry(value, receipts, columns, cost, lease))
            pendingCost += cost
        }
        return value
    }

    // One private result for this transaction. No partial list can enter pending.
    // Keep iteration outside nested inline maps, buffer loans and non-local returns.
    private fun collectColumns(row: Message, lengths: List<Long>, capture: Capture?): List<PackedSqlBytes>? {
        val saved = arrayOfNulls<PackedSqlBytes>(names.size)
        var captured = 0L
        var largestMissing = 0
        for (i in names.indices) {
            val size = lengths[i].toInt()
            val found = capture?.get(row.id, i, size)
            if (found == null) largestMissing = maxOf(largestMissing, size) else captured += size
            saved[i] = found
        }
        cancelled()
        if (largestMissing > 0 && android.os.Build.VERSION.SDK_INT >= 35 && signal == null &&
            lengths.sum() <= 6L * 1024 * 1024) {
            if (!fillNative(row, lengths, saved, largestMissing)) return null
        }
        val columns = ArrayList<PackedSqlBytes>(names.size)
        for (i in names.indices) {
            cancelled()
            val column = saved[i] ?: readColumn(row.id.value, names[i], lengths[i].toInt()) ?: return null
            columns.add(column)
        }
        cancelled()
        RuntimeDiagnostics.checkpointPressure?.historyWindow?.captured?.addAndGet(captured)
        return columns
    }

    // All lengths were bounded before entry. Check the native result even for
    // captured columns. Only missing bytes use the loan; never use its capacity.
    @android.annotation.TargetApi(35)
    private fun fillNative(row: Message, lengths: List<Long>, saved: Array<PackedSqlBytes?>, largest: Int): Boolean {
        return db.createRawStatement("SELECT CAST(blocks AS BLOB),CAST(protocol AS BLOB)," +
            "CAST(history_segments AS BLOB) FROM messages WHERE id=? AND conversation_id=?").use { query ->
            query.bindText(1, row.id.value); query.bindText(2, row.conversationId.value)
            check(query.step())
            buffer(largest, allowLarger = true) { raw ->
                for (i in names.indices) {
                    cancelled()
                    val size = lengths[i].toInt()
                    check(query.getColumnLength(i) == size)
                    if (saved[i] != null) continue
                    check(query.readColumnBlob(i, raw, 0, size, 0) == size)
                    saved[i] = codec.packPrefix(raw, size, 128 * 1024) ?: return@buffer false
                }
                true
            }
        }
    }

    private fun readColumn(id: String, name: String, size: Int): PackedSqlBytes? =
        buffer(size, allowLarger = true) { raw ->
            SQLiteText.withUtf8Bytes(db, "messages", name, "id", id, ::cancelled, signal) { source ->
                var off = 0
                while (off < size) {
                    val n = source.read(raw, off, size - off)
                    check(n > 0); off += n
                }
                check(source.read() == -1)
                codec.packPrefix(raw, size, 128 * 1024)
            }
        }

    fun publish() {
        if (pending.isEmpty()) return
        check(!db.inTransaction())
        if (Dmr.pressure() != 0) return close()
        synchronized(lock) {
            if (stores[db] !== generation) return close()
            val store = generation
            for (entry in pending) {
                store.remove(entry.row.id)
                while (store.rows.size >= 192 || store.size + entry.cost > 16 * 1024 * 1024) {
                    store.remove(store.rows.keys.first())
                }
                store.rows[entry.row.id] = entry
                store.size += entry.cost
            }
            pending.clear() // ownership transferred to store
            pendingCost = 0
        }
    }

    override fun close() {
        for (entry in pending) entry.lease.close()
        pending.clear()
        pendingCost = 0
    }

    private class Store {
        var writer: java.lang.ref.WeakReference<CommitMessageDecodeReuse>? = null
        val rows = LinkedHashMap<MessageId, Entry>()
        var size = 0
        fun remove(id: MessageId) {
            val old = rows.remove(id) ?: return
            size -= old.cost
            old.lease.close()
        }
    }
    companion object {
        // Only the immutable, single assistant tool produced by packed() has no
        // image/video or user supplement. The ownership pass needs its call,
        // not a copy of the result. Never return this view to a caller or writer.
        private fun structure(row: Message): Message {
            if (row.role != Message.ASSISTANT_ROLE || row.status != RunStatus.COMPLETED || row.error != null) return row
            val outer = row.blocks as? SharedReceiptProtocol.ToolList ?: return row
            val part = row.historySegments.singleOrNull() ?: return row
            val inner = part.blocks as? SharedReceiptProtocol.ToolList ?: return row
            if (part.role != Message.ASSISTANT_ROLE || part.messageId != row.id ||
                part.protocolItems !is SharedReceiptProtocol || row.protocolItems !is SharedReceiptProtocol ||
                outer.invocationOnly() !== inner.invocationOnly() || outer.bodyUnits != inner.bodyUnits ||
                inner.bodyUnits > 4 * 1024 * 1024 / 3 || inner.invocationOnly().invocation.arguments.length > 4096) return row
            val calls = listOf(inner.invocationOnly())
            return row.copy(blocks = calls, historySegments = listOf(part.copy(blocks = calls)))
        }

        internal fun validateReceipt(row: Message, receipts: ScreenHistoryReceiptReuse) {
            val view = structure(row)
            if (view !== row) {
                // Owner rechecks the three identities, time, role, tool IDs and
                // reasoning, even on a hit. One tool and two protocol items fit
                // the codec counts. Arguments and result fit at 3 bytes/unit;
                // provesSecond checks BOTH protocol sizes and the original pair.
                MessageHistory.validateOwner(view)
                if (receipts.provesSecond(row.historySegments.single())) return
            }
            MessageHistoryCodec.validate(row, receipts)
        }

        internal fun validateOwners(rows: List<Message>) {
            // Validate the entire order together, including claims from other
            // rows. Do not change any user row or any supplement comparison.
            var views: ArrayList<Message>? = null
            rows.forEachIndexed { index, row ->
                val view = structure(row)
                if (view !== row) {
                    val target = views ?: ArrayList(rows).also { views = it }
                    target[index] = view
                }
            }
            MessageHistory.validate(views ?: rows)
        }

        private const val COMPARE_RECEIPT = "SELECT EXISTS(SELECT 1 FROM messages WHERE id=? AND conversation_id=? " +
            "AND CAST(blocks AS BLOB)=? AND error IS NULL AND CAST(protocol AS BLOB)=? " +
            "AND CAST(history_segments AS BLOB)=?)"
        private val names = listOf("blocks", "protocol", "history_segments")
        private val lock = Any()
        private val stores = java.util.WeakHashMap<SQLiteDatabase, Store>()
        private const val BUFFER_LIMIT = 12 * 1024 * 1024
        private val combined = java.util.concurrent.Semaphore(BUFFER_LIMIT)
        private val scratch = ReceiptScratchPool(BUFFER_LIMIT)
        fun attach(db: SQLiteDatabase, writer: CommitMessageDecodeReuse) {
            synchronized(lock) {
                val store = stores.getOrPut(db) { Store() }
                if (store.writer?.get() !== writer) store.writer = java.lang.ref.WeakReference(writer)
            }
        }
        fun clear(db: SQLiteDatabase) {
            synchronized(lock) {
                val store = stores.remove(db)
                if (store != null) {
                    for (entry in store.rows.values) entry.lease.close()
                    store.rows.clear()
                    store.size = 0
                }
            }
            scratch.clear()
        }
        // Every ASCII code unit is its own UTF-8 byte, including embedded NUL.
        // A non-ASCII unit (even an unpaired surrogate) requires the full round trip.
        internal fun packBody(text: String, encoder: PackedSqlBytes.Encoder): PackedSqlBytes? {
            require(text.length in 524288..2097152)
            val size = Utf8Payload.byteCount(text, Long.MAX_VALUE).toInt()
            return buffer(size, allowLarger = true) { bytes ->
                if (size == text.length) {
                    for (i in text.indices) {
                        val c = text[i].code
                        if (c > 127) return@buffer null // e.g. unpaired surrogate
                        bytes[i] = c.toByte()
                    }
                } else {
                    // No replacement and no second full-length round-trip String.
                    val encoderUtf8 = Charsets.UTF_8.newEncoder()
                    val out = java.nio.ByteBuffer.wrap(bytes, 0, size)
                    if (!encoderUtf8.encode(java.nio.CharBuffer.wrap(text), out, true).isUnderflow ||
                        !encoderUtf8.flush(out).isUnderflow || out.position() != size) return@buffer null
                    val chars = CharArray(4096)
                    java.io.InputStreamReader(java.io.ByteArrayInputStream(bytes, 0, size),
                        Charsets.UTF_8.newDecoder()).use { input ->
                        var at = 0
                        while (true) {
                            val count = input.read(chars)
                            if (count < 0) break
                            if (count > text.length - at) return@buffer null
                            for (i in 0 until count) if (chars[i] != text[at++]) return@buffer null
                        }
                        if (at != text.length) return@buffer null
                    }
                }
                encoder.packPrefix(bytes, size, 128 * 1024)
            }
        }
        // Only the temporary byte array is shared. The returned immutable
        // String never aliases the buffer, which is wiped on every exit.
        internal fun restoreBody(packed: PackedSqlBytes, ascii: Boolean): String = buffer(packed.size, allowLarger = true) { bytes ->
            RuntimeDiagnostics.checkpointPressure?.historyWindow?.restored?.addAndGet(packed.size.toLong())
            packed.restorePrefix(bytes)
            heapSite(HeapSite.WORK_RECEIPT_STRING, packed.size) {
                String(bytes, 0, packed.size, if (ascii) Charsets.ISO_8859_1 else Charsets.UTF_8)
            }
        }
        // Only for the already round-tripped ASCII body and ASCII envelope.
        // Place the body flush against the tail. Each escape consumes one byte
        // of slack, so the destination never overtakes unread input. After the
        // final escape the entire remaining suffix is already in its final place.
        internal fun restoreAsciiOutput(packed: PackedSqlBytes, head: String, tail: String,
            escapes: ByteArray, length: Int): String = buffer(length, allowLarger = true) { bytes ->
            val base = length - tail.length - packed.size
            require(base >= head.length)
            packed.restoreAt(bytes, base)
            RuntimeDiagnostics.checkpointPressure?.historyWindow?.restored?.addAndGet(packed.size.toLong())
            for (i in head.indices) bytes[i] = head[i].code.toByte()
            var dest = head.length
            var source = base
            var gap = 0
            var shift = 0
            for (byte in escapes) {
                gap = gap or ((byte.toInt() and 127) shl shift)
                if (byte < 0) { shift += 7; continue }
                check(dest < source && gap in 0 until (length - tail.length - source))
                bytes.copyInto(bytes, dest, source, source + gap)
                source += gap
                dest += gap
                bytes[dest++] = '\\'.code.toByte()
                gap = 0
                shift = 0
            }
            check(shift == 0 && dest == source)
            for (i in tail.indices) bytes[length - tail.length + i] = tail[i].code.toByte()
            heapSite(HeapSite.WORK_RECEIPT_STRING, length) { String(bytes, 0, length, Charsets.ISO_8859_1) }
        }
        private fun <T> buffer(size: Int, allowLarger: Boolean = false, work: (ByteArray) -> T): T =
            scratch.use(size, allowLarger, RuntimeDiagnostics.checkpointPressure?.historyWindow, work)
    }
}
