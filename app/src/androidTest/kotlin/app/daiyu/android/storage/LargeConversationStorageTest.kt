package app.daiyu.android.storage

import android.content.Context
import android.content.ContextWrapper
import android.test.InstrumentationTestCase
import app.daiyu.android.domain.*
import app.daiyu.android.testContext
import java.io.File
import java.util.UUID

@Suppress("DEPRECATION")
class LargeConversationStorageTest : InstrumentationTestCase() {
    private val contexts = mutableListOf<Context>()
    private val databases = mutableListOf<ConversationDatabase>()

    private fun fresh(): Context {
        val token = UUID.randomUUID().toString()
        val base = testContext(instrumentation.targetContext, "large-history-$token-")
        val files = File(base.cacheDir, token).apply { check(mkdirs()) }
        return object : ContextWrapper(base) { override fun getFilesDir() = files }.also { contexts += it }
    }
    private fun open(context: Context) = ConversationDatabase(context).also { databases += it }
    override fun tearDown() {
        try {
            databases.forEach { it.close() }
            contexts.forEach { it.deleteDatabase("conversations.db"); it.filesDir.deleteRecursively() }
        } finally { super.tearDown() }
    }
    private fun seed(db: ConversationDatabase): Message {
        val owner = db.create("default").id
        val run = RunId("run-${UUID.randomUUID()}")
        val user = Message(MessageId("user-${UUID.randomUUID()}"), owner, run, "user",
            listOf(MessageBlock.Text("u", "question")), RunStatus.COMPLETED)
        val assistant = Message(MessageId("assistant-${UUID.randomUUID()}"), owner, run, "assistant",
            emptyList(), RunStatus.RUNNING)
        db.send(user, assistant)
        return assistant
    }
    private fun largeText() = "earliest\u0000" + "数🙂".repeat(340_000) + "\u0000latest"
    private fun rejects(block: () -> Unit) {
        try { block(); fail("Expected a rejected operation") } catch (expected: PersistenceException) { }
    }

    // Synthetic, deterministic payload. Match the observed SQL byte counts, not
    // any real chat. Build on the native side; no giant fixture string in ART.
    private fun seedRefreshColumns(db: ConversationDatabase, row: Message) {
        val sql = db.writableDatabase
        val bodySize = 12_890_889
        val historySize = 29_782_360
        val parts = List(32) { i ->
            val prefix = if (i == 0) "界".repeat(69_931) + "🙂é" else ""
            """{"type":"text","item":"i$i","text":"$prefix$i-@-\"\n-end"}"""
        }.joinToString(",", "[", "]")
        val fill = bodySize - parts.toByteArray().size + 32
        val id = row.id.value
        val head = """[{"message_id":"$id","role":"assistant","blocks":"""
        val tail = (0 until 20).joinToString(",", ",\"protocol\":[", "]}]") { "\"p$it-@-done\"" }
        val protocolFill = historySize - head.length - bodySize - tail.length + 20
        val data = "replace(hex(zeroblob(?)),'0','x')"
        fun filler(size: Int) = (size + 1) / 2
        // The small remainder is legal whitespace after the JSON array.
        sql.execSQL("UPDATE messages SET status='COMPLETED',blocks=replace(CAST(? AS TEXT),'@',substr($data,1,?))||? WHERE id=?",
            arrayOf<Any>(parts.toByteArray(), filler(fill / 32), fill / 32, " ".repeat(fill % 32), id))
        sql.execSQL("UPDATE messages SET history_segments=?||blocks||replace(?,'@',substr($data,1,?))||? WHERE id=?",
            arrayOf<Any>(head, tail, filler(protocolFill / 20), protocolFill / 20, " ".repeat(protocolFill % 20), id))
        sql.rawQuery("SELECT length(CAST(blocks AS BLOB)),length(CAST(history_segments AS BLOB)) FROM messages WHERE id=?",
            arrayOf(id)).use { c ->
            check(c.moveToFirst()); assertEquals(bodySize, c.getInt(0)); assertEquals(historySize, c.getInt(1))
        }
    }

    fun testOversizedRefreshStreamsOwnerUnderHeapPressure() = refreshUnderPressure(mixed = false)

    fun testOversizedRefreshWithMixedLiveHeap() = refreshUnderPressure(mixed = true)

    // Model publication while the previous full reply still owns the UI. A local
    // reference remains reachable through the next read; never pin a growing list.
    fun testRepeatedOversizedRefreshWithPreviousOwner() = refreshUnderPressure(mixed = true, overlap = true)

    // One priming read then 24 balanced ABBA blocks. Both arms pin the same
    // previous owner and re-read the same oversized physical row under pressure.
    fun testDisplayedLeavesUnderRefreshPressure() =
        refreshUnderPressure(mixed = true, overlap = true, compareDisplayed = true)

    private fun refreshUnderPressure(mixed: Boolean, overlap: Boolean = false, compareDisplayed: Boolean = false) {
        val db = open(fresh())
        val row = seed(db)
        seedRefreshColumns(db, row)
        val rt = Runtime.getRuntime()
        val mib = 1024 * 1024
        fun remaining() = rt.maxMemory() - (rt.totalMemory() - rt.freeMemory())
        fun allocated() = checkNotNull(android.os.Debug.getRuntimeStat("art.gc.bytes-allocated")?.toLongOrNull())
        // Same immutable SQL row, previous whole-column path without pressure.
        fun reference(): Long {
            val start = allocated()
            val result = db.messages(row.conversationId, limit = 1).single().second
            assertEquals(32, result.blocks.size)
            assertEquals(20, result.historySegments.single().protocolItems.size)
            return allocated() - start
        }
        val original = reference()
        val pressure = ArrayList<ByteArray>()
        try {
            // Keep the live set pinned across multiple uncached refreshes. Do not
            // change heap settings, force collection or catch an allocation error.
            // Keep the all-large allocation trial intact. API 26 can run out of
            // large-object mappings during setup, before the first SELECT. In a
            // separate run use exactly the same payload, half in 8 KiB arrays.
            val pinned = (rt.maxMemory() / mib - 88).coerceAtMost(1024L).toInt()
            android.util.Log.i("WindowRefresh", "pin_start mixed=$mixed target_mib=$pinned")
            repeat(pinned) { index ->
                val parts = if (mixed && index % 2 == 0) 128 else 1
                repeat(parts) { pressure.add(ByteArray(mib / parts).also { it[0] = 7 }) }
            }
            assertEquals(pinned.toLong() * mib, pressure.sumOf { it.size.toLong() })
            android.util.Log.i("WindowRefresh", "pin_end mixed=$mixed pinned=$pinned arrays=${pressure.size}")
            fun stat(key: String) = android.os.Debug.getRuntimeStat("art.gc.$key")?.toLongOrNull() ?: -1L
            var previous: Message? = null
            var position = -1L
            repeat(if (compareDisplayed) 97 else if (overlap) 96 else if (mixed) 24 else 4) { round ->
                val hint = compareDisplayed && (round % 4 == 2 || round % 4 == 3)
                val displayed = if (hint) listOf(position to checkNotNull(previous)) else emptyList()
                val available = remaining()
                val start = allocated()
                val cpu = android.os.Debug.threadCpuTimeNanos()
                val now = System.nanoTime()
                val entry = db.chatMessages(row.conversationId, limit = 1,
                    first = if (compareDisplayed && round > 0) position else null, displayed = displayed).single()
                val message = entry.second
                val elapsed = (System.nanoTime() - now) / 1_000_000
                val cpuMs = (android.os.Debug.threadCpuTimeNanos() - cpu) / 1_000_000
                val delta = allocated() - start
                android.util.Log.i("WindowRefresh", "round=$round max=${rt.maxMemory()} pinned=$pinned " +
                    "free_before=$available free_after=${remaining()} legacy_alloc=$original alloc=$delta ms=$elapsed " +
                    "gc=${stat("gc-count")} blocking=${stat("blocking-gc-count")} mixed=$mixed " +
                    "overlap=$overlap native=${android.os.Debug.getNativeHeapAllocatedSize()} hint=$hint cpu_ms=$cpuMs")
                if (overlap) {
                    if (round > 0) {
                        val old = checkNotNull(previous)
                        assertEquals(row.id, old.id)
                        if (compareDisplayed) {
                            assertEquals(position, entry.first)
                            assertNotSame(old, message)
                            val before = old.historySegments.single()
                            val after = message.historySegments.single()
                            assertNotSame(before, after)
                            assertNotSame(before.blocks, after.blocks)
                            assertNotSame(before.protocolItems, after.protocolItems)
                            for (i in before.blocks.indices) {
                                val a = before.blocks[i] as MessageBlock.Text
                                val b = after.blocks[i] as MessageBlock.Text
                                assertNotSame(a, b)
                                check(a.text == b.text && (a.text === b.text) == hint)
                            }
                            for (i in before.protocolItems.indices) {
                                val a = before.protocolItems[i]
                                val b = after.protocolItems[i]
                                check(a == b && (a === b) == hint)
                            }
                        }
                        assertEquals(32, old.blocks.size)
                        assertTrue(old.historySegments.single().protocolItems.last().endsWith("-done"))
                    }
                    previous = message
                    position = entry.first
                }
                assertEquals(row.id, message.id)
                val segment = message.historySegments.single()
                assertEquals(32, message.blocks.size)
                assertEquals(20, segment.protocolItems.size)
                assertTrue(message.protocolItems.isEmpty())
                assertTrue(segment.protocolItems.last().endsWith("-done"))
                assertNotSame(message.blocks, segment.blocks)
                for ((i, block) in message.blocks.withIndex()) {
                    val body = block as MessageBlock.Text
                    assertEquals("i$i", body.itemId)
                    assertTrue(body.text.endsWith("-\"\n-end"))
                    assertNotSame(block, segment.blocks[i])
                    assertSame(body.text, (segment.blocks[i] as MessageBlock.Text).text)
                }
                assertTrue((message.blocks.first() as MessageBlock.Text).text.contains("🙂é0-"))
                assertEquals(segment.blocks, message.blocks)
            }
            assertTrue(pressure.isNotEmpty() && pressure.all { it[0].toInt() == 7 })
        } finally { pressure.clear() }
    }

    fun testDisplayedWindowReadsChangedColumnsAndRejectsCorruptTails() {
        val db = open(fresh())
        val row = seed(db)
        val sql = db.writableDatabase
        val common = "前🙂" + "x".repeat(540_000) + "\\\"\n"
        val block = MessageBlock.Text("same", common + "old-end")
        val protocol = listOf(common + "old-end")
        val history = listOf(MessageHistorySegment(row.id, row.role, listOf(block), protocol))
        sql.execSQL("UPDATE messages SET blocks=?,protocol=?,history_segments=? WHERE id=?", arrayOf(
            db.encodeStoredBlocks(listOf(block)).toString(), org.json.JSONArray(protocol).toString(),
            MessageHistoryCodec.encode(history).toString(), row.id.value))
        val shown = db.chatMessages(row.conversationId, limit = 1)
        val old = shown.single().second
        val original = (old.blocks.single() as MessageBlock.Text).text
        // Force a cold graph in the transaction; hints must never become a revision hit.
        fun read(source: List<Pair<Long, Message>>) = db.chatMessages(row.conversationId, limit = 1,
            displayed = source).single().second
        sql.beginTransaction()
        try {
            val pos = shown.single().first
            for (wrong in listOf(listOf(pos + 1 to old), shown + shown,
                listOf(pos to old.copy(conversationId = ConversationId("other"))),
                listOf(pos to old.copy(id = MessageId("other"))))) {
                val fresh = read(wrong)
                check(fresh.id == old.id && fresh.conversationId == old.conversationId)
                val text = (fresh.blocks.single() as MessageBlock.Text).text
                check(text == original && text !== original)
            }
            val same = read(shown)
            check((same.blocks.single() as MessageBlock.Text).text === original)
            check(same !== old && same.blocks !== old.blocks && same.historySegments !== old.historySegments)
        } finally { sql.endTransaction() }
        for (field in listOf("blocks", "protocol", "history_segments")) {
            sql.beginTransaction()
            try {
                sql.execSQL("UPDATE messages SET $field=replace($field,'old-end','new-end') WHERE id=?", arrayOf(row.id.value))
                val next = read(shown)
                val segment = next.historySegments.single()
                fun expected(column: String) = if (field == column) common + "new-end" else original
                check((next.blocks.single() as MessageBlock.Text).text == expected("blocks"))
                check(next.protocolItems.single() == expected("protocol"))
                check((segment.blocks.single() as MessageBlock.Text).text == expected("history_segments"))
                check(segment.protocolItems.single() == expected("history_segments"))
                sql.execSQL("UPDATE messages SET $field=CAST($field || X'80' AS TEXT) WHERE id=?", arrayOf(row.id.value))
                try { read(shown); fail("accepted a damaged column") } catch (_: Exception) { }
            } finally { sql.endTransaction() }
        }
    }

    fun testOversizedRefreshKeepsDistinctOwnerTailsAndRejectsBadEof() {
        val db = open(fresh())
        val row = seed(db)
        val sql = db.writableDatabase
        val text = "头" + "x".repeat(570_000) + "\\\"\n\u0000🙂"
        val body = MessageBlock.Text("a", text + "A")
        val tool = MessageBlock.Tool(ToolInvocation(ToolCallId("test"), "inspect", "{}"), "小结果".repeat(200))
        val segments = listOf(MessageHistorySegment(row.id, row.role, listOf(body), listOf(text + "P")),
            MessageHistorySegment(row.id, row.role, listOf(tool), listOf(text + "Q")))
        val blocks = listOf(body.copy(text = text + "B"), tool)
        val protocol = listOf(text + "P", text + "R")
        sql.execSQL("UPDATE messages SET blocks=?,protocol=?,history_segments=? WHERE id=?", arrayOf(
            db.encodeStoredBlocks(blocks).toString() + "  ", org.json.JSONArray(protocol).toString(),
            MessageHistoryCodec.encode(segments).toString(), row.id.value))
        fun read() = db.chatMessages(row.conversationId, limit = 1).single().second
        val loaded = read()
        assertEquals(blocks, loaded.blocks); assertEquals(protocol, loaded.protocolItems)
        assertEquals(segments, loaded.historySegments)
        assertNotSame(loaded.blocks.last(), loaded.historySegments.last().blocks.single())
        assertSame((loaded.blocks.last() as MessageBlock.Tool).result,
            (loaded.historySegments.last().blocks.single() as MessageBlock.Tool).result)
        for (field in listOf("blocks", "protocol")) {
            for (extra in listOf("X'80'", "'[]'")) {
                sql.beginTransaction()
                try {
                    sql.execSQL("UPDATE messages SET $field=CAST($field || $extra AS TEXT) WHERE id=?", arrayOf(row.id.value))
                    try { read(); fail("Accepted corrupt $field") } catch (_: Exception) { }
                } finally { sql.endTransaction() }
                assertEquals(loaded, read())
            }
        }
    }

    fun testLargeTerminalReceiptIsIdempotentButDifferentLateReceiptStillRejects() {
        val context = fresh(); var db = open(context)
        val pending = seed(db)
        val text = largeText()
        val result = pending.copy(blocks = listOf(MessageBlock.Text("answer", text)),
            status = RunStatus.COMPLETED, error = "error\u0000" + "e".repeat(2_200_000))
        db.save(result)
        db.save(result)
        assertEquals(result, db.messages(pending.conversationId).last().second)
        rejects { db.save(result.copy(error = result.error + "changed")) }
        rejects { db.save(result.copy(blocks = listOf(MessageBlock.Text("answer", text + "changed")))) }
        assertEquals(result, db.messages(pending.conversationId).last().second)
        db.close(); databases.remove(db); db = open(context)
        assertEquals(result, db.messages(pending.conversationId).last().second)
    }

    fun testLargeBlocksAndHistorySegmentsRoundTripThroughBothTextExports() {
        val context = fresh(); var db = open(context)
        val pending = seed(db)
        val blocks = listOf(MessageBlock.Text("answer", largeText()))
        val result = pending.copy(blocks = blocks, status = RunStatus.COMPLETED,
            historySegments = listOf(MessageHistorySegment(pending.id, "assistant", blocks)))
        db.save(result)
        db.close(); databases.remove(db); db = open(context)
        assertEquals(result, db.messages(pending.conversationId).last().second)
        val all = db.exportBackup()
        val selected = db.exportConversationBackup(pending.conversationId)
        for (backup in listOf(all, selected)) {
            val target = open(fresh())
            assertEquals(1 to 2, target.importBackup(backup))
            assertEquals(result, target.messages(pending.conversationId).last().second)
            assertEquals(backup, target.exportBackup())
        }
    }

    fun testChatHistoryBudgetIsAppliedBeforeDecodingAndOlderPageHasNoGaps() {
        val db = open(fresh())
        val pending = seed(db)
        db.save(pending.copy(status = RunStatus.COMPLETED))
        val sql = db.writableDatabase
        val newer = (1..5).map { index ->
            val user = pending.copy(id = MessageId("budget-user-$index"), runId = RunId("budget-run-$index"),
                role = Message.USER_ROLE, blocks = listOf(MessageBlock.Text("question", "question $index")),
                status = RunStatus.COMPLETED)
            val reply = user.copy(id = MessageId("budget-reply-$index"), role = Message.ASSISTANT_ROLE,
                blocks = emptyList(), status = RunStatus.RUNNING)
            db.send(user, reply)
            db.save(reply.copy(status = RunStatus.COMPLETED))
            listOf(user.id, reply.id)
        }.flatten()
        // This deliberately invalid protocol stands in for raw payload that must not be decoded
        // on the first page. Its byte cost is greater than the remaining budget.
        sql.execSQL("UPDATE messages SET protocol=CAST(zeroblob(?) AS TEXT) WHERE id=?",
            arrayOf<Any>(ChatHistoryPayload.PAGE_BYTES, pending.id.value))
        val latest = db.chatMessages(pending.conversationId, limit = 200)
        assertEquals(newer, latest.map { it.second.id })
        assertEquals(newer, db.displayMessages(pending.conversationId).rows.map { it.second.id }.takeLast(newer.size))
        assertEquals(ChatHistoryPayload.PAGE_BYTES, sql.rawQuery("SELECT length(CAST(protocol AS BLOB)) FROM messages WHERE id=?",
            arrayOf(pending.id.value)).use { check(it.moveToFirst()); it.getLong(0) })
        sql.execSQL("UPDATE messages SET protocol='[]' WHERE id=?", arrayOf(pending.id.value))
        val earlier = db.chatMessages(pending.conversationId, before = latest.first().first)
        assertEquals(pending.id, earlier.last().second.id)
        assertEquals(db.messages(pending.conversationId), earlier + latest)
    }

    fun testChatRowsReuseUnchangedGraphsAndInvalidateOnSqlUpdate() {
        val db = open(fresh())
        val pending = seed(db)
        val text = "x".repeat(2_200_000)
        db.save(pending.copy(status = RunStatus.COMPLETED, blocks = listOf(MessageBlock.Text("large", text))))
        val first = db.chatMessages(pending.conversationId)
        repeat(8) {
            val next = db.chatMessages(pending.conversationId)
            assertSame(first.last().second, next.last().second)
        }
        db.writableDatabase.execSQL("UPDATE messages SET error='changed' WHERE id=?", arrayOf(pending.id.value))
        val changed = db.chatMessages(pending.conversationId)
        assertSame(first.first().second, changed.first().second)
        assertNotSame(first.last().second, changed.last().second)
        assertEquals("changed", changed.last().second.error)
        assertEquals(text, (changed.last().second.blocks.single() as MessageBlock.Text).text)
        db.trimChatCaches()
        assertNotSame(changed.last().second, db.chatMessages(pending.conversationId).last().second)
    }

    fun testDisplayHistoryStreamsPastLargeProtocolAndLeavesItUnchanged() {
        val db = open(fresh())
        val pending = seed(db)
        val blocks = listOf(MessageBlock.Text("body", "visible response"))
        val history = MessageHistoryCodec.encode(listOf(MessageHistorySegment(pending.id, Message.ASSISTANT_ROLE, blocks)))
        history.getJSONObject(0).getJSONArray("protocol").put("x".repeat(2_200_000))
        val raw = history.toString()
        db.writableDatabase.execSQL("UPDATE messages SET status='COMPLETED',history_segments=? WHERE id=?",
            arrayOf(raw, pending.id.value))
        val window = db.displayMessages(pending.conversationId)
        assertEquals(blocks, window.rows.last().second.segments.single().blocks)
        assertEquals(window, db.displayMessages(pending.conversationId))
        assertEquals(raw, SQLiteText.read(db.readableDatabase, "messages", "history_segments", "id", pending.id.value))
    }

    fun testLargeConversationAndComposerDraftsExportAndImportWithoutClipping() {
        val db = open(fresh()); val pending = seed(db)
        db.save(pending.copy(status = RunStatus.COMPLETED))
        val draft = largeText()
        db.draft(pending.conversationId, draft)
        db.draft(draft)
        val backup = db.exportBackup()
        val target = open(fresh())
        assertEquals(1 to 2, target.importBackup(backup))
        assertEquals(draft, target.draft())
        assertEquals(draft, SQLiteText.read(target.readableDatabase, "conversations", "draft", "id", pending.conversationId.value))
        assertEquals(backup, target.exportBackup())
    }

    fun testUnrelatedLargeComposerSurvivesSelectedImportAndConflictingImportRollsBack() {
        val source = open(fresh()); val pending = seed(source)
        source.save(pending.copy(status = RunStatus.COMPLETED))
        val selected = source.exportConversationBackup(pending.conversationId)
        val target = open(fresh())
        val draft = largeText()
        target.draft(draft)
        assertEquals(1 to 2, target.importBackup(selected))
        assertEquals(draft, target.draft())
        assertEquals(source.messages(pending.conversationId), target.messages(pending.conversationId))
        val conflict = open(fresh())
        val conflictPending = seed(conflict)
        conflict.save(conflictPending.copy(status = RunStatus.COMPLETED))
        conflict.draft("different composer")
        val before = target.exportBackup()
        var rejected = false
        try { target.importBackup(conflict.exportBackup()) } catch (expected: IllegalArgumentException) { rejected = true }
        assertTrue(rejected)
        assertEquals(before, target.exportBackup())
        assertEquals(draft, target.draft())
    }

    fun testDuplicateReceiptPreservesRawJsonAndNullVersusEmptyErrorContract() {
        val db = open(fresh()); val pending = seed(db)
        val result = pending.copy(status = RunStatus.COMPLETED,
            blocks = listOf(MessageBlock.Text("answer", "original")))
        db.save(result)
        val encoded = SQLiteText.read(db.readableDatabase, "messages", "blocks", "id", result.id.value)!!
        db.writableDatabase.execSQL("UPDATE messages SET blocks=? WHERE id=?", arrayOf(" $encoded ", result.id.value))
        rejects { db.save(result) }
        assertEquals(" $encoded ", SQLiteText.read(db.readableDatabase, "messages", "blocks", "id", result.id.value))
        db.writableDatabase.execSQL("UPDATE messages SET blocks=?,error='' WHERE id=?", arrayOf(encoded, result.id.value))
        rejects { db.save(result) }
        assertEquals("", db.messages(pending.conversationId).last().second.error)
        db.save(result.copy(error = ""))
    }

    fun testLargeRawProtocolKeepsOriginalBytesAcrossDuplicateSaveAndBackup() {
        val db = open(fresh()); val pending = seed(db)
        val raw = " { \"type\":\"message\",\"role\":\"assistant\",\"content\":[{\"type\":\"output_text\",\"text\":\"" +
            "x".repeat(2_200_000) + "\"}]} "
        val result = pending.copy(status = RunStatus.COMPLETED,
            blocks = listOf(MessageBlock.Text("answer", "shown")), protocolItems = listOf(raw))
        db.save(result); db.save(result)
        val backup = db.exportBackup()
        val target = open(fresh())
        assertEquals(1 to 2, target.importBackup(backup))
        assertEquals(raw, target.messages(pending.conversationId).last().second.protocolItems.single())
        assertEquals(backup, target.exportBackup())
    }

    fun testInvalidUtf8AndChunkBudgetRejectInsteadOfReplacingOrClipping() {
        val db = open(fresh()); val pending = seed(db)
        val result = pending.copy(status = RunStatus.COMPLETED,
            blocks = listOf(MessageBlock.Text("answer", "unaltered")))
        db.save(result)
        var bounded = false
        try { SQLiteText.read(db.readableDatabase, "messages", "blocks", "id", result.id.value, 1) }
        catch (expected: IllegalArgumentException) { bounded = true }
        assertTrue(bounded)
        db.writableDatabase.execSQL("UPDATE messages SET error=CAST(X'80' AS TEXT) WHERE id=?", arrayOf(result.id.value))
        var malformed = false
        try { db.exportBackup() } catch (expected: java.nio.charset.CharacterCodingException) { malformed = true }
        assertTrue(malformed)
    }

    fun testBackupKeepsOriginalSixteenMiBBudget() {
        val db = open(fresh()); val pending = seed(db)
        val result = pending.copy(status = RunStatus.COMPLETED,
            blocks = listOf(MessageBlock.Text("answer", "x".repeat(16 * 1024 * 1024))))
        db.save(result)
        var rejected = false
        try { db.exportBackup() } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message.orEmpty().contains("16MiB")); rejected = true
        }
        assertTrue(rejected)
        assertEquals(result, db.messages(pending.conversationId).last().second)
    }
}
