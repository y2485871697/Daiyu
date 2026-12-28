package app.daiyu.android.storage

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import app.daiyu.android.domain.Message

/** Disposable sidebar projection; direct SQL/import writers invalidate it too. */
internal object ConversationOutputTimes {
    fun install(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS conversation_output_times(conversation_id TEXT PRIMARY KEY NOT NULL REFERENCES conversations(id) ON DELETE CASCADE,created_at INTEGER)")
        db.execSQL("CREATE TRIGGER IF NOT EXISTS conversation_output_insert AFTER INSERT ON messages BEGIN DELETE FROM conversation_output_times WHERE conversation_id=NEW.conversation_id; END")
        db.execSQL("CREATE TRIGGER IF NOT EXISTS conversation_output_update AFTER UPDATE ON messages BEGIN DELETE FROM conversation_output_times WHERE conversation_id=OLD.conversation_id OR conversation_id=NEW.conversation_id; END")
        db.execSQL("CREATE TRIGGER IF NOT EXISTS conversation_output_delete AFTER DELETE ON messages BEGIN DELETE FROM conversation_output_times WHERE conversation_id=OLD.conversation_id; END")
    }

    // The last output can be an embedded user in a large assistant row. Pin all
    // contributing rows (including older pages) together. A version for just the
    // last physical row would miss edits to an earlier supplement or a deletion.
    fun forPane(database: ConversationDatabase): Map<String, Long?> {
        val db = database.readableDatabase
        val tx = app.daiyu.android.context.DatabaseTransactions { db }
        if (android.os.Build.VERSION.SDK_INT < 35 || db.inTransaction() || !db.isWriteAheadLoggingEnabled)
            return tx.run { read(it, null) }
        val missing = linkedMapOf<String, Long?>()
        val (revision, times) = tx.displaySnapshot { snapshot ->
            RetainedDisplayWindow.revision(snapshot) to read(snapshot, missing)
        }
        // A write is optional. Never promote a read transaction or queue a
        // speculative fill behind an in-flight checkpoint. Hits need no writer.
        if (missing.isNotEmpty() && !database.checkpointWrites.busy) {
            tx.run { writer -> publish(writer, revision, missing) }
        }
        return times
    }

    internal fun publish(db: SQLiteDatabase, revision: Long, missing: Map<String, Long?>) {
        if (RetainedDisplayWindow.revision(db) != revision) return
        db.compileStatement("INSERT OR IGNORE INTO conversation_output_times(conversation_id,created_at) " +
            "SELECT id,? FROM conversations WHERE id=?").use { insert ->
            for ((id, time) in missing) {
                if (time == null) insert.bindNull(1) else insert.bindLong(1, time)
                insert.bindString(2, id)
                insert.executeInsert()
            }
        }
    }

    private fun read(db: SQLiteDatabase, missing: MutableMap<String, Long?>?): Map<String, Long?> {
        app.daiyu.android.storage.RecentReadTiming.tag(app.daiyu.android.storage.RecentReadTiming.Source.OUTPUT_TIMES)
        check(db.inTransaction())
        val cached = db.rawQuery("SELECT c.id,t.conversation_id,t.created_at FROM conversations c " +
            "LEFT JOIN conversation_output_times t ON t.conversation_id=c.id WHERE c.id NOT GLOB 'voice-call-*'", null).use { rows ->
            buildList { while (rows.moveToNext()) add(Triple(rows.getString(0), !rows.isNull(1),
                if (rows.isNull(2)) null else rows.getLong(2))) }
        }
        return buildMap {
            for ((id, hit, value) in cached) {
                val time = if (hit) value else tailTime(db, id).also { time ->
                    if (missing != null) missing[id] = time
                    else db.insertOrThrow("conversation_output_times", null, ContentValues().apply {
                        put("conversation_id", id); put("created_at", time)
                    })
                }
                put(id, time)
            }
        }
    }

    private data class Tail(val seq: Long, val id: String, val run: String, val role: String,
        val status: String, val time: Long?, val hasHistory: Boolean)

    // A CursorWindow can otherwise evaluate history_segments for the entire conversation
    // before moveToFirst. Start with a reply/question pair. Seek (don't OFFSET) only
    // when running rows or absorbed supplements have hidden this entire page.
    private const val TAIL_SQL = "SELECT seq,id,run_id,role,status,created_at," +
        "length(history_segments)>2 AND substr(history_segments,1,1)='[' FROM messages WHERE conversation_id=?"
    private const val FIRST_PAGE = "$TAIL_SQL ORDER BY seq DESC LIMIT 2"
    private const val OLDER_PAGE = "$TAIL_SQL AND seq<? ORDER BY seq DESC LIMIT 16"

    private fun segmentTime(db: SQLiteDatabase, conversation: String, run: String, id: String): Long? =
        db.rawQuery("SELECT created_at FROM messages WHERE conversation_id=? AND run_id=? AND id=? ORDER BY seq DESC LIMIT 1",
            arrayOf(conversation, run, id)).use { row ->
            if (row.moveToFirst() && !row.isNull(0)) row.getLong(0) else null
        }

    private data class Segment(val id: String, val role: String, val time: Long?)
    private data class HistoryTail(val users: Set<String>, val last: Segment?, val lastUser: Segment?)

    private fun tailTime(db: SQLiteDatabase, conversation: String): Long? {
        val histories = mutableMapOf<String, HistoryTail>()
        fun history(owner: Tail): HistoryTail = histories.getOrPut(owner.id) { readHistory(db, owner) }
        val coveredByRun = mutableMapOf<String, Set<String>>()
        fun coveredUsers(run: String): Set<String> = coveredByRun.getOrPut(run) {
            db.rawQuery("SELECT seq,id,run_id,role,status,created_at,1 FROM messages WHERE conversation_id=? " +
                "AND run_id=? AND role='assistant' AND length(history_segments)>2 AND substr(history_segments,1,1)='['",
                arrayOf(conversation, run)).use { owners -> buildSet {
                while (owners.moveToNext()) addAll(history(tail(owners)).users)
            } }
        }
        var before: Long? = null
        while (true) {
            val bound = before
            val page = if (bound == null) db.rawQuery(FIRST_PAGE, arrayOf(conversation))
                else db.rawQuery(OLDER_PAGE, arrayOf(conversation, bound.toString()))
            page.use { rows ->
                if (!rows.moveToFirst()) return null
                do {
                    val row = tail(rows)
                    before = row.seq
                    if (row.role == Message.USER_ROLE && row.id in coveredUsers(row.run)) continue
                    if (row.hasHistory) {
                        val projected = history(row)
                        val last = if (row.status == "RUNNING") projected.lastUser else projected.last
                        if (last != null) return last.time ?: segmentTime(db, conversation, row.run, last.id)
                    }
                    // A visible row with an unknown timestamp still terminates the search.
                    if (row.status != "RUNNING") return row.time
                } while (rows.moveToNext())
            }
        }
    }

    private fun tail(row: android.database.Cursor) = Tail(row.getLong(0), row.getString(1), row.getString(2),
        row.getString(3), row.getString(4), if (row.isNull(5)) null else row.getLong(5), row.getInt(6) != 0)

    private fun readHistory(db: SQLiteDatabase, owner: Tail): HistoryTail {
        val probe = app.daiyu.android.diagnostics.RuntimeDiagnostics.checkpointPressure?.visitProbe
        val work = app.daiyu.android.diagnostics.CheckpointPressure.VisitProbe.Work.OUTPUT_TIME
        probe?.work(work, 1)
        try {
            return checkNotNull(SQLiteText.withReader(db, "messages", "history_segments", "id", owner.id, ::parseHistory))
        } finally { probe?.work(work, -1) }
    }

    // Closing several runs invalidates multiple sidebar tails at once. Scan
    // metadata only, without accumulating skipped tool outputs or protocols.
    private fun parseHistory(source: java.io.Reader): HistoryTail {
        val users = mutableSetOf<String>()
        var last: Segment? = null
        var lastUser: Segment? = null
        JsonReader(source).apply { strictness = Strictness.STRICT }.use { reader ->
            reader.beginArray()
            while (reader.hasNext()) {
                var id: String? = null
                var role: String? = null
                var time: Long? = null
                reader.beginObject()
                while (reader.hasNext()) when (reader.nextName()) {
                    "message_id" -> id = reader.nextString()
                    "role" -> role = reader.nextString()
                    MessageTimeCodec.FIELD -> if (reader.peek() == JsonToken.NULL) reader.nextNull() else time = reader.nextLong()
                    else -> reader.skipValue()
                }
                reader.endObject()
                last = Segment(checkNotNull(id), checkNotNull(role), time)
                if (role == Message.USER_ROLE) { users += checkNotNull(id); lastUser = last }
            }
            reader.endArray()
            require(reader.peek() == JsonToken.END_DOCUMENT)
        }
        return HistoryTail(users, last, lastUser)
    }
}
