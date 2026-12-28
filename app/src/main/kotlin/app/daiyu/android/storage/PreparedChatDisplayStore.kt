package app.daiyu.android.storage

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase

/** Derived display data only. Original messages and tool/media sources are never modified. */
internal object PreparedChatDisplayStore {
    private const val TABLE = "prepared_chat_display"
    private const val MAX_CHARS = 2 * 1024 * 1024

    fun install(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS $TABLE(message_id TEXT PRIMARY KEY NOT NULL REFERENCES messages(id) ON DELETE CASCADE,conversation_id TEXT NOT NULL,revision INTEGER NOT NULL,variant TEXT NOT NULL,payload TEXT NOT NULL)")
        db.execSQL("CREATE INDEX IF NOT EXISTS prepared_chat_display_owner ON $TABLE(conversation_id)")
        val sources = listOf("messages" to "id", "runtime_checkpoints" to "message_id",
            "checkpoint_display_header" to "message_id", "checkpoint_display_tools" to "message_id",
            "child_tasks" to "parent_message_id", "chat_timeline_events" to "conversation_id")
        for ((source, key) in sources) for (event in listOf("INSERT", "UPDATE", "DELETE")) {
            val column = if (source == "chat_timeline_events") "conversation_id" else "message_id"
            val owners = when (event) { "INSERT" -> "NEW.$key"; "DELETE" -> "OLD.$key"; else -> "OLD.$key,NEW.$key" }
            db.execSQL("CREATE TRIGGER IF NOT EXISTS prepared_display_${source}_$event AFTER $event ON $source BEGIN DELETE FROM $TABLE WHERE $column IN ($owners); END")
        }
    }

    // A reply identity is independent of the message body. Invalidate both
    // display layers even on a direct import or a change between two reads.
    fun installIdentityInvalidation(db: SQLiteDatabase) {
        for (event in listOf("INSERT", "UPDATE", "DELETE")) {
            val owners = when (event) {
                "INSERT" -> "NEW.message_id"
                "DELETE" -> "OLD.message_id"
                else -> "OLD.message_id,NEW.message_id"
            }
            db.execSQL("CREATE TRIGGER IF NOT EXISTS prepared_display_identity_$event AFTER $event ON assistant_reply_identities " +
                "BEGIN DELETE FROM $TABLE WHERE message_id IN ($owners); " +
                "UPDATE retained_display_revision SET revision=revision+1 WHERE id=1; END")
        }
    }

    // A single row and a single SQLite snapshot. No partial payload or second
    // cursor window: oversized records keep the existing chunked transaction.
    private const val INLINE = 256 * 1024
    private const val OWNER = "message_id=? AND conversation_id=? AND revision=? AND variant=?"

    fun smallRecord(db: SQLiteDatabase, index: ChatHistoryIndex, row: ChatHistoryIndex.Row, variant: String): ByteArray? =
        db.rawQuery("SELECT CAST(payload AS BLOB) FROM $TABLE WHERE $OWNER " +
            "AND length(CAST(payload AS BLOB)) BETWEEN 1 AND $INLINE",
            arrayOf(row.id, index.conversation.value, row.revision.toString(), variant)).use {
            if (it.moveToFirst()) it.getBlob(0) else null
        }

    fun matches(db: SQLiteDatabase, index: ChatHistoryIndex, row: ChatHistoryIndex.Row, variant: String,
        bytes: ByteArray, size: Int): Boolean {
        require(size in 1..INLINE && size <= bytes.size && bytes.size <= INLINE)
        // BLOB equality includes byte length, NUL and trailing spaces. Ignore only
        // unused scratch capacity, never a suffix of the stored value.
        val value = if (size == bytes.size) "?" else "substr(?,1,?)"
        return db.compileStatement("SELECT EXISTS(SELECT 1 FROM $TABLE WHERE $OWNER " +
            "AND CAST(payload AS BLOB)=$value)").use {
            it.bindString(1, row.id); it.bindString(2, index.conversation.value)
            it.bindLong(3, row.revision); it.bindString(4, variant); it.bindBlob(5, bytes)
            if (size != bytes.size) it.bindLong(6, size.toLong())
            it.simpleQueryForLong() == 1L
        }
    }

    private fun present(db: SQLiteDatabase, row: ChatHistoryIndex.Row, variant: String): Boolean =
        db.rawQuery("SELECT 1 FROM $TABLE WHERE message_id=? AND revision=? AND variant=?",
            arrayOf(row.id, row.revision.toString(), variant)).use { it.moveToFirst() }

    // Used by the raw payload size probe outside a transaction, not the chat reader.
    fun read(db: SQLiteDatabase, row: ChatHistoryIndex.Row, variant: String): String? =
        if (present(db, row, variant)) SQLiteText.read(db, TABLE, "payload", "message_id", row.id, MAX_CHARS.toLong() * 4) else null

    fun <T> read(db: SQLiteDatabase, index: ChatHistoryIndex, row: ChatHistoryIndex.Row, variant: String, decode: (java.io.Reader) -> T): T? {
        check(db.inTransaction())
        if (!db.rawQuery("SELECT 1 FROM $TABLE WHERE $OWNER",
                arrayOf(row.id, index.conversation.value, row.revision.toString(), variant)).use { it.moveToFirst() }) return null
        return SQLiteText.readStream(db, TABLE, "payload", "message_id", row.id, witnessLimit = 0,
            maxBytes = MAX_CHARS.toLong() * 4, read = decode)?.value
    }

    fun save(db: SQLiteDatabase, index: ChatHistoryIndex, row: ChatHistoryIndex.Row, variant: String, payload: String) {
        if (payload.length > MAX_CHARS) return
        db.insertWithOnConflict(TABLE, null, ContentValues().apply {
            put("message_id", row.id); put("conversation_id", index.conversation.value); put("revision", row.revision)
            put("variant", variant); put("payload", payload)
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }
}
