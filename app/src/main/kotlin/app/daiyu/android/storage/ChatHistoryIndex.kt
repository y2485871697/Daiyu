package app.daiyu.android.storage

import android.database.sqlite.SQLiteDatabase
import android.util.JsonReader
import app.daiyu.android.domain.ConversationId
import app.daiyu.android.domain.Message
import app.daiyu.android.timeline.TimelineAnchor

/** Stable metadata for the lazy historical prefix; no message or presentation payload. */
class ChatHistoryIndex internal constructor(
    internal val conversation: ConversationId,
    internal val rows: List<Row>,
) {
    internal data class Row(val seq: Long, val id: String, val run: String, val role: String,
        val revision: Long, val segments: List<String>, val key: String) {
        fun matches(messageId: String?, segment: Int?, listKey: String?, conversation: ConversationId): Boolean {
            val ids = segments.ifEmpty { listOf(id) }
            val occurrences = mutableMapOf<String, Int>()
            return ids.any { source ->
                val ordinal = occurrences.getOrDefault(source, 0)
                occurrences[source] = ordinal + 1
                if (listKey != null) TimelineAnchor(conversation.value, run, source, ordinal).listKey == listKey
                else messageId == source && (segment == null || ordinal == segment)
            }
        }
    }

    internal fun prefixSize(before: Long?): Int {
        if (before == null) return 0
        val index = rows.binarySearchBy(before) { it.seq }
        return if (index >= 0) index else -index - 1
    }

    internal companion object {
        fun read(db: SQLiteDatabase, id: ConversationId): ChatHistoryIndex {
            // One WAL snapshot for identities and virtual user segments. Skip all segment bodies.
            db.beginTransactionNonExclusive()
            try {
                val physical = db.rawQuery("SELECT seq,id,run_id,role,coalesce(r.revision,0)," +
                    "length(CAST(history_segments AS BLOB))>2 FROM messages m LEFT JOIN chat_row_revision r " +
                    "ON r.message_id=m.id WHERE conversation_id=? ORDER BY seq", arrayOf(id.value)).use { cursor ->
                    buildList {
                        while (cursor.moveToNext()) {
                            checkActive()
                            val rowId = cursor.getString(1)
                            val run = cursor.getString(2)
                            val segments = if (cursor.getInt(5) == 0) emptyList() else readSegments(db, rowId)
                            add(Row(cursor.getLong(0), rowId, run, cursor.getString(3), cursor.getLong(4), segments,
                                TimelineAnchor(id.value, run, segments.firstOrNull() ?: rowId, 0).listKey))
                        }
                    }
                }
                val embeddedUsers = physical.asSequence().flatMap { row ->
                    row.segments.asSequence().filter { it != row.id }.map { row.run to it }
                }.toHashSet()
                val rows = physical.filterNot { it.role == Message.USER_ROLE && (it.run to it.id) in embeddedUsers }
                db.setTransactionSuccessful()
                return ChatHistoryIndex(id, rows)
            } finally { db.endTransaction() }
        }

        private fun readSegments(db: SQLiteDatabase, id: String): List<String> = try {
            SQLiteText.withReader(db, "messages", "history_segments", "id", id) { source ->
                val reader = JsonReader(source)
                reader.beginArray()
                buildList {
                    while (reader.hasNext()) {
                        checkActive()
                        var messageId: String? = null
                        reader.beginObject()
                        while (reader.hasNext()) {
                            if (reader.nextName() == "message_id") messageId = reader.nextString()
                            else reader.skipValue()
                        }
                        reader.endObject()
                        add(requireNotNull(messageId))
                    }
                    reader.endArray()
                }
            }.orEmpty()
        } catch (cancelled: java.util.concurrent.CancellationException) { throw cancelled }
        catch (cancelled: android.os.OperationCanceledException) { throw cancelled }
        catch (_: Exception) { emptyList() } // Corrupt payload must not hide other indexed owners.

        private fun checkActive() {
            if (Thread.currentThread().isInterrupted) throw java.util.concurrent.CancellationException()
        }
    }
}
