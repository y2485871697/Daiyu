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

    @Test fun coldHistoryKeepsOriginalSpellingOnlyAfterStrictEofAndHandlesSplitUtf8() {
        val id = MessageId("row")
        val marker = "中🙂"
        fun segment(text: String) = MessageHistorySegment(id, "assistant", listOf(MessageBlock.Text("t", text)))
        fun json(text: String) = " \n" + MessageHistoryCodec.encode(listOf(segment(text))).toString() + "\t"
        val before = json(marker).substringBefore(marker).toByteArray().size
        val text = "a".repeat(SQLiteText.CHUNK_BYTES - before - 1) + marker + "b".repeat(10000)
        val raw = json(text).toByteArray()
        assertEquals(marker.toByteArray()[0], raw[SQLiteText.CHUNK_BYTES - 1])
        SQLiteDatabase.create(null).use { db ->
            db.execSQL("CREATE TABLE messages(id TEXT PRIMARY KEY, history_segments TEXT)")
            db.beginTransaction()
            try {
                val saved = checkNotNull(HistoryReceiptEvidence(db, null).capture(id))
                fun read(bytes: ByteArray): List<MessageHistorySegment> {
                    db.execSQL("INSERT OR REPLACE INTO messages VALUES('row', CAST(? AS TEXT))", arrayOf(bytes))
                    return saved.readHistory(ScreenHistoryReceiptReuse(), HistoryStringReader.Scratch())
                }
                assertEquals(listOf(segment(text)), read(raw))
                val packed = checkNotNull(saved.get(id, 2, raw.size))
                assertNull(saved.get(id, 0, raw.size))
                for (bad in listOf(raw + 'x'.code.toByte(), raw.copyOf().apply { this[lastIndex] = 0xc3.toByte() })) {
                    assertTrue(runCatching { read(bad) }.isFailure)
                    assertNull(saved.get(id, 2, raw.size))
                    assertNull(saved.get(id, 2, bad.size))
                }
                val small = json("x").toByteArray()
                assertEquals(listOf(segment("x")), read(small))
                assertNull(saved.get(id, 2, small.size))
                val restored = ByteArray(raw.size)
                packed.restore(restored)
                assertArrayEquals(raw, restored)
            } finally { db.endTransaction() }
        }
    }

    @Test fun pooledComparisonsAreExclusiveAndWipedOnAllExits() {
        SQLiteDatabase.create(null).use { db ->
            val sink = checkNotNull(HistoryReceiptEvidence(db, null).capture(MessageId("row")))
            var returned: ByteArray? = null
            val failure = runCatching {
                sink.compareSlab { first ->
                    returned = first
                    first.fill(12)
                    assertFalse(sink.compareSlab { second ->
                        assertNotSame(first, second)
                        second.fill(34)
                        false
                    })
                    assertTrue(first.all { it == 12.toByte() })
                    throw java.util.concurrent.CancellationException()
                }
            }.exceptionOrNull()
            assertTrue(failure is java.util.concurrent.CancellationException)
            assertTrue(checkNotNull(returned).all { it == 0.toByte() })
            assertTrue(sink.compareSlab { it.size == SQLiteText.CHUNK_BYTES && it.all { b -> b == 0.toByte() } })
        }
    }
}
