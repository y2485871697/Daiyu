package app.daiyu.android.storage

import android.database.sqlite.SQLiteDatabase
import app.daiyu.android.diagnostics.RuntimeDiagnostics

/** Each invocation re-reads the current transaction, including all trigger effects.
 * A cursor String of malformed UTF-8 would not be a lossless spelling. Keep the
 * original BLOB conversion, cancellation checks and strict UTF-8 decoder. */
internal object RuntimeRowRead {
    enum class Point { BEFORE, AFTER_CHECKPOINT, AFTER_MESSAGE }
    private const val LIMIT = SQLiteText.CHUNK_BYTES / 4
    private const val SQL = "SELECT run_id,role,status,created_at,CAST(blocks AS BLOB),CAST(error AS BLOB)," +
        "CAST(protocol AS BLOB),CAST(history_segments AS BLOB) FROM messages " +
        "WHERE id=? AND conversation_id=? AND status='RUNNING' AND role='assistant' " +
        "AND ${ChatHistoryPayload.RAW_BYTES_SQL} + length(CAST(run_id AS BLOB)) < $LIMIT"

    // Scoped to one UPDATE. No caller-supplied graph is a read receipt. Compare the
    // exact current SQL BLOB (including trigger effects) before using a local tree
    // as parser input. Unknown or different spellings follow the normal decoder.
    class Written(val writer: CheckpointJsonWriter) {
        var body: org.json.JSONArray? = null
        var history: org.json.JSONArray? = null
        fun verify(index: Int, bytes: ByteArray) {
            if (index == 4) body = body?.takeIf { writer.matchesColumn(it, bytes) }
            if (index == 7) history = history?.takeIf { writer.matchesColumn(it, bytes) }
        }
    }

    fun read(db: SQLiteDatabase, id: String, conversation: String, point: Point,
        written: Written? = null): StoredMessageColumns? {
        check(db.inTransaction())
        val row = db.rawQuery(SQL, arrayOf(id, conversation)).use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            fun text(index: Int): String {
                val bytes = checkNotNull(cursor.getBlob(index))
                val value = SQLiteText.decodeBoundUtf8(bytes)
                if (point == Point.AFTER_MESSAGE) written?.verify(index, bytes)
                return value
            }
            StoredMessageColumns(id, conversation, cursor.getString(0), cursor.getString(1), cursor.getString(2),
                if (cursor.isNull(3)) null else cursor.getLong(3), text(4),
                if (cursor.isNull(5)) null else text(5), text(6), text(7))
        }
        RuntimeDiagnostics.checkpointPressure?.observedRuntimeRow(point.ordinal, row != null)
        return row
    }
}
