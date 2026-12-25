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
}
