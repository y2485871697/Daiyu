package app.daiyu.android.storage

import android.database.sqlite.SQLiteDatabase
import app.daiyu.android.context.ArchiveCodec
import app.daiyu.android.context.ContextMessageColumns
import app.daiyu.android.context.HistoryReceiptEvidence
import app.daiyu.android.domain.*
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [30])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class MatchedReceiptColumnsTest {
    @Test fun onlyMatchedColumnsOfThisRowCanBeRestoredAfterScratchIsReused() {
        val id = MessageId("row")
        val tool = MessageBlock.Tool(ToolInvocation(ToolCallId("call"), "screen", "{}"),
            "a".repeat(SQLiteText.CHUNK_BYTES + 13) + "中🙂\"tail")
        val segment = MessageHistorySegment(id, "assistant", listOf(tool), listOf("b".repeat(800000)), createdAt = 4L)
        val blocks = ArchiveCodec.blocks(segment.blocks).toString()
        val protocol = JSONArray(segment.protocolItems).toString()
        val history = MessageHistoryCodec.encode(listOf(segment)).toString()
        val expected = listOf(blocks, protocol, history).map { it.toByteArray() }
        SQLiteDatabase.create(null).use { db ->
            db.execSQL("CREATE TABLE messages(id TEXT PRIMARY KEY, blocks TEXT, protocol TEXT, history_segments TEXT)")
            db.execSQL("INSERT INTO messages VALUES('row',?,?,?)", arrayOf(blocks, protocol, history))
            db.beginTransaction()
            try {
                val proof = ContextMessageColumns.Proof()
                val reader = HistoryReceiptEvidence(db, null)
                fun capture() = checkNotNull(reader.capture(id))
                val saved = capture()
                fun columns(sink: HistoryReceiptEvidence.Capture) = ContextMessageColumns(db, id.value, null,
                    listOf(segment), proof, sink)
                val actual = columns(saved)
                assertEquals(listOf(segment), actual.adjacentHistory(ScreenHistoryReceiptReuse()))
                assertEquals(segment.blocks, actual.blocks())
                assertEquals(segment.protocolItems, actual.protocol())
                proof.slab.fill(42)
                expected.forEachIndexed { i, bytes ->
                    val out = ByteArray(bytes.size)
                    checkNotNull(saved.get(id, i, out.size)).restore(out)
                    assertArrayEquals(bytes, out)
                    assertNull(saved.get(MessageId("different"), i, out.size))
                    assertNull(saved.get(id, i, out.size - 1))
                }
                val changed = history.replace("tail", "tAil")
                assertNotEquals(history, changed)
                db.execSQL("UPDATE messages SET history_segments=?, protocol=?", arrayOf(changed, protocol + " "))
                val failed = capture()
                val fallback = columns(failed)
                assertNull(fallback.adjacentHistory(ScreenHistoryReceiptReuse()))
                assertEquals(segment.protocolItems, fallback.protocol())
                assertEquals(segment.blocks, fallback.blocks())
                assertNull(failed.get(id, 2, expected[2].size))
                assertNull(failed.get(id, 1, expected[1].size))
                assertNotNull(failed.get(id, 0, expected[0].size))
            } finally { db.endTransaction() }
        }
    }
}
