package app.daiyu.android.storage

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import app.daiyu.android.domain.*
import app.daiyu.android.domain.runtime.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/** 用原生 SQLite 事务和触发器检查消息解码复用。 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [30])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class ConversationMessageDecodeReuseSQLiteTest {
    private lateinit var database: ConversationDatabase
    private lateinit var runtime: SQLiteRuntimeStore
    private lateinit var user: Message
    private lateinit var assistant: Message
    @Before fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("conversations.db")
        database = ConversationDatabase(context)
        runtime = SQLiteRuntimeStore.acquire(database)
        runtime.recoverPending()
        val conversation = database.create("default").id
        user = Message(MessageId("user"), conversation, RunId("run"), "user",
            listOf(MessageBlock.Text("question", "question")), RunStatus.COMPLETED, createdAt = 12L)
        assistant = user.copy(id = MessageId("assistant"), role = "assistant", blocks = emptyList(),
            status = RunStatus.RUNNING)
        database.send(user, assistant)
    }
    @After fun tearDown() {
        if (::runtime.isInitialized) runtime.close()
        if (::database.isInitialized) database.close()
        RuntimeEnvironment.getApplication().deleteDatabase("conversations.db")
    }
    private fun transaction(work: (SQLiteDatabase, CommitMessageDecodeReuse) -> Unit) {
        val db = database.writableDatabase
        db.beginTransaction()
        try {
            CommitMessageDecodeReuse().use { work(db, it) }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }
    private fun rejected(work: () -> Unit) {
        assertNotNull("integrity failure must reject", runCatching(work).exceptionOrNull())
    }
    private fun rows() = database.messages(user.conversationId).map { it.second }
    private fun checkpoint(message: Message = assistant, revision: Long = 1) =
        RunCheckpoint(message, listOf(user), ExecutionPhase.BOUNDARY, owner = "decode-owner", revision = revision)


    @Test fun displayRowsRebindNullsAndRollbackAnInterruptedReplacement() {
        val db = database.writableDatabase
        val saved = checkpoint()
        runtime.commitCheckpoint(saved)
        val done = CheckpointDisplayEvidence.Entry(0, "a", "first", "aa", "bb", ToolDisposition.SUCCEEDED)
        val waiting = CheckpointDisplayEvidence.Entry(-1, "b", "second", "cc", null, null)
        fun write(entries: List<CheckpointDisplayEvidence.Entry>) = transaction { sql, _ ->
            CheckpointDisplayEvidence.write(sql, saved, null, entries)
        }
        fun verify() {
            db.rawQuery("SELECT position,call_id,name,arguments_hash,result_hash,disposition FROM " +
                "checkpoint_display_tools WHERE message_id=? ORDER BY position DESC", arrayOf(assistant.id.value)).use {
                assertTrue(it.moveToFirst()); assertEquals(0, it.getInt(0)); assertEquals("a", it.getString(1))
                assertEquals("first", it.getString(2)); assertEquals("aa", it.getString(3))
                assertEquals("bb", it.getString(4)); assertEquals("SUCCEEDED", it.getString(5))
                assertTrue(it.moveToNext()); assertEquals(-1, it.getInt(0)); assertEquals("b", it.getString(1))
                assertEquals("second", it.getString(2)); assertEquals("cc", it.getString(3))
                assertTrue(it.isNull(4)); assertTrue(it.isNull(5)); assertFalse(it.moveToNext())
            }
        }
        write(listOf(done, waiting))
        verify()
        rejected { write(listOf(waiting, waiting)) }
        verify()
        write(emptyList())
        assertEquals(0L, db.compileStatement("SELECT count(*) FROM checkpoint_display_tools").use { it.simpleQueryForLong() })
    }

    // One isolated database per case. Race only the writers, not the fixture or the verifier.
    @Test fun stressOneCheckpointWriter() = stressWriters(1)
    @Test fun stressFourCheckpointWriters() = stressWriters(4)
    @Test fun stressEightCheckpointWriters() = stressWriters(8)

    // Independent database and lease for each replicate, including cold starts.
    @Test fun repeatFourWritersA() = stressWriters(4)
    @Test fun repeatFourWritersB() = stressWriters(4)
    @Test fun repeatEightWritersA() = stressWriters(8)
    @Test fun repeatEightWritersB() = stressWriters(8)

    private fun stressWriters(width: Int, steps: Int = 6) {
        val inputs = List(width) { index ->
            val conversation = database.create("default").id
            val question = user.copy(id = MessageId("q-$index"), conversationId = conversation, runId = RunId("r-$index"))
            val reply = assistant.copy(id = MessageId("a-$index"), conversationId = conversation, runId = question.runId)
            database.send(question, reply)
            question to reply
        }
        val prefix = "x".repeat(1_120_000)
        fun value(index: Int, step: Int): RunCheckpoint {
            val (question, reply) = inputs[index]
            val blocks = listOf(MessageBlock.Text("body", "$index:$prefix" + "增🙂".repeat(step)))
            val history = MessageHistorySegment(reply.id, "assistant", blocks, createdAt = reply.createdAt)
            return RunCheckpoint(reply.copy(blocks = blocks, historySegments = listOf(history)), listOf(question),
                ExecutionPhase.BOUNDARY, owner = "load-owner-$index", revision = step.toLong())
        }
        check(inputs.map { it.second.conversationId }.toSet().size == width)
        val diagnostics = app.daiyu.android.diagnostics.RuntimeDiagnostics
        val prior = diagnostics.enabled
        val pool = java.util.concurrent.Executors.newFixedThreadPool(width)
        val first = org.json.JSONObject()
        var wave = 0
        val heap = Runtime.getRuntime()
        val windows = ArrayList<Long>()
        val barrier = java.util.concurrent.CyclicBarrier(width) {
            if (steps == 256 && wave > 0 && wave % 16 == 0) windows.add(heap.totalMemory() - heap.freeMemory())
            // At the original second gate, all first commits have returned and none of
            // the next wave have started. No new lock or timer in the measured path.
            if (++wave == 2) {
                checkNotNull(diagnostics.checkpointPressure).appendTo(first)
                check(first.getInt("cp_pending") == 0 && first.getInt("cp_admitted_total") == width)
            }
        }
        val unit = java.util.concurrent.TimeUnit.SECONDS
        val times = Array(width) { LongArray(steps) }
        val stats = org.json.JSONObject()
        try {
            diagnostics.enabled = false
            diagnostics.enabled = true
            val work = inputs.indices.map { i -> pool.submit {
                repeat(steps) { round ->
                    val cp = value(i, round + 1)
                    barrier.await(60, unit)
                    val start = System.nanoTime()
                    runtime.commitCheckpoint(cp)
                    times[i][round] = (System.nanoTime() - start) / 1000L
                }
            } }
            work.forEach { it.get(if (steps > 64) 720L else 180L, unit) }
            if (steps == 256) windows.add(heap.totalMemory() - heap.freeMemory())
            checkNotNull(diagnostics.checkpointPressure).appendTo(stats)
            if (steps > 6) {
                val parts = checkNotNull(diagnostics.checkpointPressure).writeIntervals()
                check(parts.all { it > 0 } && parts.sum() <= stats.getLong("cp_write_us_total"))
                println("CP_PARTS us=" + parts.joinToString(","))
            }
        } finally {
            pool.shutdownNow()
            diagnostics.enabled = prior
            check(pool.awaitTermination(60, unit))
        }
        check(wave == steps)
        stats.put("first_admitted", first.getInt("cp_admitted_total"))
        for (stage in listOf("wait", "held", "encode", "prior", "row", "write")) {
            val key = "cp_${stage}_us_total"
            val initial = first.getLong(key)
            check(initial in 0L..stats.getLong(key))
            stats.put("first_$key", initial)
        }
        val samples = times.flatMap { it.toList() }.sorted()
        assertEquals(width * steps, stats.getInt("cp_admitted_total"))
        check(stats.getLong("cp_bound_blocks_bytes_total") >= 1_120_000L * width * steps)
        assertEquals(0, stats.getInt("cp_pending"))
        assertEquals(0, stats.getInt("cp_mismatch_total"))
        val db = database.writableDatabase
        for (i in inputs.indices) {
            val expected = value(i, steps)
            check(SQLiteRuntimeStore.readCheckpointSnapshot(db, expected.message.id.value) == expected)
            check(database.messages(expected.message.conversationId).last().second == expected.message)
        }
        // Fail a write after the burst and verify all runs against durable state, without any lease caches.
        db.execSQL("CREATE TRIGGER abort_burst AFTER UPDATE ON runtime_checkpoints BEGIN SELECT RAISE(ABORT,'rollback'); END")
        try { rejected { runtime.commitCheckpoint(value(0, steps + 1)) } }
        finally { db.execSQL("DROP TRIGGER abort_burst") }
        runtime.close()
        runtime = SQLiteRuntimeStore.acquire(database)
        runtime.recoverPending()
        for (i in inputs.indices) {
            val expected = value(i, steps).message
            val saved = checkNotNull(SQLiteRuntimeStore.readCheckpointSnapshot(db, expected.id.value)).message
            check(saved.status == RunStatus.INTERRUPTED && saved.blocks == expected.blocks)
            check(saved.historySegments == expected.historySegments)
            check(database.messages(expected.conversationId).last().second == saved)
        }
        stats.put("writers", width).put("recovered", width).put("p50_us", samples[(samples.size - 1) / 2])
            .put("p95_us", samples[(95 * samples.size - 1) / 100]).put("max_us", samples.last())
        // No admission-order assumptions. Keep the original six waves and all samples.
        val steady = times.flatMap { it.drop(1) }.sorted()
        stats.put("first_max_us", times.maxOf { it.first() })
            .put("later_p95_us", steady[(95 * steady.size - 1) / 100])
            .put("later_max_us", steady.last())
        repeat(steps) { wave ->
            stats.put("wave_${wave + 1}_max_us", times.maxOf { it[wave] })
            stats.put("wave_${wave + 1}_tail_count", times.count { it[wave] >= stats.getLong("p95_us") })
        }
        if (steps == 6) println("CP_BURST $stats") else {
            check((width == 8 && (steps == 64 || steps == 256) || width == 20 && steps == 256) &&
                Runtime.getRuntime().maxMemory() == 512L * 1024 * 1024)
            if (width == 20) {
                val worst = times.maxOf { it.sorted()[(95 * steps - 1) / 100] }
                val hits = stats.getLong("cp_proven_total")
                val misses = stats.getLong("cp_absent_total")
                check(hits + misses == width.toLong() * (steps - 1))
                println("CP_TWENTY writers=$width waves=$steps p50=${samples[(samples.size-1)/2]} " +
                    "p99=${samples[(99*samples.size-1)/100]} first=${times.maxOf { it.first() }} worst=$worst " +
                    "hits=$hits misses=$misses encode=${stats.getLong("cp_encode_us_total")} " +
                    "prior=${stats.getLong("cp_prior_us_total")} row=${stats.getLong("cp_row_us_total")}")
            }
            if (steps == 256) {
                check(windows.size == 16)
                for (n in windows.indices) {
                    val group = times.flatMap { it.slice(n * 16 until (n + 1) * 16) }.sorted()
                    println("CP_WINDOW index=${n+1} used=${windows[n]} p95=${group[(95 * group.size - 1) / 100]}")
                }
            }
            println("CP_SOAK count=${stats.getLong("cp_admitted_total")} pending=${stats.getInt("cp_pending")} " +
                "mismatch=${stats.getLong("cp_mismatch_total")} recovered=$width p95=${stats.getLong("p95_us")} " +
                "later=${stats.getLong("later_p95_us")} max=${samples.last()} wait=${stats.getLong("cp_wait_us_total")} " +
                "held=${stats.getLong("cp_held_us_total")} write=${stats.getLong("cp_write_us_total")}")
        }
    }

    @Test fun plainTextProofRejectsChangesEscapesAndTrailingContent() {
        val text = "a".repeat(65536) + "中🙂Aa"
        val block = MessageBlock.Text("body", text)
        val raw = database.encodeStoredBlocks(listOf(block)).toString()
        fun proof(value: String, b: MessageBlock.Text = block) = database.provenPlainText(value, b)
        val exact = checkNotNull(proof(raw + " ".repeat(4095)))
        check(database.decodeStoredBlock(exact.getJSONObject(0)) == block)
        check(exact.getJSONObject(0).getString("text") === text)
        for (i in listOf(0, 32768, 65535, text.lastIndex)) {
            val start = raw.indexOf(text) + i
            check(proof(raw.replaceRange(start, start + 1, "Z")) == null)
        }
        check(proof(raw.replace("Aa", "BB")) == null)
        check(proof(raw, MessageBlock.Text("other", text)) == null)
        check(proof(raw.replace("body", "Body")) == null)
        for (suffix in listOf("x", "{}", "[]", "\u0000", "\t", " ".repeat(4096))) check(proof(raw + suffix) == null)
        for (s in listOf("\"", "\\", "\r", "\n", "\u0000", "\"},{\"type\":\"text")) {
            val altered = text + s
            check(proof(raw.replace(text, altered), MessageBlock.Text("body", altered)) == null)
        }
        check(proof(raw.dropLast(1)) == null)
        check(proof(raw.replace("Aa", "\\u0041a")) == null)
    }

    @Test fun streamedPlainTextSharesOnlyMatchingOwnerAndHistoryAfterSqlRead() {
        val body = "a".repeat(1_120_000) + "中🙂Aa"
        val blocks = listOf(MessageBlock.Text("body", body))
        val history = MessageHistorySegment(assistant.id, "assistant", blocks, createdAt = assistant.createdAt)
        val next = assistant.copy(blocks = blocks, historySegments = listOf(history))
        transaction { db, reuse ->
            database.writeRuntimeMessage(db, next, reuse)
            check(reuse.boundHistoryHits > 0 && reuse.boundBlocksHits > 0)
            val saved = database.storedMessage(db, assistant.conversationId, assistant.id.value, reuse)
            check(saved == next)
            val actual = (saved.blocks.single() as MessageBlock.Text).text
            check(actual === (saved.historySegments.single().blocks.single() as MessageBlock.Text).text)
            db.execSQL("UPDATE messages SET blocks=replace(blocks,'Aa','BB') WHERE id='assistant'")
            val changed = database.storedMessage(db, assistant.conversationId, assistant.id.value, reuse)
            check((changed.blocks.single() as MessageBlock.Text).text == body.dropLast(2) + "BB")
            check(changed.historySegments == next.historySegments)
            db.execSQL("UPDATE messages SET blocks=replace(blocks,'BB','Aa') WHERE id='assistant'")
        }
    }

    @Test fun historyStringsRestoreBeforeValidationAcrossEscapesChunksAndNestedNames() {
        fun parse(text: String, width: Int, fast: Boolean): String {
            val source = object : java.io.StringReader(text) {
                override fun read(buffer: CharArray, offset: Int, length: Int): Int =
                    super.read(buffer, offset, minOf(width, length))
            }
            val split = if (fast) HistoryStringReader(source) else null
            val reader = com.google.gson.stream.JsonReader(split ?: source).apply {
                strictness = com.google.gson.Strictness.STRICT
            }
            val value = if (split != null) app.daiyu.android.context.readJsonValue(reader, 0, Int.MAX_VALUE, split::restore)
                else app.daiyu.android.context.readJsonValue(reader, 0, Int.MAX_VALUE)
            check(reader.peek() == com.google.gson.stream.JsonToken.END_DOCUMENT)
            split?.finish()
            return value.toString()
        }
        val escaped = "a\\/b\\\\c\\\"d\\r\\n\\b\\f\\t".repeat(1600)
        val run = "🙂中" + "x".repeat(40000)
        for (width in listOf(1, 2047, 2048, 2049, 4096, 8191, 8192)) {
            for (offset in listOf(0, 1, 2046, 6143, 8189)) {
                val raw = " ".repeat(offset) + "{\"$run\":[\"$escaped\",1,null,false,{\"b\":\"$run\\u0000$escaped\"},\"\",\"$run\"]}"
                check(parse(raw, width, true) == parse(raw, width, false))
            }
        }
        val long = "x".repeat(4 * 1024 * 1024 + 1)
        val raw = "[\"$long\\n中\",\"$run\"]"
        check(parse(raw, 8192, true) == parse(raw, 8192, false))
        for (bad in listOf("{\"$run\":1,\"$run\":2}", "[\"$run\"{}]", "[\"$run\"", "[\"$escaped", "[\"$run\"]{}",
            "[\"$run\\q\"]", "[\"$run\\u0x00\"]", "[\"$run\u0000\"]", "[\"$run\\")) {
            rejected { parse(bad, 8192, false) }
            rejected { parse(bad, 8192, true) }
        }
        val broken = object : java.io.StringReader(raw) {
            var calls = 0
            override fun read(buffer: CharArray, offset: Int, length: Int): Int {
                if (++calls == 3) throw java.util.concurrent.CancellationException()
                return super.read(buffer, offset, length)
            }
        }
        check(runCatching { MessageHistoryCodec.read(broken, null) }.exceptionOrNull() is java.util.concurrent.CancellationException)
    }

    @Test fun sustainedCheckpointDecodeControl() {
        val block = MessageBlock.Text("body", "0:" + "x".repeat(1_120_000) + "增🙂".repeat(6))
        val bytes = CheckpointJsonWriter().writeRunningColumnUtf8(database.encodeStoredBlocks(listOf(block)), RunCheckpointCodec.MAX_BYTES)
        val raw = SQLiteText.decodeBoundUtf8(bytes)
        fun full() = database.decodeStoredBlock(org.json.JSONArray(raw).getJSONObject(0))
        fun proven() = database.decodeStoredBlock(checkNotNull(database.provenPlainText(raw, block)).getJSONObject(0))
        check(full() == block && proven() == block)
        val api = Class.forName("com.sun.management.ThreadMXBean")
        val bean = Class.forName("java.lang.management.ManagementFactory").getMethod("getThreadMXBean").invoke(null)
        check(api.getMethod("isThreadAllocatedMemoryEnabled").invoke(bean) == true)
        val read = api.getMethod("getCurrentThreadAllocatedBytes")
        fun used() = (read.invoke(bean) as Long).also { check(it >= 0) }
        fun run(work: () -> MessageBlock): Pair<Long, Long> {
            val start = used()
            val t = System.nanoTime()
            val result = work()
            val ns = System.nanoTime() - t
            val allocated = used() - start
            check(result == block && ns > 0 && allocated > 0)
            return allocated to ns
        }
        repeat(6) { i ->
            val a = if (i % 2 == 0) run(::full) else run(::proven)
            val b = if (i % 2 == 0) run(::proven) else run(::full)
            val old = if (i % 2 == 0) a else b
            val next = if (i % 2 == 0) b else a
            println("CP_BODY round=${i+1} old=${old.first} proof=${next.first} old_ns=${old.second} proof_ns=${next.second}")
        }
        if (System.getProperty("daiyu.context.soak") == "true") {
            val long = System.getProperty("daiyu.checkpoint.long") == "true"
            val twenty = System.getProperty("daiyu.pressure.twenty") == "true"
            check(!twenty || long)
            stressWriters(if (twenty) 20 else 8, if (long) 256 else 64)
            compareBoundProofs(::used)
        }
    }

    @Test fun boundBodyChecksEveryByteAndRollsBackCorruption() {
        val body = "a".repeat(8191) + "🙂中".repeat(160000) + "Aa"
        val next = assistant.copy(blocks = listOf(MessageBlock.Text("body", body)))
        transaction { db, reuse ->
            database.writeRuntimeMessage(db, next, reuse)
            assertEquals(1L, reuse.boundBlocksHits)
            val bytes = db.rawQuery("SELECT CAST(blocks AS BLOB) FROM messages WHERE id='assistant'", null)
                .use { check(it.moveToFirst()); it.getBlob(0) }
            check(reuse.readBoundBlocks(db, "assistant", bytes) == String(bytes, Charsets.UTF_8))
            CommitMessageDecodeReuse(maxCharacters = 100).use { assertNull(it.readBoundBlocks(db, "assistant", bytes)) }
            db.execSQL("UPDATE messages SET blocks=replace(blocks,'Aa','BB') WHERE id='assistant'")
            assertNull(reuse.readBoundBlocks(db, "assistant", bytes))
            db.execSQL("UPDATE messages SET blocks=replace(blocks,'BB','Aa') WHERE id='assistant'")
        }
        val db = database.writableDatabase
        db.execSQL("CREATE TRIGGER bad_body AFTER UPDATE OF blocks ON messages WHEN NEW.id='assistant' " +
            "BEGIN UPDATE messages SET blocks=CAST(x'ff' AS TEXT) WHERE id=NEW.id; END")
        rejected { transaction { d, reuse ->
            database.writeRuntimeMessage(d, next.copy(blocks = listOf(MessageBlock.Text("body", body + "x"))), reuse)
        } }
        check(rows().last() == next)
    }

    @Test fun boundBodyUtf8ChecksBoundariesErrorsAndCancellation() {
        for (cut in 0..3) {
            val text = "x".repeat(8192 - cut) + "🙂中" + "a".repeat(9000)
            val bytes = text.toByteArray(Charsets.UTF_8)
            check(SQLiteText.decodeBoundUtf8(bytes) == text)
            bytes[8192] = 0xff.toByte()
            assertThrows(java.nio.charset.CharacterCodingException::class.java) { SQLiteText.decodeBoundUtf8(bytes) }
        }
        assertThrows(java.nio.charset.CharacterCodingException::class.java) {
            SQLiteText.decodeBoundUtf8(ByteArray(8192).apply { this[lastIndex] = 0xf0.toByte() })
        }
        Thread.currentThread().interrupt()
        try {
            assertThrows(java.util.concurrent.CancellationException::class.java) { SQLiteText.decodeBoundUtf8(ByteArray(9)) }
        } finally { Thread.interrupted() }
    }

    // Test-only comparison against the previous full-size scratch, with identical input,
    // strict error policy, limit increments, and interruption checks.
    private fun fullSizeDecode(bytes: ByteArray): String {
        fun checkCancelled() {
            if (Thread.currentThread().isInterrupted) throw java.util.concurrent.CancellationException()
        }
        checkCancelled()
        val decoder = Charsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
        val input = java.nio.ByteBuffer.wrap(bytes)
        val output = java.nio.CharBuffer.allocate(bytes.size)
        var end = 0
        do {
            checkCancelled()
            end += minOf(8192, bytes.size - end)
            input.limit(end)
            val result = decoder.decode(input, output, end == bytes.size)
            if (!result.isUnderflow) result.throwException()
        } while (end < bytes.size)
        check(!input.hasRemaining() && decoder.flush(output).isUnderflow)
        checkCancelled()
        output.flip()
        return output.toString().also { checkCancelled() }
    }

    @Test fun boundBodyLargeStrictDecoderRejectsErrorsAndPreservesEveryBoundary() {
        for (size in listOf(0, 65535, 65536, 65537, 1_120_000)) {
            val ascii = ByteArray(size) { 0x41 }
            check(SQLiteText.decodeBoundUtf8(ascii) == fullSizeDecode(ascii))
        }
        for (cut in 0..4) {
            val text = "x".repeat(8 * 8192 - cut) + "🙂中\u0000" + "数🙂".repeat(20100) + "z"
            val bytes = text.toByteArray()
            check(SQLiteText.decodeBoundUtf8(bytes) == text)
            for (index in listOf(0, 65535, 65536, bytes.lastIndex)) {
                val malformed = bytes.copyOf().apply { this[index] = 0xff.toByte() }
                assertThrows(java.nio.charset.CharacterCodingException::class.java) { SQLiteText.decodeBoundUtf8(malformed) }
            }
        }
        val prefix = ByteArray(9 * 8192 - 1) { 65 }
        for (bad in listOf(0xf0, 0x80, 0xc0, 0xed)) {
            assertThrows(java.nio.charset.CharacterCodingException::class.java) {
                SQLiteText.decodeBoundUtf8(prefix + bad.toByte())
            }
        }
        for (b in listOf(0x80, 0xc0, 0xed, 0xf5, 0xff)) {
            val malformed = ByteArray(65536) { b.toByte() }
            assertThrows(java.nio.charset.CharacterCodingException::class.java) { SQLiteText.decodeBoundUtf8(malformed) }
        }
        val twoByte = "é".repeat(65536) + " " + "增🙂"
        check(SQLiteText.decodeBoundUtf8(twoByte.toByteArray()) == twoByte)
        val large = ByteArray(65536)
        Thread.currentThread().interrupt()
        try {
            assertThrows(java.util.concurrent.CancellationException::class.java) { SQLiteText.decodeBoundUtf8(large) }
        } finally { Thread.interrupted() }
    }

    @Test fun shortMixedSuffixProvesAllBytesWithoutReplacingMalformedSequences() {
        val raw = ByteArray(128 * 1024) { 65 }
        for (tail in listOf(8, 16, 8191, 8192, 8193, 8200)) {
            val start = raw.size - tail
            val value = raw.copyOf()
            "\ufffd🙂".toByteArray().copyInto(value, start)
            check(fullSizeDecode(value) == SQLiteText.decodeBoundUtf8(value))
            for (bad in listOf("c080", "eda080", "ff", "f4908080", "80", "f09f")) {
                val broken = value.copyOf()
                val part = bad.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
                part.copyInto(broken, broken.size - part.size)
                assertThrows(java.nio.charset.CharacterCodingException::class.java) { SQLiteText.decodeBoundUtf8(broken) }
            }
        }
    }

    @Test fun historyScratchDoesNotCarryTokensAcrossRowsOrFailures() {
        val scratch = HistoryStringReader.Scratch()
        val mark = "😀" + "\\".repeat(5) + "\"/"
        for (n in listOf(8191,8192,8193,16383,32769)) {
            val body = "a".repeat(n) + mark + "中".repeat(5000)
            val row = MessageHistorySegment(assistant.id, "assistant", listOf(MessageBlock.Text("body", body)))
            val json = MessageHistoryCodec.encode(listOf(row)).toString()
            rejected { MessageHistoryCodec.read(json.dropLast(4).reader(), null, scratch) }
            check(MessageHistoryCodec.read(json.reader(), null, scratch) == listOf(row))
            check(MessageHistoryCodec.read("[]".reader(), null, scratch).isEmpty())
        }
    }

    @Test fun boundBodyWordScanKeepsAllLanesAndTruncatedSuffixesStrict() {
        val suffix = "a\u0000é中🙂\u007f\u07ff\u0800\uffff"
        for (lane in 0..7) {
            val prefix = "x".repeat(9 * 8192 - 8 + lane)
            for (tail in 0..7) {
                val text = prefix + suffix + "q".repeat(tail)
                val encoded = text.toByteArray()
                check(SQLiteText.decodeBoundUtf8(encoded) == text)
            }
            val invalid = ByteArray(10 * 8192) { 65 }
            invalid[prefix.length] = 0x80.toByte()
            assertThrows(java.nio.charset.CharacterCodingException::class.java) { SQLiteText.decodeBoundUtf8(invalid) }
            val truncated = (prefix + "🙂").toByteArray()
            for (lost in 1..3) {
                assertThrows(java.nio.charset.CharacterCodingException::class.java) {
                    SQLiteText.decodeBoundUtf8(truncated.copyOf(truncated.size - lost))
                }
            }
        }
    }

    @Test fun boundBodyPairedAllocationAndTimeOnSameRawColumns() {
        val bean = Class.forName("java.lang.management.ManagementFactory").getMethod("getThreadMXBean").invoke(null)
        val api = Class.forName("com.sun.management.ThreadMXBean")
        check(api.getMethod("isThreadAllocatedMemoryEnabled").invoke(bean) == true)
        val readBytes = api.getMethod("getCurrentThreadAllocatedBytes")
        fun used() = (readBytes.invoke(bean) as Long).also { check(it >= 0) }
        val writer = CheckpointJsonWriter()
        for ((kind, value) in listOf("mixed" to ("x".repeat(1_120_000) + "增🙂"),
            "unicode" to "数🙂".repeat(160000), "ascii" to "a".repeat(1_120_000))) {
            val raw = writer.writeRunningColumnUtf8(database.encodeStoredBlocks(listOf(MessageBlock.Text("body", value))),
                RunCheckpointCodec.MAX_BYTES)
            val expected = fullSizeDecode(raw)
            check(SQLiteText.decodeBoundUtf8(raw) == expected)
            val bytes = Array(2) { LongArray(7) }
            val ns = Array(2) { LongArray(7) }
            fun sample(i: Int, variant: Int) {
                val start = used()
                val t = System.nanoTime()
                val text = if (variant == 0) fullSizeDecode(raw) else SQLiteText.decodeBoundUtf8(raw)
                val elapsed = System.nanoTime() - t
                val allocated = used() - start
                check(text == expected)
                if (i >= 0) {
                    ns[variant][i] = elapsed
                    bytes[variant][i] = allocated
                }
            }
            for (i in -3..6) {
                val first = i and 1
                sample(i, first); sample(i, 1 - first)
            }
            val old = bytes[0].sorted()[3]
            val now = bytes[1].sorted()[3]
            println("BODY_PAIR kind=$kind input=${raw.size} full=$old bounded=$now full_ns=${ns[0].sorted()[3]} bounded_ns=${ns[1].sorted()[3]}")
            check(now in 1L until old)
        }
    }

    @Test fun largeBlocksReuseRequiresExactFreshBytesEvenForEqualLengthChanges() {
        val prefix = "x".repeat(SQLiteText.CHUNK_BYTES) + "🙂中文"
        fun row(tail: String) = assistant.copy(blocks = listOf(MessageBlock.Text("body", prefix + tail)))
        val first = row("Aa")
        database.save(first)
        transaction { db, reuse ->
            assertEquals(first, database.runtimeMessage(db, assistant, reuse))
            val charge = reuse.retainedCharacters
            assertEquals(0L, reuse.blocksHits)
            assertEquals(first, database.runtimeMessage(db, assistant, reuse))
            assertEquals(1L, reuse.blocksHits)
            assertEquals(charge, reuse.retainedCharacters)
            db.execSQL("UPDATE messages SET blocks=replace(blocks,'Aa','BB') WHERE id='assistant'")
            assertEquals(row("BB"), database.runtimeMessage(db, assistant, reuse))
            assertEquals(1L, reuse.blocksHits)
            assertEquals(row("BB"), database.runtimeMessage(db, assistant, reuse))
            assertEquals(2L, reuse.blocksHits)
            reuse.clear()
            assertNull(reuse.verifiedBlocks(db, assistant.id.value))
            assertEquals(0L, reuse.retainedCharacters)
        }
    }

    @Test fun identicalLaterRevisionSkipsOnlyMessageUpdateAndStillCommitsCheckpoint() {
        val db = database.writableDatabase
        db.execSQL("CREATE TABLE update_audit(n INTEGER)")
        db.execSQL("INSERT INTO update_audit VALUES(0)")
        db.execSQL("CREATE TRIGGER count_message AFTER UPDATE ON messages WHEN OLD.id='assistant' " +
            "BEGIN UPDATE update_audit SET n=n+1; END")
        fun updates() = db.compileStatement("SELECT n FROM update_audit").use { it.simpleQueryForLong() }
        runtime.commitCheckpoint(checkpoint())
        assertEquals(1L, updates())
        val second = checkpoint(revision = 2)
        runtime.commitCheckpoint(second)
        assertEquals(1L, updates())
        assertEquals(second, SQLiteRuntimeStore.readCheckpointSnapshot(db, assistant.id.value))
        rejected { runtime.commitCheckpoint(second) }
        val next = checkpoint(assistant.copy(blocks = listOf(MessageBlock.Text("body", "same length A"))), 3)
        runtime.commitCheckpoint(next)
        val changed = checkpoint(assistant.copy(blocks = listOf(MessageBlock.Text("body", "same length B"))), 4)
        runtime.commitCheckpoint(changed)
        assertEquals(3L, updates())
        assertEquals(changed.message, rows().last())
        val extra = user.copy(id = MessageId("extra"), blocks = listOf(MessageBlock.Text("more", "extra")))
        runtime.commitSupplement(changed.copy(revision = 5, supplements = listOf(extra)), extra)
        assertEquals(4L, updates())
        assertEquals(extra, rows().last())
    }

    @Test fun unchangedMessageMustNotIgnoreStatusChangeInsideCheckpointTrigger() {
        runtime.commitCheckpoint(checkpoint())
        val db = database.writableDatabase
        db.execSQL("CREATE TRIGGER end_during_checkpoint AFTER UPDATE ON runtime_checkpoints BEGIN " +
            "UPDATE messages SET status='STOPPED' WHERE id=NEW.message_id; END")
        rejected { runtime.commitCheckpoint(checkpoint(revision = 2)) }
        assertEquals(checkpoint(), SQLiteRuntimeStore.readCheckpointSnapshot(db, assistant.id.value))
        assertEquals(assistant, rows().last())
    }

    @Test fun streamedMessageArraysStayAlignedUntilTerminalCommit() {
        val db = database.writableDatabase
        val prefix = "x".repeat(160_000)
        fun step(rev: Long): RunCheckpoint {
            val blocks = listOf(MessageBlock.Text("body", prefix + "增🙂".repeat(rev.toInt())))
            val segment = MessageHistorySegment(assistant.id, "assistant", blocks, createdAt = assistant.createdAt)
            return checkpoint(assistant.copy(blocks = blocks, historySegments = listOf(segment)), rev)
        }
        fun lengths() = db.rawQuery("SELECT length(CAST(blocks AS BLOB)),length(CAST(history_segments AS BLOB)) " +
            "FROM messages WHERE id='assistant'", null).use { check(it.moveToFirst()); it.getInt(0) to it.getInt(1) }
        val first = step(1)
        runtime.commitCheckpoint(first)
        val initial = lengths()
        assertEquals(0, initial.first % 4096)
        assertEquals(0, initial.second % 4096)
        val next = step(2)
        runtime.commitCheckpoint(next)
        assertEquals(initial, lengths())
        assertEquals(next.message, rows().last())
        assertEquals(next, runtime.readCommittedCheckpoint(next))
        val done = next.copy(message = next.message.copy(status = RunStatus.COMPLETED),
            phase = ExecutionPhase.TERMINAL, revision = 3)
        runtime.commitCheckpoint(done)
        val compact = lengths()
        assertTrue(compact.first < initial.first && compact.second < initial.second)
        assertEquals(done.message, rows().last())
        assertEquals(done, SQLiteRuntimeStore.readCheckpointSnapshot(db, assistant.id.value))
    }

    @Test fun largeRunningSnapshotSurvivesRereadRollbackAndProcessRecovery() {
        val db = database.writableDatabase
        val body = "x".repeat(620_000)
        fun step(rev: Long) = checkpoint(assistant.copy(blocks = listOf(
            MessageBlock.Text("body", body + "新".repeat(rev.toInt())))), rev)
        runtime.commitCheckpoint(step(1))
        runtime.commitCheckpoint(step(2))
        assertEquals(step(2), SQLiteRuntimeStore.readCheckpointSnapshot(db, assistant.id.value))
        db.execSQL("CREATE TRIGGER corrupt_padding AFTER UPDATE ON runtime_checkpoints BEGIN " +
            "UPDATE runtime_checkpoints SET payload=rtrim(payload) WHERE message_id=NEW.message_id; END")
        rejected { runtime.commitCheckpoint(step(3)) }
        db.execSQL("DROP TRIGGER corrupt_padding")
        assertEquals(step(2), SQLiteRuntimeStore.readCheckpointSnapshot(db, assistant.id.value))
        runtime.close()
        runtime = SQLiteRuntimeStore.acquire(database)
        runtime.recoverPending()
        val recovered = checkNotNull(SQLiteRuntimeStore.readCheckpointSnapshot(db, assistant.id.value))
        assertEquals(RunStatus.INTERRUPTED, recovered.message.status)
        assertEquals(step(2).message.blocks, recovered.message.blocks)
        assertEquals(1L, db.compileStatement("SELECT blocks=rtrim(blocks,' ') FROM messages WHERE id='assistant'")
            .use { it.simpleQueryForLong() })
        assertEquals(recovered.message, rows().last())
    }

    private fun pairedRow(row: Message, chars: Int, tail: String = "Aa"): Message {
        val blocks = listOf(MessageBlock.Text("body", "x".repeat(chars) + "中🙂" + tail))
        return row.copy(blocks = blocks, historySegments = listOf(
            MessageHistorySegment(row.id, row.role, blocks, createdAt = row.createdAt)))
    }

    @Test fun stoppedRowProvesCompactAndStreamedBytesAfterPaddingAndCancellation() {
        for (size in listOf(7, 160_000, SQLiteText.CHUNK_BYTES + 13)) {
            val db = database.writableDatabase
            val row = pairedRow(assistant, size, "Aa  ")
            val stop = row.copy(status = RunStatus.STOPPED)
            val writer = CheckpointJsonWriter()
            CommitMessageDecodeReuse().use { reuse ->
                reuse.enablePacking(rotatingRows = true)
                reuse.begin(row)
                db.beginTransaction()
                try {
                    database.writeRuntimeMessage(db, row, reuse, writer, allowUnchanged = true)
                    db.setTransactionSuccessful()
                } finally { db.endTransaction() }
                writer.releaseColumns()
                reuse.committed(row.id.value)
                reuse.begin(stop)
                reuse.prepare(row.id.value, writer, stop)
                db.beginTransaction()
                try {
                    assertEquals(row, database.runtimeMessage(db, stop, reuse))
                    database.writeRuntimeMessage(db, stop, reuse, writer)
                    assertEquals(1L, reuse.stoppedHits)
                    assertEquals(stop, database.storedMessage(db, row.conversationId, row.id.value))
                    val trimmed = if (size == 7) emptyList() else listOf("blocks", "history_segments")
                    assertNotSame(stop, checkNotNull(reuse.stoppedRow(db, stop, trimmed)))
                    if (trimmed.isNotEmpty()) assertNull(reuse.stoppedRow(db, stop, emptyList()))
                    val failure = try {
                        Thread.currentThread().interrupt()
                        runCatching { reuse.stoppedRow(db, stop, trimmed) }.exceptionOrNull()
                    } finally { Thread.interrupted() }
                    assertTrue(failure is java.util.concurrent.CancellationException)
                    for (column in listOf("blocks", "history_segments", "protocol")) {
                        db.execSQL("UPDATE messages SET $column=$column||' ' WHERE id='assistant'")
                        assertNull(reuse.stoppedRow(db, stop, trimmed))
                        db.execSQL("UPDATE messages SET $column=rtrim($column,' ') WHERE id='assistant'")
                        assertEquals(stop, reuse.stoppedRow(db, stop, trimmed))
                    }
                } finally { db.endTransaction() } // Roll back the stop, including all padding changes.
                reuse.retire(stop)
                assertFalse(reuse.hasRow(row.id.value))
                assertFalse(reuse.hasRow(user.id.value))
                assertNull(reuse.publishedRow(row.id.value))
                assertEquals(0L, reuse.retainedCharacters)
                assertEquals(0L, reuse.textReads.retainedCharacters)
                assertEquals(row, rows().last())
            }
        }
    }

    @Test fun stoppedHistoryRechecksItsNewDurationAndNeverReusesChangedBody() {
        val row = pairedRow(assistant, 160_000)
        fun timed(ms: Long) = row.copy(historySegments = listOf(row.historySegments.single().copy(
            reportedReasoning = listOf(ReportedReasoning("why", "中🙂", elapsedMillis = ms, blockOffset = 0)))))
        val stop = timed(321).copy(status = RunStatus.STOPPED)
        transaction { db, reuse ->
            reuse.enablePacking(rotatingRows = true)
            reuse.begin(row)
            database.writeRuntimeMessage(db, timed(13), reuse, allowUnchanged = true)
            database.writeRuntimeMessage(db, stop, reuse)
            assertEquals(1L, reuse.stoppedHits)
            assertNull(reuse.stoppedRow(db, stop, listOf("blocks"))) // Old history is no longer a proof.
            assertEquals(stop, database.storedMessage(db, row.conversationId, row.id.value))
        }
        assertEquals(stop, rows().last())
    }

    @Test fun stoppedTriggerChangesRollbackBothRowsAndLeaveAnotherRunReadable() {
        val db = database.writableDatabase
        val otherId = database.create("default").id
        val question = user.copy(id = MessageId("other-user"), conversationId = otherId)
        val other = assistant.copy(id = MessageId("other-assistant"), conversationId = otherId)
        database.send(question, other)
        val peer = checkpoint(pairedRow(other, 160_000)).copy(history = listOf(question), owner = "peer")
        val first = checkpoint(pairedRow(assistant, 160_000))
        val stop = first.copy(message = first.message.copy(status = RunStatus.STOPPED),
            phase = ExecutionPhase.TERMINAL, revision = 2)
        runtime.commitCheckpoint(first)
        runtime.commitCheckpoint(peer)
        for (mutation in listOf("blocks=replace(blocks,'Aa','BB')", "history_segments=replace(history_segments,'Aa','BB')",
            "protocol='[\"extra\"]'", "created_at=12.5", "error='unexpected'", "run_id='moved'",
            "history_segments=CAST(x'FF' AS TEXT)")) {
            db.execSQL("CREATE TRIGGER stop_mutation AFTER UPDATE OF status ON messages " +
                "WHEN NEW.id='assistant' AND NEW.status='STOPPED' BEGIN UPDATE messages SET $mutation WHERE id=NEW.id; END")
            try { rejected { runtime.commitCheckpoint(stop) } } finally { db.execSQL("DROP TRIGGER stop_mutation") }
            assertEquals(first, runtime.readCommittedCheckpoint(stop))
            assertEquals(first.message, rows().last())
            assertEquals(peer, runtime.readCommittedCheckpoint(peer))
        }
        runtime.commitCheckpoint(stop)
        assertEquals(stop, runtime.readCommittedCheckpoint(stop))
        val next = peer.copy(revision = 2, message = pairedRow(other, 160_000, "BB"))
        runtime.commitCheckpoint(next)
        assertEquals(next, runtime.readCommittedCheckpoint(next))
    }

    @Test fun privatePairBoundaryChecksBothTreesAndRejectsMixedOrOversizedKeys() {
        transaction { db, reuse ->
            reuse.enablePacking(rotatingRows = true)
            val writer = CheckpointJsonWriter()
            for (kib in listOf(248, 256, 304, 384, 392)) {
                // Both physical columns round up to the next 4096-byte bucket.
                val row = pairedRow(assistant, kib * 512 - 1024)
                database.writeRuntimeMessage(db, row, reuse, writer, allowUnchanged = true)
                val blocks = database.encodeStoredBlocks(row.blocks)
                val segments = MessageHistoryCodec.encode(row.historySegments)
                val b = writer.writeRunningColumnUtf8(blocks, RunCheckpointCodec.MAX_BYTES)
                val h = writer.writeRunningColumnUtf8(segments, RunCheckpointCodec.MAX_BYTES)
                assertEquals(kib * 1024, b.size + h.size)
                fun proof(candidate: Message, bytes: ByteArray? = b) = reuse.compactWritten(db, row, bytes, h,
                    RuntimeRowRead.Written(writer).apply {
                        if (bytes != null) body = database.encodeStoredBlocks(candidate.blocks)
                        history = MessageHistoryCodec.encode(candidate.historySegments)
                    }, database::encodeStoredBlocks)
                val key = proof(row)
                if (kib > 384) {
                    assertNull(key)
                    assertNull(reuse.compactPrior(db, row.conversationId.value, row.id.value, RuntimeRowRead.Point.BEFORE))
                    assertEquals(row, database.runtimeMessage(db, assistant, reuse))
                    continue
                }
                assertEquals(kib >= 256, checkNotNull(key).extendedPair)
                assertSame(b, key.compactBody)
                assertSame(h, key.compactHistory)
                assertNotNull(proof(row, null))
                val wrong = pairedRow(assistant, kib * 512 - 1024, "BB")
                assertNull(proof(row.copy(blocks = wrong.blocks)))
                assertNull(proof(row.copy(historySegments = wrong.historySegments)))
                if (kib >= 256) {
                    assertNull(RuntimeRowRead.read(db, row.id.value, row.conversationId.value, RuntimeRowRead.Point.BEFORE))
                    assertNotNull(reuse.compactPrior(db, row.conversationId.value, row.id.value, RuntimeRowRead.Point.BEFORE))
                    val mixed = key.copy(blocks = String(b, Charsets.UTF_8), compactBody = null)
                    reuse.read(mixed, { row }, { MessageHistoryCodec.validate(it) })
                    assertNull(reuse.compactPrior(db, row.conversationId.value, row.id.value, RuntimeRowRead.Point.BEFORE))
                }
            }
        }
    }

    @Test fun privatePairsRotateAcrossTransactionsWithoutGrowingTheSharedAllowance() {
        checkPrivateBindingsAfterRetirement()
        val replies = List(20) { lane ->
            val id = database.create("default").id
            val question = user.copy(id = MessageId("q$lane"), conversationId = id, runId = RunId("r$lane"))
            val reply = assistant.copy(id = MessageId("a$lane"), conversationId = id, runId = question.runId)
            database.send(question, reply)
            pairedRow(reply, 152 * 1024 - 1024)
        }
        val db = database.writableDatabase
        fun committed(work: () -> Unit) {
            db.beginTransaction()
            try { work(); db.setTransactionSuccessful() } finally { db.endTransaction() }
        }
        CommitMessageDecodeReuse().use { reuse ->
            reuse.enablePacking(rotatingRows = true)
            val writer = CheckpointJsonWriter()
            for (row in replies) {
                committed { database.writeRuntimeMessage(db, row, reuse, writer, allowUnchanged = true) }
                reuse.committed(row.id.value)
            }
            val count = reuse.decodeCount
            assertEquals(40, reuse.retainedEntries)
            assertTrue(reuse.retainedCharacters in (20L * 304 * 1024)..(40L * 256 * 1024))
            for (row in replies) committed {
                val prior = database.runtimeMessage(db, row, reuse)
                assertEquals(row, prior)
                assertNotSame(row, prior)
                assertSame(prior, reuse.compactPrior(db, row.conversationId.value, row.id.value, RuntimeRowRead.Point.AFTER_CHECKPOINT))
                assertNull(reuse.compactPrior(db, row.conversationId.value, row.id.value, RuntimeRowRead.Point.AFTER_MESSAGE))
            }
            assertEquals(count, reuse.decodeCount)
            val row = replies.first()
            committed {
                val key = checkNotNull(reuse.compactWritten(db, row,
                    writer.writeRunningColumnUtf8(database.encodeStoredBlocks(row.blocks), RunCheckpointCodec.MAX_BYTES),
                    writer.writeRunningColumnUtf8(MessageHistoryCodec.encode(row.historySegments), RunCheckpointCodec.MAX_BYTES),
                    RuntimeRowRead.Written(writer).apply {
                        body = database.encodeStoredBlocks(row.blocks)
                        history = MessageHistoryCodec.encode(row.historySegments)
                    }, database::encodeStoredBlocks))
                // Distinct full-size charges force byte eviction well before slot 40.
                repeat(40) { i ->
                    val id = MessageId("other$i")
                    val copy = row.copy(id = id, historySegments = listOf(row.historySegments.single().copy(messageId = id)))
                    reuse.read(key.copy(messageId = id.value), { copy }, { MessageHistoryCodec.validate(it) })
                    assertTrue(reuse.retainedCharacters <= 40L * 256 * 1024)
                    assertTrue(reuse.retainedEntries <= 40)
                }
                assertTrue(reuse.retainedEntries < 40)
                assertFalse(reuse.hasRow(row.id.value))
            }
            reuse.clear()
            assertEquals(0L, reuse.retainedCharacters)
        }
    }

    private fun checkPrivateBindingsAfterRetirement() {
        val db = database.writableDatabase
        val counters = app.daiyu.android.diagnostics.CheckpointPressure()
        val writer = CheckpointJsonWriter(checkpointBuffers = RuntimeCheckpointReuse { counters })
        CommitMessageDecodeReuse().use { reuse ->
            reuse.enablePacking(rotatingRows = true)
            fun write(row: Message) {
                db.beginTransaction()
                try {
                    database.writeRuntimeMessage(db, row, reuse, writer, allowUnchanged = true)
                    assertEquals(row, database.storedMessage(db, row.conversationId, row.id.value))
                    db.setTransactionSuccessful()
                } finally { db.endTransaction(); writer.releaseColumns() }
                reuse.committed(row.id.value)
            }
            val a = pairedRow(assistant, 160_000)
            val b = pairedRow(assistant, 160_000, "BB")
            write(a)
            val first = counters.freshColumnBytes.get()
            assertTrue(first >= 320_000L)
            assertEquals(0L, counters.reusedColumnBytes.get())
            write(b)
            assertEquals(first, counters.reusedColumnBytes.get())
            assertEquals(first, counters.freshColumnBytes.get())
            // An ordinary cursor snapshot and caller-owned keys are never loans.
            reuse.clear()
            db.beginTransaction()
            try {
                val before = database.runtimeMessage(db, b, reuse)
                assertEquals(b, before)
                database.writeRuntimeMessage(db, a, reuse, writer, allowUnchanged = true)
                assertEquals(first, counters.reusedColumnBytes.get())
                assertEquals(b, before)
                assertEquals(a, database.runtimeMessage(db, a, reuse))
                // Roll back the overwrite. Reuse must prove the restored SQLite
                // bytes again, never return a decoded tree from the abandoned row.
            } finally { db.endTransaction(); writer.releaseColumns() }
            db.beginTransaction()
            try { assertEquals(b, database.runtimeMessage(db, b, reuse)) }
            finally { db.endTransaction() }
        }
    }

    @Test fun privatePairFreshSqlSeesPaddingMalformedBytesAndCancellation() {
        val row = pairedRow(assistant, 160_000)
        val db = database.writableDatabase
        CommitMessageDecodeReuse().use { reuse ->
            reuse.enablePacking(rotatingRows = true)
            db.beginTransaction()
            try {
                database.writeRuntimeMessage(db, row, reuse, allowUnchanged = true)
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
            reuse.committed(row.id.value)
            for (column in listOf("blocks", "history_segments")) {
                for (change in listOf("replace($column,'Aa','BB')", "substr($column,1,length($column)-1)||char(9)",
                    "CAST(substr(CAST($column AS BLOB),1,length(CAST($column AS BLOB))-1)||x'FF' AS TEXT)")) {
                    db.beginTransaction()
                    try {
                        assertEquals(row, reuse.compactPrior(db, row.conversationId.value, row.id.value, RuntimeRowRead.Point.BEFORE))
                        db.execSQL("UPDATE messages SET $column=$change WHERE id='assistant'")
                        assertNull(reuse.compactPrior(db, row.conversationId.value, row.id.value, RuntimeRowRead.Point.AFTER_CHECKPOINT))
                    } finally { db.endTransaction() } // Roll back each change independently.
                }
            }
            db.beginTransaction()
            try {
                val cancelled = try {
                    Thread.currentThread().interrupt()
                    runCatching { reuse.compactPrior(db, row.conversationId.value, row.id.value, RuntimeRowRead.Point.BEFORE) }.exceptionOrNull()
                } finally { Thread.interrupted() }
                assertTrue(cancelled is java.util.concurrent.CancellationException)
                assertEquals(row, database.runtimeMessage(db, row, reuse))
            } finally { db.endTransaction() }
        }
    }

    @Test fun privatePairBothTriggerBoundariesRollbackWithoutPublishing() {
        val db = database.writableDatabase
        fun step(n: Long) = checkpoint(pairedRow(assistant, 160_000, "Aa$n"), n)
        runtime.commitCheckpoint(step(1))
        runtime.commitCheckpoint(step(2))
        for ((table, id) in listOf("runtime_checkpoints" to "NEW.message_id", "messages" to "NEW.id")) {
            db.execSQL("CREATE TRIGGER bad_pair AFTER UPDATE ON $table WHEN $id='assistant' " +
                "AND instr((SELECT history_segments FROM messages WHERE id=$id),'message_id')>0 BEGIN " +
                "UPDATE messages SET history_segments=replace(history_segments,'message_id','message_xx') WHERE id=$id; END")
            rejected { runtime.commitCheckpoint(step(3)) }
            db.execSQL("DROP TRIGGER bad_pair")
            assertEquals(step(2), runtime.readCommittedCheckpoint(step(2)))
            assertEquals(step(2), SQLiteRuntimeStore.readCheckpointSnapshot(db, assistant.id.value))
            assertEquals(step(2).message, rows().last())
        }
        runtime.commitCheckpoint(step(3))
        assertEquals(step(3), runtime.readCommittedCheckpoint(step(3)))
    }

    @Test fun crossTransactionReuseStillReadsExactColumns() {
        val reuse = CommitMessageDecodeReuse()
        fun <T> sql(work: (SQLiteDatabase) -> T): T {
            val db = database.writableDatabase
            db.beginTransaction()
            try { return work(db).also { db.setTransactionSuccessful() } }
            finally { db.endTransaction() }
        }
        try {
            val first = sql { database.runtimeMessage(it, assistant, reuse) }
            sql { db ->
                assertSame(first, database.runtimeMessage(db, assistant, reuse))
                assertEquals(1, reuse.decodeCount)
                db.execSQL("UPDATE messages SET blocks='[{}]' WHERE id='assistant'")
            }
            rejected { sql { database.runtimeMessage(it, assistant, reuse) } }
            assertEquals(0, reuse.retainedEntries)
            sql { db ->
                db.execSQL("UPDATE messages SET blocks='[]' WHERE id='assistant'")
                database.runtimeMessage(db, assistant, reuse)
            }
            sql { it.execSQL("UPDATE messages SET blocks='[ ]' WHERE id='assistant'") }
            sql { database.runtimeMessage(it, assistant, reuse) }
            assertEquals(4, reuse.decodeCount) // Includes the rejected decode; it is never cached.
        } finally { reuse.close() }
    }

    @Test fun allThreeValidationPointsReadSqlButUnchangedRowsDecodeOnlyOnce() {
        transaction { db, reuse ->
            assertEquals(assistant, database.runtimeMessage(db, assistant, reuse)) // first proof
            database.writeRuntimeMessage(db, assistant, reuse) // second + third proofs
            assertEquals(2, reuse.decodeCount) // assistant once + standalone user once
            assertEquals(2, reuse.retainedEntries)
            // A same-metadata, same-length different body is NOT a hit.
            val changed = assistant.copy(blocks = listOf(MessageBlock.Text("body", "数🙂")))
            database.writeRuntimeMessage(db, changed, reuse)
            assertEquals(3, reuse.decodeCount)
            assertEquals(changed, database.runtimeMessage(db, assistant, reuse))
            db.execSQL("UPDATE messages SET blocks=replace(blocks,'数🙂','字🙃') WHERE id='assistant'")
            assertEquals("字🙃", (database.runtimeMessage(db, assistant, reuse).blocks.single() as MessageBlock.Text).text)
            assertEquals(4, reuse.decodeCount)
        }
    }

    @Test fun rawColumnsNullAndAlternateJsonSpellingAreExactNotSemanticKeys() {
        transaction { db, reuse ->
            fun read() = database.storedMessage(db, assistant.conversationId, assistant.id.value, decodeReuse = reuse)
            read(); read()
            assertEquals(1, reuse.decodeCount)
            val changes = listOf<Pair<String, Any?>>("error" to "", "error" to null, "protocol" to "[ ]",
                "history_segments" to "[ ]", "blocks" to "[ ]", "created_at" to null,
                "created_at" to 13L, "status" to "COMPLETED", "run_id" to "another-run", "role" to "user")
            changes.forEachIndexed { index, (column, value) ->
                val values = ContentValues().apply {
                    when (value) { null -> putNull(column); is Long -> put(column, value); else -> put(column, value as String) }
                }
                assertEquals(1, db.update("messages", values, "id='assistant'", null))
                read()
                // A superseded row is no longer retained, even when a later revision returns to NULL.
                assertEquals(index + 2, reuse.decodeCount)
                val decoded = read()
                assertSame(decoded, read())
                assertEquals(index + 2, reuse.decodeCount)
                assertEquals(1, reuse.retainedEntries)
            }
        }
    }

    @Test fun largeUtf8ScreenToolAndImageSurviveChunkedReadsAndReusableHistory() {
        val result = "a".repeat(65535) + "数🙂".repeat(310000)
        assertTrue(result.toByteArray(Charsets.UTF_8).size > 2 * 1024 * 1024)
        val image = MessageBlock.Image(MessageImageReference(
            MessageImageOwner(assistant.conversationId.value, assistant.id.value),
            "11111111-1111-1111-1111-111111111111", "image/png", 500, "a".repeat(64), 100, 100))
        val blocks = listOf(MessageBlock.Tool(ToolInvocation(ToolCallId("screen"), "screen", "{}"), result), image)
        val large = assistant.copy(blocks = blocks, historySegments = listOf(
            MessageHistorySegment(assistant.id, "assistant", blocks, createdAt = assistant.createdAt)))
        database.save(large)
        transaction { db, reuse ->
            assertEquals(large, database.runtimeMessage(db, large, reuse))
            database.writeRuntimeMessage(db, large, reuse)
            assertEquals(2, reuse.decodeCount)
            assertEquals(large, database.runtimeMessage(db, large, reuse))
        }
        assertEquals(large, rows().last())
    }

    @Test fun canonicalTextBytesRequireEveryByteIncludingEscapesAndPadding() {
        val prefix = "a".repeat(1_120_000) + "\"\\🙂中\n\u0000"
        val block = MessageBlock.Text("body", prefix + "Aa")
        val writer = CheckpointJsonWriter()
        fun bytes(b: MessageBlock.Text) = writer.writeRunningColumnUtf8(database.encodeStoredBlocks(listOf(b)),
            RunCheckpointCodec.MAX_BYTES)
        val original = bytes(block)
        val result = checkNotNull(database.provenTextBytes(original, block))
        check(result.getJSONObject(0).getString("text") === block.text)
        assertNull(database.provenTextBytes(original, MessageBlock.Text("body", prefix + "BB")))
        assertNull(database.provenTextBytes(original, MessageBlock.Text("body2", block.text)))
        for (at in listOf(0, 65536, 1048576, original.lastIndex)) {
            val changed = original.copyOf().apply { this[at] = 0xff.toByte() }
            assertNull(database.provenTextBytes(changed, block))
        }
        assertNull(database.provenTextBytes(original + ByteArray(4096) { 32 }, block))
        assertNull(database.provenTextBytes(original + byteArrayOf(91,93), block))
        val unpaired = MessageBlock.Text("body", prefix + "\uD800")
        assertNull(database.provenTextBytes(bytes(MessageBlock.Text("body", prefix + "?")), unpaired))
    }

    @Test fun neighboringHistorySharesOnlyEqualImmutableLeavesNotReceiptsOrRows() {
        val scratch = HistoryStringReader.Scratch()
        val prefix = "x".repeat(131072) + "🙂\n"
        fun row(id: String, tail: String): Message {
            val body = listOf(MessageBlock.Text("body", prefix + tail))
            val mid = MessageId(id)
            return assistant.copy(id = mid, blocks = body, historySegments = listOf(
                MessageHistorySegment(mid, "assistant", body, createdAt = assistant.createdAt)))
        }
        val first = row("first", "Aa")
        scratch.previous(first)
        fun decode(other: Message): String {
            val raw = MessageHistoryCodec.encode(other.historySegments).toString()
            val read = MessageHistoryCodec.read(raw.reader(), null, scratch)
            check(read == other.historySegments && read !== first.historySegments)
            check(read.single().blocks !== first.historySegments.single().blocks)
            return (read.single().blocks.single() as MessageBlock.Text).text
        }
        val text = (first.blocks.single() as MessageBlock.Text).text
        check(decode(row("second", "Aa")) === text)
        check(decode(row("third", "BB")) == prefix + "BB")
        scratch.previous(assistant.copy(historySegments = emptyList()))
        check(decode(row("fourth", "Aa")) !== text)
    }

    private fun compareBoundProofs(allocated: () -> Long) {
        // Recovery above may have finalized every running fixture. Use an
        // independent row only after all original observations are complete.
        val id = database.create("default").id
        val question = user.copy(id = MessageId("dual-question"), conversationId = id, runId = RunId("dual-run"))
        val reply = assistant.copy(id = MessageId("dual-reply"), conversationId = id, runId = question.runId)
        database.send(question, reply)
        val blocks = listOf(MessageBlock.Text("body", "z".repeat(1_120_000) + "追加🙂"))
        val history = MessageHistorySegment(reply.id, "assistant", blocks, createdAt = reply.createdAt)
        val row = reply.copy(blocks = blocks, historySegments = listOf(history))
        transaction { db, reuse ->
            database.writeRuntimeMessage(db, row, reuse)
            val proved = checkNotNull(reuse.verifiedHistory(db, reply.id.value))
            val h = proved.witness
            val b = checkNotNull(proved.blocks)
            fun one(pair: Boolean): Pair<Long, Long> {
                val before = allocated()
                val t = System.nanoTime()
                val decoded: List<MessageHistorySegment>
                val copy: ByteArray
                if (pair) {
                    val result = checkNotNull(reuse.readBoundPair(db, reply.id.value, h, b, blocks.single().text))
                    decoded = result.history.value
                    copy = result.blocks
                } else {
                    decoded = checkNotNull(reuse.readBoundHistory(db, reply.id.value, h)).value
                    copy = checkNotNull(reuse.copyBoundBlocks(db, reply.id.value, b))
                }
                val ns = System.nanoTime() - t
                val bytes = allocated() - before
                check(decoded == row.historySegments && copy !== b && copy.contentEquals(b))
                return ns to bytes
            }
            for (n in -1..6) {
                val a = one(n % 2 == 0)
                val bNext = one(n % 2 != 0)
                val single = if (n % 2 == 0) bNext else a
                val paired = if (n % 2 == 0) a else bNext
                if (n > 0) check(paired.second < single.second)
                if (n > 0) println("CP_DUAL n=$n split=${single.first} paired=${paired.first} old=${single.second} new=${paired.second}")
            }
        }
    }

    @Test fun streamingHintSharesOnlyCompletePlainStringsAndPreservesFallback() {
        val start = "a".repeat(131072)
        val original = start + "🙂中Aa"
        fun decode(body: String, hint: String): String {
            val segment = MessageHistorySegment(assistant.id, "assistant", listOf(MessageBlock.Text("body", body)))
            val raw = MessageHistoryCodec.encode(listOf(segment)).toString()
            val result = MessageHistoryCodec.read(raw.reader(), null, HistoryStringReader.Scratch(hint)).single()
            check(result == segment)
            return (result.blocks.single() as MessageBlock.Text).text
        }
        check(decode(original, original) === original)
        for (body in listOf(original + "!", original.dropLast(1), start + "🙂中BB", start + "\"\\\n中",
            start + "\u0000", start + "\t", start + "🙂", "!" + original)) {
            check(decode(body, original) == body)
        }
        for (offset in listOf(8191,8192,8193,65535,65536,65537)) {
            val changed = original.replaceRange(offset, offset+1, "中")
            check(decode(changed, original) == changed)
        }
        for (bad in listOf("[\"$original", "[\"$original\\q\"]", "[\"$original\"][]", "[\"$original\u0000\"]")) {
            rejected { MessageHistoryCodec.read(bad.reader(), null, HistoryStringReader.Scratch(original)) }
        }
    }

    @Test fun boundPairChecksBothSqlBlobsAndStrictHistoryBeforeReturning() {
        val blocks = listOf(MessageBlock.Text("body", "x".repeat(1_120_000) + "🙂中Aa"))
        val history = MessageHistorySegment(assistant.id, "assistant", blocks, createdAt = assistant.createdAt)
        val row = assistant.copy(blocks = blocks, historySegments = listOf(history))
        transaction { db, reuse ->
            val writer = CheckpointJsonWriter()
            database.writeRuntimeMessage(db, row, reuse, writer)
            check(reuse.pairHits == 1L)
            val proved = checkNotNull(reuse.verifiedHistory(db, assistant.id.value))
            val h = proved.witness.copyOf()
            val b = checkNotNull(proved.blocks).copyOf()
            val pair = checkNotNull(reuse.readBoundPair(db, assistant.id.value, h, b))
            check(pair.history.value == row.historySegments && pair.blocks !== b && pair.blocks.contentEquals(b))
            fun changed(bytes: ByteArray) = bytes.copyOf().apply { this[SQLiteText.CHUNK_BYTES] = 0xff.toByte() }
            check(reuse.readBoundPair(db, assistant.id.value, h, changed(b)) == null)
            check(reuse.readBoundPair(db, assistant.id.value, changed(h), b) == null)
            CommitMessageDecodeReuse(maxCharacters = h.size.toLong() + b.size - 1).use { tiny ->
                check(tiny.readBoundPair(db, assistant.id.value, h, b) == null)
            }
            val bad = changed(h)
            db.execSQL("UPDATE messages SET history_segments=CAST(? AS TEXT) WHERE id='assistant'", arrayOf(bad))
            check(reuse.readBoundPair(db, assistant.id.value, h, b) == null)
            rejected { reuse.readBoundPair(db, assistant.id.value, bad, b) }
            check(reuse.pairHits == 2L)
            db.execSQL("UPDATE messages SET history_segments=CAST(? AS TEXT) WHERE id='assistant'", arrayOf(h))
            val owned = b.copyOf()
            val transferred = checkNotNull(reuse.takeWrittenPair(db, assistant.id.value, h.copyOf(), owned, null))
            check(transferred.blocks === owned && transferred.history.value == row.historySegments)
            check(reuse.takeWrittenPair(db, assistant.id.value, changed(h), b.copyOf(), null) == null)
            check(reuse.takeWrittenPair(db, assistant.id.value, h.copyOf(), changed(b), null) == null)
            run {
                val witness = checkNotNull(reuse.verifiedHistory(db, assistant.id.value))
                val before = checkNotNull(witness.blocks).copyOf()
                repeat(10) { writer.writeRunningColumnUtf8(org.json.JSONArray().put("n".repeat(1_120_000)+it),2_000_000) }
                check(before.contentEquals(checkNotNull(witness.blocks)))
            }
        }
    }

    @Test fun coldPairUsesOnlyCurrentSqlBytesAndEvictsWithoutWeakeningValidation() {
        val body = "x".repeat(1_120_000) + "增🙂Aa"
        val blocks = listOf(MessageBlock.Text("body", body))
        val segment = MessageHistorySegment(assistant.id,"assistant",blocks,createdAt=assistant.createdAt)
        val row = assistant.copy(blocks=blocks,historySegments=listOf(segment))
        val writer = CheckpointJsonWriter()
        transaction { db, reuse ->
            database.writeRuntimeMessage(db,row,reuse)
            reuse.clear()
            fun read(candidate: Message) = database.runtimeMessage(db,assistant,reuse,candidate,writer)
            val result = read(row)
            check(result == row && result !== row && reuse.coldPairHits == 1L)
            val charge = reuse.retainedCharacters
            check(charge > 2L*SQLiteText.CHUNK_BYTES)
            reuse.trimPairs(74,100)
            check(reuse.retainedCharacters == charge && read(row) == row && reuse.coldPairHits == 1L)
            reuse.trimPairs(75,100)
            check(reuse.retainedCharacters == 0L && !reuse.hasRow(row.id.value))
            check(read(row.copy(createdAt=13L)) == row && reuse.coldPairHits == 1L)
            reuse.clear()
            check(read(row.copy(runId=RunId("other"))) == row && reuse.coldPairHits == 1L)
            reuse.clear()
            db.execSQL("UPDATE messages SET blocks=replace(blocks,'Aa','BB') WHERE id='assistant'")
            val changed = read(row)
            check((changed.blocks.single() as MessageBlock.Text).text.endsWith("BB"))
            check(changed.historySegments==row.historySegments && reuse.coldPairHits==1L)
            reuse.clear()
            db.execSQL("UPDATE messages SET blocks=replace(blocks,'BB','Aa'),history_segments=replace(history_segments,'Aa','BB') WHERE id='assistant'")
            check(read(row).historySegments != row.historySegments && reuse.coldPairHits==1L)
            reuse.clear()
            db.execSQL("UPDATE messages SET history_segments=CAST(x'ff' AS TEXT) WHERE id='assistant'")
            rejected { read(row) }
            check(reuse.coldPairHits==1L)
        }
    }

    @Test fun pairedRawWitnessRechecksBothColumnsChargesBytesAndRejectsCorruption() {
        val blocks = listOf(MessageBlock.Text("body", "x".repeat(1_120_000) + "🙂中Aa"))
        val history = MessageHistorySegment(assistant.id, "assistant", blocks, createdAt = assistant.createdAt)
        val row = assistant.copy(blocks = blocks, historySegments = listOf(history))
        transaction { db, reuse ->
            database.writeRuntimeMessage(db, row, reuse)
            check(reuse.retainedCharacters >= 2L * 1_120_000)
            val proof = checkNotNull(reuse.verifiedHistory(db, assistant.id.value))
            val copy = checkNotNull(proof.blocks)
            val bytes = copy.copyOf()
            val isolated = checkNotNull(reuse.copyBoundBlocks(db, assistant.id.value, bytes))
            bytes[0] = 0
            check(isolated !== bytes && isolated.contentEquals(copy))
            val count = reuse.decodeCount
            check(database.runtimeMessage(db, assistant, reuse) == row && reuse.decodeCount == count)
            db.execSQL("UPDATE messages SET blocks=replace(blocks,'Aa','BB') WHERE id='assistant'")
            check(reuse.verifiedHistory(db, assistant.id.value) == null)
            val changed = database.runtimeMessage(db, assistant, reuse)
            check((changed.blocks.single() as MessageBlock.Text).text.endsWith("BB"))
            check(changed.historySegments == row.historySegments)
            db.execSQL("UPDATE messages SET blocks=CAST(x'ff' AS TEXT) WHERE id='assistant'")
            rejected { database.runtimeMessage(db, assistant, reuse) }
            db.execSQL("UPDATE messages SET blocks=CAST(? AS TEXT) WHERE id='assistant'", arrayOf(copy))
            check(database.runtimeMessage(db, assistant, reuse) == row)
            reuse.clear()
            check(reuse.retainedCharacters == 0L)
        }
    }

    @Test fun extremeWrittenRowRequiresFullFreshProofAndRejectsEqualLengthChanges() {
        val w = CheckpointJsonWriter()
        val long = "abc".repeat(375000)
        fun message(value: String): Message {
            val blocks = listOf(MessageBlock.Text("body", value))
            return assistant.copy(blocks = blocks, historySegments = listOf(
                MessageHistorySegment(assistant.id, assistant.role, blocks, createdAt = assistant.createdAt)))
        }
        val row = message(long + "🙂Aa")
        val other = message(long + "🙂BB")
        val body = w.writeRunningColumnUtf8(database.encodeStoredBlocks(row.blocks), RunCheckpointCodec.MAX_BYTES)
        val history = w.writeRunningColumnUtf8(MessageHistoryCodec.encode(row.historySegments), RunCheckpointCodec.MAX_BYTES)
        transaction { sql, reuse ->
            reuse.enablePacking()
            assertNull(reuse.writtenRow(sql, row, body, history, w, database::encodeStoredBlocks))
            database.writeRuntimeMessage(sql, row, reuse, w)
        }
        val sql = database.writableDatabase
        for (change in listOf("error='!'", "created_at=NULL", "protocol='[ ]'", "run_id='else'",
            "blocks=replace(blocks,'Aa','BB')", "history_segments=replace(history_segments,'Aa','BB')")) {
            sql.beginTransaction()
            try {
                CommitMessageDecodeReuse().use { reuse ->
                    reuse.enablePacking()
                    fun read(candidate: Message) = reuse.writtenRow(sql, candidate, body.copyOf(),
                        history.copyOf(), w, database::encodeStoredBlocks)
                    assertEquals(row, read(row))
                    assertNull(read(other))
                    sql.execSQL("UPDATE messages SET $change WHERE id='assistant'")
                    assertNull(change, read(row))
                }
            } finally { sql.endTransaction() }
        }
        val bad = message(long + "\ud800").historySegments
        val input = row.copy(historySegments = bad)
        val array = app.daiyu.android.context.ArchiveCodec.checkpointArray(listOf(input))
        val decoded = app.daiyu.android.context.ArchiveCodec.decodeCheckpointArray(array).single()
        assertEquals(row.blocks, decoded.blocks)
        assertEquals(long + "?", (decoded.historySegments.single().blocks.single() as MessageBlock.Text).text)
    }

    @Test fun extremePackedSpellingSurvivesCommitAndRetirementWithoutAliasing() {
        val db = database.writableDatabase
        val writer = CheckpointJsonWriter()
        val first = "x".repeat(1_120_000) + "尾🙂<"
        fun message(text: String): Message {
            val blocks = listOf(MessageBlock.Text("body", text))
            return assistant.copy(blocks = blocks, historySegments = listOf(
                MessageHistorySegment(assistant.id, assistant.role, blocks, createdAt = assistant.createdAt)))
        }
        CommitMessageDecodeReuse().use { reuse ->
            reuse.enablePacking()
            for (text in listOf(first, first + "/尾", first + "/尾🙂")) {
                val row = message(text)
                reuse.prepare(row.id.value, writer, row)
                val before = writer.appendedPrefixBytes
                val root = org.json.JSONObject().put("text", text)
                val bytes = writer.writeRunningUtf8(root, RunCheckpointCodec.MAX_BYTES)
                val copied = writer.copiedSpan()
                writer.endAppend()
                assertNull(writer.copiedSpan())
                if (text != first) {
                    val packed = checkNotNull(reuse.packPayload(row.id.value, bytes, copied))
                    assertNull(reuse.packPayload("other", bytes, copied))
                    val restored = ByteArray(bytes.size)
                    packed.restore(restored)
                    assertArrayEquals(bytes, restored)
                }
                assertArrayEquals(CheckpointJsonWriter().writeRunningUtf8(root, RunCheckpointCodec.MAX_BYTES), bytes)
                if (text != first) assertTrue(writer.appendedPrefixBytes > before)
                db.beginTransaction()
                try {
                    database.writeRuntimeMessage(db, row, reuse, writer)
                    db.setTransactionSuccessful()
                } finally { db.endTransaction() }
                writer.releaseColumns()
                reuse.committed(row.id.value)
                assertEquals(row, rows().last())
            }
        }
    }

    @Test fun extremeIndependentHistoryUsesOnlyPublishedImmutableRowsAndChecksBothColumns() {
        val db = database.writableDatabase
        val blocks = listOf(MessageBlock.Text("body", "xy".repeat(560000) + "尾🙂Aa"))
        val segment = MessageHistorySegment(assistant.id, assistant.role, blocks, createdAt = assistant.createdAt)
        val row = assistant.copy(blocks = blocks, historySegments = listOf(segment))
        val reader = app.daiyu.android.context.HistoryReceiptEvidence(db, null)
        fun cached() = reader.reuse(row.conversationId, row.id, row.runId, row.role, row.status, row.createdAt)
        assertNull(cached())
        runtime.commitCheckpoint(checkpoint(row))
        assertNull(cached())
        val frozen = app.daiyu.android.context.ContextService.read(db, row.conversationId).last()
        assertEquals(row, frozen)
        for (change in listOf("created_at=NULL", "error='x'", "protocol='[ ]'", "run_id='other'",
            "status='COMPLETED'", "blocks=replace(blocks,'Aa','BB')",
            "history_segments=replace(history_segments,'Aa','BB')")) {
            db.beginTransaction()
            try {
                assertSame(frozen, cached())
                assertNull(reader.reuse(row.conversationId, row.id, RunId("other"), row.role, row.status, row.createdAt))
                db.execSQL("UPDATE messages SET $change WHERE id='assistant'")
                assertNull(change, cached())
            } finally { db.endTransaction() }
        }
        database.trimChatCaches()
        db.beginTransaction()
        try { assertNull(cached()) } finally { db.endTransaction() }
    }

    @Test fun extremeRestoredRowRequiresFreshIdentityAndIndependentBodyAndHistory() {
        val db = database.writableDatabase
        val blocks = listOf(MessageBlock.Text("body", "x".repeat(1_120_000) + "尾🙂Aa"))
        val part = MessageHistorySegment(assistant.id, assistant.role, blocks, createdAt = assistant.createdAt)
        val message = assistant.copy(blocks = blocks, historySegments = listOf(part))
        CommitMessageDecodeReuse().use { reuse ->
            reuse.enablePacking()
            db.beginTransaction()
            try {
                database.writeRuntimeMessage(db, message, reuse)
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
            reuse.committed(assistant.id.value)
            val published = checkNotNull(reuse.publishedRow(assistant.id.value))
            app.daiyu.android.context.HistoryReceiptEvidence.attach(db, reuse)
            val reader = app.daiyu.android.context.HistoryReceiptEvidence(db, null)
            fun snapshot() = reader.reuse(message.conversationId, message.id, message.runId,
                message.role, message.status, message.createdAt)
            reuse.prepare(assistant.id.value)
            assertSame(published, reuse.publishedRow(assistant.id.value))
            assertTrue(reuse.retainedCharacters <= 20L * 1024 * 1024)
            fun cached() = reuse.runningRow(db, assistant.conversationId.value, assistant.id.value)
            for (change in listOf("created_at=NULL", "error='x'", "protocol='[ ]'", "run_id='other'",
                "status='COMPLETED'", "blocks=replace(blocks,'Aa','BB')",
                "history_segments=replace(history_segments,'Aa','BB')")) {
                db.beginTransaction()
                try {
                    assertEquals(message, cached())
                    assertEquals(message, snapshot())
                    assertNull(reuse.runningRow(db, "other", assistant.id.value))
                    db.execSQL("UPDATE messages SET $change WHERE id='assistant'")
                    assertNull(change, cached())
                    assertNull(change, snapshot())
                } finally { db.endTransaction() }
            }
            reuse.clear()
            assertNull(reuse.publishedRow(assistant.id.value))
        }
    }

    @Test fun extremeFieldUpperBoundStillChecksExactLimitAndMixedUnicode() {
        val limit = 4 * 1024 * 1024
        fun segment(text: String) = MessageHistorySegment(assistant.id, assistant.role,
            listOf(MessageBlock.Text("body", text)), createdAt = assistant.createdAt)
        val prefix = "中".repeat(limit / 3)
        MessageHistoryCodec.validateSegment(segment(prefix))
        MessageHistoryCodec.validateSegment(segment(prefix + "a"))
        rejected { MessageHistoryCodec.validateSegment(segment(prefix + "ab")) }
        val text = "🙂".repeat(limit / 4)
        MessageHistoryCodec.validateSegment(segment(text))
        rejected { MessageHistoryCodec.validateSegment(segment(text + "x")) }
        val mixed = "a\\b\"🙂中\n".repeat(125000)
        val part = segment(mixed)
        val row = assistant.copy(blocks = part.blocks, historySegments = listOf(part))
        transaction { db, reuse ->
            val writer = CheckpointJsonWriter()
            database.writeRuntimeMessage(db, row, reuse, writer)
            val restored = database.runtimeMessage(db, assistant, reuse)
            assertEquals(row, restored)
            assertNotSame(part, restored.historySegments.single())
            assertEquals(1L, reuse.pairHits)
            val h = writer.writeRunningColumnUtf8(MessageHistoryCodec.encode(listOf(part)), RunCheckpointCodec.MAX_BYTES)
            val b = writer.writeRunningColumnUtf8(database.encodeStoredBlocks(part.blocks), RunCheckpointCodec.MAX_BYTES)
            val wrong = segment(mixed.dropLast(1) + "x")
            val result = checkNotNull(reuse.takeWrittenPair(db, row.id.value, h, b,
                (wrong.blocks.single() as MessageBlock.Text).text, writer, wrong))
            assertEquals(part, result.history.value.single())
        }
    }

    @Test fun postWriteUsesOnlyExactHistoryBytesAndStillValidatesTriggerChanges() {
        val blocks = listOf(MessageBlock.Text("body", "中🙂".repeat(160000) + "Aa"))
        val large = assistant.copy(blocks = blocks, historySegments = listOf(
            MessageHistorySegment(assistant.id, "assistant", blocks, createdAt = assistant.createdAt)))
        transaction { db, reuse ->
            database.writeRuntimeMessage(db, large, reuse)
            assertEquals(1L, reuse.boundHistoryHits)
            val count = reuse.decodeCount
            assertEquals(large, database.runtimeMessage(db, assistant, reuse))
            assertEquals(count, reuse.decodeCount)
            val bytes = db.rawQuery("SELECT CAST(history_segments AS BLOB) FROM messages WHERE id='assistant'", null)
                .use { check(it.moveToFirst()); it.getBlob(0) }
            assertTrue(bytes.size >= SQLiteText.CHUNK_BYTES)
            assertSame(bytes, checkNotNull(reuse.readBoundHistory(db, "assistant", bytes)).witness)
            val tight = CommitMessageDecodeReuse(maxCharacters = 1024)
            tight.use { assertNull(it.readBoundHistory(db, "assistant", bytes)) }
            db.execSQL("UPDATE messages SET history_segments=replace(history_segments,'Aa','BB') WHERE id='assistant'")
            assertNull(reuse.readBoundHistory(db, "assistant", bytes))
            db.execSQL("UPDATE messages SET history_segments=replace(history_segments,'BB','Aa') WHERE id='assistant'")
        }
        val db = database.writableDatabase
        db.execSQL("CREATE TRIGGER bad_history AFTER UPDATE OF history_segments ON messages " +
            "WHEN NEW.id='assistant' BEGIN UPDATE messages SET history_segments=" +
            "replace(NEW.history_segments,'message_id','message_xx') WHERE id=NEW.id; END")
        val changedBlocks = listOf(MessageBlock.Text("body", "x".repeat(1_100_000)))
        val changed = large.copy(blocks = changedBlocks, historySegments = listOf(
            MessageHistorySegment(assistant.id, "assistant", changedBlocks, createdAt = assistant.createdAt)))
        rejected { transaction { d, reuse -> database.writeRuntimeMessage(d, changed, reuse) } }
        assertEquals(large, rows().last())
    }

    @Test fun firstReadRejectsCorruptOldMessageBeforeWritingCheckpoint() {
        database.writableDatabase.execSQL("UPDATE messages SET history_segments='[{}]' WHERE id='assistant'")
        rejected { runtime.commitCheckpoint(checkpoint()) }
        assertNull(SQLiteRuntimeStore.readCheckpointSnapshot(database.readableDatabase, assistant.id.value))
    }

    @Test fun checkpointInsertTriggerChangingOldHistoryIsCaughtBySecondFullReadAndRollsBack() {
        val db = database.writableDatabase
        db.execSQL("CREATE TRIGGER change_old_message AFTER INSERT ON runtime_checkpoints BEGIN " +
            "UPDATE messages SET history_segments='[{}]' WHERE id=NEW.message_id; END")
        rejected { runtime.commitCheckpoint(checkpoint()) }
        assertEquals(listOf(user, assistant), rows())
        assertNull(SQLiteRuntimeStore.readCheckpointSnapshot(db, assistant.id.value))
        db.execSQL("DROP TRIGGER change_old_message")
        runtime.commitCheckpoint(checkpoint())
        assertEquals(checkpoint(), runtime.readCommittedCheckpoint(checkpoint()))
    }

    @Test fun checkpointUpdateTriggerChangingOldHistoryAlsoRollsBackAndKeepsDurableAck() {
        val first = checkpoint()
        runtime.commitCheckpoint(first)
        val db = database.writableDatabase
        db.execSQL("CREATE TRIGGER change_old_message AFTER UPDATE ON runtime_checkpoints BEGIN " +
            "UPDATE messages SET history_segments='[{}]' WHERE id=NEW.message_id; END")
        val next = checkpoint(assistant.copy(blocks = listOf(MessageBlock.Text("body", "next"))), 2)
        rejected { runtime.commitCheckpoint(next) }
        assertEquals(first, runtime.readCommittedCheckpoint(first))
        assertEquals(first, SQLiteRuntimeStore.readCheckpointSnapshot(db, assistant.id.value))
        assertEquals(listOf(user, assistant), rows())
        db.execSQL("DROP TRIGGER change_old_message")
        runtime.commitCheckpoint(next)
        assertEquals(next, runtime.readCommittedCheckpoint(next))
    }

    @Test fun messageUpdateTriggerCorruptingNewHistoryIsCaughtByThirdReadAndRollsBack() {
        val db = database.writableDatabase
        db.execSQL("CREATE TRIGGER break_new_history AFTER UPDATE ON messages WHEN NEW.id='assistant' AND NEW.history_segments!='[{}]' BEGIN " +
            "UPDATE messages SET history_segments='[{}]' WHERE id=NEW.id; END")
        rejected { runtime.commitCheckpoint(checkpoint(assistant.copy(blocks = listOf(MessageBlock.Text("body", "new"))))) }
        assertEquals(listOf(user, assistant), rows())
        assertNull(SQLiteRuntimeStore.readCheckpointSnapshot(db, assistant.id.value))
    }

    @Test fun messageTimeChangeBetweenFirstAndSecondReadIsNotHiddenByCache() {
        val db = database.writableDatabase
        db.execSQL("CREATE TRIGGER change_old_time AFTER INSERT ON runtime_checkpoints BEGIN " +
            "UPDATE messages SET created_at=13 WHERE id=NEW.message_id; END")
        rejected { runtime.commitCheckpoint(checkpoint()) }
        assertEquals(listOf(user, assistant), rows())
        assertNull(SQLiteRuntimeStore.readCheckpointSnapshot(db, assistant.id.value))
    }

    @Test fun historyRescansFreshIdsAndRejectsCrossMessageMismatchEvenWithCachedAssistant() {
        val extra = user.copy(id = MessageId("extra"), blocks = listOf(MessageBlock.Text("extra", "accepted")))
        val withHistory = assistant.copy(historySegments = listOf(
            MessageHistorySegment(assistant.id, "assistant", emptyList()),
            MessageHistorySegment(extra.id, "user", extra.blocks)))
        database.save(withHistory)
        rejected {
            transaction { db, reuse ->
                database.runtimeMessage(db, withHistory, reuse)
                database.insertRuntimeSupplement(db, withHistory, extra.copy(blocks = listOf(MessageBlock.Text("extra", "changed"))))
                database.writeRuntimeMessage(db, withHistory, reuse)
            }
        }
        assertEquals(listOf(user, withHistory), rows()) // inserted ID and writes rolled back
    }

    @Test fun supplementalMessageAndCheckpointAckRemainAtomicAndDurable() {
        val first = checkpoint()
        runtime.commitCheckpoint(first)
        val extra = user.copy(id = MessageId("extra"), blocks = listOf(MessageBlock.Text("extra", "追加🙂")), createdAt = null)
        val next = first.copy(revision = 2, supplements = listOf(extra))
        runtime.commitSupplement(next, extra)
        assertEquals(next, runtime.readCommittedCheckpoint(next))
        assertEquals(listOf(user, next.message, extra), rows())
        rejected { runtime.commitSupplement(next.copy(revision = 3), extra) }
        assertEquals(next, runtime.readCommittedCheckpoint(next))
        runtime.close(); database.close()
        database = ConversationDatabase(RuntimeEnvironment.getApplication())
        assertEquals(next, SQLiteRuntimeStore.readCheckpointSnapshot(database.readableDatabase, assistant.id.value))
        assertEquals(listOf(user, next.message, extra), rows())
    }

    private fun nativeHistoryMessage(randomPadding: Boolean = false): Message {
        val png = java.util.Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aE6sAAAAASUVORK5CYII=")
        val padding = ByteArray(1_000_000)
        if (randomPadding) java.util.Random(37L).nextBytes(padding)
        val type = "raNd".toByteArray(Charsets.US_ASCII)
        val crc = java.util.zip.CRC32().apply { update(type); update(padding) }.value.toInt()
        val chunk = java.io.ByteArrayOutputStream().apply {
            write(java.nio.ByteBuffer.allocate(4).putInt(padding.size).array()); write(type); write(padding)
            write(java.nio.ByteBuffer.allocate(4).putInt(crc).array())
        }.toByteArray()
        val bytes = png.copyOfRange(0, png.size - 12) + chunk + png.copyOfRange(png.size - 12, png.size)
        val args = "{\"operation\":\"screenshot\"}"
        val result = org.json.JSONObject().put("observation_id", "native-fixture").put("width", 1).put("height", 1)
            .put("mime_type", "image/png").put("data_base64", java.util.Base64.getEncoder().encodeToString(bytes)).toString()
        val block = MessageBlock.Tool(ToolInvocation(ToolCallId("large-screen"), "screen", args), result)
        val protocol = listOf(org.json.JSONObject().put("type", "function_call").put("call_id", "large-screen")
            .put("name", "screen").put("arguments", args).toString(), org.json.JSONObject()
            .put("type", "function_call_output").put("call_id", "large-screen").put("output", result).toString())
        assertTrue(protocol.last().length > 1_000_000)
        return assistant.copy(blocks = listOf(block), protocolItems = protocol, historySegments = listOf(
            MessageHistorySegment(assistant.id, "assistant", listOf(block), protocol, createdAt = assistant.createdAt)))
    }

    /** Keep four independently decoded conversations live. No process data or raw rows in output. */
    @Test fun contextFourRetainedConversationsUnderPressure() {
        val heap = Runtime.getRuntime()
        fun used() = heap.totalMemory() - heap.freeMemory()
        val db = database.writableDatabase
        val seed = nativeHistoryMessage()
        val width = if (System.getProperty("daiyu.pressure.twenty") == "true") 20 else 4
        val ids = List(width) { index ->
            val id = database.create("default").id
            repeat(6) { n ->
                val mid = MessageId("history-$index-$n")
                val row = seed.copy(id = mid, conversationId = id, runId = RunId("run-$index-$n"),
                    status = RunStatus.COMPLETED, historySegments = listOf(seed.historySegments.single().copy(messageId = mid)))
                db.insertOrThrow("messages", null, app.daiyu.android.context.ContextService.messageValues(row))
            }
            id
        }
        val service = app.daiyu.android.context.ContextService
        check(service.read(db, ids.first()).size == 6)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(width)
        val sampler = java.util.concurrent.Executors.newSingleThreadScheduledExecutor()
        val unit = java.util.concurrent.TimeUnit.MILLISECONDS
        // Host-only counter: sampled on the actual reader threads, not the sampler.
        // A missing or disabled counter must not be represented by a measurement of zero.
        val soak = System.getProperty("daiyu.context.soak") == "true"
        val allocated: (() -> Long)? = if (!soak) null else {
            val bean = Class.forName("java.lang.management.ManagementFactory").getMethod("getThreadMXBean").invoke(null)
            val api = Class.forName("com.sun.management.ThreadMXBean")
            check(api.getMethod("isThreadAllocatedMemoryEnabled").invoke(bean) == true)
            val readBytes = api.getMethod("getCurrentThreadAllocatedBytes")
            val read = { (readBytes.invoke(bean) as Long).also { check(it >= 0) } }
            read
        }
        val collections: (() -> Long)? = if (!soak) null else {
            val beans = Class.forName("java.lang.management.ManagementFactory")
                .getMethod("getGarbageCollectorMXBeans").invoke(null) as List<*>
            val count = Class.forName("java.lang.management.GarbageCollectorMXBean").getMethod("getCollectionCount")
            check(beans.isNotEmpty())
            val read = { beans.sumOf { (count.invoke(it) as Long).also { value -> check(value >= 0L) } } }
            read
        }
        fun measure(round: Int, natural: Boolean = false) {
            val gcBefore = collections?.invoke() ?: 0L
            val before = used()
            val peak = java.util.concurrent.atomic.AtomicLong(before)
            val task = sampler.scheduleAtFixedRate({ peak.accumulateAndGet(used()) { a, b -> maxOf(a, b) } }, 0, 5, unit)
            val allocations = LongArray(width)
            val gate = java.util.concurrent.CyclicBarrier(width)
            val start = System.nanoTime()
            val results = try {
                ids.mapIndexed { index, id -> pool.submit<List<Message>> {
                    gate.await(30000, unit)
                    val counter = if (natural) checkNotNull(allocated) else null
                    val startBytes = counter?.invoke() ?: 0L
                    val rows = service.read(db, id)
                    if (counter != null) allocations[index] = counter() - startBytes
                    rows
                } }.map { it.get(120000, unit) }
            } finally { task.cancel(false) }
            val ms = (System.nanoTime() - start) / 1_000_000
            val held = used()
            // The assertions below materialize lazy tool/protocol bodies on the
            // verifier, after sampling stops. Never charge that work to readers.
            val split = natural && width == 20
            val gcHeld = if (split) checkNotNull(collections).invoke() else 0L
            val verifyStart = if (split) checkNotNull(allocated).invoke() else 0L
            val verifyNs = if (split) System.nanoTime() else 0L
            var chars = 0L
            results.forEachIndexed { i, messages ->
                check(messages.size == 6)
                messages.forEach { row ->
                    check(row.conversationId == ids[i] && row.protocolItems == seed.protocolItems && row.blocks == seed.blocks)
                    val segment = row.historySegments.single()
                    check(row.protocolItems.last() === segment.protocolItems.last())
                    val result = (row.blocks.single() as MessageBlock.Tool).result!!
                    check(result === (segment.blocks.single() as MessageBlock.Tool).result)
                    chars += row.protocolItems.last().length + result.length
                }
            }
            if (natural) {
                val elapsedNs = if (split) System.nanoTime() - verifyNs else 0L
                val verified = if (split) checkNotNull(allocated).invoke() - verifyStart else 0L
                val gcEnd = checkNotNull(collections).invoke()
                val delta = gcEnd - gcBefore
                check(allocations.all { it > 0 } && delta >= 0)
                if (split) {
                    check(gcHeld in gcBefore..gcEnd && verified > 0 && elapsedNs > 0)
                    println("CONTEXT_VERIFY round=$round reader_gc=${gcHeld - gcBefore} verify_gc=${gcEnd - gcHeld} " +
                        "verify_bytes=$verified verify_ns=$elapsedNs after=${used()}")
                }
                println("CONTEXT_ALLOC round=$round reader_bytes=${allocations.sum()}")
                println("CONTEXT_GC round=$round cycles=$delta")
            }
            val label = if (natural) "CONTEXT_NATURAL" else "CONTEXT_HEAP"
            println("$label round=$round cap=${heap.maxMemory()} before=$before sampled=${maxOf(peak.get(), held)} held=$held ms=$ms shared_chars=$chars")
        }
        try {
            if (width == 20) {
                check(soak && ids.toSet().size == 20 && heap.maxMemory() == 512L * 1024 * 1024)
                println("CONTEXT_TWENTY width=$width rows=6")
                repeat(36) { measure(it + 1, natural = true) }
                println("CONTEXT_NATURAL_END used=${used()}")
                return
            }
            repeat(3) { round ->
                // Test-only collection outside the timed interval, never in production.
                System.gc()
                measure(round + 1)
            }
            System.gc()
            println("CONTEXT_RELEASE used=${used()}")
            // Separate phase after the original comparison. No explicit GC, no sleeps.
            if (soak) {
                repeat(36) { measure(it + 1, natural = true) }
                println("CONTEXT_NATURAL_END used=${used()}")
                CloudHistoryAllocation(checkNotNull(allocated)).run(db, ids.first())
            }
        } finally {
            sampler.shutdownNow()
            pool.shutdownNow()
            check(pool.awaitTermination(30000, unit) && sampler.awaitTermination(30000, unit))
        }
    }

    @Test fun extremeReceiptCacheProvesAllColumnsAndDecodesChangedRows() {
        val original = nativeHistoryMessage().copy(status = RunStatus.COMPLETED)
        database.save(original)
        val db = database.writableDatabase
        fun reload() = app.daiyu.android.context.ContextService.read(db, assistant.conversationId).last()
        val first = reload()
        assertEquals(original, first)
        assertTrue(first.blocks is app.daiyu.android.context.SharedReceiptProtocol.ToolList)
        assertSame(first, reload())
        db.execSQL("UPDATE messages SET error='changed' WHERE id='assistant'")
        assertEquals("changed", reload().error)
        db.execSQL("UPDATE messages SET error=NULL,protocol=replace(protocol,'native-fixture','native-fixturX') WHERE id='assistant'")
        assertEquals(original.protocolItems.last().replace("native-fixture", "native-fixturX"), reload().protocolItems.last())
        db.execSQL("UPDATE messages SET protocol=replace(protocol,'native-fixturX','native-fixture'),blocks='[]' WHERE id='assistant'")
        assertTrue(reload().blocks.isEmpty())
        db.execSQL("UPDATE messages SET blocks=CAST(? AS TEXT),history_segments='[' WHERE id='assistant'",
            arrayOf(app.daiyu.android.context.ArchiveCodec.blocks(original.blocks).toString()))
        rejected { reload() }
        assertEquals(original, first)
    }

    @Test fun extremeDraftQueueIsOrderedUnderWriterContentionAndCannotReviveAClearedDraft() {
        val db = database.writableDatabase
        val owner = assistant.conversationId
        val errors = java.util.concurrent.atomic.AtomicInteger()
        val pool = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            db.beginTransaction()
            try {
                pool.submit {
                    repeat(24) { n ->
                        database.enqueueDraft(owner, "value-$n") { errors.incrementAndGet() }
                        database.enqueueDraft(null, "global-$n") { errors.incrementAndGet() }
                    }
                }.get(5, java.util.concurrent.TimeUnit.SECONDS)
                rejected { database.awaitDraftWrites() }
            } finally { db.endTransaction() }
            assertEquals("value-23", database.visibleConversation(owner)?.draft)
            assertEquals("global-23", database.draft())
            database.enqueueDraft(owner, "queued") { errors.incrementAndGet() }
            database.draft(owner, "")
            assertEquals("", database.visibleConversation(owner)?.draft)
            assertEquals(0, errors.get())
            database.enqueueDraft(ConversationId("not-present"), "x") { errors.incrementAndGet() }
            database.awaitDraftWrites()
            assertEquals(1, errors.get())
            assertEquals("global-23", database.draft())
        } finally { pool.shutdownNow() }
    }

    @Test fun receiptPackingSurvivesSameSizeLoansAndRejectsLossyUnicode() {
        val encoder = PackedSqlBytes.Encoder()
        val evidence = app.daiyu.android.context.HistoryReceiptEvidence
        val base = "abc".repeat(180000)
        val ascii = "\u0000" + base + "\u007f"
        val saved = checkNotNull(evidence.packBody(ascii, encoder))
        val unicode = base + "🙂"
        val other = checkNotNull(evidence.packBody(unicode, encoder))
        assertNull(evidence.packBody(base + "x\ud800", encoder))
        assertEquals(ascii, evidence.restoreBody(saved, true))
        assertEquals(unicode, evidence.restoreBody(other, false))
        assertEquals(ascii, evidence.restoreBody(saved, true))
    }

    @Test fun sendFreezeKeepsRandomReceiptLazyThroughPhysicalAndLogicalHistory() {
        val original = nativeHistoryMessage(randomPadding = true)
        database.save(original)
        val row = app.daiyu.android.context.ContextService.read(database.writableDatabase, original.conversationId).last()
        // Random data exceeds the single 128 KiB receipt budget. This path must
        // retain the paged immutable leaves, not materialize either protocol list.
        val segment = row.historySegments.single()
        assertTrue(row.blocks is ColdHistoryList<*>)
        assertTrue(segment.blocks is ColdHistoryList<*>)
        assertTrue(row.protocolItems is ColdHistoryList<*>)
        assertTrue(segment.protocolItems is ColdHistoryList<*>)
        val captured = app.daiyu.android.context.freezeContextMessages(listOf(row))
        val retained = app.daiyu.android.ControllerVideoHistorySnapshot(row.conversationId, true, captured).rows.single()
        assertSame(row.blocks, retained.blocks)
        assertSame(segment.blocks, retained.historySegments.single().blocks)
        assertSame(row.protocolItems, retained.protocolItems)
        assertSame(row.historySegments.single().protocolItems, retained.historySegments.single().protocolItems)
        val logical = app.daiyu.android.context.freezeContextMessages(MessageHistory.expand(captured))
        val input = app.daiyu.android.context.freezeContextMessages(logical)
        assertSame(segment.blocks, input.single().blocks)
        assertSame(row.historySegments.single().protocolItems, input.single().protocolItems)
        assertEquals(original, retained)
        assertEquals(MessageHistory.expand(listOf(original)), input)
    }

    @Test fun physicalSnapshotsKeepLazyReceiptViewsButNeverBorrowMutableLists() {
        val original = nativeHistoryMessage()
        val compact = app.daiyu.android.context.SharedReceiptProtocol.compact(original)
        val view = compact.protocolItems as app.daiyu.android.context.SharedReceiptProtocol
        val packed = checkNotNull(view.packed(compact, PackedSqlBytes.Encoder()))
        for (source in listOf(compact, packed)) {
            val snapshot = app.daiyu.android.ControllerVideoHistorySnapshot(
                source.conversationId, true, app.daiyu.android.context.freezeContextMessages(listOf(source)))
            val frozen = snapshot.retaining(snapshot.rows).rows.single()
            assertNotSame(source, frozen)
            assertSame(source.protocolItems, frozen.protocolItems)
            assertSame(source.historySegments.single().protocolItems, frozen.historySegments.single().protocolItems)
            if (source === packed) {
                assertSame(source.blocks, frozen.blocks)
                assertSame(source.historySegments.single().blocks, frozen.historySegments.single().blocks)
            }
            assertEquals(original, frozen)
            assertEquals(MessageHistory.expand(listOf(original)), MessageHistory.expand(listOf(frozen)))
        }
        val items = original.protocolItems.toMutableList()
        val blocks = original.blocks.toMutableList()
        val segments = mutableListOf(original.historySegments.single().copy(protocolItems = items, blocks = blocks))
        val outer = mutableListOf(original.copy(protocolItems = items, blocks = blocks, historySegments = segments))
        val frozen = app.daiyu.android.physicalVideoHistoryCopy(outer)
        val notes = mutableListOf(ReportedReasoning("item", "sample"))
        val prepared = app.daiyu.android.context.freezeContextMessages(listOf(outer.single().copy(
            reportedReasoning = notes, historySegments = listOf(segments.single().copy(reportedReasoning = notes)))))
        items.clear(); blocks.clear(); segments.clear(); outer.clear(); notes.clear()
        assertEquals(listOf(original), frozen)
        val expected = listOf(ReportedReasoning("item", "sample"))
        assertEquals(original.copy(reportedReasoning = expected, historySegments = listOf(
            original.historySegments.single().copy(reportedReasoning = expected))), prepared.single())
    }

    @Test fun extremeReceiptSpellingIsExactWithoutTheOriginalOrItsLists() {
        val seed = nativeHistoryMessage()
        val retained = app.daiyu.android.context.SharedReceiptProtocol.compact(seed)
        val view = retained.protocolItems as app.daiyu.android.context.SharedReceiptProtocol
        assertEquals(seed.protocolItems.last(),view.reconstructed())
        assertNotSame(retained.protocolItems,retained.historySegments.single().protocolItems)
        assertSame(retained.protocolItems.last(),retained.historySegments.single().protocolItems.last())
        assertEquals(seed,retained)
        assertEquals(seed.hashCode(),retained.hashCode())
        assertThrows(IndexOutOfBoundsException::class.java) { view[2] }
        val body = "start \"\\/🙂" + "abc".repeat(100000) + "\\end"
        val tool = (seed.blocks.single() as MessageBlock.Tool).copy(result=body)
        val raw = org.json.JSONObject().put("output",body).put("extra","tail").toString()
        val items = mutableListOf("start",raw)
        val segment = seed.historySegments.single().copy(blocks=listOf(tool),protocolItems=items)
        val row = seed.copy(blocks=listOf(tool),protocolItems=items,historySegments=listOf(segment))
        val packed = app.daiyu.android.context.SharedReceiptProtocol.compact(row)
        val code = packed.protocolItems as app.daiyu.android.context.SharedReceiptProtocol
        assertEquals(raw, code.reconstructed())
        val changed = row.copy(protocolItems=listOf("start",raw.replaceFirst("abc","acc")))
        assertSame(changed,app.daiyu.android.context.SharedReceiptProtocol.compact(changed))
        items[1]=raw.dropLast(10).replaceFirst("abc","xbc")
        assertSame(row,app.daiyu.android.context.SharedReceiptProtocol.compact(row))
        items.clear()
        assertEquals(listOf("start",raw),packed.protocolItems)
        assertEquals(raw,code.reconstructed())
        database.save(seed)
        val actual = app.daiyu.android.context.ContextService.read(database.writableDatabase, assistant.conversationId).last()
        assertEquals(seed,actual)
        assertEquals(seed.protocolItems.last(),(actual.protocolItems as app.daiyu.android.context.SharedReceiptProtocol).reconstructed())
    }

    @Test fun contextLargeProtocolAndBodyShareOnlyByteProvenHistoryValues() {
        val original = nativeHistoryMessage()
        database.save(original)
        val db = database.writableDatabase
        repeat(3) {
            val row = app.daiyu.android.context.ContextService.read(db, assistant.conversationId).last()
            check(row == original)
            val history = row.historySegments.single()
            assertNotSame(row.protocolItems, history.protocolItems)
            assertSame(row.protocolItems.last(), history.protocolItems.last())
            val result = (row.blocks.single() as MessageBlock.Tool).result
            assertSame(result, (history.blocks.single() as MessageBlock.Tool).result)
            println("CONTEXT_SHARED protocol_chars=${row.protocolItems.last().length} result_chars=${result!!.length}")
        }
        // Same length changes must be read from the independent owner, not inferred from the segment.
        db.execSQL("UPDATE messages SET protocol=replace(protocol,'native-fixture','native-fixturX')," +
            "blocks=replace(blocks,'native-fixture','native-fixturX') WHERE id='assistant'")
        val changed = app.daiyu.android.context.ContextService.read(db, assistant.conversationId).last()
        check(changed.protocolItems.last() == original.protocolItems.last().replace("native-fixture", "native-fixturX"))
        check((changed.blocks.single() as MessageBlock.Tool).result ==
            (original.blocks.single() as MessageBlock.Tool).result!!.replace("native-fixture", "native-fixturX"))
        check(changed.historySegments == original.historySegments)
    }

    @Test fun adjacentHistoryRequiresCompleteCanonicalBytesAndIndependentValidation() {
        val previous = nativeHistoryMessage()
        val old = previous.historySegments.single().copy(messageId = MessageId("prior"))
        val expected = old.copy(messageId = assistant.id)
        val wire = MessageHistoryCodec.encode(listOf(expected)).toString()
        val proof = app.daiyu.android.context.ContextMessageColumns.Proof()
        transaction { db, _ ->
            fun save(raw: String) = db.execSQL("UPDATE messages SET history_segments=? WHERE id='assistant'", arrayOf(raw))
            fun propose(receipt: ScreenHistoryReceiptReuse) = app.daiyu.android.context.ContextMessageColumns(
                db, "assistant", null, listOf(old), proof).adjacentHistory(receipt)
            save(wire)
            val receipt = ScreenHistoryReceiptReuse(maxEntries = 1)
            val result = checkNotNull(propose(receipt)).single()
            check(receipt.validationCalls == 1L && result == expected && result.blocks !== old.blocks &&
                result.protocolItems !== old.protocolItems && result.messageId != old.messageId)
            for (changed in listOf(wire.replace("native-fixture", "native-fixturX"),
                wire.replace("\"assistant\"", "\"assistanX\""), wire.dropLast(1), wire + " ", wire + "[]",
                wire.replaceRange(SQLiteText.CHUNK_BYTES, SQLiteText.CHUNK_BYTES + 1, "!"))) {
                check(changed != wire)
                save(changed)
                check(propose(ScreenHistoryReceiptReuse()) == null)
            }
            save(wire)
            db.execSQL("UPDATE messages SET history_segments='[]' WHERE id='assistant'")
        }
    }

    @Test fun contextChunkProofRequiresExactBytesLengthAndCancellation() {
        val proof = app.daiyu.android.context.ContextMessageColumns.Proof()
        val size = SQLiteText.CHUNK_BYTES
        transaction { db, _ ->
            for (n in listOf(size, size + 1, size - 1, 2 * size)) {
                val text = "a".repeat(n - 4)
                val segment = MessageHistorySegment(assistant.id, "assistant", emptyList(), listOf(text))
                val wire = "[\"$text\"]"
                fun save(value: String) = db.execSQL("UPDATE messages SET protocol=? WHERE id='assistant'", arrayOf(value))
                fun read(signal: android.os.CancellationSignal? = null) = app.daiyu.android.context.ContextMessageColumns(
                    db, "assistant", signal, listOf(segment), proof).protocol().single()
                save(wire)
                check(read() === text)
                for (i in listOf(0, text.length / 2, text.lastIndex)) {
                    val changed = text.replaceRange(i, i+1, "b")
                    save("[\"$changed\"]")
                    check(read() == changed)
                }
                save(wire + "[]")
                rejected { read() }
                save(wire.dropLast(1))
                rejected { read() }
                save(wire)
                val signal = android.os.CancellationSignal().apply { cancel() }
                assertThrows(android.os.OperationCanceledException::class.java) { read(signal) }
            }
        }
        val array = org.json.JSONArray().put("x".repeat(size) + "\uD800")
        check(!proof.writer.matchesChunks(array, proof.slab, {}) { _, _, _ -> true })
    }

    @Test fun contextLegacyProtocolStreamsAcrossWindowsAndRejectsTruncation() {
        val db = database.writableDatabase
        val long = "a".repeat(SQLiteText.CHUNK_BYTES - 3) + "🙂中\n\"\\".repeat(110_000)
        val items = listOf(long, "", "Aa", "BB")
        db.execSQL("UPDATE messages SET protocol=? WHERE id='assistant'", arrayOf("  " + org.json.JSONArray(items) + "  "))
        fun read() = app.daiyu.android.context.ContextService.read(db, assistant.conversationId).last()
        check(read().protocolItems == items)
        for (invalid in listOf("[\"x\"", "[\"x\"] false", "[42]", "[null]")) {
            db.execSQL("UPDATE messages SET protocol=? WHERE id='assistant'", arrayOf(invalid))
            rejected { read() }
            assertFalse(db.inTransaction())
        }
        db.execSQL("UPDATE messages SET protocol=CAST(x'5b22ff225d' AS TEXT) WHERE id='assistant'")
        rejected { read() }
        val signal = android.os.CancellationSignal().apply { cancel() }
        transaction { d, _ ->
            assertThrows(android.os.OperationCanceledException::class.java) {
                app.daiyu.android.context.ContextMessageColumns(d, "assistant", signal, emptyList()).protocol()
            }
        }
    }

    @Test fun largeNativeReceiptProofIsSharedButEverySqlReadStillRuns() {
        val original = nativeHistoryMessage()
        database.save(original)
        val db = database.writableDatabase
        val writer = CheckpointJsonWriter()
        CommitMessageDecodeReuse().use { reuse ->
            repeat(4) { n ->
                val next = original.copy(blocks = original.blocks + MessageBlock.Text("body", "append-$n"))
                val cp = RunCheckpoint(next, listOf(user), ExecutionPhase.BOUNDARY, owner = "owner", revision = n + 1L)
                val bytes = RunCheckpointCodec.encodeUtf8(cp, writer, historyReceipts = reuse.historyReceipts)
                assertTrue(bytes.size > 1_000_000)
                db.beginTransaction()
                try {
                    val stored = database.runtimeMessage(db, next, reuse)
                    val segment = stored.historySegments.single()
                    assertNotSame(stored.protocolItems, segment.protocolItems)
                    assertSame(stored.protocolItems.last(), segment.protocolItems.last())
                    if (n == 0) {
                        assertNotSame(stored.blocks, segment.blocks)
                        assertSame(stored.blocks.single(), segment.blocks.single())
                    } else check(stored.blocks.last() == MessageBlock.Text("body", "append-${n - 1}"))
                    database.writeRuntimeMessage(db, next, reuse, writer)
                    db.setTransactionSuccessful()
                } finally { db.endTransaction() }
            }
            assertEquals(1L, reuse.historyReceipts.validationCalls)
            assertTrue(reuse.historyReceipts.hits >= 8)
            // A pure receipt hit cannot authorize changed SQL evidence.
            for (change in listOf(
                "UPDATE messages SET history_segments=replace(history_segments,'mime_type','mime_typf') WHERE id='assistant'")) {
                db.beginTransaction()
                try {
                    database.runtimeMessage(db, original, reuse)
                    db.execSQL(change)
                    rejected { database.runtimeMessage(db, original, reuse) }
                } finally { db.endTransaction() }
            }
        }
        writer.clear()
    }
    @Test fun twoNativeReceiptsShareTheContextBudgetAndStillRequireBothProofs() {
        val one = nativeHistoryMessage()
        val first = one.blocks.single() as MessageBlock.Tool
        val second = first.copy(invocation = first.invocation.copy(id = ToolCallId("second-screen")))
        val protocol = one.protocolItems + one.protocolItems.map {
            org.json.JSONObject(it).put("call_id", "second-screen").toString()
        }
        val blocks = listOf(first, second)
        val message = one.copy(blocks = blocks, protocolItems = protocol, historySegments = listOf(
            MessageHistorySegment(one.id, "assistant", blocks, protocol, createdAt = one.createdAt)))
        database.save(message)
        val db = database.writableDatabase
        db.beginTransaction()
        try {
            CommitMessageDecodeReuse().use { reuse ->
                repeat(3) {
                    assertEquals(message, database.runtimeMessage(db, message, reuse))
                    database.writeRuntimeMessage(db, message, reuse)
                }
                assertEquals(2L, reuse.historyReceipts.validationCalls)
                assertEquals(2, reuse.decodeCount) // The >8Mi-character row plus the standalone user.
                assertTrue(reuse.textReads.hits > 0)
                assertTrue(reuse.textReads.retainedCharacters <= 14L * 1024 * 1024)
                reuse.clear()
                assertEquals(0L, reuse.textReads.retainedCharacters)
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

}
