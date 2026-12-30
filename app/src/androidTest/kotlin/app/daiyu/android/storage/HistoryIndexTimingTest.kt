package app.daiyu.android.storage

import android.database.sqlite.SQLiteDatabase
import android.test.InstrumentationTestCase
import android.util.Log
import app.daiyu.android.ui.screens.chat.conversation.IndexedChatHistory
import app.daiyu.android.domain.ConversationId

/** Synthetic-only fixture: no app database, user content, sleeps or performance thresholds. */
@Suppress("DEPRECATION")
class HistoryIndexTimingTest : InstrumentationTestCase() {
    fun testIndexAndNearReadCommittedSnapshotWhileWriterIsHeld() {
        if (android.os.Build.VERSION.SDK_INT < 35) return
        val file = java.io.File.createTempFile("index-wal", ".db", instrumentation.targetContext.cacheDir)
        val pool = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
                check(db.enableWriteAheadLogging())
                db.execSQL("CREATE TABLE messages(seq INTEGER PRIMARY KEY,id TEXT UNIQUE NOT NULL,conversation_id TEXT NOT NULL," +
                    "run_id TEXT NOT NULL,role TEXT NOT NULL,history_segments TEXT NOT NULL,status TEXT,created_at INTEGER)")
                RetainedDisplayWindow.install(db)
                ChatRowRevision.install(db)
                val owner = ConversationId("conv")
                val large = "a".repeat(SQLiteText.CHUNK_BYTES + 50)
                fun history(name: String) = """[{"message_id":"$name","role":"assistant","blocks":[],"protocol":["$large"]}]"""
                db.execSQL("INSERT INTO messages VALUES(1,'r','conv','run','assistant',?,'COMPLETED',123)", arrayOf(history("old")))
                val cache = RecentHistoryIndexes()
                db.beginTransactionNonExclusive()
                val old = try {
                    db.execSQL("UPDATE messages SET history_segments=? WHERE id='r'", arrayOf(history("new")))
                    val future = pool.submit<ChatHistoryIndex> {
                        val near = checkNotNull(cache.near(db, owner, 2L, 4, NearDisplaySegments()))
                        val full = cache.read(db, owner, null, null)
                        assertEquals(listOf("old"), full.rows.single().segments)
                        assertEquals(full.rows, near.rows)
                        full
                    }
                    val result = future.get(10, java.util.concurrent.TimeUnit.SECONDS)
                    val nested = cache.read(db, owner, result, null)
                    assertEquals(listOf("new"), nested.rows.single().segments)
                    assertFalse(nested.belongsTo(db))
                    db.setTransactionSuccessful()
                    result
                } finally { db.endTransaction() }
                val fresh = cache.read(db, owner, old, null).rows.single()
                assertTrue(fresh.revision > old.rows.single().revision)
                assertEquals(listOf("new"), fresh.segments)
            }
        } finally {
            pool.shutdownNow()
            SQLiteDatabase.deleteDatabase(file)
        }
    }

    fun testSliceWriteCostWithMatchedUpdates() {
        SQLiteDatabase.create(null).use { db ->
            db.execSQL("CREATE TABLE messages(id TEXT PRIMARY KEY NOT NULL,role TEXT,status TEXT,history_segments TEXT,created_at INTEGER)")
            db.execSQL("INSERT INTO messages VALUES('r','assistant','COMPLETED','[]',0)")
            val padding = "p".repeat(780_000)
            val text = """[{"message_id":"r","role":"assistant","blocks":[],"protocol":["""" +
                List(8) { padding }.joinToString("\",\"") + "\"]}]"
            val bytes = text.toByteArray().size.toLong()
            HistoryDisplaySlice.install(db)
            repeat(5) { round ->
                for (enabled in if (round % 2 == 0) listOf(false, true) else listOf(true, false)) {
                    if (enabled) HistoryDisplaySlice.install(db) else db.execSQL("DROP TRIGGER IF EXISTS slice_fill_update")
                    db.execSQL("DELETE FROM history_display_slice")
                    val start = System.nanoTime()
                    db.execSQL("UPDATE messages SET history_segments=?", arrayOf(text))
                    val elapsed = (System.nanoTime() - start) / 1000
                    val charge = db.compileStatement("SELECT coalesce(sum(bytes),0) FROM history_display_slice").use { it.simpleQueryForLong() }
                    assertEquals(if (enabled) bytes else 0L, charge)
                    Log.i("SliceWrite", "round=$round enabled=$enabled bytes=$bytes us=$elapsed")
                }
            }
        }
    }

    fun testDisplaySliceRequiresStrictSingleOwnerAndRejectsRewrites() {
        SQLiteDatabase.create(null).use { db ->
            db.execSQL("CREATE TABLE messages(seq INTEGER PRIMARY KEY,id TEXT UNIQUE NOT NULL,conversation_id TEXT NOT NULL," +
                "run_id TEXT NOT NULL,role TEXT NOT NULL,history_segments TEXT NOT NULL,status TEXT,created_at INTEGER)")
            RetainedDisplayWindow.install(db)
            ChatRowRevision.install(db)
            val padding = "a".repeat(1_050_000)
            val head = """[{"message_id":"r","role":"assistant","blocks":["字🙂"],"protocol":[""""
            val tail = """"],"created_at":321}]"""
            val original = head + padding + """","{\"tool\":1}""" + tail
            db.execSQL("INSERT INTO messages VALUES(1,'r','conv','run','assistant',?,'COMPLETED',123)", arrayOf(original))
            HistoryDisplaySlice.install(db)
            fun hit(): HistoryDisplaySlice.Hit? {
                db.beginTransaction()
                return try { HistoryDisplaySlice.read(db, "r") } finally { db.endTransaction() }
            }
            fun write(text: String) = db.execSQL("UPDATE messages SET history_segments=?", arrayOf(text))
            assertNull(hit()) // no scan of old data at open
            write(original)
            val ok = checkNotNull(hit())
            assertEquals(original.toByteArray().size.toLong(), ok.bytes)
            assertEquals(123L, ok.stamp)
            assertEquals(MessageDisplayStore.stripProtocols(original.reader()).toString(), ok.tree.toString())
            val batch = NearDisplaySegments().apply { useSlices = true }
            val owner = ConversationId("conv")
            val page = checkNotNull(ChatHistoryIndex.readNear(db, owner, 2L, transfer = batch))
            assertEquals(1, batch.sliceHits)
            assertEquals(ChatHistoryIndex.read(db, owner).rows, page.rows)
            val fresh = NearDisplaySegments().apply { useSlices = true }
            val row = page.rows.single()
            db.beginTransaction()
            try {
                fresh.restoreSlice(db, row.copy(segmentBytes = row.segmentBytes + 1))
                assertNull(fresh.verifiedSlice(db, row))
                fresh.restoreSlice(db, row)
                assertNull(fresh.verifiedSlice(db, row.copy(revision = row.revision + 1)))
                val restored = checkNotNull(fresh.verifiedSlice(db, row))
                assertSame(restored.tree, fresh.take(db, row))
                assertNull(fresh.take(db, row))
            } finally { db.endTransaction() }
            db.execSQL("UPDATE messages SET created_at=45")
            assertNull(hit())
            val replacement = ChatHistoryIndex.read(db, owner).rows.single()
            db.beginTransaction()
            try { assertNull(batch.take(db, replacement)) } finally { db.endTransaction() }
            for (bad in listOf("\\q", "\u0000", "\n", "\"],\"other\":[\"", "\"x\"")) {
                write(head + padding + bad + tail)
                assertNull("bad suffix: ${bad.map { it.code }}", hit())
            }
            write(original.replace("\"assistant\"", "\"user\"")); assertNull(hit())
            write(original.replace("\"blocks\"", "\"other\"")); assertNull(hit())
            write(original.replace("\"r\"", "\"other\"")); assertNull(hit())
            write(original.dropLast(1)); assertNull(hit())
            write(original.replace("\"blocks\":[\"字🙂\"]", "\"blocks\":[{\"a\":2,\"protocol\":[\"$padding\"]}]")); assertNull(hit())
            val old = head + padding + "字\"]}]"
            write(old); assertNull(hit())
            db.beginTransaction()
            try {
                HistoryDisplaySlice.remember(db, "r", old.toByteArray().size.toLong(), 45L,
                    MessageDisplayStore.stripProtocols(old.reader()))
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
            assertNotNull(hit())
            db.execSQL("DELETE FROM messages"); assertNull(hit())
            Log.i("SliceWrite", "strictOwnerAndInvalidation=passed invalidSuffixes=5")
        }
    }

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
            // Split the escape at the direct projection block boundary. The last
            // non-protocol field and the owner's actual bytes must still be read.
            val head = """[{"message_id":"v1","protocol":["""".toByteArray()
            val pad = ByteArray(262143 - head.size) { 97 }
            val tail = (padding + """"],"blocks":["尾🙂"]}]""").toByteArray()
            fun rewrite(part: ByteArray) {
                db.execSQL("UPDATE messages SET history_segments=CAST(? AS TEXT)", arrayOf(head + pad + part + tail))
            }
            rewrite("\\u0041".toByteArray())
            val seam = NearDisplaySegments(traceFirst = true)
            val valid = scan(seam)
            assertEquals(listOf("v1"), valid.segments)
            db.beginTransaction()
            try {
                val body = checkNotNull(seam.take(db, valid)).getJSONObject(0)
                assertEquals("尾🙂", body.getJSONArray("blocks").getString(0))
            } finally { db.endTransaction() }
            rewrite(byteArrayOf(0xc2.toByte(), 97, 0x80.toByte()))
            val invalid = NearDisplaySegments()
            val rejected = scan(invalid)
            assertTrue(rejected.segments.isEmpty())
            db.beginTransaction()
            try { assertNull(invalid.take(db, rejected)) } finally { db.endTransaction() }
            db.execSQL("UPDATE messages SET history_segments=?", arrayOf(original))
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

            assertEquals(0, batch.metadataFallbacks)
            assertEquals(1, heavy.metadataFallbacks)
            // IDs after the exhausted display budget, including a later key and
            // a repeated owner, must still be scanned through the last SQL chunk.
            val longBody = "字🙂".repeat(6000)
            val across = """[{"blocks":["$longBody"],"message_id":"late","protocol":["$padding"]},
                {"message_id":"next","protocol":[]},{"message_id":"late"}]"""
            db.execSQL("UPDATE messages SET history_segments=?", arrayOf(across))
            val delayed = NearDisplaySegments()
            val afterLimit = scan(delayed)
            assertEquals(listOf("late", "next", "late"), afterLimit.segments)
            assertEquals(1, delayed.metadataFallbacks)
            db.beginTransaction()
            try { assertNull(delayed.take(db, afterLimit)) } finally { db.endTransaction() }
            db.beginTransaction()
            try {
                val stats = IndexReadStats()
                val bytes = across.toByteArray().size.toLong()
                val ids = SQLiteText.readSegments<List<String>>(db, "row", bytes, stats, displayProjection = true,
                    onBudget = { ChatHistoryIndex.scanIds(it, "row") }) { r ->
                    check(r.read() == '['.code)
                    throw NearDisplaySegments.BudgetExceeded()
                }
                assertEquals(afterLimit.segments, ids)
                assertEquals(1, stats.segmentStarts)
                val cancel = java.util.concurrent.CancellationException()
                val failure = runCatching {
                    SQLiteText.readSegments<Unit>(db, "row", bytes, stats, displayProjection = true,
                        onBudget = { throw cancel }) { throw NearDisplaySegments.BudgetExceeded() }
                }.exceptionOrNull()
                assertSame(cancel, failure)
                assertEquals(2, stats.segmentStarts)
                val signal = android.os.OperationCanceledException()
                val aborted = runCatching {
                    SQLiteText.readSegments<Unit>(db, "row", bytes, stats, displayProjection = true,
                        onBudget = { error("cancellation must not retry") }) { throw signal }
                }.exceptionOrNull()
                assertSame(signal, aborted)
                assertEquals(3, stats.segmentStarts)
            } finally { db.endTransaction() }
            val tooMany = (0..9).joinToString(",", "[", "]") {
                val body = if (it == 9) padding else "x"
                """{"protocol":["$body"],"message_id":"i$it"}"""
            }
            db.execSQL("UPDATE messages SET history_segments=?", arrayOf(tooMany))
            val skipLimit = NearDisplaySegments()
            assertEquals((0..9).map { "i$it" }, scan(skipLimit).segments)
            assertEquals(1, skipLimit.metadataFallbacks)
            // No partial IDs even if only the last byte is corrupt.
            db.execSQL("UPDATE messages SET history_segments=CAST(? AS TEXT)", arrayOf(across.toByteArray() + 0xc2.toByte()))
            val broken = NearDisplaySegments()
            assertTrue(scan(broken).segments.isEmpty())
            assertEquals(1, broken.metadataFallbacks)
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
                // Same scratch, fresh decoder: valid split scalar, truncated tail,
                // then a different shorter row. Check cleanup even on failure.
                val scratch = SQLiteText.IndexScratch()
                fun scan(bytes: ByteArray): String? {
                    db.execSQL("UPDATE messages SET history_segments=CAST(? AS TEXT)", arrayOf(bytes))
                    return SQLiteText.readSegments(db, "m", bytes.size.toLong(), null, indexScratch = scratch) { it.readText() }
                }
                val split = "z".repeat(65535) + "🙂"
                val slab = scratch.slab
                assertEquals(split, scan(split.toByteArray()))
                assertTrue(slab.all { it == 0.toByte() })
                val truncated = split.toByteArray().let { it.copyOf(it.size - 1) }
                assertTrue(runCatching { scan(truncated) }.exceptionOrNull() is java.nio.charset.CharacterCodingException)
                assertTrue(slab.all { it == 0.toByte() })
                assertEquals(value, scan(raw))
                assertEquals("w".repeat(65536), scan(ByteArray(65536) { 119 }))
                assertSame(slab, scratch.slab)
                assertTrue(slab.all { it == 0.toByte() })
            } finally { db.endTransaction() }
        }
    }

    fun testWideDisplayBudgetRestartsFromZeroAndRejectsLateDamage() {
        SQLiteDatabase.create(null).use { db ->
            db.execSQL("CREATE TABLE messages(id TEXT PRIMARY KEY,history_segments TEXT NOT NULL)")
            val space = 8 * SQLiteText.CHUNK_BYTES
            db.execSQL("INSERT INTO messages VALUES('m','[' || replace(hex(zeroblob($space / 2)), '0', ' ') || ']')")
            db.beginTransaction()
            try {
                val bytes = space + 2L
                val stats = IndexReadStats()
                var projections = 0
                var scans = 0
                fun consume(source: java.io.Reader): Long {
                    assertEquals('['.code, source.read())
                    val part = CharArray(8192)
                    var seen = 1L
                    var last = ' '
                    while (true) {
                        val n = source.read(part)
                        if (n == -1) break
                        last = part[n - 1]
                        seen += n
                    }
                    assertEquals(']', last)
                    return seen
                }
                val result = SQLiteText.readSegments<Long>(db, "m", bytes, stats, displayProjection = true,
                    onBudget = { scans++; consume(it) }) { reader ->
                    projections++
                    assertEquals('['.code, reader.read())
                    throw NearDisplaySegments.BudgetExceeded()
                }
                assertEquals(bytes, checkNotNull(result))
                assertEquals(1, projections); assertEquals(1, scans)
                assertEquals(1, stats.segmentStarts)
                val ordinary = IndexReadStats()
                assertEquals(bytes, checkNotNull(SQLiteText.readSegments(db, "m", bytes + 500, ordinary, read = ::consume)))
                Log.i("DaiyuHistoryIndexTiming", "fixture=wide bytes=$bytes mapped=${stats.mappedDisplayBytes} ordinary=${ordinary.mappedDisplayBytes}")
                if (android.os.Build.VERSION.SDK_INT < 35 && HistoryRange.canMapCopy) {
                    // Distinguish a genuinely unavailable descriptor from silently not using it.
                    val supported = SQLiteText.rawMessageCopy(db, "m", "history_segments", bytes, {}) { _, _ -> true }
                    if (supported == true) assertEquals(bytes, stats.mappedDisplayBytes)
                }
                if (stats.mappedDisplayBytes != 0L) {
                    assertEquals(bytes, stats.mappedDisplayBytes)
                    assertEquals(bytes, ordinary.mappedDisplayBytes)
                }
                var calls = 0
                val nullable = SQLiteText.readSegments<String?>(db, "m", bytes, null) { calls++; consume(it); null }
                assertNull(nullable); assertEquals(1, calls)
                val cancelled = runCatching {
                    SQLiteText.readSegments<Long>(db, "m", bytes, null, displayProjection = true,
                        onBudget = { error("cancelled_consumer_restarted") }) { throw java.util.concurrent.CancellationException() }
                }.exceptionOrNull()
                assertTrue(cancelled is java.util.concurrent.CancellationException)
                db.execSQL("UPDATE messages SET history_segments=CAST(history_segments || x'E2' AS TEXT)")
                val broken = runCatching {
                    SQLiteText.readSegments<Long>(db, "m", bytes + 1, null, displayProjection = true,
                        onBudget = ::consume) { throw NearDisplaySegments.BudgetExceeded() }
                }.exceptionOrNull()
                assertTrue(broken is java.nio.charset.CharacterCodingException)
            } finally { db.endTransaction() }
        }
    }

    fun testPartialNearHintsSurviveInterruptedBuildButNeverReplaceFreshValidation() {
        SQLiteDatabase.create(null).use { db ->
            db.execSQL("CREATE TABLE messages(seq INTEGER PRIMARY KEY,id TEXT UNIQUE NOT NULL,conversation_id TEXT NOT NULL," +
                "run_id TEXT NOT NULL,role TEXT NOT NULL,history_segments TEXT NOT NULL)")
            RetainedDisplayWindow.install(db)
            ChatRowRevision.install(db)
            val cache = RecentHistoryIndexes()
            val id = ConversationId("handoff")
            fun put(seq: Int, name: String) {
                val value = """'[{"message_id":"$name","blocks":["' || hex(zeroblob(530000)) || '"]}]'"""
                db.execSQL("INSERT OR REPLACE INTO messages VALUES($seq,'r$seq','handoff','run$seq','assistant',$value)")
            }
            for (i in 1..4) put(i, "s$i")
            // Two near reads commit. No final index is published by that reader.
            val tail = checkNotNull(cache.near(db, id, 5L, 1))
            val middle = checkNotNull(cache.near(db, id, 4L, 2))
            val one = middle.rows.first().segmentBytes
            assertTrue(one > SQLiteText.CHUNK_BYTES)
            val first = IndexReadStats()
            val index = cache.read(db, id, tail, first)
            assertEquals(one, first.scannedBytes)
            assertEquals(2L * one, first.cachedBytes)
            assertEquals(3L * one, first.reusedBytes)
            assertSame(middle.rows.first(), index.rows[1])
            assertSame(tail.rows.single(), index.rows.last())
            assertEquals(ChatHistoryIndex.read(db, id).rows, index.rows)
            put(2, "xx")
            db.execSQL("DELETE FROM messages WHERE seq=3")
            val changed = IndexReadStats()
            val next = cache.read(db, id, tail, changed)
            assertEquals(listOf(1L, 2L, 4L), next.rows.map { it.seq })
            assertEquals(listOf("xx"), next.rows[1].segments)
            assertEquals(one, changed.scannedBytes)
            assertEquals(one, changed.cachedBytes)
            cache.clear()
            db.beginTransaction()
            try {
                put(2, "yy")
                assertFalse(checkNotNull(cache.near(db, id, 3L, 1)).belongsTo(db))
            } finally { db.endTransaction() }
            val cleared = IndexReadStats()
            val clean = cache.read(db, id, null, cleared)
            assertEquals(0L, cleared.cachedBytes)
            assertEquals(3L * one, cleared.scannedBytes)
            assertEquals(next.rows, clean.rows)
            Log.i("DaiyuHistoryIndexTiming", "fixture=handoff full=${4 * one} scanned=${first.scannedBytes} cached=${first.cachedBytes}")
        }
    }

    fun testLargeOwnerComparesLastSlabAndRestartsFromOriginalBytes() {
        SQLiteDatabase.create(null).use { db ->
            db.execSQL("CREATE TABLE messages(id TEXT PRIMARY KEY,blocks TEXT NOT NULL)")
            val text = "a".repeat(SQLiteText.CHUNK_BYTES + 79) + "尾🙂"
            val block = org.json.JSONObject().put("type", "text").put("text", text)
            val expected = org.json.JSONArray().put(block)
            val segments = org.json.JSONArray().put(org.json.JSONObject().put("message_id", "m")
                .put("role", "assistant").put("blocks", expected))
            val body = CheckpointJsonWriter.MessageColumnText().write(expected)
            db.beginTransaction()
            try {
                fun read(value: String): org.json.JSONArray {
                    db.execSQL("INSERT OR REPLACE INTO messages VALUES('m',?)", arrayOf(value))
                    return DisplayOwnerBlocks.read(db, "m", segments)
                }
                assertSame(block, read(body).getJSONObject(0))
                val changed = read(body.replace("尾", "新")).getJSONObject(0)
                assertNotSame(block, changed)
                assertEquals(text.replace("尾", "新"), changed.getString("text"))
                val padded = read(body + " ").getJSONObject(0)
                assertNotSame(block, padded)
                assertEquals(text, padded.getString("text"))
                assertTrue(runCatching { read(body + "!") }.isFailure)
                db.execSQL("UPDATE messages SET blocks=CAST(CAST(? AS BLOB) || X'F09F' AS TEXT)", arrayOf(body))
                assertTrue(runCatching { DisplayOwnerBlocks.read(db, "m", segments) }.isFailure)
                assertSame(block, read(body).getJSONObject(0))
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
            assertTrue(IndexReadStats().diagnosticFields().isEmpty())
            Log.i("DaiyuHistoryIndexTiming", "fixture=cold $cold")
            Log.i("DaiyuHistoryIndexTiming", "fixture=warm $warm")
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
