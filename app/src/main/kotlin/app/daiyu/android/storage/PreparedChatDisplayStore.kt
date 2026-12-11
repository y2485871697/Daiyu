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

    fun read(db: SQLiteDatabase, row: ChatHistoryIndex.Row, variant: String): String? {
        val match = db.rawQuery("SELECT 1 FROM $TABLE WHERE message_id=? AND revision=? AND variant=?",
            arrayOf(row.id, row.revision.toString(), variant)).use { it.moveToFirst() }
        return if (match) SQLiteText.read(db, TABLE, "payload", "message_id", row.id, MAX_CHARS.toLong() * 4) else null
    }

    fun save(db: SQLiteDatabase, index: ChatHistoryIndex, row: ChatHistoryIndex.Row, variant: String, payload: String) {
        if (payload.length > MAX_CHARS) return
        db.insertWithOnConflict(TABLE, null, ContentValues().apply {
            put("message_id", row.id); put("conversation_id", index.conversation.value); put("revision", row.revision)
            put("variant", variant); put("payload", payload)
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }
}
