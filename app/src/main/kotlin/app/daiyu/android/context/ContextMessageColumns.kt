package app.daiyu.android.context

import app.daiyu.android.diagnostics.HeapSite
import app.daiyu.android.diagnostics.heapSite
import android.database.sqlite.SQLiteDatabase
import android.os.CancellationSignal
import app.daiyu.android.domain.Message
import app.daiyu.android.domain.MessageBlock
import app.daiyu.android.domain.MessageHistorySegment
import app.daiyu.android.storage.CheckpointJsonWriter
import app.daiyu.android.storage.SQLiteText
import app.daiyu.android.storage.HistoryStringReader
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import org.json.JSONArray

/** One row only. History and owner columns are independent evidence, not interchangeable. */
internal class ContextMessageColumns(
    private val db: SQLiteDatabase,
    private val id: String,
    private val signal: CancellationSignal?,
    private val segments: List<MessageHistorySegment>,
    private val proof: Proof? = null,
    private val capture: HistoryReceiptEvidence.Capture? = null,
    private val sendStrings: HistoryStringReader.Scratch? = null,
) {
    private fun cancelled() {
        signal?.throwIfCanceled()
        if (app.daiyu.android.storage.CheckpointInterrupt.shouldCancel()) throw java.util.concurrent.CancellationException()
    }

    // One bounded scratch per traversal, allocated only for a large column.
    // The SQLite cursor is closed before any byte in the slab can be reused.
    internal class Proof {
        val cold = app.daiyu.android.storage.ColdHistoryList.Comparison()
        val writer = CheckpointJsonWriter(maxEntries = 0, retainUtf8Fragments = false)
        val probe: ByteArray by lazy(LazyThreadSafetyMode.NONE) { ByteArray(4096) }
        val slab: ByteArray by lazy(LazyThreadSafetyMode.NONE) { heapSite(HeapSite.NEW_SQL_SLAB, SQLiteText.CHUNK_BYTES) { ByteArray(SQLiteText.CHUNK_BYTES) } }
        val comparison: ByteArray by lazy(LazyThreadSafetyMode.NONE) { heapSite(HeapSite.NEW_SQL_SLAB, 64 * 1024) { ByteArray(64 * 1024) } }
        val stored: ByteArray by lazy(LazyThreadSafetyMode.NONE) { heapSite(HeapSite.NEW_SQL_SLAB, 64 * 1024) { ByteArray(64 * 1024) } }
    }

    // No candidate fields are trusted, including the ID, time and role.
    // Only canonical bytes are eligible. Alternate encodings and changed
    // payloads go through the same strict SQL reader as a cold read.
    fun adjacentHistory(receipt: app.daiyu.android.storage.ScreenHistoryReceiptReuse): List<MessageHistorySegment>? {
        val previous = segments.singleOrNull() ?: return null
        if (proof == null) return null
        cancelled()
        val candidate = app.daiyu.android.storage.MessageHistoryCodec.adjacentCandidate(previous, id) ?: return null
        // A neighboring tool call usually has a different ID near the start.
        // Reject only, never grant a match from this small prefix.
        if (previous.blocks.singleOrNull() is MessageBlock.Tool) {
            var different = false
            proof.writer.matchesChunks(candidate, proof.probe, ::cancelled) { _, count, _ ->
                cancelled()
                val sql = "SELECT substr(CAST(history_segments AS BLOB),1,?)=substr(?,1,?) FROM messages WHERE id=?"
                different = !db.rawQueryWithFactory({ _, driver, table, query ->
                    query.bindLong(1, count.toLong()); query.bindBlob(2, proof.probe)
                    query.bindLong(3, count.toLong()); query.bindString(4, id)
                    android.database.sqlite.SQLiteCursor(driver, table, query)
                }, sql, null, "messages", signal).use { it.moveToFirst() && it.getInt(0) == 1 }
                false
            }
            cancelled()
            if (different) return null
        }
        if (!matches("history_segments", candidate, true)) return null
        cancelled()
        return app.daiyu.android.storage.MessageHistoryCodec.decode(candidate, receipt)
    }

    // A native cursor is pinned to the existing read transaction. Fetch the
    // column once instead of repeatedly materializing CAST + substr for every
    // slab. Never request a whole Java BLOB. Folded receipts retain their own
    // smaller eligibility limit; the plain byte comparison uses the SQL read cap.
    @android.annotation.TargetApi(35)
    private fun direct(column: String, array: JSONArray, local: Proof): Boolean? {
        if (db === SQLiteText.replayLegacyDb) return null
        cancelled()
        return db.createRawStatement("SELECT CAST($column AS BLOB) FROM messages WHERE id=?").use { query ->
            query.bindText(1, id)
            if (!query.step()) return@use false
            val bytes = query.getColumnLength(0).toLong()
            if (bytes !in 1L..(64L * SQLiteText.CHUNK_BYTES)) return@use false
            if (capture != null && bytes > 4L * SQLiteText.CHUNK_BYTES) return@use null
            comparePinned(column, array, local, bytes) { slab, offset, count ->
                query.readColumnBlob(0, slab, 0, count, offset)
            }
        }
    }

    private fun comparePinned(column: String, array: JSONArray, local: Proof, bytes: Long,
        load: (ByteArray, Int, Int) -> Int): Boolean {
        val expected = local.comparison
        val actual = local.stored
        val folding = receiptFold()
        var packed: app.daiyu.android.storage.PackedSqlBytes? = null
        val same = local.writer.matchesChunks(array, expected, ::cancelled) { offset, count, last ->
            cancelled()
            if (offset + count > bytes || last != (offset + count == bytes)) return@matchesChunks false
            check(load(actual, offset.toInt(), count) == count)
            val equal = if (count == expected.size) actual.contentEquals(expected)
                else (0 until count).all { i -> actual[i] == expected[i] }
            if (equal && folding != null) packed = folding.append(actual, offset, count, last)
            equal
        }
        cancelled()
        if (same) packed?.let { checkNotNull(capture).completed(column, it) }
        return same
    }

    private fun receiptFold() = capture?.let {
        val tool = segments.singleOrNull()?.blocks?.singleOrNull() as? MessageBlock.Tool
        if ((tool?.result?.length ?: 0) in 524288..2097152) it.begin() else null
    }

    // No shared proof across columns or transactions. Only the scratch slab is reused.
    internal fun exactSendColumns(body: JSONArray, protocol: JSONArray, history: JSONArray): Boolean {
        check(proof != null && db.inTransaction())
        return matches("blocks", body, true) && matches("protocol", protocol, protocol.length() > 0) &&
            matches("history_segments", history, true)
    }

    private fun matches(column: String, array: JSONArray, large: Boolean): Boolean {
        val local = proof
        if (local != null && large) {
            check(db.inTransaction() && (column == "blocks" || column == "protocol" || column == "history_segments"))
            cancelled()
            return app.daiyu.android.diagnostics.RuntimeDiagnostics.measure(
                app.daiyu.android.diagnostics.RuntimeDiagnostics.Stage.SQL_TEXT_PROOF) {
                if (android.os.Build.VERSION.SDK_INT >= 35 && signal == null) {
                    direct(column, array, local)?.let { return@measure it }
                } else if (signal == null && capture == null) {
                    SQLiteText.rawMessageCopy(db, id, column, null, ::cancelled) { size, load ->
                        comparePinned(column, array, local, size.toLong(), load)
                    }?.let { return@measure it }
                }
                val folding = receiptFold()
                fun compare(slab: ByteArray) = local.writer.matchesChunks(array, slab, ::cancelled) { offset, count, last ->
                    cancelled()
                    // No text collation, conversion to a C string, or hash. The
                    // tail of a reused buffer is not part of the last comparison.
                    val op = if (last) "=" else ">"
                    val sql = "SELECT length(CAST($column AS BLOB)) $op ? AND " +
                        "length(CAST($column AS BLOB)) <= 67108864 AND " +
                        "substr(CAST($column AS BLOB),?,?)=substr(?,1,?) FROM messages WHERE id=?"
                    val equal = db.rawQueryWithFactory({ _, driver, table, query ->
                        query.bindLong(1, offset + count)
                        query.bindLong(2, offset + 1)
                        query.bindLong(3, count.toLong())
                        query.bindBlob(4, slab)
                        query.bindLong(5, count.toLong())
                        query.bindString(6, id)
                        android.database.sqlite.SQLiteCursor(driver, table, query)
                    }, sql, null, "messages", signal).use { it.moveToFirst() && it.getInt(0) == 1 }
                    cancelled()
                    if (equal && folding != null) {
                        folding.append(slab, offset, count, last)?.let { checkNotNull(capture).completed(column, it) }
                    }
                    equal
                }
                if (folding != null) checkNotNull(capture).compareSlab(::compare) else compare(local.slab)
            }
        }
        return SQLiteText.withUtf8Bytes(db, "messages", column, "id", id, ::cancelled, signal) { source ->
            CheckpointJsonWriter(maxEntries = 0, retainUtf8Fragments = false)
                .matchesUtf8(array, source, ::cancelled)
        } == true
    }

    private fun <T : Any> read(column: String, decode: (JsonReader, ((String) -> String)?) -> T): T = requireNotNull(
        SQLiteText.withReader(db, "messages", column, "id", id, signal) { source ->
            // All traversals, including single-segment and manual reads, may
            // borrow the same bounded scratch. Never borrow a validation result.
            HistoryStringReader(source, sendStrings ?: HistoryStringReader.Scratch()).use { input ->
                val reader = JsonReader(input).apply { strictness = Strictness.STRICT }
                val value = decode(reader, input::restore)
                require(reader.peek() == JsonToken.END_DOCUMENT)
                input.finish()
                cancelled()
                value
            }
        })

    fun protocol(): List<String> {
        // A new list of immutable strings, never the mutable segment list. Even one
        // different byte (including alternate escapes) falls back to the actual SQL row.
        val candidate = segments.asSequence().filter { it.role == Message.ASSISTANT_ROLE }
            .flatMap { it.protocolItems.asSequence() }.toList()
        if (candidate.any { it.length >= 64 * 1024 } && matches("protocol", JSONArray(candidate),
                candidate.any { it.length >= SQLiteText.CHUNK_BYTES / 2 })) return candidate
        return read("protocol") { reader, restore ->
            val reuse = RowProtocolReuse(candidate)
            reader.beginArray()
            val items = buildList<String> {
                while (reader.hasNext()) {
                    cancelled()
                    require(reader.peek() == JsonToken.STRING)
                    val item = reader.nextString().let { restore?.invoke(it) ?: it }
                    add(reuse.select(size, item))
                }
            }
            reader.endArray()
            items
        }
    }

    fun blocks(): List<MessageBlock> {
        val segment = segments.singleOrNull()?.takeIf { it.role == Message.ASSISTANT_ROLE }
        if (segment != null && segment.blocks.size <= ArchiveCodec.MAX_BLOCKS &&
            segment.blocks.all { it is MessageBlock.Text || it is MessageBlock.Tool } &&
            segment.blocks.any { when (it) {
                is MessageBlock.Text -> it.text.length >= 64 * 1024
                is MessageBlock.Tool -> (it.result?.length ?: 0) >= 64 * 1024
                else -> false
            } }) {
            val candidate = ArchiveCodec.blocks(segment.blocks)
            // Still run owner-side field limits and duplicate tool ID checks.
            if (matches("blocks", candidate, segment.blocks.any { block -> when (block) {
                is MessageBlock.Text -> block.text.length >= SQLiteText.CHUNK_BYTES / 2
                is MessageBlock.Tool -> (block.result?.length ?: 0) >= SQLiteText.CHUNK_BYTES / 2
                else -> false
            } })) return ArchiveCodec.decodeBlocks(candidate)
        }
        return read("blocks") { reader, restore ->
            reader.beginArray()
            // Do not retain every JSON tree until the last value of a long row is read.
            // Validate both independent columns, including duplicate IDs across the entire
            // owner. Only share immutable text/tool values *after* full field equality.
            val toolIds = HashSet<String>()
            val candidates = segments.asSequence().filter { it.role == Message.ASSISTANT_ROLE }
                .flatMap { it.blocks.asSequence() }.iterator()
            val blocks = buildList<MessageBlock> {
                while (reader.hasNext()) {
                    cancelled()
                    require(size < ArchiveCodec.MAX_BLOCKS)
                    val value = readJsonValue(reader, 0, Int.MAX_VALUE, restore)
                    require(value is org.json.JSONObject) { "消息块格式非法" }
                    val decoded = ArchiveCodec.decodeBlock(value, toolIds)
                    val candidate = if (candidates.hasNext()) candidates.next() else null
                    add(if ((decoded is MessageBlock.Text || decoded is MessageBlock.Tool) &&
                        candidate != null && candidate == decoded) candidate else decoded)
                }
            }
            reader.endArray()
            blocks
        }
    }
}
