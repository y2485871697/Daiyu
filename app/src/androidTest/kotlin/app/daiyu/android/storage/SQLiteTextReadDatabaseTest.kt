package app.daiyu.android.storage

import android.content.ContentValues
import android.database.sqlite.SQLiteCursor
import android.database.sqlite.SQLiteDatabase
import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.test.InstrumentationTestCase
import app.daiyu.android.domain.ConversationId
import app.daiyu.android.domain.Message
import app.daiyu.android.domain.MessageBlock
import app.daiyu.android.domain.MessageId
import app.daiyu.android.domain.RunId
import app.daiyu.android.domain.RunStatus

@Suppress("DEPRECATION")
class SQLiteTextReadDatabaseTest : InstrumentationTestCase() {
    private fun <T> withDatabase(factory: SQLiteDatabase.CursorFactory? = null,
        block: (SQLiteDatabase) -> T): T = SQLiteDatabase.create(factory).use { db ->
        db.execSQL("CREATE TABLE messages(id TEXT PRIMARY KEY,blocks TEXT)")
        block(db)
    }

    private fun put(db: SQLiteDatabase, text: String?) {
        val values = ContentValues().apply {
            put("id", "m")
            if (text == null) putNull("blocks") else put("blocks", text)
        }
        db.insertWithOnConflict("messages", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    private fun read(db: SQLiteDatabase, maxBytes: Long = 64L * 1024 * 1024,
        cancellation: CancellationSignal? = null) = SQLiteText.read(db, "messages", "blocks", "id", "m", maxBytes, cancellation)

    fun testNullEmptySmallAndCrossChunkUtf8PreserveExactValue() = withDatabase { db ->
        for (text in listOf(null, "", "\u0000", "a".repeat(65536), "a".repeat(65535) + "🙂数\u0000",
            "a".repeat(SQLiteText.CHUNK_BYTES), "a".repeat(SQLiteText.CHUNK_BYTES - 1) + "🙂数\u0000",
            "数🙂".repeat(340_000))) {
            put(db, text)
            assertEquals(text, read(db))
        }
    }

    fun testMultiMiBReadUsesOneSqlQueryPerChunkAndKeepsEveryByte() {
        var queries = 0
        val factory = SQLiteDatabase.CursorFactory { _, driver, editTable, query ->
            queries++
            SQLiteCursor(driver, editTable, query)
        }
        withDatabase(factory) { db ->
            val text = "a".repeat(SQLiteText.CHUNK_BYTES - 1) + "🙂数\u0000" + "数🙂".repeat(340_000) + " \n"
            val bytes = text.toByteArray(Charsets.UTF_8)
            put(db, text)
            queries = 0
            val actual = read(db, bytes.size.toLong())
            assertEquals(text, actual)
            assertTrue(bytes.contentEquals(actual!!.toByteArray(Charsets.UTF_8)))
            assertEquals((bytes.size + SQLiteText.CHUNK_BYTES - 1) / SQLiteText.CHUNK_BYTES, queries)
            assertEquals(4, queries)
            assertTrue(queries * 8 <= (bytes.size + 65535) / 65536)
            queries = 0
            assertTrue(runCatching { read(db, bytes.size - 1L) }.exceptionOrNull() is IllegalArgumentException)
            assertEquals(1, queries)
        }
    }

    fun testCancellationDuringContinuationDoesNotReturnPartialText() {
        val cancellation = CancellationSignal()
        var queries = 0
        var cancelDuringRead = false
        val factory = SQLiteDatabase.CursorFactory { _, driver, editTable, query ->
            if (++queries == 2 && cancelDuringRead) cancellation.cancel()
            SQLiteCursor(driver, editTable, query)
        }
        withDatabase(factory) { db ->
            put(db, "a".repeat(SQLiteText.CHUNK_BYTES + 1))
            queries = 0
            cancelDuringRead = true
            assertTrue(runCatching { read(db, cancellation = cancellation) }.exceptionOrNull() is OperationCanceledException)
            assertEquals(2, queries)
        }
    }

    fun testMissingOverBudgetAndInvalidUtf8RemainRejected() = withDatabase { db ->
        assertTrue(runCatching { read(db) }.exceptionOrNull() is IllegalStateException)
        put(db, "数🙂")
        assertEquals("数🙂", read(db, 7))
        assertTrue(runCatching { read(db, 6) }.exceptionOrNull() is IllegalArgumentException)
        for (size in listOf(0L, 64L * 1024 * 1024 + 1)) {
            assertTrue(runCatching { read(db, size) }.exceptionOrNull() is IllegalArgumentException)
        }
        for (prefix in listOf(0, 65535, SQLiteText.CHUNK_BYTES - 1, SQLiteText.CHUNK_BYTES)) {
            val invalid = ByteArray(prefix) { 0x61 } + byteArrayOf(0xf0.toByte(), 0x9f.toByte(), 0x99.toByte())
            db.execSQL("UPDATE messages SET blocks=CAST(? AS TEXT) WHERE id='m'", arrayOf(invalid))
            assertTrue(runCatching { read(db) }.exceptionOrNull() is java.nio.charset.CharacterCodingException)
        }
        db.execSQL("UPDATE messages SET blocks=CAST(X'FF' AS TEXT) WHERE id='m'")
        assertTrue(runCatching { read(db) }.exceptionOrNull() is java.nio.charset.CharacterCodingException)
    }

    fun testCancellationAndFieldWhitelistRemainEnforced() = withDatabase { db ->
        put(db, "value")
        val cancelled = CancellationSignal().apply { cancel() }
        assertTrue(runCatching { read(db, cancellation = cancelled) }.exceptionOrNull() is OperationCanceledException)
        assertTrue(runCatching { SQLiteText.read(db, "messages", "id", "id", "m") }
            .exceptionOrNull() is IllegalArgumentException)
    }

    fun testCheckpointReaderConsumesExactBlobAndLeavesOuterTransactionUsable() = withDatabase { db ->
        db.execSQL("CREATE TABLE runtime_checkpoints(message_id TEXT PRIMARY KEY, payload TEXT)")
        val value = "a".repeat(SQLiteText.CHUNK_BYTES - 7) + "🙂数" + "z".repeat(65_535) + "\n\"\\"
        val data = org.json.JSONObject().put("v", value).put("n", 4294967301L).toString().toByteArray()
        db.execSQL("INSERT INTO runtime_checkpoints VALUES('m', CAST(? AS TEXT))", arrayOf(data))
        fun readBlob(n: Int) = SQLiteText.withCheckpointReader(db, "m", n, RunCheckpointCodec::parseStorage)
        assertTrue(runCatching { readBlob(data.size) }.exceptionOrNull() is IllegalStateException)
        db.beginTransactionNonExclusive()
        try {
            val parsed = readBlob(data.size)
            assertEquals(value, parsed.getString("v"))
            assertEquals(4294967301L, parsed.getLong("n"))
            assertTrue(runCatching { readBlob(data.size - 1) }.isFailure)
            assertTrue(runCatching { readBlob(data.size + 1) }.isFailure)
            assertTrue(runCatching { SQLiteText.withCheckpointReader(db, "m", data.size) { it.read() } }.isFailure)
            for (tail in listOf(byteArrayOf(-16, -97, -103), " {}".toByteArray(), byteArrayOf(0))) {
                db.execSQL("UPDATE runtime_checkpoints SET payload=CAST(? AS TEXT)", arrayOf(data + tail))
                assertTrue(runCatching { readBlob(data.size + tail.size) }.isFailure)
                assertTrue(db.inTransaction())
            }
            db.execSQL("UPDATE runtime_checkpoints SET payload=CAST(? AS TEXT)", arrayOf(data))
            assertEquals(value, readBlob(data.size).getString("v"))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    // Same SQLite row, same process, alternating paths. Each decoded leaf is
    // 8K..64K, so the previous 64K-only reader had no eligible owner hits.
    // One stale last character in every eight keeps the miss path exercised.
    fun testMediumCheckpointReceiptsAcrossTheCursorBoundary() = withDatabase { db ->
        db.execSQL("CREATE TABLE runtime_checkpoints(message_id TEXT PRIMARY KEY, payload TEXT)")
        val directory = java.io.File(instrumentation.targetContext.getExternalFilesDir(null),
            "visual-diagnostics/checkpoint-leaves").apply { check(isDirectory || mkdirs()) }
        val report = java.io.File(directory, "medium.csv")
        report.writeText("pass,optimized,bytes,count,allocated,gc,ns,shared,heapBefore,heapAfter,heapHigh,samples\n")
        fun stat(key: String) = checkNotNull(android.os.Debug.getRuntimeStat("art.gc.$key")?.toLongOrNull())
        fun used() = Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() }
        val body = "a".repeat(8191) + "🙂" + "文".repeat(6500) + "q".repeat(23420) + "\\\n\""
        for (count in listOf(17, 120)) {
            val values = List(count) { "receipt:$it:$body!" }
            val hints = values.mapIndexed { i, v -> if (i % 8 == 0) v.dropLast(1) + "?" else v }
            val owner = Message(MessageId("m"), ConversationId("c"), RunId("r"), Message.ASSISTANT_ROLE,
                hints.mapIndexed { i, v -> MessageBlock.Text("t$i", v) }, RunStatus.RUNNING)
            db.execSQL("INSERT OR REPLACE INTO runtime_checkpoints VALUES('m',?)", arrayOf("{\"items\":["))
            values.forEachIndexed { i, value ->
                db.execSQL("UPDATE runtime_checkpoints SET payload=payload||?",
                    arrayOf((if (i == 0) "" else ",") + org.json.JSONObject.quote(value)))
            }
            db.execSQL("UPDATE runtime_checkpoints SET payload=payload||'],\"n\":4294967301}'")
            val bytes = db.compileStatement("SELECT length(CAST(payload AS BLOB)) FROM runtime_checkpoints").use {
                it.simpleQueryForLong().toInt()
            }
            assertTrue(bytes >= SQLiteText.CHECKPOINT_STREAM_BYTES)
            assertEquals(count == 17, bytes < SQLiteText.CHUNK_BYTES)
            db.beginTransactionNonExclusive()
            try {
                fun measure(pass: Int, optimized: Boolean) {
                    // Some older runtimes report a *negative* allocation delta across GC.
                    // Independently sample used heap, including both endpoints, with
                    // identical observation on each path. No forced GC or input change.
                    val ready = java.util.concurrent.CountDownLatch(1)
                    val done = java.util.concurrent.atomic.AtomicBoolean(false)
                    var high = 0L
                    var samples = 0
                    val sampler = kotlin.concurrent.thread(isDaemon = true, name = "checkpoint-heap-sample") {
                        ready.countDown()
                        while (!done.get()) {
                            high = maxOf(high, used())
                            samples++
                            Thread.sleep(1L)
                        }
                    }
                    val root: org.json.JSONObject
                    val before: Long
                    val after: Long
                    val ns: Long
                    val allocated: Long
                    val cycles: Long
                    try {
                        check(ready.await(5, java.util.concurrent.TimeUnit.SECONDS))
                        val gc = stat("gc-count")
                        val startBytes = stat("bytes-allocated")
                        before = used()
                        val start = System.nanoTime()
                        root = if (!optimized && bytes < SQLiteText.CHUNK_BYTES)
                            RunCheckpointCodec.parseText(checkNotNull(SQLiteText.read(db, "runtime_checkpoints", "payload", "message_id", "m")))
                        else SQLiteText.withCheckpointReader(db, "m", bytes) {
                            RunCheckpointCodec.parseStorage(it, if (optimized) owner else null)
                        }
                        ns = System.nanoTime() - start
                        after = used()
                        allocated = stat("bytes-allocated") - startBytes
                        cycles = stat("gc-count") - gc
                    } finally {
                        done.set(true)
                        sampler.join(5000)
                        check(!sampler.isAlive)
                    }
                    high = maxOf(before, high, after)
                    val items = root.getJSONArray("items")
                    assertEquals(count, items.length())
                    assertEquals(4294967301L, root.getLong("n"))
                    var shared = 0
                    for (i in values.indices) {
                        val actual = items.getString(i)
                        assertTrue("decoded receipt $i", values[i] == actual)
                        if (hints[i] === actual) shared++
                    }
                    assertEquals(if (optimized) values.indices.count { it % 8 != 0 } else 0, shared)
                    report.appendText("$pass,$optimized,$bytes,$count,$allocated,$cycles,$ns,$shared,$before,$after,$high,$samples\n")
                }
                measure(-2, false); measure(-1, true)
                for (pass in 0..7) measure(pass, pass % 4 in 1..2)
                db.execSQL("UPDATE runtime_checkpoints SET payload=CAST(payload||X'FF' AS TEXT)")
                assertTrue(runCatching { SQLiteText.withCheckpointReader(db, "m", bytes + 1) {
                    RunCheckpointCodec.parseStorage(it, owner)
                } }.isFailure)
                assertTrue(db.inTransaction())
            } finally { db.endTransaction() }
        }
    }

    fun testCheckpointEscapedLeafReadUsesExactObjectsWithoutTrustingCaller() = withDatabase { db ->
        val values = List(6) { "$it:" + "段落🙂\"\\\n".repeat(120_000) }
        val owner = Message(MessageId("m"), ConversationId("c"), RunId("r"), Message.ASSISTANT_ROLE,
            values.mapIndexed { i, value -> MessageBlock.Text("t$i", value) }, RunStatus.RUNNING)
        db.execSQL("CREATE TABLE runtime_checkpoints(message_id TEXT PRIMARY KEY, payload TEXT)")
        // Assemble in SQLite so the measurement does not need an additional full JSON string.
        db.execSQL("INSERT INTO runtime_checkpoints VALUES('m', ?)", arrayOf("{\"values\":["))
        values.forEachIndexed { i, v -> db.execSQL("UPDATE runtime_checkpoints SET payload=payload||?",
            arrayOf((if (i == 0) "" else ",") + org.json.JSONObject.quote(v))) }
        db.execSQL("UPDATE runtime_checkpoints SET payload=payload||']}'")
        val bytes = db.compileStatement("SELECT length(CAST(payload AS BLOB)) FROM runtime_checkpoints").use {
            it.simpleQueryForLong().toInt()
        }
        val directory = java.io.File(instrumentation.targetContext.getExternalFilesDir(null),
            "visual-diagnostics/checkpoint-leaves").apply { check(isDirectory || mkdirs()) }
        val report = java.io.File(directory, "reads.csv")
        report.writeText("pass,borrow,bytes,allocated,gc,ns,shared\n")
        fun stat(k: String) = checkNotNull(android.os.Debug.getRuntimeStat("art.gc.$k")?.toLongOrNull())
        db.beginTransactionNonExclusive()
        try {
            listOf(false, true, true, false).forEachIndexed { pass, borrow ->
                val gc = stat("gc-count")
                val before = stat("bytes-allocated")
                val start = System.nanoTime()
                val items = SQLiteText.withCheckpointReader(db, "m", bytes) { source ->
                    RunCheckpointCodec.parseStorage(source, if (borrow) owner else null)
                }.getJSONArray("values")
                val ns = System.nanoTime() - start
                val allocated = stat("bytes-allocated") - before
                val cycles = stat("gc-count") - gc
                assertEquals(values.size, items.length())
                var shared = 0
                values.forEachIndexed { i, expected ->
                    val actual = items.getString(i)
                    assertTrue("leaf $i differs", expected == actual)
                    if (expected === actual) shared++
                }
                assertEquals(if (borrow) values.size else 0, shared)
                report.appendText("$pass,$borrow,$bytes,$allocated,$cycles,$ns,$shared\n")
            }
            // Same size, change the very last character of the final string, not its header.
            val wrong = owner.copy(blocks = listOf(MessageBlock.Text("t", values.last().dropLast(1) + "!")))
            val result = SQLiteText.withCheckpointReader(db, "m", bytes) { RunCheckpointCodec.parseStorage(it, wrong) }
            assertTrue(result.getJSONArray("values").getString(values.lastIndex) == values.last())
            db.execSQL("UPDATE runtime_checkpoints SET payload=CAST(payload||X'FF' AS TEXT)")
            assertTrue(runCatching { SQLiteText.withCheckpointReader(db, "m", bytes + 1) {
                RunCheckpointCodec.parseStorage(it, owner)
            } }.isFailure)
            assertTrue(db.inTransaction())
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    fun testCheckpointSharedHeadersKeepTheExactLeafWithoutASecondBuilder() = withDatabase { db ->
        // Same DB rows, same JSON reader, identical prefix until the last escape.
        // Only the set of already-held, immutable candidate strings varies.
        val header = "回执🙂\"\\\n".repeat(90_000)
        val leaves = List(6) { header + "\t" + it }
        val owner = Message(MessageId("m"), ConversationId("c"), RunId("r"), Message.ASSISTANT_ROLE,
            leaves.mapIndexed { i, v -> MessageBlock.Text("t$i", v) }, RunStatus.RUNNING)
        val firstOnly = owner.copy(blocks = listOf(owner.blocks.last()))
        db.execSQL("CREATE TABLE runtime_checkpoints(message_id TEXT PRIMARY KEY, payload TEXT)")
        db.execSQL("INSERT INTO runtime_checkpoints VALUES('m', ?)", arrayOf("{\"values\":["))
        leaves.forEachIndexed { i, v -> db.execSQL("UPDATE runtime_checkpoints SET payload=payload||?",
            arrayOf((if (i == 0) "" else ",") + org.json.JSONObject.quote(v))) }
        db.execSQL("UPDATE runtime_checkpoints SET payload=payload||']}'")
        val bytes = db.compileStatement("SELECT length(CAST(payload AS BLOB)) FROM runtime_checkpoints").use {
            it.simpleQueryForLong().toInt()
        }
        val directory = java.io.File(instrumentation.targetContext.getExternalFilesDir(null),
            "visual-diagnostics/checkpoint-leaves").apply { check(isDirectory || mkdirs()) }
        val out = java.io.File(directory, "headers.csv")
        out.writeText("pass,candidates,bytes,allocated,gc,ns,shared\n")
        fun stat(key: String) = checkNotNull(android.os.Debug.getRuntimeStat("art.gc.$key")?.toLongOrNull())
        db.beginTransactionNonExclusive()
        try {
            listOf(firstOnly, owner, owner, firstOnly).forEachIndexed { pass, available ->
                val beforeGc = stat("gc-count")
                val before = stat("bytes-allocated")
                val start = System.nanoTime()
                val values = SQLiteText.withCheckpointReader(db, "m", bytes) {
                    RunCheckpointCodec.parseStorage(it, available)
                }.getJSONArray("values")
                val elapsed = System.nanoTime() - start
                val allocated = stat("bytes-allocated") - before
                val cycles = stat("gc-count") - beforeGc
                assertEquals(leaves.size, values.length())
                leaves.forEachIndexed { i, leaf -> assertTrue(leaf == values.getString(i)) }
                val shared = leaves.indices.count { leaves[it] === values.getString(it) }
                assertEquals(available.blocks.size, shared)
                out.appendText("$pass,${available.blocks.size},$bytes,$allocated,$cycles,$elapsed,$shared\n")
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    // Same synthetic 32 MiB column for both readers. This isolates SQL through JSON parsing,
    // not the domain object graph, process-death recovery or a full application memory peak.
    fun testCheckpointColumn32MiBReadComparison() = withDatabase { db ->
        val bytes = 32 * 1024 * 1024
        val count = 256
        val item = "a".repeat(bytes / count - 4)
        val padding = " ".repeat(count - 11) // envelope plus (item, quotes, comma) minus last comma
        db.execSQL("CREATE TABLE runtime_checkpoints(message_id TEXT PRIMARY KEY, payload TEXT)")
        db.execSQL("""WITH RECURSIVE seq(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM seq WHERE n < 256)
            INSERT INTO runtime_checkpoints SELECT 'm', '{"items":[' || group_concat('"' || ? || '"') || ']}' || ? FROM seq""",
            arrayOf(item, padding))
        val rt = Runtime.getRuntime()
        fun used() = rt.totalMemory() - rt.freeMemory()
        fun stat(key: String) = checkNotNull(android.os.Debug.getRuntimeStat("art.gc.$key")?.toLongOrNull())
        fun measure(pass: Int, stream: Boolean) {
            val started = java.util.concurrent.CountDownLatch(1)
            val done = java.util.concurrent.CountDownLatch(1)
            var samples = 0
            var high = 0L
            val before = used()
            val gc = stat("gc-count")
            val allocated = stat("bytes-allocated")
            val sampler = kotlin.concurrent.thread(name = "checkpoint-comparison") {
                do {
                    high = maxOf(high, used())
                    samples++
                    started.countDown()
                } while (!done.await(5, java.util.concurrent.TimeUnit.MILLISECONDS))
            }
            val start = System.nanoTime()
            val parsed = try {
                check(started.await(5, java.util.concurrent.TimeUnit.SECONDS))
                if (stream) SQLiteText.withCheckpointReader(db, "m", bytes, RunCheckpointCodec::parseStorage)
                else RunCheckpointCodec.parseText(checkNotNull(SQLiteText.read(db, "runtime_checkpoints", "payload", "message_id", "m")))
            } finally {
                done.countDown()
                sampler.join(5_000)
                check(!sampler.isAlive)
            }
            val elapsed = System.nanoTime() - start
            val after = used()
            val delta = stat("bytes-allocated") - allocated
            val cycles = stat("gc-count") - gc
            val items = parsed.getJSONArray("items")
            assertEquals(count, items.length())
            for (i in 0 until count) assertTrue(items.getString(i) == item)
            android.util.Log.i("DyColumnCompare", "pass=$pass stream=$stream bytes=$bytes nanos=$elapsed " +
                "before=$before after=$after high=${maxOf(after, high)} samples=$samples allocated=$delta gc=$cycles")
        }
        db.beginTransactionNonExclusive()
        try {
            db.rawQuery("SELECT length(CAST(payload AS BLOB)) FROM runtime_checkpoints WHERE message_id='m'", null).use {
                assertTrue(it.moveToFirst())
                assertEquals(bytes, it.getInt(0))
            }
            // No forced GC. Alternate order and report all passes, including the first.
            listOf(true, false, false, true).forEachIndexed { pass, stream -> measure(pass, stream) }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    fun testMeasuredHistoryKeepsSqlSpellingWithoutChunkCursorsOn35() {
        var cursors = 0
        val factory = SQLiteDatabase.CursorFactory { _, driver, table, query ->
            cursors++
            SQLiteCursor(driver, table, query)
        }
        withDatabase(factory) { db ->
            db.execSQL("ALTER TABLE messages ADD COLUMN history_segments TEXT")
            db.execSQL("ALTER TABLE messages ADD COLUMN protocol TEXT")
            val text = "a".repeat(65535) + "🙂数\u0000" + "数🙂".repeat(505_000) + "  \n"
            val raw = text.toByteArray()
            val size = raw.size.toLong()
            db.beginTransactionNonExclusive()
            try {
                db.execSQL("INSERT INTO messages(id,history_segments,protocol) VALUES('m',CAST(? AS TEXT),CAST(? AS TEXT))",
                    arrayOf(raw, raw))
                cursors = 0
                val reference = checkNotNull(SQLiteText.readStream(db, "messages", "history_segments", "id", "m", size) { it.readText() })
                val previous = cursors
                assertEquals((raw.size + SQLiteText.CHUNK_BYTES - 1) / SQLiteText.CHUNK_BYTES, previous)
                // On pre-35 devices the optional mapped BLOB also avoids all
                // CursorWindows. Verify availability against this row, not just
                // a loaded library. Keep the independent chunk-count assertion.
                val direct = android.os.Build.VERSION.SDK_INT >= 35
                val mapped = !direct && SQLiteText.rawMessageCopy(db, "m", "history_segments", size, {}) { length, load ->
                    assertEquals(raw.size, length)
                    val tail = ByteArray(8)
                    assertEquals(tail.size, load(tail, length - tail.size, tail.size))
                    assertTrue(tail.contentEquals(raw.copyOfRange(length - tail.size, length)))
                    true
                } == true
                cursors = 0
                val next = SQLiteText.readMeasuredHistory(db, "m", size, size) { it.readText() }
                val after = cursors
                assertEquals(if (direct || mapped) 0 else previous, after)
                assertEquals(text, next.value)
                assertEquals(reference.value, next.value)
                assertTrue(raw.contentEquals(checkNotNull(next.witness)))
                assertTrue(raw.contentEquals(checkNotNull(reference.witness)))
                android.util.Log.i("DaiyuMeasuredHistory", "bytes=$size legacy_cursors=$previous measured_cursors=$after direct=$direct mapped=$mapped")
                val cold = SQLiteText.readMeasuredHistory(db, "m", size, size - 1) { it.readText() }
                assertNull(cold.witness)
                assertEquals(text, cold.value)
                assertEquals(text, SQLiteText.read(db, "messages", "protocol", "id", "m"))
                if (android.os.Build.VERSION.SDK_INT >= 35) {
                    assertTrue(runCatching { SQLiteText.readMeasuredHistory(db, "m", size + 1, size) { it.readText() } }
                        .exceptionOrNull() is IllegalStateException)
                }
                val broken = raw + byteArrayOf(-16, -97, -103)
                db.execSQL("UPDATE messages SET history_segments=CAST(? AS TEXT),protocol=CAST(? AS TEXT) WHERE id='m'",
                    arrayOf(broken, broken))
                assertTrue(runCatching { SQLiteText.readMeasuredHistory(db, "m", size + 3, size + 3) { it.readText() } }
                    .exceptionOrNull() is java.nio.charset.CharacterCodingException)
                assertTrue(runCatching { SQLiteText.read(db, "messages", "protocol", "id", "m") }
                    .exceptionOrNull() is java.nio.charset.CharacterCodingException)
                assertTrue(db.inTransaction())
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
        }
    }

    fun testTransactionalRuntimeColumnPreservesUtf8AndRejectsDamagedTail() = withDatabase { db ->
        db.execSQL("CREATE TABLE runtime_checkpoints(message_id TEXT PRIMARY KEY, payload TEXT)")
        val text = "a".repeat(SQLiteText.CHUNK_BYTES - 1) + "🙂数\u0000" + "数🙂".repeat(340_000) + " \n"
        val bytes = text.toByteArray()
        db.beginTransactionNonExclusive()
        try {
            db.execSQL("INSERT INTO runtime_checkpoints VALUES('m', CAST(? AS TEXT))", arrayOf(bytes))
            put(db, text)
            fun checkpoint() = SQLiteText.read(db, "runtime_checkpoints", "payload", "message_id", "m")
            assertEquals(text, checkpoint())
            assertEquals(text, read(db, bytes.size.toLong()))
            assertTrue(runCatching { read(db, bytes.size - 1L) }.exceptionOrNull() is IllegalArgumentException)
            db.execSQL("UPDATE runtime_checkpoints SET payload=CAST(? AS TEXT) WHERE message_id='m'",
                arrayOf(bytes + byteArrayOf(-16, -97, -103)))
            assertTrue(runCatching { checkpoint() }.exceptionOrNull() is java.nio.charset.CharacterCodingException)
            // A failed statement must close without ending the caller's transaction.
            assertTrue(db.inTransaction())
            assertEquals(text, read(db))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }
}
