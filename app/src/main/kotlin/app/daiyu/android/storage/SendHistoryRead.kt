package app.daiyu.android.storage

import android.database.sqlite.SQLiteDatabase
import app.daiyu.android.context.ArchiveCodec
import app.daiyu.android.context.readJsonValue
import app.daiyu.android.domain.Message
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import org.json.JSONObject

/** Used only with the isolated replay's explicitly injected budget. */
internal class SendHistoryPressureException : IllegalStateException("send_history_memory_pressure")

internal object SendHistoryRead {
    const val LARGE = 128 * 1024L
    fun checkInterrupted() {
        if (CheckpointInterrupt.shouldCancel() || HistoryReadStop.visitCancelled()) throw java.util.concurrent.CancellationException()
    }

    // Nullable plain text is independent of the three JSON columns. Do not
    // bind a UTF-16 string as SQL TEXT: embedded NULs and suffixes matter.
    fun sameError(db: SQLiteDatabase, row: Message): Boolean {
        val expected = row.error
        return SQLiteText.withReader(db, "messages", "error", "id", row.id.value) { input ->
            if (expected == null) return@withReader false
            val buffer = CharArray(4096)
            var offset = 0
            while (true) {
                checkInterrupted()
                val n = input.read(buffer)
                if (n < 0) break
                if (n > expected.length - offset) return@withReader false
                for (i in 0 until n) if (buffer[i] != expected[offset++]) return@withReader false
            }
            offset == expected.length
        } ?: (expected == null)
    }

    /** Noncanonical spelling (including older escapes and padding). Parse the
     * actual SQL stream. Retain one element, not a column or a second owner.
     * Identity, time, role, status and error have already matched in this transaction. */
    fun matchesAlternate(store: ConversationDatabase, db: SQLiteDatabase, row: Message,
        strict: Boolean, receipts: ScreenHistoryReceiptReuse, compareCold: ColdHistoryList.Comparison): Boolean {
        val window = app.daiyu.android.diagnostics.RuntimeDiagnostics.checkpointPressure?.sendWindow
        val start = if (window != null) System.nanoTime() else 0L
        window?.alternateRows?.incrementAndGet()
        return try { compareElements(store, db, row, strict, receipts, compareCold) }
        finally { window?.alternateNs?.addAndGet(System.nanoTime() - start) }
    }

    private fun compareElements(store: ConversationDatabase, db: SQLiteDatabase, row: Message,
        strict: Boolean, receipts: ScreenHistoryReceiptReuse, compareCold: ColdHistoryList.Comparison): Boolean {
        check(db.inTransaction())
        checkInterrupted()
        // Reuse only slabs and immutable leaf candidates. Both the pre- and
        // post-insert passes must parse fresh SQL, including names, the end of
        // every escaped token and the exact end of the document.
        val scratch = HistoryStringReader.Scratch(windowColumn = true)
        fun matches(column: String, count: Int, compare: (Int, JsonReader, (String) -> String) -> Boolean): Boolean =
            SQLiteText.withReader(db, "messages", column, "id", row.id.value) { source ->
                val input = HistoryStringReader(source, scratch,
                    if (column == "history_segments") MessageHistoryCodec.FIELD_LIMIT else Int.MAX_VALUE)
                input.use {
                    val restore = input::restore
                    val reader = JsonReader(input).apply { strictness = Strictness.STRICT }
                    reader.beginArray()
                    var i = 0
                    while (reader.hasNext()) {
                        checkInterrupted()
                        if (i >= count || !compare(i++, reader, restore)) return@withReader false
                    }
                    reader.endArray()
                    if (!(i == count && reader.peek() == JsonToken.END_DOCUMENT)) return@withReader false
                    input.finish()
                    true
                }
            } == true
        val tools = HashSet<String>()
        if (strict && row.blocks.size > ArchiveCodec.MAX_BLOCKS) return false
        if (!matches("blocks", row.blocks.size) { index, reader, restore ->
                val value = readJsonValue(reader, 0, Int.MAX_VALUE, restore) as? JSONObject ?: return@matches false
                val block = if (strict) ArchiveCodec.decodeBlock(value, tools) else store.decodeStoredBlock(value)
                compareCold.block(row.blocks, index, block)
            }) return false
        if (!matches("protocol", row.protocolItems.size) { index, reader, restore ->
                reader.peek() == JsonToken.STRING && compareCold.item(row.protocolItems, index, restore(reader.nextString()))
            }) return false
        if (!matches("history_segments", row.historySegments.size) { index, reader, restore ->
                val value = readJsonValue(reader, 0, Int.MAX_VALUE, restore) as? JSONObject ?: return@matches false
                compareCold.segment(row.historySegments[index], MessageHistoryCodec.decodeSegment(value, receipts))
            }) return false
        MessageHistoryCodec.validate(row, receipts)
        return true
    }
}
