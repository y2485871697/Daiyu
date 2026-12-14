package app.daiyu.android.storage

import android.database.sqlite.SQLiteDatabase

/** Only file compaction is deferred. No deleted content, owner IDs or pending DELETEs are queued. */
internal object ConversationSpaceReclaim {
    private const val MIN_BYTES = 16L * 1024 * 1024
    private const val STEP_PAGES = 256L
    private const val FULL = 1L
    private const val INCREMENTAL = 2L

    private fun SQLiteDatabase.pragma(name: String): Long =
        rawQuery("PRAGMA main.$name", null).use { if (it.moveToFirst()) it.getLong(0) else -1L }

    /** Run on the writer after all deletion checks. FULL would move the live tail at COMMIT.
     * FULL and INCREMENTAL share a page layout; never rebuild a NONE database. The marker and
     * the mode change commit together, so a restart can resume without claiming other DB modes. */
    fun deferLargeTrim(db: SQLiteDatabase) {
        check(db.inTransaction())
        val free = db.pragma("freelist_count")
        if (free <= 0 || free * db.pragma("page_size") < MIN_BYTES || db.pragma("auto_vacuum") != FULL) return
        db.execSQL("PRAGMA main.auto_vacuum=INCREMENTAL")
        if (db.pragma("auto_vacuum") == INCREMENTAL) {
            db.execSQL("CREATE TABLE IF NOT EXISTS pending_conversation_trim(restore_full INTEGER PRIMARY KEY)")
            db.execSQL("INSERT OR IGNORE INTO pending_conversation_trim VALUES(1)")
        }
    }

    /** One bounded writer turn. Recheck space after acquiring the writer: new messages may
     * already have reused it. Never restore FULL while a large tail remains. */
    fun step(db: SQLiteDatabase): Boolean {
        check(!db.inTransaction())
        db.beginTransactionNonExclusive()
        try {
            if (db.pragma("auto_vacuum") != INCREMENTAL || !db.rawQuery(
                    "SELECT 1 FROM sqlite_master WHERE type='table' AND name='pending_conversation_trim'", null
                ).use { it.moveToFirst() } || !db.rawQuery(
                    "SELECT 1 FROM pending_conversation_trim WHERE restore_full=1", null
                ).use { it.moveToFirst() }) return false
            val before = db.pragma("freelist_count")
            if (before > 0) {
                // SQLite returns one result per step. Consume the entire bounded result.
                db.rawQuery("PRAGMA main.incremental_vacuum($STEP_PAGES)", null).use { it.count }
            }
            val remaining = db.pragma("freelist_count")
            if (remaining == 0L) {
                db.execSQL("PRAGMA main.auto_vacuum=FULL")
                check(db.pragma("auto_vacuum") == FULL)
                db.delete("pending_conversation_trim", "restore_full=1", null)
            }
            db.setTransactionSuccessful()
            return remaining > 0 && remaining < before
        } finally { db.endTransaction() }
    }
}
