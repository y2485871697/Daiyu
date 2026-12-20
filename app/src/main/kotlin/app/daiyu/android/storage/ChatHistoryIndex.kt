package app.daiyu.android.storage

import android.database.sqlite.SQLiteDatabase
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.lang.ref.WeakReference
import app.daiyu.android.domain.ConversationId
import app.daiyu.android.domain.Message
import app.daiyu.android.timeline.TimelineAnchor

/** Stable metadata for the lazy historical prefix; no message or presentation payload. */
class ChatHistoryIndex internal constructor(
    internal val conversation: ConversationId,
    internal val rows: List<Row>,
    private val source: WeakReference<SQLiteDatabase>? = null,
) {
    internal data class Row(val seq: Long, val id: String, val run: String, val role: String,
        val revision: Long, val segments: List<String>, val key: String, val segmentBytes: Long = -1L,
        val mediaCandidate: Boolean = true) {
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

    internal fun belongsTo(db: SQLiteDatabase) = source?.get() === db

    internal fun prefixSize(before: Long?): Int {
        if (before == null) return 0
        val index = rows.binarySearchBy(before) { it.seq }
        return if (index >= 0) index else -index - 1
    }

    internal companion object {
        fun read(db: SQLiteDatabase, id: ConversationId, previous: ChatHistoryIndex? = null,
            stats: IndexReadStats? = null): ChatHistoryIndex {
            // Never promote uncommitted metadata or share across databases. ChatRowRevision
            // changes on every message mutation, including direct writes and re-insertion.
            val standalone = !db.inTransaction()
            val old = previous?.takeIf { standalone && it.conversation == id && it.source?.get() === db }?.rows
            var at = 0
            // One WAL snapshot for identities and virtual user segments. Skip all segment bodies.
            db.beginTransactionNonExclusive()
            try {
                // Casting TEXT to BLOB for length on *every* hot row can still
                // touch the large payload. Fetch the size only on a revision miss.
                val size = if (old == null) "length(CAST(history_segments AS BLOB))" else "-1"
                // False positives only cost a projection. Escaped JSON tags take the
                // conservative path. Never expose raw JSON, URLs or tool text to UI.
                val possibleMedia = listOf("blocks", "history_segments").joinToString(" OR ") {
                    "instr($it, '\"image\"') OR instr($it, '\"video\"') OR instr($it, char(92)||'u')"
                }
                val media = if (old == null) "($possibleMedia)" else "-1"
                val physical = db.rawQuery("SELECT seq,id,run_id,role,coalesce(r.revision,0),$size,$media " +
                    "FROM messages m LEFT JOIN chat_row_revision r " +
                    "ON r.message_id=m.id WHERE conversation_id=? ORDER BY seq", arrayOf(id.value)).use { cursor ->
                    buildList {
                        while (cursor.moveToNext()) {
                            checkActive()
                            val seq = cursor.getLong(0)
                            val rowId = cursor.getString(1)
                            val run = cursor.getString(2)
                            val role = cursor.getString(3)
                            val revision = cursor.getLong(4)
                            // Filtered embedded users may be absent from the previous index.
                            while (old != null && at < old.size && old[at].seq < seq) at++
                            val prior = old?.getOrNull(at)
                            if (prior != null && revision > 0 && prior.seq == seq && prior.id == rowId &&
                                prior.run == run && prior.role == role && prior.revision == revision &&
                                prior.segmentBytes >= 0 && (prior.segmentBytes > 2) == prior.segments.isNotEmpty()) {
                                if (stats != null) { stats.reused++; if (prior.segmentBytes > 2) stats.reusedBytes += prior.segmentBytes }
                                add(prior)
                            } else {
                                val (bytes, candidate) = if (old == null) cursor.getLong(5) to (cursor.getInt(6) != 0)
                                else db.rawQuery("SELECT length(CAST(history_segments AS BLOB)),($possibleMedia) " +
                                    "FROM messages WHERE seq=?", arrayOf(seq.toString())).use {
                                    check(it.moveToFirst()); it.getLong(0) to (it.getInt(1) != 0)
                                }
                                if (stats != null && bytes > 2) stats.scannedBytes += bytes
                                val segments = if (bytes <= 2) emptyList() else readSegments(db, rowId)
                                add(Row(seq, rowId, run, role, revision, segments,
                                    TimelineAnchor(id.value, run, segments.firstOrNull() ?: rowId, 0).listKey, bytes, candidate))
                            }
                        }
                    }
                }
                val embeddedUsers = physical.asSequence().flatMap { row ->
                    row.segments.asSequence().filter { it != row.id }.map { row.run to it }
                }.toHashSet()
                val rows = physical.filterNot { it.role == Message.USER_ROLE && (it.run to it.id) in embeddedUsers }
                db.setTransactionSuccessful()
                return ChatHistoryIndex(id, rows, if (standalone) WeakReference(db) else null)
            } finally { db.endTransaction() }
        }

        private fun readSegments(db: SQLiteDatabase, id: String): List<String> = try {
            SQLiteText.withReader(db, "messages", "history_segments", "id", id) { source ->
                // android.util.JsonReader.skipValue can still grow a StringBuilder for
                // escaped strings. Gson skips quoted bodies in the reader buffer. Only
                // direct segment IDs and property names are materialized by this scan.
                val reader = JsonReader(source).apply { strictness = Strictness.STRICT }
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
                    require(reader.peek() == JsonToken.END_DOCUMENT)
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

/** Per-read counters only. No chat identifiers, message bodies or previous snapshots. */
internal class IndexReadStats {
    var reused = 0
    var scannedBytes = 0L
    var reusedBytes = 0L
}
