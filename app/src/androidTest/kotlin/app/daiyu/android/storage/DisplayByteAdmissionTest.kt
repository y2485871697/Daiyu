package app.daiyu.android.storage

import android.database.sqlite.SQLiteDatabase
import android.test.InstrumentationTestCase
import android.util.Log

/** Compare the exact old expression with the new expression in the same snapshot.
 * Includes nullable, embedded-NUL, non-ASCII, damaged and oversized SQL values.
 * This is a sizing test, not evidence that a corrupt message can be decoded. */
@Suppress("DEPRECATION")
class DisplayByteAdmissionTest : InstrumentationTestCase() {
    fun testWindowSizingIncludesProtocolAndKeepsTheSamePage() {
        SQLiteDatabase.create(null).use { db ->
            db.execSQL("CREATE TABLE messages(seq INTEGER PRIMARY KEY,id TEXT UNIQUE,role TEXT,run_id TEXT," +
                "blocks TEXT NOT NULL,history_segments TEXT NOT NULL,error TEXT,protocol TEXT NOT NULL)")
            db.execSQL("INSERT INTO messages VALUES(1,'a','assistant','a','[]',char(0,20013),NULL,char(0,233,128578))," +
                "(2,'b','assistant','b',CAST(x'FF0080' AS TEXT),x'FF41',x'FF',x'0041FF')," +
                "(3,'c','assistant','c','[]','[]',char(0,233),CAST(x'80C00041' AS TEXT))," +
                "(4,'d','assistant','d',hex(zeroblob(6445444))||'x',hex(zeroblob(14891180)),NULL,'[]')," +
                "(5,'e','user','d','[]','[]',NULL,'[]')")
            db.beginTransaction()
            try {
                fun costs(expr: String) = db.rawQuery("SELECT id,$expr FROM messages ORDER BY seq DESC", null).use { c ->
                    buildList { while (c.moveToNext()) add(c.getString(0) to c.getLong(1)) }
                }
                val old = ChatHistoryPayload.RAW_BYTES_SQL
                val current = ChatHistoryPayload.windowBytesSql(db)
                val expected = costs(old)
                assertEquals(expected, costs(current))
                assertEquals(42_673_251L + ChatHistoryPayload.ROW_OVERHEAD, expected[1].second)
                assertEquals(13L + ChatHistoryPayload.ROW_OVERHEAD, expected.last().second)
                if (SQLiteText.supportsOctets(db)) assertTrue(current.contains("octet_length(protocol)"))
                else assertEquals(old, current)
                val saved = SQLiteText.replayLegacyDb
                val page = try {
                    SQLiteText.replayLegacyDb = db
                    assertEquals(old, ChatHistoryPayload.windowBytesSql(db))
                    ChatHistoryPayload.page(db, expected, { it.first }, { it.second })
                } finally { SQLiteText.replayLegacyDb = saved }
                assertEquals(page, ChatHistoryPayload.page(db, costs(current), { it.first }, { it.second }))
                assertEquals("e", page.first().first)
                // The protocol alone can cause exclusion. A display-only count
                // must not silently admit this row as a neighbour.
                db.execSQL("UPDATE messages SET protocol=zeroblob(?) WHERE id='d'",
                    arrayOf<Any>(HistoryMemoryBudget.current().pageBytes))
                assertEquals(costs(old), costs(current))
                assertEquals(listOf("e"), ChatHistoryPayload.page(db, costs(current), { it.first }, { it.second }).map { it.first })
                repeat(10) { round ->
                    for (legacy in listOf(round % 2 == 0, round % 2 != 0)) {
                        val expr = if (legacy) old else current
                        val start = System.nanoTime()
                        val rows = costs(expr)
                        val us = (System.nanoTime() - start) / 1000L
                        assertEquals(5, rows.size)
                        Log.i("WindowAdmission", "round=$round legacy=$legacy octets=${current != old} us=$us")
                    }
                }
            } finally { db.endTransaction() }
        }
    }

    fun testSameSnapshotDisplayCostsAndAdmission() {
        SQLiteDatabase.create(null).use { db ->
            db.execSQL("CREATE TABLE messages(seq INTEGER PRIMARY KEY,id TEXT UNIQUE,role TEXT,run_id TEXT," +
                "blocks TEXT NOT NULL,history_segments TEXT NOT NULL,error TEXT)")
            db.execSQL("INSERT INTO messages VALUES(1,'a','assistant','a','[]','[]',NULL)," +
                "(2,'b','assistant','b',char(20013,0,128578),'[]','')," +
                "(3,'c','assistant','c','[]',char(0,20013),char(128578,0,233))," +
                "(4,'d','assistant','d',CAST(x'80C00041' AS TEXT),x'FF41',x'FF')," +
                "(5,'e','assistant','e',hex(zeroblob(6445444))||'x',hex(zeroblob(14891180)),NULL)," +
                "(6,'f','user','e','[]','[]',NULL)")
            db.beginTransaction()
            try {
                val old = "length(CAST(blocks AS BLOB)) + ${SQLiteText.historyLengthSql(db)} + " +
                    "coalesce(length(CAST(error AS BLOB)),0) + ${ChatHistoryPayload.ROW_OVERHEAD}"
                val current = ChatHistoryPayload.displayBytesSql(db)
                val fallback = ChatHistoryPayload.DISPLAY_BYTES_SQL
                fun rows(expression: String) = db.rawQuery("SELECT id,$expression FROM messages ORDER BY seq DESC", null).use { c ->
                    buildList { while (c.moveToNext()) add(c.getString(0) to c.getLong(1)) }
                }
                val reference = rows(fallback)
                assertEquals(reference, rows(current))
                assertEquals(reference, rows(old))
                assertEquals(42_673_249L + ChatHistoryPayload.ROW_OVERHEAD, reference[1].second)
                assertEquals(10L + ChatHistoryPayload.ROW_OVERHEAD, reference[4].second)
                val hasOctets = android.os.Build.VERSION.SDK_INT >= 35 && try {
                    db.compileStatement("SELECT octet_length(char(0,233))").use { it.simpleQueryForLong() == 3L }
                } catch (_: android.database.sqlite.SQLiteException) { false }
                if (hasOctets) {
                    for (column in listOf("blocks", "history_segments", "error"))
                        assertTrue(current.contains("octet_length($column)"))
                } else assertEquals(fallback, current)
                val legacy = SQLiteText.replayLegacyDb
                val expected = try {
                    SQLiteText.replayLegacyDb = db
                    assertEquals(fallback, ChatHistoryPayload.displayBytesSql(db))
                    ChatHistoryPayload.page(db, reference, { it.first }, { it.second })
                } finally { SQLiteText.replayLegacyDb = legacy }
                assertEquals(expected, ChatHistoryPayload.page(db, rows(current), { it.first }, { it.second }))
                assertEquals("f", expected.first().first)
                if (HistoryMemoryBudget.current().segmentedWindowBytes >= reference.take(2).sumOf { it.second })
                    assertEquals(listOf("f", "e"), expected.map { it.first })
                // AB/BA, neither arm is the acceptance threshold.
                repeat(10) { round ->
                    for (useOld in listOf(round % 2 == 0, round % 2 != 0)) {
                        val expression = if (useOld) old else current
                        val start = System.nanoTime()
                        val result = rows(expression)
                        val us = (System.nanoTime() - start) / 1_000L
                        assertEquals(reference, result)
                        Log.i("DisplayAdmission", "round=$round old=$useOld octets=${current != fallback} rows=${result.size} us=$us")
                    }
                }
            } finally { db.endTransaction() }
        }
    }
}
