package app.daiyu.android.integration.tools

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import app.daiyu.android.domain.tools.LedgerEntry
import app.daiyu.android.domain.tools.LedgerState
import app.daiyu.android.domain.tools.ToolLedgerStore
import java.io.Closeable

/** App-private, transactional ledger. Multiple instances/processes share SQLite's write serialization.
 * UNKNOWN rows deliberately survive reopen; no recovery routine automatically retries or deletes them. */
class SQLiteToolLedgerStore(
    private val helper: SQLiteOpenHelper,
    private val closeHelper: Boolean = false
) : ToolLedgerStore, Closeable {
    /** Shared app helper stays owned by the host. The context constructor owns its standalone helper. */
    constructor(context: Context, databaseName: String = "integration-tools.db") : this(standaloneHelper(context, databaseName), true)

    @Synchronized override fun <T> transaction(block: (MutableList<LedgerEntry>) -> T): T =
        transact(null, emptyList(), emptyList(), block)

    @Synchronized override fun <T> transaction(sessionId: String, callIds: List<String>, effectKeys: List<String>,
        block: (MutableList<LedgerEntry>) -> T): T = transact(sessionId, callIds, effectKeys, block)

    private fun <T> transact(sessionId: String?, callIds: List<String>, effectKeys: List<String>,
        block: (MutableList<LedgerEntry>) -> T): T {
        val db = helper.writableDatabase
        check(!db.inTransaction()) { "ledger_requires_top_level_transaction" }
        db.beginTransaction()
        try {
            createSchema(db)
            val loaded = sortedMapOf<Long, LedgerEntry>()
            fun read(selection: String?, arguments: Array<String>?) {
                db.rawQuery("SELECT rowid AS ledger_rowid,* FROM tool_ledger" +
                    (selection?.let { " WHERE $it" } ?: "") + " ORDER BY rowid ASC", arguments).use { cursor ->
                    fun text(name: String) = cursor.getString(cursor.getColumnIndexOrThrow(name))
                    while (cursor.moveToNext()) {
                        val effectIndex = cursor.getColumnIndexOrThrow("effect_key")
                        val errorFlag = cursor.getInt(cursor.getColumnIndexOrThrow("is_error"))
                        check(errorFlag == 0 || errorFlag == 1) { "invalid_ledger" }
                        loaded[cursor.getLong(cursor.getColumnIndexOrThrow("ledger_rowid"))] = LedgerEntry(
                            text("session_id"), text("call_id"), text("task_id"), text("request_key"),
                            if (cursor.isNull(effectIndex)) null else cursor.getString(effectIndex),
                            text("owner"), LedgerState.valueOf(text("state")), text("payload"),
                            errorFlag == 1, text("code"), cursor.getInt(cursor.getColumnIndexOrThrow("repeatable")) == 1)
                    }
                }
            }
            if (sessionId == null) read(null, null)
            else {
                // Stay below older SQLite bind limits, retaining cross-session UNKNOWN protection.
                callIds.distinct().chunked(400).forEach { ids ->
                    read("session_id=? AND call_id IN (${ids.joinToString(",") { "?" }})", (listOf(sessionId) + ids).toTypedArray())
                }
                effectKeys.distinct().chunked(400).forEach { keys ->
                    read("effect_key IN (${keys.joinToString(",") { "?" }})", keys.toTypedArray())
                }
            }
            val entries = loaded.values.toMutableList()
            check(entries.all { it.sessionId.isNotBlank() && it.callId.isNotBlank() && it.taskId.isNotBlank() && it.owner.isNotBlank() }) { "invalid_ledger" }
            val original = entries.associateBy { it.sessionId to it.callId }
            val result = block(entries)
            val updated = entries.associateBy { it.sessionId to it.callId }
            check(updated.size == entries.size) { "invalid_ledger" }
            for ((key, _) in original) if (key !in updated)
                check(db.delete("tool_ledger", "session_id=? AND call_id=?", arrayOf(key.first, key.second)) == 1)
            for ((key, entry) in updated) {
                if (original[key] == entry) continue
                val values = ContentValues().apply {
                    put("session_id", entry.sessionId); put("call_id", entry.callId); put("task_id", entry.taskId)
                    put("request_key", entry.requestKey); put("effect_key", entry.effectKey); put("owner", entry.owner)
                    put("state", entry.state.name); put("payload", entry.payload)
                    put("is_error", if (entry.isError) 1 else 0); put("code", entry.code)
                    put("repeatable", if (entry.repeatable) 1 else 0)
                }
                if (key !in original) db.insertOrThrow("tool_ledger", null, values)
                else check(db.update("tool_ledger", values, "session_id=? AND call_id=?", arrayOf(key.first, key.second)) == 1)
            }
            db.setTransactionSuccessful()
            return result
        } finally {
            // Commit before any caller may invoke an adapter; failures must propagate.
            db.endTransaction()
        }
    }
    @Synchronized override fun close() { if (closeHelper) helper.close() }

    companion object {
        const val TABLE_NAME = "tool_ledger"

        /** Additive only: callable from the host's onCreate/migration; never resets existing rows.
         * Also installed lazily in a top-level transaction for an injected existing helper. */
        fun createSchema(db: SQLiteDatabase) {
            db.execSQL("""CREATE TABLE IF NOT EXISTS tool_ledger (
                session_id TEXT NOT NULL, call_id TEXT NOT NULL, task_id TEXT NOT NULL,
                request_key TEXT NOT NULL, effect_key TEXT, owner TEXT NOT NULL,
                state TEXT NOT NULL CHECK(state IN ('UNKNOWN','CONFIRMED','NOT_EXECUTED')),
                payload TEXT NOT NULL, is_error INTEGER NOT NULL CHECK(is_error IN (0,1)), code TEXT NOT NULL,
                PRIMARY KEY(session_id, call_id)
            )""".trimIndent())
            val columns = mutableSetOf<String>()
            db.rawQuery("PRAGMA table_info(tool_ledger)", null).use { cursor ->
                while (cursor.moveToNext()) columns.add(cursor.getString(cursor.getColumnIndexOrThrow("name")))
            }
            if ("repeatable" !in columns) db.execSQL("ALTER TABLE tool_ledger ADD COLUMN repeatable INTEGER NOT NULL DEFAULT 0 CHECK(repeatable IN (0,1))")
            db.execSQL("CREATE INDEX IF NOT EXISTS tool_ledger_effect ON tool_ledger(effect_key)")
        }

        private fun standaloneHelper(context: Context, name: String): SQLiteOpenHelper {
            require(name.matches(Regex("[a-zA-Z0-9_.-]+")) && name != "." && name != "..")
            return Helper(context.applicationContext ?: context, name)
        }
    }

    private class Helper(context: Context, name: String) : SQLiteOpenHelper(context, name, null, 1) {
        override fun onConfigure(db: SQLiteDatabase) {
            super.onConfigure(db)
            db.execSQL("PRAGMA synchronous=FULL")
        }
        override fun onCreate(db: SQLiteDatabase) = createSchema(db)
        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            // A future migration must preserve unknown protections; never fall back to DROP/CREATE.
            error("unsupported_ledger_version")
        }
    }
}
