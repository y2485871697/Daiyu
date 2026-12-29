package app.daiyu.android.storage

import app.daiyu.android.diagnostics.HeapSite
import app.daiyu.android.diagnostics.heapSite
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
        // Only a detached writer-owned body, never a cursor or caller's binding.
        var detachedBody: ByteArray? = null
        var body: org.json.JSONArray? = null
        var history: org.json.JSONArray? = null
        fun verify(index: Int, bytes: ByteArray) {
            if (index == 4) body = body?.takeIf { writer.matchesColumn(it, bytes) }
            if (index == 7) history = history?.takeIf { writer.matchesColumn(it, bytes) }
        }
    }

    // Oversized histories and cold composite rows with a candidate can
    // compare their canonical spelling against fresh SQL without caching.
    // This comparison owns no row, and no statement or byte proof survives a
    // trigger. Only immutable leaves of the verified trees may be shared.
    @android.annotation.TargetApi(35)
    internal fun matchesOversized(db: SQLiteDatabase, id: String, historySize: Long,
        body: org.json.JSONArray, protocol: org.json.JSONArray, history: org.json.JSONArray): Boolean {
        check(db.inTransaction())
        val writer = CheckpointJsonWriter(maxEntries = 0, retainUtf8Fragments = false)
        val expected = ByteArray(64 * 1024)
        val actual = ByteArray(expected.size)
        fun active() {
            if (CheckpointInterrupt.shouldCancel()) throw java.util.concurrent.CancellationException()
        }
        fun matches(column: String, tree: org.json.JSONArray): Boolean {
            active()
            // Keep just one column in SQLite at a time. Caller has just read
            // the row identity and timestamp in this same transaction.
            val sql = "SELECT CAST($column AS BLOB) FROM messages WHERE id=? AND error IS NULL " +
                "AND typeof(created_at) IN ('integer','null')"
            return db.createRawStatement(sql).use { query ->
                query.bindText(1, id)
                if (!query.step()) return@use false
                val size = query.getColumnLength(0)
                if (size !in 2..64 * SQLiteText.CHUNK_BYTES ||
                    (column == "history_segments" && size.toLong() != historySize)) return@use false
                heapSite(HeapSite.WORK_COLUMN_COMPARE, size, SQLiteText.diagnosticField("messages", column)) {
                    writer.matchesChunks(tree, expected, ::active) { offset, count, last ->
                        active()
                        val remaining = size - offset - count
                        if (remaining < 0 || (!last && remaining == 0L)) return@matchesChunks false
                        check(query.readColumnBlob(0, actual, 0, count, offset.toInt()) == count)
                        if (!java.util.Arrays.equals(expected, 0, count, actual, 0, count)) return@matchesChunks false
                        if (!last || remaining == 0L) return@matchesChunks true
                        // Protocol is never padded. A running array may end with just
                        // enough ASCII spaces for its last column bucket, even when
                        // the JSON itself ends exactly on a comparison boundary.
                        val jsonBytes = size - remaining
                        val bucket = when {
                            jsonBytes >= CheckpointJsonWriter.COLUMN_MIN_BYTES -> CheckpointJsonWriter.COLUMN_BUCKET
                            jsonBytes >= CheckpointJsonWriter.SMALL_COLUMN_MIN_BYTES -> CheckpointJsonWriter.SMALL_COLUMN_BUCKET
                            else -> return@matchesChunks false
                        }
                        if (column == "protocol" || remaining >= bucket || size % bucket != 0) return@matchesChunks false
                        val padding = remaining.toInt()
                        check(query.readColumnBlob(0, actual, 0, padding, size - padding) == padding)
                        (0 until padding).all { actual[it] == 32.toByte() }
                    }
                }
            }
        }
        return try {
            (matches("protocol", protocol) && matches("blocks", body) && matches("history_segments", history))
                .also { active() }
        } finally { expected.fill(0); actual.fill(0) }
    }

    fun read(db: SQLiteDatabase, id: String, conversation: String, point: Point,
        written: Written? = null): StoredMessageColumns? {
        check(db.inTransaction())
        val row = db.rawQuery(SQL, arrayOf(id, conversation)).use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            // The lossless writer compares every byte, including the permitted
            // ASCII padding. A match proves valid UTF-8 without building a second
            // copy of the JSON as a UTF-16 string. Keep the actual SQL spelling.
            var bodyBytes: ByteArray? = null
            var historyBytes: ByteArray? = null
            fun text(index: Int): String {
                val bytes = heapSite(HeapSite.NEW_ROW_BLOB, -1, when (index) {
                    4 -> 1L; 5 -> 4L; 6 -> 2L; else -> 3L
                }) { checkNotNull(cursor.getBlob(index)) }
                if (point == Point.AFTER_MESSAGE && written != null && (index == 4 || index == 7)) {
                    written.verify(index, bytes)
                    if (index == 4 && written.body != null) { bodyBytes = bytes; return "" }
                    if (index == 7 && written.history != null) { historyBytes = bytes; return "" }
                }
                return SQLiteText.decodeBoundUtf8(bytes)
            }
            StoredMessageColumns(id, conversation, cursor.getString(0), cursor.getString(1), cursor.getString(2),
                if (cursor.isNull(3)) null else cursor.getLong(3), text(4),
                if (cursor.isNull(5)) null else text(5), text(6), text(7),
                compactBody = bodyBytes, compactHistory = historyBytes)
        }
        RuntimeDiagnostics.checkpointPressure?.observedRuntimeRow(point.ordinal, row != null)
        return row
    }
}
