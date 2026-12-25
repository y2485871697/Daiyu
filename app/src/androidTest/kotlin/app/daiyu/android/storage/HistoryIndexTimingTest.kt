package app.daiyu.android.storage

import android.database.sqlite.SQLiteDatabase
import android.test.InstrumentationTestCase
import android.util.Log
import app.daiyu.android.domain.ConversationId

/** Synthetic-only fixture: no app database, user content, sleeps or performance thresholds. */
@Suppress("DEPRECATION")
class HistoryIndexTimingTest : InstrumentationTestCase() {
    fun testColdSegmentScanAndWarmReuseReportDisjointPhases() {
        SQLiteDatabase.create(null).use { db ->
            db.execSQL("CREATE TABLE messages(seq INTEGER PRIMARY KEY,id TEXT UNIQUE NOT NULL,conversation_id TEXT NOT NULL," +
                "run_id TEXT NOT NULL,role TEXT NOT NULL,history_segments TEXT NOT NULL)")
            RetainedDisplayWindow.install(db)
            ChatRowRevision.install(db)
            val owner = ConversationId("fixture")
            // Force both the first and continuation SQL chunks, including escaped and multibyte text.
            val body = """段落\n\"\\""".repeat(215_000)
            db.beginTransaction()
            try {
                repeat(232) { row ->
                    val segment = if (row % 29 == 0) """[{"blocks":[{"message_id":"ignored","text":"$body"}],"message_id":"segment-$row"}]""" else "[]"
                    db.execSQL("INSERT INTO messages(id,conversation_id,run_id,role,history_segments) VALUES(?,?,?,?,?)",
                        arrayOf("row-$row", owner.value, "run-$row", "assistant", segment))
                }
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
            val cache = RecentHistoryIndexes()
            fun read(previous: ChatHistoryIndex? = null): Pair<ChatHistoryIndex, Map<String, Long>> {
                val stats = IndexReadStats(timing = true)
                val index = stats.measure(IndexReadStats.Phase.TOTAL) { cache.read(db, owner, previous, stats) }
                val fields = stats.diagnosticFields().associate { (key, number) -> key to (number as Number).toLong() }
                assertEquals(10, fields.size)
                assertTrue(fields.values.all { it >= 0 })
                val components = listOf("index_begin_us", "index_row_scan_us", "index_segment_sql_us",
                    "index_segment_reader_us", "index_end_us", "index_other_us").sumOf(fields::getValue)
                assertTrue(fields.getValue("index_us") - components in 0L..5L)
                return index to fields
            }
            val (coldIndex, cold) = read()
            assertEquals(232, coldIndex.rows.size)
            assertEquals(listOf("segment-0"), coldIndex.rows.first().segments)
            assertEquals(8L, cold.getValue("index_segment_rows"))
            assertTrue(cold.getValue("index_scan_bytes") > 8L * SQLiteText.CHUNK_BYTES)
            assertTrue(cold.getValue("index_segment_sql_us") > 0)
            assertTrue(cold.getValue("index_segment_reader_us") > 0)
            val (warmIndex, warm) = read(coldIndex)
            assertEquals(coldIndex.rows, warmIndex.rows)
            assertEquals(232L, warm.getValue("index_reused_rows"))
            for (field in listOf("index_scan_bytes", "index_segment_rows", "index_segment_sql_us", "index_segment_reader_us")) {
                assertEquals(field, 0L, warm.getValue(field))
            }
            assertTrue(IndexReadStats().diagnosticFields().isEmpty())
            Log.i("DaiyuHistoryIndexTiming", "fixture=cold $cold")
            Log.i("DaiyuHistoryIndexTiming", "fixture=warm $warm")
        }
    }

    fun testNearIndexKeepsExactSequenceBoundaryAndRejectsAnUnseenEmbeddedOwner() {
        SQLiteDatabase.create(null).use { db ->
            db.execSQL("CREATE TABLE messages(seq INTEGER PRIMARY KEY,id TEXT UNIQUE NOT NULL,conversation_id TEXT NOT NULL," +
                "run_id TEXT NOT NULL,role TEXT NOT NULL,history_segments TEXT NOT NULL)")
            db.execSQL("CREATE INDEX messages_tail ON messages(conversation_id,seq)")
            RetainedDisplayWindow.install(db)
            ChatRowRevision.install(db)
            val owner = ConversationId("near-fixture")
            fun insert(seq: Int, id: String, run: String, role: String = "assistant", segments: String = "[]") {
                db.execSQL("INSERT INTO messages VALUES(?,?,?,?,?,?)", arrayOf<Any>(seq, id, owner.value, run, role, segments))
            }
            insert(1, "old", "other", segments = """[{"message_id":"user"}]""")
            insert(5, "user", "same", "user")
            insert(7, "answer", "same")
            insert(8, "third", "next")
            insert(10, "fourth", "next")
            insert(12, "live", "tail")
            fun near() = ChatHistoryIndex.readNear(db, owner, 12L)
            val full = ChatHistoryIndex.read(db, owner)
            val suffix = checkNotNull(near())
            assertEquals(listOf(5L, 7L, 8L, 10L), suffix.rows.map { it.seq })
            assertEquals(full.rows.take(full.prefixSize(12L)).takeLast(4), suffix.rows)
            assertEquals(5L, suffix.nearLowerBound)
            val preceding = checkNotNull(ChatHistoryIndex.readNear(db, owner, 5L))
            val joined = checkNotNull(suffix.prependNear(preceding))
            assertEquals(full.rows.take(full.prefixSize(12L)), joined.rows)
            assertNull(suffix.prependNear(suffix))
            assertNull(ChatHistoryIndex.readNear(db, owner, 1L))
            db.execSQL("""UPDATE messages SET history_segments='[{"message_id":"user"}]' WHERE seq=7""")
            val filtered = checkNotNull(near())
            assertEquals(listOf("answer", "third", "fourth"), filtered.rows.map { it.id })
            assertEquals(5L, filtered.nearLowerBound) // Not the first surviving logical row.
            assertEquals(listOf("old", "answer", "third", "fourth"),
                checkNotNull(filtered.prependNear(preceding)).rows.map { it.id })
            db.execSQL("UPDATE messages SET history_segments='[]' WHERE seq=7")
            db.execSQL("UPDATE messages SET run_id='same' WHERE seq=1")
            assertNull(near()) // A segmented same-run owner before the bounded slice may hide this user.
            db.execSQL("UPDATE messages SET run_id='other' WHERE seq=1")
            db.execSQL("""UPDATE messages SET run_id='same',history_segments='[{"message_id":"user"}]' WHERE seq=12""")
            assertNull(near()) // The full index also considers owners at or after the live boundary.
            assertFalse(ChatHistoryIndex.read(db, owner).rows.any { it.id == "user" })
        }
    }
}
