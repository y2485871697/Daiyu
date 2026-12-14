package app.daiyu.android.storage

import android.database.sqlite.SQLiteDatabase
import android.os.CancellationSignal
import app.daiyu.android.domain.*
import org.json.JSONArray
import org.json.JSONException

/** Disposable, local projection of one physical row. Expand supplements only at query time.
 * Keep empty segments, text item identities and boundaries, never tool or protocol data. */
internal object SearchTextIndex {
    private const val MAX_CHARS = 128 * 1024
    fun install(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS search_text_v1(message_id TEXT PRIMARY KEY REFERENCES messages(id) ON DELETE CASCADE,payload TEXT NOT NULL)")
        db.execSQL("CREATE TRIGGER IF NOT EXISTS search_text_update BEFORE UPDATE ON messages BEGIN DELETE FROM search_text_v1 WHERE message_id=OLD.id OR message_id=NEW.id; END")
        db.execSQL("CREATE TRIGGER IF NOT EXISTS search_text_insert AFTER INSERT ON messages BEGIN DELETE FROM search_text_v1 WHERE message_id=NEW.id; END")
        db.execSQL("CREATE TRIGGER IF NOT EXISTS search_text_delete BEFORE DELETE ON messages BEGIN DELETE FROM search_text_v1 WHERE message_id=OLD.id; END")
    }

    data class Parts(val blocks: List<MessageBlock.Text>, val history: List<MessageHistorySegment>) {
        fun encode(): String? {
            var budget = MAX_CHARS
            fun texts(items: List<MessageBlock>): JSONArray? {
                val encoded = JSONArray()
                for (item in items) if (item is MessageBlock.Text) {
                    budget -= 8 + item.itemId.length + item.text.length
                    if (budget < 0) return null
                    encoded.put(JSONArray().put(item.itemId).put(item.text))
                }
                return encoded
            }
            val segments = JSONArray()
            for (s in history) {
                budget -= 12 + s.messageId.value.length + s.role.length
                if (budget < 0) return null
                segments.put(JSONArray().put(s.messageId.value).put(s.role).put(texts(s.blocks) ?: return null))
            }
            return JSONArray().put(texts(blocks) ?: return null).put(segments).toString().takeIf { it.length <= MAX_CHARS }
        }
    }

    fun read(db: SQLiteDatabase, id: String, signal: CancellationSignal): Parts? {
        val payload = db.rawQuery("SELECT payload FROM search_text_v1 WHERE message_id=?", arrayOf(id), signal)
            .use { if (it.moveToFirst()) it.getString(0) else null } ?: return null
        return try {
            fun texts(items: JSONArray) = List(items.length()) { i ->
                val item = items.getJSONArray(i)
                MessageBlock.Text(item.getString(0), item.getString(1))
            }
            val pair = JSONArray(payload)
            val history = pair.getJSONArray(1)
            Parts(texts(pair.getJSONArray(0)), List(history.length()) { i ->
                val s = history.getJSONArray(i)
                MessageHistorySegment(MessageId(s.getString(0)), s.getString(1), texts(s.getJSONArray(2)))
            })
        } catch (_: JSONException) { null }
    }

    /** Bounded read-through buffer. Never upgrade a read transaction. A write racing the
     * snapshot changes chat_row_revision even on delete/reinsert with the same id. */
    class Batch {
        private class Entry(val id: String, val revision: Long, val payload: String)
        private val entries = ArrayList<Entry>()
        private var remaining = 1024 * 1024
        fun add(id: String, revision: Long, parts: Parts) {
            if (entries.size >= 512 || remaining <= 0) return
            val payload = parts.encode() ?: return
            remaining -= payload.length
            entries.add(Entry(id, revision, payload))
        }
        fun save(database: ConversationDatabase, signal: CancellationSignal) {
            if (entries.isEmpty()) return
            val db = database.writableDatabase
            if (db.inTransaction()) return
            db.beginTransactionNonExclusive()
            try {
                for (entry in entries) {
                    signal.throwIfCanceled()
                    db.execSQL("INSERT OR REPLACE INTO search_text_v1(message_id,payload) " +
                        "SELECT m.id,? FROM messages m LEFT JOIN chat_row_revision r ON r.message_id=m.id " +
                        "WHERE m.id=? AND coalesce(r.revision,0)=?", arrayOf<Any>(entry.payload, entry.id, entry.revision))
                }
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
        }
    }
}
