package app.daiyu.android.context

import android.database.sqlite.SQLiteCursor
import android.database.sqlite.SQLiteDatabase
import android.os.CancellationSignal
import app.daiyu.android.domain.*
import app.daiyu.android.storage.MessageHistoryCodec
import app.daiyu.android.storage.PackedSqlBytes
import app.daiyu.android.storage.SQLiteText
import app.daiyu.android.storage.ScreenHistoryReceiptReuse

/** Only pure, already-validated, single-tool receipts. No media handles, videos,
 * commands or runtime checkpoints. Every reuse proves all three independent SQL
 * columns from this transaction. No database access under the cache monitor. */
internal class HistoryReceiptEvidence(private val db: SQLiteDatabase, private val signal: CancellationSignal?) {
    private class Entry(val row: Message, val proofs: ScreenHistoryReceiptReuse,
        val columns: List<PackedSqlBytes>, val cost: Int)
    private val pending = ArrayList<Entry>()
    private var pendingCost = 0
    private val codec by lazy(LazyThreadSafetyMode.NONE) { PackedSqlBytes.Encoder() }
    private fun cancelled() {
        signal?.throwIfCanceled()
        if (Thread.currentThread().isInterrupted) throw java.util.concurrent.CancellationException()
    }
    fun reuse(owner: ConversationId, id: MessageId, run: RunId, role: String, status: RunStatus, time: Long?): Message? {
        if (role != Message.ASSISTANT_ROLE || status != RunStatus.COMPLETED || !db.inTransaction()) return null
        val entry = synchronized(lock) { stores[db]?.rows?.get(id) } ?: return null
        val row = entry.row
        if (row.id != id || row.conversationId != owner || row.runId != run || row.role != role ||
            row.status != status || row.createdAt != time) return null
        for ((i, bytes) in entry.columns.withIndex()) {
            cancelled()
            val same = buffer(bytes.size) { raw ->
                bytes.restore(raw)
                val sql = "SELECT error IS NULL AND CAST(${names[i]} AS BLOB)=? FROM messages WHERE id=? AND conversation_id=?"
                db.rawQueryWithFactory({ _, driver, table, q ->
                    q.bindBlob(1, raw); q.bindString(2, id.value); q.bindString(3, owner.value)
                    SQLiteCursor(driver, table, q)
                }, sql, null, "messages", signal).use { it.moveToFirst() && it.getInt(0) == 1 }
            }
            if (!same) return null
        }
        cancelled()
        // Receipt reuse is a local mutable memo. Do not share counters across readers.
        val receipts = entry.proofs.compactCopy(row.historySegments.single()) ?: return null
        MessageHistoryCodec.validate(row, receipts)
        cancelled()
        return row
    }

    fun retain(row: Message, proof: ScreenHistoryReceiptReuse): Message {
        if (row.status != RunStatus.COMPLETED || row.error != null || !db.inTransaction()) return row
        if (pendingCost >= 4 * 1024 * 1024 || pending.size >= 48) return row
        val protocol = row.protocolItems as? SharedReceiptProtocol ?: return row
        val value = protocol.packed(row, codec) ?: return row
        val receipts = proof.compactCopy(value.historySegments.single()) ?: return row
        val id = row.id.value
        val lengths = db.rawQuery("SELECT length(CAST(blocks AS BLOB)),length(CAST(protocol AS BLOB))," +
            "length(CAST(history_segments AS BLOB)) FROM messages WHERE id=?", arrayOf(id), signal).use { c ->
            if (!c.moveToFirst()) return row
            List(3) { c.getLong(it) }
        }
        if (lengths.any { it !in 32768L..4194304L }) return value
        val columns = names.mapIndexed { i, name ->
            cancelled()
            val size = lengths[i].toInt()
            buffer(size) { raw ->
                SQLiteText.withUtf8Bytes(db, "messages", name, "id", id, ::cancelled, signal) { source ->
                    var off = 0
                    while (off < size) {
                        val n = source.read(raw, off, size - off)
                        check(n > 0); off += n
                    }
                    check(source.read() == -1)
                    codec.pack(raw, 128 * 1024)
                }
            } ?: return value
        }
        val cost = columns.sumOf { it.charge } + (value.protocolItems as SharedReceiptProtocol).charge + 16384
        if (pendingCost + cost <= 4 * 1024 * 1024 && pending.size < 48) {
            pending.add(Entry(value, receipts, columns, cost))
            pendingCost += cost
        }
        return value
    }
    fun publish() {
        if (pending.isEmpty()) return
        check(!db.inTransaction())
        synchronized(lock) {
            for (entry in pending) {
                val row = entry.row
                val cost = entry.cost
                val store = stores.getOrPut(db) { Store() }
                store.rows.remove(row.id)?.let { store.size -= it.cost }
                while (store.rows.size >= 192 || store.size + cost > 16 * 1024 * 1024) {
                    store.size -= checkNotNull(store.rows.remove(store.rows.keys.first())).cost
                }
                store.rows[row.id] = entry
                store.size += cost
            }
        }
    }
    private class Store {
        val rows = LinkedHashMap<MessageId, Entry>()
        var size = 0
    }
    companion object {
        private val names = listOf("blocks", "protocol", "history_segments")
        private val lock = Any()
        private val stores = java.util.WeakHashMap<SQLiteDatabase, Store>()
        private val scratch = ArrayList<ByteArray>()
        fun clear(db: SQLiteDatabase) { synchronized(lock) { stores.remove(db); scratch.clear() } }
        private inline fun <T> buffer(size: Int, work: (ByteArray) -> T): T {
            val raw = synchronized(lock) {
                val i = scratch.indexOfLast { it.size == size }
                if (i < 0) null else scratch.removeAt(i)
            } ?: ByteArray(size)
            try { return work(raw) } finally {
                raw.fill(0)
                synchronized(lock) {
                    while (scratch.isNotEmpty() && scratch.sumOf { it.size } + size > 12 * 1024 * 1024) scratch.removeAt(0)
                    if (scratch.size < 24) scratch.add(raw)
                }
            }
        }
    }
}
