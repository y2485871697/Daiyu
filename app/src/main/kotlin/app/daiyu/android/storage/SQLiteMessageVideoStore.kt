package app.daiyu.android.storage

import android.database.sqlite.SQLiteDatabase

internal object SQLiteMessageVideoStore {
    fun hasVideos(db: SQLiteDatabase, conversationId: String?): Boolean = db.rawQuery(
        "SELECT 1 FROM messages WHERE (instr(blocks, '\"type\":\"video\"') > 0 OR " +
            "instr(history_segments, '\"type\":\"video\"') > 0)" +
            (if (conversationId == null) "" else " AND conversation_id=?") + " LIMIT 1",
        conversationId?.let { arrayOf(it) }).use { it.moveToFirst() }

    fun legacyRows(db: SQLiteDatabase): Map<String, String> {
        if (!db.rawQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name='message_video_inputs'", null)
                .use { it.moveToFirst() }) return emptyMap()
        return db.rawQuery("SELECT message_id FROM message_video_inputs", null).use { cursor ->
            buildMap {
                while (cursor.moveToNext()) {
                    val id = cursor.getString(0)
                    put(id, checkNotNull(SQLiteText.read(db, "message_video_inputs", "payload", "message_id", id,
                        MessageVideoInputCodec.MAX_UTF8_BYTES.toLong())))
                }
            }
        }
    }
}
