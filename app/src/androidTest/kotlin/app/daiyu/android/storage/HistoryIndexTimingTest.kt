package app.daiyu.android.storage

import android.database.sqlite.SQLiteDatabase
import android.test.InstrumentationTestCase
import android.util.Log
import app.daiyu.android.ui.screens.chat.conversation.IndexedChatHistory
import app.daiyu.android.domain.ConversationId

/** Synthetic-only fixture: no app database, user content, sleeps or performance thresholds. */
@Suppress("DEPRECATION")
class HistoryIndexTimingTest : InstrumentationTestCase() {
    fun testProtocolProjectionOnlySkipsDirectStringsAndKeepsInvalidInputInvalid() {
        val text = "xy字🙂".repeat(75)
        val body = "a".repeat(131_072)
        val original = """[{"blocks":[{"protocol":["$text"]}],"protocol":["$body\"\\${body}字🙂\u4e2d","$body"],"message_id":"$text"}]"""
        fun compact(bytes: ByteArray, size: Int = 8192): ByteArray {
            val sink = java.io.ByteArrayOutputStream()
            val buf = ByteArray(size + 7)
            HistoryRange.displayInput(bytes.inputStream()).use { stream ->
                while (true) {
                    val n = stream.read(buf, 7, size)
                    if (n == -1) break
                    check(n > 0)
                    sink.write(buf, 7, n)
                }
            }
            return sink.toByteArray()
        }
        val expected = MessageDisplayStore.stripProtocols(original.reader()).toString()
        for (size in listOf(13, 137, 8192, 65536)) {
            val bytes = compact(original.toByteArray(), size)
            if (size == 8192) assertTrue(bytes.size < 8192)
            assertEquals(expected, MessageDisplayStore.stripProtocols(bytes.decodeToString(throwOnInvalidSequence = true).reader()).toString())
        }
        val start = """[{"protocol":["$body""".toByteArray()
        val end = """"]}]""".toByteArray()
        val bad = start + byteArrayOf(0xc2.toByte()) + body.toByteArray() + byteArrayOf(0x80.toByte()) + end
        assertTrue(runCatching { compact(bad).decodeToString(throwOnInvalidSequence = true) }.isFailure)
        for (invalid in listOf("\\q", "\\u0xxd", "\n")) {
            for (size in listOf(17, 8192)) {
                val failure = runCatching {
                    val bytes = compact(start + invalid.toByteArray() + end, size)
                    MessageDisplayStore.stripProtocols(bytes.inputStream().reader())
                }.exceptionOrNull()
                assertTrue("Invalid escape/control accepted at $size", failure is java.io.IOException)
            }
        }
    }

    fun testBoundedNearDisplayTransferUsesFreshRevisionOrFallsBack() {
        SQLiteDatabase.create(null).use { db ->
            db.execSQL("CREATE TABLE messages(seq INTEGER PRIMARY KEY,id TEXT UNIQUE NOT NULL,conversation_id TEXT NOT NULL," +
                "run_id TEXT NOT NULL,role TEXT NOT NULL,history_segments TEXT NOT NULL)")
            RetainedDisplayWindow.install(db)
            ChatRowRevision.install(db)
            val owner = ConversationId("bounded")
            val padding = "a".repeat(1_100_000)
            val original = """[{"message_id":"v1","blocks":["字🙂"],"protocol":["$padding"],"role":"assistant"}]"""
            db.execSQL("INSERT INTO messages VALUES(1,'row','bounded','run','assistant',?)", arrayOf(original))
            fun scan(batch: NearDisplaySegments) = checkNotNull(ChatHistoryIndex.readNear(db, owner, 2L, transfer = batch)).rows.single()
            val batch = NearDisplaySegments()
            val row = scan(batch)
            assertEquals(listOf("v1"), row.segments)
            db.beginTransaction()
            try {
                val segment = checkNotNull(batch.take(db, row)).getJSONObject(0)
                assertEquals("字🙂", segment.getJSONArray("blocks").getString(0))
                assertEquals(0, segment.getJSONArray("protocol").length())
                assertEquals("assistant", segment.getString("role"))
                assertNull(batch.take(db, row))
            } finally { db.endTransaction() }
            val stale = NearDisplaySegments()
            scan(stale)
            db.execSQL("UPDATE messages SET history_segments=?", arrayOf(original.replace("v1", "v2")))
            val fresh = scan(NearDisplaySegments())
            assertEquals(listOf("v2"), fresh.segments)
            db.beginTransaction()
            try { assertNull(stale.take(db, fresh)) } finally { db.endTransaction() }
            val heavy = NearDisplaySegments()
            db.execSQL("UPDATE messages SET history_segments=?", arrayOf(original.replace("字🙂", "b".repeat(24_000))))
            val fallback = scan(heavy)
            assertEquals(listOf("v1"), fallback.segments)
            db.beginTransaction()
            try { assertNull(heavy.take(db, fallback)) } finally { db.endTransaction() }
        }
    }

    fun testLargeSegmentStreamKeepsByteSizeAndRejectsLateMalformedUtf8() {
        SQLiteDatabase.create(null).use { db ->
            db.execSQL("CREATE TABLE messages(id TEXT PRIMARY KEY,history_segments TEXT NOT NULL)")
            val value = "a".repeat(65535) + "🙂数\u0000" + "字".repeat(380_000)
            val raw = value.toByteArray()
            db.execSQL("INSERT INTO messages VALUES('m',CAST(? AS TEXT))", arrayOf(raw))
            db.beginTransaction()
            try {
                val length = db.compileStatement("SELECT ${SQLiteText.historyLengthSql(db)} FROM messages").use {
                    it.simpleQueryForLong()
                }
                assertEquals(raw.size.toLong(), length)
                assertEquals(value, SQLiteText.readSegments(db, "m", length, null) { it.readText() })
                assertEquals(value, SQLiteText.readSegments(db, "m", length + 500, null) { it.readText() })
                db.execSQL("UPDATE messages SET history_segments=CAST(? AS TEXT)", arrayOf(raw.copyOf(raw.size - 1)))
                val error = runCatching {
                    SQLiteText.readSegments(db, "m", length - 1, null) { it.readText() }
                }.exceptionOrNull()
                assertTrue(error is java.nio.charset.CharacterCodingException)
            } finally { db.endTransaction() }
        }
    }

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
            // The four-row preview excludes all eight large owners. Final validation
            // must still reuse them from the preceding visit, on both sides of the page.
            val preview = checkNotNull(cache.near(db, owner, 202L, 4))
            assertEquals(4, preview.rows.size)
            val (validated, partial) = read(preview)
            assertEquals(coldIndex.rows, validated.rows)
            assertEquals(232L, partial.getValue("index_reused_rows"))
            assertEquals(0L, partial.getValue("index_segment_rows"))
            assertEquals(0L, partial.getValue("index_scan_bytes"))
            assertTrue(IndexReadStats().diagnosticFields().isEmpty())
            Log.i("DaiyuHistoryIndexTiming", "fixture=cold $cold")
            Log.i("DaiyuHistoryIndexTiming", "fixture=warm $warm")
        }
    }

    fun testPreviewAndRecentReuseOnlyCurrentRowsAndRebuildEmbeddedUsers() {
        SQLiteDatabase.create(null).use { db ->
            db.execSQL("CREATE TABLE messages(seq INTEGER PRIMARY KEY,id TEXT UNIQUE NOT NULL,conversation_id TEXT NOT NULL," +
                "run_id TEXT NOT NULL,role TEXT NOT NULL,history_segments TEXT NOT NULL)")
            RetainedDisplayWindow.install(db)
            ChatRowRevision.install(db)
            val owner = ConversationId("mixed")
            val cache = RecentHistoryIndexes()
            fun segment(id: String) = """[{"message_id":"$id"}]"""
            fun update(seq: Int, body: String) {
                db.execSQL("UPDATE messages SET history_segments=? WHERE seq=?", arrayOf<Any>(body, seq))
            }
            for (i in 1..6) {
                db.execSQL("INSERT INTO messages VALUES(?,?,'mixed',?,?,?)", arrayOf<Any>(i, "m$i",
                    if (i <= 2) "pair" else "run$i", if (i == 1) "user" else "assistant",
                    if (i == 1) "[]" else segment("m$i")))
            }
            cache.read(db, owner, null, null)
            update(4, segment("fresh")) // Only the preview has this revision.
            val preview = checkNotNull(cache.near(db, owner, 6L, 2))
            update(2, segment("m1")) // Newly hides a cached physical user.
            update(5, "[broken") // Neither candidate is valid.
            val stats = IndexReadStats()
            val result = cache.read(db, owner, preview, stats)
            assertEquals(ChatHistoryIndex.read(db, owner).rows, result.rows)
            assertEquals(listOf("m2", "m3", "m4", "m5", "m6"), result.rows.map { it.id })
            assertEquals(4, stats.reused)
            assertEquals(2, stats.scannedSegments)
            assertEquals(segment("m1").toByteArray().size.toLong() + 7L, stats.scannedBytes)

            // A failed parse cannot become a cache hit. Removing the embedding
            // must also restore the user missing from both candidate lists.
            update(2, segment("m2"))
            val retry = IndexReadStats()
            val restored = cache.read(db, owner, preview, retry)
            assertEquals(ChatHistoryIndex.read(db, owner).rows, restored.rows)
            assertEquals(6, restored.rows.size)
            assertEquals(2, retry.scannedSegments)
            assertEquals(3, retry.reused)
            cache.clear()
            val cleared = IndexReadStats()
            cache.read(db, owner, preview, cleared)
            assertEquals(1, cleared.reused)
        }
    }

    // Same 66-row shape and ~186 MB segment load in both orders. Only index
    // work is timed here; do not treat the fourth page as a rendered frame.
    fun testHeavyColdIndexFirstSixteenAndFinalValidation() {
        val file = java.io.File.createTempFile("index-load-", ".db", instrumentation.targetContext.cacheDir)
        try {
            SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
                db.execSQL("CREATE TABLE messages(seq INTEGER PRIMARY KEY,id TEXT UNIQUE NOT NULL,conversation_id TEXT NOT NULL," +
                    "run_id TEXT NOT NULL,role TEXT NOT NULL,history_segments TEXT NOT NULL)")
                db.execSQL("CREATE INDEX messages_tail ON messages(conversation_id,seq)")
                RetainedDisplayWindow.install(db)
                ChatRowRevision.install(db)
                val owner = ConversationId("bulk")
                db.beginTransaction()
                try {
                    repeat(66) { i ->
                        val n = when {
                            i % 2 == 0 -> 0
                            i >= 52 -> 2048
                            i == 1 -> 30_000_000
                            else -> 6_260_000
                        }
                        val body = if (n == 0) "'[]'" else
                            "'[{\"message_id\":\"r$i\",\"blocks\":[\"' || hex(zeroblob(${n / 2})) || '\"]}]'"
                        db.execSQL("INSERT INTO messages(id,conversation_id,run_id,role,history_segments) VALUES(?,?,?,?,$body)",
                            arrayOf("r$i", owner.value, "run-${i / 2}", if (i % 2 == 0) "user" else "assistant"))
                    }
                    db.setTransactionSuccessful()
                } finally { db.endTransaction() }
                fun scan(progressive: Boolean): ChatHistoryIndex {
                    var near: ChatHistoryIndex? = null
                    val start = System.nanoTime()
                    val times = mutableListOf<Long>()
                    val stats = IndexReadStats()
                    repeat(if (progressive) 16 else 3) {
                        val prior = near
                        val page = checkNotNull(ChatHistoryIndex.readNear(db, owner, prior?.nearLowerBound ?: 65L))
                        near = if (prior == null) page else checkNotNull(prior.prependNear(page))
                        times += (System.nanoTime() - start) / 1000
                    }
                    val index = ChatHistoryIndex.read(db, owner, if (progressive) near else null, stats)
                    val us = (System.nanoTime() - start) / 1000
                    Log.i("DaiyuBulk", "progressive=$progressive pages_us=$times final_us=$us rescanned=${stats.scannedBytes} reused=${stats.reused}")
                    if (progressive) {
                        assertEquals(64, stats.reused)
                        assertTrue(stats.scannedBytes < 4096L)
                    } else assertTrue(stats.scannedBytes > 186_000_000L)
                    assertEquals(66, index.rows.size)
                    assertEquals(listOf("r1"), index.rows[1].segments)
                    return index
                }
                val baseline = scan(false)
                for (progressive in listOf(true, true, false)) assertEquals(baseline.rows, scan(progressive).rows)
            }
        } finally { SQLiteDatabase.deleteDatabase(file) }
    }

    fun testCutSupplementStaysWithItsOwnerAndMediaCannotHoldTheNextPage() {
        SQLiteDatabase.create(null).use { db ->
            db.execSQL("CREATE TABLE messages(seq INTEGER PRIMARY KEY,id TEXT UNIQUE NOT NULL,conversation_id TEXT NOT NULL," +
                "run_id TEXT NOT NULL,role TEXT NOT NULL,history_segments TEXT NOT NULL)")
            db.execSQL("CREATE INDEX messages_tail ON messages(conversation_id,seq)")
            RetainedDisplayWindow.install(db)
            ChatRowRevision.install(db)
            val owner = ConversationId("cut")
            for (i in 1..12) {
                val run = when (i) { 7, 8, 9 -> "split"; else -> "r$i" }
                val history = if (i == 8) """[{"message_id":"a8"},{"message_id":"a9"}]""" else "[]"
                db.execSQL("INSERT INTO messages VALUES(?,?,?,?,?,?)", arrayOf<Any>(i, "a$i", owner.value,
                    run, if (i == 9 || i == 7) "user" else "assistant", history))
            }
            // Fixed cut contains the supplement but not its owner. A larger bounded
            // cut must match the authoritative logical suffix, not duplicate a user.
            assertNull(ChatHistoryIndex.readNear(db, owner, 13L))
            val transfer = NearDisplaySegments()
            val slice = checkNotNull(ChatHistoryIndex.readNear(db, owner, 13L, transfer = transfer))
            assertEquals(NearDisplaySegments.Boundary.ALIGNED, transfer.boundary)
            assertEquals(7L, slice.nearLowerBound)
            val full = ChatHistoryIndex.read(db, owner)
            assertEquals(full.rows.takeLast(5), slice.rows)
            val load = { row: ChatHistoryIndex.Row ->
                IndexedChatHistory.Content(emptyList(), emptyList(), mapOf(row.id to row.run), emptyList(), 10L)
            }
            val near = IndexedChatHistory.prepare(slice, slice.rows.size, {}, load,
                previewOnly = true, prepareMedia = { error("preview waited for media") }, detail = { _, _ -> null })
            var published: IndexedChatHistory? = null
            var passes = 0
            val result = IndexedChatHistory.prepare(full, full.rows.size, {}, load, readySuffix = near,
                beforeMedia = { published = it }, prepareMedia = { all ->
                    passes++
                    val readable = checkNotNull(published)
                    assertTrue(readable.preview)
                    assertEquals(full.rows.size, all.size)
                    all.forEachIndexed { i, row -> assertSame(row, readable.content(i)) }
                    null
                }, detail = { _, _ -> null })
            assertEquals(1, passes)
            assertFalse(result.preview)
            assertSame(near.content(0), result.content(6))
            db.execSQL("""UPDATE messages SET run_id='split',history_segments='[{"message_id":"a7"}]' WHERE seq=1""")
            val unsafe = NearDisplaySegments()
            assertNull(ChatHistoryIndex.readNear(db, owner, 13L, transfer = unsafe))
            assertEquals(NearDisplaySegments.Boundary.AMBIGUOUS, unsafe.boundary)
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
            assertFalse(suffix.nearExhausted)
            assertTrue(joined.nearExhausted)
            val validation = IndexReadStats()
            val verified = ChatHistoryIndex.read(db, owner, joined, validation)
            assertEquals(full.rows, verified.rows)
            assertEquals(5, validation.reused)
            assertEquals(0L, validation.scannedBytes)
            val warm = checkNotNull(ChatHistoryIndex.readNear(db, owner, 12L, 4, verified))
            for (i in 0..3) assertSame(verified.rows[i + 1], warm.rows[i])
            assertNull(suffix.prependNear(suffix))
            assertNull(ChatHistoryIndex.readNear(db, owner, 1L))
            db.execSQL("""UPDATE messages SET history_segments='[{"message_id":"user"}]' WHERE seq=7""")
            val filtered = checkNotNull(ChatHistoryIndex.readNear(db, owner, 12L, 4, verified))
            assertEquals(near()?.rows, filtered.rows)
            assertEquals(ChatHistoryIndex.read(db, owner).rows, ChatHistoryIndex.read(db, owner, joined).rows)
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
