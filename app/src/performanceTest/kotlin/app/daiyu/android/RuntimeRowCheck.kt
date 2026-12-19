package app.daiyu.android

import android.database.sqlite.SQLiteDatabase
import app.daiyu.android.storage.RuntimeRowRead
import app.daiyu.android.storage.RuntimeRowRead.Point
import app.daiyu.android.storage.SQLiteText
import org.json.JSONObject

/** An independent Android SQLite transaction, never the replay rows. */
internal object RuntimeRowCheck {
    fun verify() {
        check(BuildConfig.APPLICATION_ID == "app.daiyu.android.synthetic")
        for (prefix in listOf(0, 8191, 8192, 65535)) {
            val valid = "a".repeat(prefix) + "😃"
            val bytes = valid.toByteArray(Charsets.UTF_8)
            check(SQLiteText.decodeBoundUtf8(bytes) == valid)
            for (missing in 1..3) {
                try {
                    SQLiteText.decodeBoundUtf8(bytes.copyOf(bytes.size - missing))
                    error("accepted_partial_code_point")
                } catch (_: java.nio.charset.CharacterCodingException) { }
            }
        }
        android.util.Log.i("DaiyuDbReplay", JSONObject().put("stage", "utf8_tail_verified").put("count", 16).toString())
        SQLiteDatabase.create(null).use { db ->
            db.beginTransaction()
            try {
                db.execSQL("CREATE TABLE messages(id TEXT PRIMARY KEY,conversation_id TEXT,run_id TEXT,role TEXT," +
                    "status TEXT,created_at INTEGER,blocks TEXT,error TEXT,protocol TEXT,history_segments TEXT)")
                val body = "原😃".repeat(1170) + "\u0000尾"
                db.execSQL("INSERT INTO messages VALUES('m','c','r','assistant','RUNNING',NULL,?,NULL,'[]','[]')",
                    arrayOf<Any>(body))
                fun read(point: Point) = RuntimeRowRead.read(db, "m", "c", point)
                fun compare(point: Point) = checkNotNull(read(point)).also { row ->
                    fun text(c: String) = SQLiteText.read(db, "messages", c, "id", "m")
                    check(row.blocks == text("blocks") && row.error == text("error") &&
                        row.protocol == text("protocol") && row.history == text("history_segments"))
                }
                val first = compare(Point.BEFORE)
                check(first.createdAt == null && first.error == null && first.blocks == body && first.runId == "r")
                check(RuntimeRowRead.read(db, "m", "other", Point.BEFORE) == null)
                db.execSQL("CREATE TABLE events(t INTEGER)")
                db.execSQL("CREATE TRIGGER changed AFTER INSERT ON events BEGIN UPDATE messages SET " +
                    "created_at=37,error='新',protocol='[1]',history_segments='[2]',blocks='变' WHERE id='m'; END")
                db.execSQL("INSERT INTO events VALUES(1)")
                val changed = compare(Point.AFTER_CHECKPOINT)
                check(changed.createdAt == 37L && changed.blocks == "变" && changed.error == "新" && changed != first)
                db.execSQL("UPDATE messages SET created_at=NULL,error='',blocks='改'")
                check(compare(Point.AFTER_MESSAGE).error == "")
                db.execSQL("UPDATE messages SET blocks=CAST(x'F09F' AS TEXT)")
                try { read(Point.BEFORE); error("accepted_truncated_utf8") }
                catch (_: java.nio.charset.CharacterCodingException) { }
                db.execSQL("UPDATE messages SET blocks='[]',protocol=zeroblob(262144)")
                check(read(Point.AFTER_CHECKPOINT) == null)
                db.execSQL("UPDATE messages SET protocol='[]',status='COMPLETED'")
                check(read(Point.AFTER_MESSAGE) == null)
                val writer = app.daiyu.android.storage.CheckpointJsonWriter()
                val tree = org.json.JSONArray().put("原😃\u0000尾")
                val data = writer.writeRunningColumnUtf8(tree, 4096)
                db.execSQL("UPDATE messages SET status='RUNNING',blocks=CAST(? AS TEXT),history_segments=CAST(? AS TEXT)",
                    arrayOf<Any>(data, data))
                fun prove() = RuntimeRowRead.Written(writer).also {
                    it.body = tree; it.history = tree
                    val row = checkNotNull(RuntimeRowRead.read(db, "m", "c", Point.AFTER_MESSAGE, it))
                    if (it.body != null) check(row.blocks.isEmpty() && data.contentEquals(row.compactBody))
                    else check(row.blocks == "[]" && row.compactBody == null)
                    if (it.history != null) check(row.history.isEmpty() && data.contentEquals(row.compactHistory))
                    else check(row.history == "[1]" && row.compactHistory == null)
                }
                check(prove().let { it.body === tree && it.history === tree })
                db.execSQL("CREATE TRIGGER alter_body AFTER UPDATE OF protocol ON messages BEGIN UPDATE messages SET blocks='[]'; END")
                db.execSQL("UPDATE messages SET protocol='[]'")
                check(prove().let { it.body == null && it.history === tree })
                db.execSQL("UPDATE messages SET history_segments='[1]'")
                check(prove().let { it.body == null && it.history == null })
                db.execSQL("UPDATE messages SET history_segments=CAST(x'F09F' AS TEXT)")
                try { prove(); error("accepted_partial_history") }
                catch (_: java.nio.charset.CharacterCodingException) { }
                db.execSQL("UPDATE messages SET role='user',status='RUNNING'")
                check(read(Point.BEFORE) == null)
            } finally { db.endTransaction() }
        }
        android.util.Log.i("DaiyuDbReplay", JSONObject().put("stage", "runtime_row_verified").put("count", 11).toString())
    }
}
