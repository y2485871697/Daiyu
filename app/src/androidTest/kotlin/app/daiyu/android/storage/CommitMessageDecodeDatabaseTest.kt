package app.daiyu.android.storage

import android.test.InstrumentationTestCase
import app.daiyu.android.domain.*
import app.daiyu.android.domain.runtime.*
import app.daiyu.android.testContext
import app.daiyu.android.ui.screens.chat.conversation.ChatTurnUi
import app.daiyu.android.ui.screens.chat.conversation.IndexedChatHistory
import app.daiyu.android.ui.screens.chat.conversation.PreparedHistoryCodec
import java.util.UUID

/** 在 Android SQLite 上检查消息提交和解码复用，与主机端回归用例对应。 */
@Suppress("DEPRECATION")
class CommitMessageDecodeDatabaseTest : InstrumentationTestCase() {
    private lateinit var context: android.content.Context
    private lateinit var database: ConversationDatabase
    private lateinit var runtime: SQLiteRuntimeStore
    private lateinit var user: Message
    private lateinit var assistant: Message
    override fun setUp() {
        super.setUp()
        context = testContext(instrumentation.targetContext, "decode-reuse-${UUID.randomUUID()}-")
        database = ConversationDatabase(context)
        runtime = SQLiteRuntimeStore.acquire(database).also { it.recoverPending() }
        user = Message(MessageId("user"), database.create("default").id, RunId("run"), "user",
            listOf(MessageBlock.Text("question", "question")), RunStatus.COMPLETED, createdAt = 123L)
        assistant = user.copy(id = MessageId("assistant"), role = "assistant", blocks = emptyList(), status = RunStatus.RUNNING)
        database.send(user, assistant)
    }
    override fun tearDown() {
        try { runtime.close(); database.close(); context.deleteDatabase("conversations.db") }
        finally { super.tearDown() }
    }
    private fun checkpoint(revision: Long = 1) = RunCheckpoint(assistant, listOf(user),
        ExecutionPhase.BOUNDARY, owner = "owner", revision = revision)
    private fun rejected(work: () -> Unit) {
        assertNotNull("integrity failure must reject", runCatching(work).exceptionOrNull())
    }
    private fun rows() = database.messages(user.conversationId).map { it.second }

    fun testPaneReadsCommittedTailAndRejectsStaleOutputCacheFill() {
        if (android.os.Build.VERSION.SDK_INT < 35) return
        val db = database.writableDatabase
        check(db.isWriteAheadLoggingEnabled)
        val tx = app.daiyu.android.context.DatabaseTransactions { db }
        val pane = app.daiyu.android.ui.RetainedConversationData(database,
            app.daiyu.android.context.ContextService(context, database))
        fun setTail(text: String, time: Long) {
            db.execSQL("UPDATE messages SET status='COMPLETED',blocks=?,created_at=? WHERE id='assistant'",
                arrayOf<Any>(database.encodeStoredBlocks(listOf(MessageBlock.Text("body", text))).toString(), time))
        }
        fun cached() = db.rawQuery("SELECT created_at FROM conversation_output_times WHERE conversation_id=?",
            arrayOf(user.conversationId.value)).use { if (it.moveToFirst()) it.getLong(0) else null }
        setTail("committed", 200L)
        val revision = tx.displaySnapshot { RetainedDisplayWindow.revision(it) }
        val pool = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            fun verifyWhileWriting() {
                db.beginTransactionNonExclusive()
                try {
                    setTail("not committed", 300L)
                    val nested = pane.paneSnapshot(null)
                    assertNull(nested.proofs)
                    assertEquals("not committed", nested.conversations.single().preview)
                    val outside = pool.submit<Boolean> {
                        val row = pane.paneSnapshot(null, nested).conversations.single()
                        row.preview == "committed" && row.lastMessageAtMillis == 200L
                    }
                    assertTrue(outside.get(10, java.util.concurrent.TimeUnit.SECONDS))
                } finally { db.endTransaction() }
            }
            // A cold read during a checkpoint must not wait to fill the cache.
            database.checkpointWrites.writing { verifyWhileWriting() }
            assertNull(cached())
            val previous = pane.paneSnapshot(null)
            assertEquals(200L, checkNotNull(cached()))
            verifyWhileWriting() // even without the hint, a warm read needs no writer
            setTail("later", 400L)
            tx.run { ConversationOutputTimes.publish(it, revision, mapOf(user.conversationId.value to 200L)) }
            assertNull(cached())
            val latest = pane.paneSnapshot(null, previous).conversations.single()
            assertEquals("later", latest.preview)
            assertEquals(400L, checkNotNull(latest.lastMessageAtMillis))
            assertEquals(400L, checkNotNull(cached()))
        } finally { pool.shutdownNow() }
    }

    fun testPaneWindowKeepsAllBlocksAndDoesNotWaitForCacheWriter() {
        val db = database.writableDatabase
        val owner = user.conversationId
        val body = "中\\\"/\n".repeat(80_000)
        val blocks = listOf(MessageBlock.Text("first", "start"),
            MessageBlock.Tool(ToolInvocation(ToolCallId("one"), "example", "{}"), body),
            MessageBlock.Text("last", "end-a"))
        val history = MessageHistoryCodec.encode(listOf(MessageHistorySegment(assistant.id,
            assistant.role, blocks, emptyList(), createdAt = assistant.createdAt)))
        val original = database.encodeStoredBlocks(blocks).toString()
        val different = original.replace("end-a", "end-b")
        check(different != original && different.length == original.length)
        db.execSQL("UPDATE messages SET status='COMPLETED',blocks=?,history_segments=? WHERE id='assistant'",
            arrayOf(original, history.toString()))
        fun read() = database.paneDisplayMessages(owner).rows.last().second
        val row = read()
        assertEquals(blocks, row.coordinateBlocks)
        assertEquals(blocks, row.segments.single().coordinateBlocks)
        assertSame((row.coordinateBlocks[1] as MessageBlock.Tool).result,
            (row.segments.single().coordinateBlocks[1] as MessageBlock.Tool).result)
        fun rewrite() = db.execSQL("UPDATE messages SET blocks=? WHERE id='assistant'", arrayOf(different))
        if (android.os.Build.VERSION.SDK_INT >= 35) {
            check(db.isWriteAheadLoggingEnabled)
            val pool = java.util.concurrent.Executors.newSingleThreadExecutor()
            try {
                db.beginTransactionNonExclusive()
                try {
                    rewrite()
                    val concurrent = pool.submit<Boolean> { read().coordinateBlocks == blocks }
                    assertTrue(concurrent.get(15, java.util.concurrent.TimeUnit.SECONDS))
                } finally { db.endTransaction() }
            } finally { pool.shutdownNow() }
            assertEquals(0L, db.compileStatement("SELECT COUNT(*) FROM message_display WHERE message_id='assistant'")
                .use { it.simpleQueryForLong() })
        }
        // An equal-length change to the final small sibling must defeat the
        // entire comparison; neither column may silently overwrite the other.
        rewrite()
        val changed = read()
        assertEquals("end-b", (changed.coordinateBlocks.last() as MessageBlock.Text).text)
        assertEquals("end-a", (changed.segments.single().coordinateBlocks.last() as MessageBlock.Text).text)
        assertEquals(changed, database.displayMessages(owner).rows.last().second)
    }

    fun testPreparedDisplayReadsWithoutWriterThenRechecksRevisionAndCache() {
        if (android.os.Build.VERSION.SDK_INT < 35) return
        val db = database.writableDatabase
        check(db.isWriteAheadLoggingEnabled)
        val owner = user.conversationId
        val variant = "${PreparedHistoryCodec.VERSION}:false:"
        fun setText(text: String) {
            val block = MessageBlock.Text("body", text)
            val history = MessageHistoryCodec.encode(listOf(MessageHistorySegment(assistant.id, "assistant",
                listOf(block), listOf("p".repeat(100_000)), createdAt = assistant.createdAt)))
            db.execSQL("UPDATE messages SET status='COMPLETED',blocks=?,history_segments=? WHERE id='assistant'",
                arrayOf(database.encodeStoredBlocks(listOf(block)).toString(), history.toString()))
        }
        fun body(window: MessageDisplayWindow) = (window.rows.single().second.segments.single().blocks.single() as MessageBlock.Text).text
        fun content(text: String) = IndexedChatHistory.Content(listOf(ChatTurnUi.Assistant("assistant", finalText = text)),
            emptyList(), mapOf("assistant" to text), emptyList(), 200L)
        setText("old")
        val index = database.chatHistoryIndex(owner)
        val row = index.rows.last()
        assertTrue(row.revision > 0 && row.segmentBytes > 65536)
        val pool = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            db.beginTransactionNonExclusive()
            try {
                setText("uncommitted")
                assertNull(database.indexedHistoryDisplay(index, row))
                val committed = pool.submit<String> {
                    body(checkNotNull(database.indexedHistoryDisplay(index, row)))
                }
                assertEquals("old", committed.get(10, java.util.concurrent.TimeUnit.SECONDS))
            } finally { db.endTransaction() }
        } finally { pool.shutdownNow() }
        assertEquals("old", body(checkNotNull(database.indexedHistoryDisplay(index, row))))
        val oldPhase = NearDisplaySegments.onPhase
        var staged = 0
        try {
            NearDisplaySegments.onPhase = { phase, _, _ ->
                if (phase == "source_snapshot") {
                    assertFalse(db.inTransaction())
                    staged++
                    setText("new")
                }
            }
            val stale = database.preparedChatDisplay(PreparedDisplayPass(index, variant, null), row, {}) {
                error("stale display must not be projected")
            }
            assertEquals(1, staged)
            assertNull(stale.first)
            assertNull(PreparedChatDisplayStore.read(db, row, variant))
            val fresh = database.chatHistoryIndex(owner, index)
            val next = fresh.rows.last()
            assertTrue(next.revision > row.revision)
            val winner = content("winner")
            NearDisplaySegments.onPhase = { phase, _, _ ->
                if (phase == "source_snapshot") {
                    assertFalse(db.inTransaction())
                    PreparedChatDisplayStore.save(db, fresh, next, variant, PreparedHistoryCodec.encode(winner))
                }
            }
            val hit = database.preparedChatDisplay(PreparedDisplayPass(fresh, variant, null), next, {}) {
                error("competing cache publication must be read in the transaction")
            }
            assertTrue(hit.second)
            assertEquals(winner, hit.first)
            NearDisplaySegments.onPhase = null
            db.execSQL("UPDATE prepared_chat_display SET conversation_id='wrong' WHERE message_id='assistant'")
            val rebuilt = database.preparedChatDisplay(PreparedDisplayPass(fresh, variant, null), next, {}) {
                assertTrue(db.inTransaction())
                content(body(it))
            }
            assertFalse(rebuilt.second)
            assertEquals(content("new"), rebuilt.first)
            val first = app.daiyu.android.assistants.AssistantReplyIdentity("default", "One")
            AssistantReplyIdentities.insert(db, assistant, first)
            assertNull(PreparedChatDisplayStore.read(db, next, variant))
            NearDisplaySegments.onPhase = { phase, _, _ ->
                if (phase == "source_snapshot") db.execSQL("UPDATE assistant_reply_identities SET name='Two' WHERE message_id='assistant'")
            }
            val replaced = database.preparedChatDisplay(PreparedDisplayPass(fresh, variant, null), next, {}) {
                val identity = checkNotNull(it.rows.single().second.assistantIdentity)
                assertEquals(first.copy(name = "Two"), identity)
                content(identity.name)
            }
            assertEquals(content("Two"), replaced.first)
            assertNotNull(PreparedChatDisplayStore.read(db, next, variant))
            db.execSQL("DELETE FROM assistant_reply_identities WHERE message_id='assistant'")
            assertNull(PreparedChatDisplayStore.read(db, next, variant))
            db.execSQL("INSERT INTO prepared_chat_display VALUES(?,?,?,?,?)",
                arrayOf<Any>(next.id, owner.value, next.revision, variant, "{"))
            NearDisplaySegments.onPhase = null
            val damaged = database.preparedChatDisplay(PreparedDisplayPass(fresh, variant, null), next, {}) {
                assertNull(it.rows.single().second.assistantIdentity)
                content(body(it))
            }
            assertEquals(content("new"), damaged.first)
            assertFalse(damaged.second)
            assertFalse(db.inTransaction())
        } finally { NearDisplaySegments.onPhase = oldPhase }
    }

    fun testRunMembersUseCoveringIndexAcrossReopenAndObserveTransactionChanges() {
        val query = "SELECT id FROM messages WHERE conversation_id=? AND run_id=? ORDER BY seq"
        val args = arrayOf(user.conversationId.value, user.runId.value)
        fun verify(expected: List<String>) {
            val db = database.readableDatabase
            val plan = db.rawQuery("EXPLAIN QUERY PLAN $query", args).use { c ->
                buildList { while (c.moveToNext()) add(c.getString(3)) }.joinToString(" ")
            }
            assertTrue(plan, plan.contains("COVERING INDEX messages_run_sequence", ignoreCase = true))
            assertFalse(plan, plan.contains("TEMP B-TREE", ignoreCase = true))
            val actual = db.rawQuery(query, args).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
            assertEquals(expected, actual)
        }
        val members = listOf(user.id.value, assistant.id.value)
        verify(members)
        val other = database.create("default").id
        val db = database.writableDatabase
        db.beginTransaction()
        try {
            fun add(id: String, conversation: String, run: String) {
                db.execSQL("INSERT INTO messages(id,conversation_id,run_id,role,blocks,status,protocol) " +
                    "SELECT ?,?,?,role,blocks,status,protocol FROM messages WHERE id=?",
                    arrayOf(id, conversation, run, user.id.value))
            }
            add("other-run", args[0], "other")
            add("other-chat", other.value, args[1])
            add("supplement", args[0], args[1])
            verify(members + "supplement")
            db.execSQL("UPDATE messages SET run_id='other' WHERE id='assistant'")
            verify(listOf(user.id.value, "supplement"))
        } finally { db.endTransaction() }
        verify(members)
        // Older installations have the same schema version, but no covering index.
        runtime.close()
        db.execSQL("DROP INDEX messages_run_sequence")
        database.close()
        verify(members)
        assertEquals(listOf(user, assistant), rows())
    }

    fun testThreeProofsReuseDecodeButSameMetadataDifferentContentMisses() {
        val db = database.writableDatabase
        db.beginTransaction()
        try {
            CommitMessageDecodeReuse().use { reuse ->
                assertEquals(assistant, database.runtimeMessage(db, assistant, reuse))
                database.writeRuntimeMessage(db, assistant, reuse)
                assertEquals(2, reuse.decodeCount)
                val changed = assistant.copy(blocks = listOf(MessageBlock.Text("body", "数🙂")))
                database.writeRuntimeMessage(db, changed, reuse)
                assertEquals(3, reuse.decodeCount)
                db.execSQL("UPDATE messages SET blocks=replace(blocks,'数🙂','字🙃') WHERE id='assistant'")
                assertEquals("字🙃", (database.runtimeMessage(db, assistant, reuse).blocks.single() as MessageBlock.Text).text)
                assertEquals(4, reuse.decodeCount)
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    fun testCheckpointTriggersAndPostUpdateHistoryCannotSkipSecondOrThirdProof() {
        val db = database.writableDatabase
        val triggers = listOf(
            "AFTER INSERT ON runtime_checkpoints BEGIN UPDATE messages SET history_segments='[{}]' WHERE id=NEW.message_id; END",
            "AFTER UPDATE ON messages WHEN NEW.id='assistant' AND NEW.history_segments!='[{}]' BEGIN UPDATE messages SET history_segments='[{}]' WHERE id=NEW.id; END")
        triggers.forEach { trigger ->
            db.execSQL("CREATE TRIGGER corrupt_history $trigger")
            try {
                rejected { runtime.commitCheckpoint(checkpoint()) }
                assertEquals(listOf(user, assistant), rows())
                assertNull(SQLiteRuntimeStore.readCheckpointSnapshot(db, assistant.id.value))
            } finally { db.execSQL("DROP TRIGGER corrupt_history") }
        }
        runtime.commitCheckpoint(checkpoint())
        assertEquals(checkpoint(), runtime.readCommittedCheckpoint(checkpoint()))
        db.execSQL("CREATE TRIGGER corrupt_history AFTER UPDATE ON runtime_checkpoints BEGIN " +
            "UPDATE messages SET history_segments='[{}]' WHERE id=NEW.message_id; END")
        try { rejected { runtime.commitCheckpoint(checkpoint(2)) } }
        finally { db.execSQL("DROP TRIGGER corrupt_history") }
        assertEquals(checkpoint(), runtime.readCommittedCheckpoint(checkpoint()))
    }

    fun testChangedInlineVideoBlockIsDecodedAndInvalidMetadataIsNotCached() {
        val db = database.writableDatabase
        val owner = app.daiyu.android.media.video.MessageVideoOwner(user.conversationId.value, user.id.value)
        val block = MessageVideoBlockCodec.fromAsset(app.daiyu.android.media.video.MessageVideoReference(
            owner, UUID.randomUUID().toString(), "video/mp4", 3, "a".repeat(64), 1000, 32, 24))
        db.beginTransaction()
        try {
            CommitMessageDecodeReuse().use { reuse ->
                database.storedMessage(db, user.conversationId, user.id.value, reuse)
                val blocks = app.daiyu.android.context.ArchiveCodec.blocks(user.blocks + block).toString()
                db.execSQL("UPDATE messages SET blocks=? WHERE id=?", arrayOf(blocks, user.id.value))
                val changed = database.storedMessage(db, user.conversationId, user.id.value, reuse)
                assertEquals(user.blocks + block, changed.blocks)
                assertSame(changed, database.storedMessage(db, user.conversationId, user.id.value, reuse))
                assertEquals(2, reuse.decodeCount)
                db.execSQL("UPDATE messages SET blocks=? WHERE id=?", arrayOf(
                    app.daiyu.android.context.ArchiveCodec.blocks(user.blocks + block.copy(url = "invalid")).toString(), user.id.value))
                rejected { database.storedMessage(db, user.conversationId, user.id.value, reuse) }
                assertEquals(3, reuse.decodeCount)
            }
        } finally { db.endTransaction() }
        assertEquals(listOf(user, assistant), rows())
    }

    fun testSupplementAndDurableAckSurviveReopenWithoutReusingCommitContext() {
        runtime.commitCheckpoint(checkpoint())
        val extra = user.copy(id = MessageId("extra"), blocks = listOf(MessageBlock.Text("extra", "追加🙂")), createdAt = null)
        val next = checkpoint(2).copy(supplements = listOf(extra))
        runtime.commitSupplement(next, extra)
        assertEquals(next, runtime.readCommittedCheckpoint(next))
        rejected { runtime.commitSupplement(next.copy(revision = 3), extra) }
        assertEquals(next, runtime.readCommittedCheckpoint(next))
        runtime.close(); database.close()
        assertEquals(next, SQLiteRuntimeStore.readCheckpointSnapshot(database.readableDatabase, assistant.id.value))
        assertEquals(listOf(user, assistant, extra), rows())
    }

    private fun nativeHistoryMessage(): Message {
        val png = java.util.Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aE6sAAAAASUVORK5CYII=")
        val padding = ByteArray(1_000_000)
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

    fun testLargeNativeReceiptProofIsSharedButEverySqlAndVideoWitnessStillRuns() {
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
                    database.runtimeMessage(db, next, reuse)
                    database.writeRuntimeMessage(db, next, reuse, writer)
                    db.setTransactionSuccessful()
                } finally { db.endTransaction() }
            }
            assertEquals(1L, reuse.historyReceipts.validationCalls)
            assertTrue(reuse.historyReceipts.hits >= 8)
            // A receipt hit cannot authorize changed SQL evidence.
            for (change in listOf(
                "UPDATE messages SET blocks='[{}]' WHERE id='assistant'",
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
    fun testStreamedHistoryRechecksExactBytesAndRejectsTrailingCorruption() {
        val text = "数🙂".repeat(180_000)
        val original = assistant.copy(historySegments = listOf(MessageHistorySegment(assistant.id, "assistant",
            listOf(MessageBlock.Text("body", text)), createdAt = assistant.createdAt)))
        database.save(original)
        val db = database.writableDatabase
        db.beginTransaction()
        try {
            CommitMessageDecodeReuse(maxCharacters = 0).use { reuse ->
                repeat(2) { assertEquals(original, database.runtimeMessage(db, original, reuse)) }
                assertEquals(2, reuse.decodeCount)
                assertEquals(0, reuse.retainedEntries)
            }
            CommitMessageDecodeReuse().use { reuse ->
                val first = database.runtimeMessage(db, original, reuse)
                assertEquals(original, first)
                assertSame(first, database.runtimeMessage(db, original, reuse))
                db.execSQL("UPDATE messages SET history_segments=replace(history_segments,'数','字') WHERE id='assistant'")
                val changed = database.runtimeMessage(db, original, reuse)
                assertEquals(text.replace('数', '字'), (changed.historySegments.single().blocks.single() as MessageBlock.Text).text)
                assertEquals(2, reuse.decodeCount)
                db.execSQL("UPDATE messages SET history_segments=history_segments || ' []' WHERE id='assistant'")
                rejected { database.runtimeMessage(db, original, reuse) }
            }
        } finally { db.endTransaction() }
        assertEquals(original, rows().last())
    }

    fun testSmallRunningColumnsReuseRetiredBytesAndStillRejectDamage() {
        val db = database.writableDatabase
        val diagnostics = app.daiyu.android.diagnostics.RuntimeDiagnostics
        val enabled = diagnostics.enabled
        fun next(n: Long): RunCheckpoint {
            val text = "w".repeat(20 * 1024) + "尾🙂" + "x".repeat(n.toInt())
            val blocks = listOf(MessageBlock.Text("body", text))
            val segment = MessageHistorySegment(assistant.id, "assistant", blocks, emptyList(), createdAt = assistant.createdAt)
            return checkpoint(n).copy(message = assistant.copy(blocks = blocks, historySegments = listOf(segment)))
        }
        try {
            diagnostics.enabled = true
            val counters = checkNotNull(diagnostics.checkpointPressure)
            runtime.commitCheckpoint(checkpoint())
            runtime.commitCheckpoint(next(2))
            val before = counters.reusedColumnBytes.get()
            runtime.commitCheckpoint(next(3))
            val reused = counters.reusedColumnBytes.get() - before
            assertTrue("both closed bindings must be reused", reused >= 40L * 1024)
            assertEquals(next(3).message, rows().last())
            db.rawQuery("SELECT substr(blocks,-1),substr(history_segments,-1) FROM messages WHERE id='assistant'", null).use {
                check(it.moveToFirst())
                assertEquals(" ", it.getString(0))
                assertEquals(" ", it.getString(1))
            }
            // Exercise the independent compact SQL decoder as well as the
            // post-trigger path below. No candidate tree can authorize a suffix.
            for ((column, suffix) in listOf("blocks" to " !", "protocol" to " []",
                "history_segments" to " /*tail*/", "history_segments" to "\u0000")) {
                db.beginTransaction()
                try {
                    db.execSQL("UPDATE messages SET $column=$column || CAST(? AS TEXT) WHERE id='assistant'",
                        arrayOf(suffix.toByteArray()))
                    CommitMessageDecodeReuse().use { reuse ->
                        rejected { database.runtimeMessage(db, next(3).message, reuse) }
                        assertEquals(0, reuse.retainedEntries)
                    }
                } finally { db.endTransaction() }
            }
            db.execSQL("CREATE TRIGGER corrupt_padding AFTER UPDATE ON messages WHEN NEW.id='assistant' " +
                "AND substr(NEW.history_segments,-1)=' ' BEGIN UPDATE messages SET history_segments=" +
                "substr(NEW.history_segments,1,length(NEW.history_segments)-1)||'!' WHERE id='assistant'; END")
            try { rejected { runtime.commitCheckpoint(next(4)) } }
            finally { db.execSQL("DROP TRIGGER corrupt_padding") }
            assertEquals(next(3), runtime.readCommittedCheckpoint(next(3)))
            assertEquals(next(3).message, rows().last())
            runtime.commitCheckpoint(next(4))
            val stopped = next(4).message.copy(status = RunStatus.STOPPED)
            db.beginTransaction()
            try {
                database.writeRuntimeMessage(db, stopped)
                db.rawQuery("SELECT blocks,history_segments FROM messages WHERE id='assistant'", null).use {
                    check(it.moveToFirst())
                    assertTrue(it.getString(0).endsWith("]"))
                    assertTrue(it.getString(1).endsWith("]"))
                }
            } finally { db.endTransaction() }
        } finally { diagnostics.enabled = enabled }
    }

    fun testLargeCheckpointRetiresOnlyAfterReceiptAndRollsBackDamagedColumn() {
        val db = database.writableDatabase
        val leaf = "x".repeat(48 * 1024) + "\u0000\"</尾🙂"
        val blocks = List(174) { MessageBlock.Text("item-$it", leaf) }
        fun revision(rev: Long, tail: String): RunCheckpoint {
            val protocol = listOf("{\"round\":$rev}")
            val segment = MessageHistorySegment(assistant.id, "assistant", blocks + MessageBlock.Text("end", tail),
                protocol, createdAt = assistant.createdAt)
            return checkpoint(rev).copy(message = assistant.copy(blocks = blocks, protocolItems = protocol,
                historySegments = listOf(segment)))
        }
        val diagnostics = app.daiyu.android.diagnostics.RuntimeDiagnostics
        val enabled = diagnostics.enabled
        try {
            diagnostics.enabled = true
            val counters = checkNotNull(diagnostics.checkpointPressure)
            runtime.commitCheckpoint(checkpoint())
            fun commit(value: RunCheckpoint, body: Boolean) {
                val fresh = counters.freshColumnBytes.get()
                val reuse = counters.reusedColumnBytes.get()
                val payload = counters.freshPayloadBytes.get()
                runtime.commitCheckpoint(value, overlapPrefix = true, streamLarge = false)
                val allocated = counters.freshColumnBytes.get() - fresh
                val borrowed = counters.reusedColumnBytes.get() - reuse
                val size = counters.freshPayloadBytes.get() - payload
                val actual = db.compileStatement("SELECT length(CAST(history_segments AS BLOB))" +
                    (if (body) "+length(CAST(blocks AS BLOB))" else "") + " FROM messages WHERE id='assistant'")
                    .use { it.simpleQueryForLong() }
                android.util.Log.i("DyColumnLoan", "revision=${value.revision} payload=$size bound=$actual new=$allocated reuse=$borrowed")
                check(size > ChatCacheBudget.CHECKPOINT_BYTES && actual in (8L * 1024 * 1024 + 1)..size)
                if (android.os.Build.VERSION.SDK_INT >= 35) {
                    assertEquals(0L, allocated)
                    assertEquals(actual, borrowed)
                } else {
                    assertEquals(actual, allocated)
                    assertEquals(0L, borrowed)
                }
                check(value == runtime.readCommittedCheckpoint(value))
            }
            val second = revision(2, "尾🙂")
            commit(second, true)
            val third = revision(3, "changed")
            commit(third, false)
            // The entire last byte of an otherwise valid history is corrupted
            // after the UPDATE. The retired array must not serve as proof.
            db.execSQL("CREATE TRIGGER damage_loan AFTER UPDATE OF history_segments ON messages BEGIN " +
                "UPDATE messages SET history_segments=CAST(substr(CAST(history_segments AS BLOB),1,length(CAST(history_segments AS BLOB))-1) AS TEXT) || '!' WHERE id=NEW.id; END")
            val failure = runCatching { runtime.commitCheckpoint(revision(4, "bad"), overlapPrefix = true, streamLarge = false) }.exceptionOrNull()
            check(failure is Exception)
            db.execSQL("DROP TRIGGER damage_loan")
            check(third == runtime.readCommittedCheckpoint(third))
            check(third.message == rows().last())
        } finally { diagnostics.enabled = enabled }
    }

    // Same database, same running row, same SQL checks. Exclude cold transitions
    // and independent durable reads from both timing and ART allocation samples.
    fun testWideCheckpointCloudCrossover() {
        if (android.os.Build.VERSION.SDK_INT < 35) return
        val db = database.writableDatabase
        val diag = app.daiyu.android.diagnostics.RuntimeDiagnostics
        val wasEnabled = diag.enabled
        val leaf = "x".repeat(48 * 1024) + "\u0000\"</尾🙂"
        val pooled = "界\"</🙂".repeat(12000)
        val base = List(400) { MessageBlock.Text("item-$it", leaf) } + MessageBlock.Text("pool", pooled)
        fun value(n: Long): RunCheckpoint {
            val blocks = base + MessageBlock.Text("tail", "tail-$n")
            val items = listOf("{\"round\":$n}")
            val segment = MessageHistorySegment(assistant.id, "assistant", blocks, items, createdAt = assistant.createdAt)
            return checkpoint(n).copy(message = assistant.copy(blocks = blocks, protocolItems = items,
                historySegments = listOf(segment)))
        }
        fun stat(key: String) = checkNotNull(android.os.Debug.getRuntimeStat("art.gc.$key")?.toLongOrNull())
        val rt = Runtime.getRuntime()
        fun heap() = rt.totalMemory() - rt.freeMemory()
        try {
            diag.enabled = true
            val c = checkNotNull(diag.checkpointPressure)
            fun counters() = org.json.JSONObject().also { c.appendTo(it) }
            runtime.commitCheckpoint(checkpoint())
            var rev = 1L
            fun save(stream: Boolean, sample: Boolean) {
                val current = value(++rev)
                val before = counters()
                val sampling = java.util.concurrent.atomic.AtomicBoolean(true)
                val peak = java.util.concurrent.atomic.AtomicLong(heap())
                val native = java.util.concurrent.atomic.AtomicLong(android.os.Debug.getNativeHeapAllocatedSize())
                val sampler = kotlin.concurrent.thread(name = "checkpoint-heap-sample") {
                    while (sampling.get()) {
                        peak.set(maxOf(peak.get(), heap()))
                        native.set(maxOf(native.get(), android.os.Debug.getNativeHeapAllocatedSize()))
                        Thread.sleep(10)
                    }
                }
                val gc = stat("gc-count")
                val blocking = stat("blocking-gc-count")
                val allocated = stat("bytes-allocated")
                val start = System.nanoTime()
                try {
                    if (stream) runtime.commitCheckpoint(current)
                    else runtime.commitCheckpoint(current, overlapPrefix = true, streamLarge = false)
                } finally { sampling.set(false); sampler.join() }
                val elapsed = System.nanoTime() - start
                val bytes = stat("bytes-allocated") - allocated
                val collects = stat("gc-count") - gc
                val blocked = stat("blocking-gc-count") - blocking
                val after = counters()
                fun delta(key: String) = after.getLong(key) - before.getLong(key)
                val size = db.compileStatement("SELECT length(CAST(payload AS BLOB)) FROM runtime_checkpoints WHERE message_id='assistant'")
                    .use { it.simpleQueryForLong() }
                val columns = db.compileStatement("SELECT length(CAST(blocks AS BLOB))+length(CAST(protocol AS BLOB))+" +
                    "length(CAST(history_segments AS BLOB)) FROM messages WHERE id='assistant'").use { it.simpleQueryForLong() }
                val fresh = delta("cp_new_payload_b")
                val oldBytes = delta("cp_wide_prior_b")
                val rebuilt = delta("cp_wide_rebuilt_total")
                val proven = delta("cp_proven_total")
                val reread = delta("cp_history_read_bytes_total")
                val borrowed = delta("cp_reuse_column_b")
                val newColumn = delta("cp_new_column_b")
                android.util.Log.i("DyWide", "rev=$rev stream=$stream sample=$sample size=$size new=$fresh priorB=$oldBytes rebuilt=$rebuilt " +
                    "proven=$proven allocated=$bytes gc=$collects blocking=$blocked peak=${peak.get()} cap=${rt.maxMemory()} " +
                    "native=${native.get()} ns=$elapsed priorUs=${delta("cp_prior_us_total")} readB=$reread " +
                    "reuseCol=$borrowed newCol=$newColumn rowUs=${delta("cp_row_us_total")} writeUs=${delta("cp_write_us_total")}")
                check(size in 38_000_000L..42_000_000L && columns > 38_000_000L && fresh == size)
                if (stream) {
                    check(borrowed == columns && newColumn == 0L)
                    if (sample) check(proven == 1L && oldBytes == size && reread == 0L)
                } else check(oldBytes == 0L && rebuilt == 0L)
                check(current == runtime.readCommittedCheckpoint(current))
            }
            for (stream in listOf(false, true, true, false)) {
                save(stream, false)
                repeat(2) { save(stream, true) }
            }
            android.util.Log.i("DyWide", "durable=12 measured=8")
            // After ALL crossover samples. Isolate SQL expression shape: same
            // fixed synthetic bytes, no application writes or statement reuse.
            val length = db.compileStatement("SELECT length(CAST(payload AS BLOB)) FROM runtime_checkpoints WHERE message_id='assistant'")
                .use { it.simpleQueryForLong().toInt() }
            val input = ByteArray(length).apply { fill(97) }
            db.beginTransactionReadOnly()
            try {
                for (width in listOf(length, 1024 * 1024)) {
                    val parts = (length + width - 1) / width
                    fun join(n: Int): String = if (n == 1) "?" else "(${join(n / 2)}||${join(n - n / 2)})"
                    db.createRawStatement("SELECT CAST(CAST(${join(parts)} AS TEXT) AS BLOB)").use { query ->
                        val start = android.os.Debug.getNativeHeapAllocatedSize()
                        repeat(parts) { i -> query.bindBlob(i + 1, input, i * width, minOf(width, length - i * width)) }
                        val bound = android.os.Debug.getNativeHeapAllocatedSize() - start
                        check(query.step() && query.getColumnLength(0) == length)
                        val stepped = android.os.Debug.getNativeHeapAllocatedSize() - start
                        android.util.Log.i("DyWide", "sqlParts=$parts length=$length boundNative=$bound stepNative=$stepped")
                    }
                }
            } finally { db.endTransaction() }
        } finally { diag.enabled = wasEnabled }
    }

    fun testWideCheckpointExactPriorAndTriggerRollback() {
        if (android.os.Build.VERSION.SDK_INT < 35) return
        val db = database.writableDatabase
        val leaf = "界".repeat(16 * 1024) + "\u0000\"</🙂"
        val base = List(182) { MessageBlock.Text("item-$it", leaf) }
        val req = RequestCheckpoint("main", "attempt", "owner", RequestOperation.NEXT)
        fun next(n: Long): RunCheckpoint {
            val blocks = base + MessageBlock.Text("tail", "tail-$n")
            val segment = MessageHistorySegment(assistant.id, "assistant", blocks, emptyList(), createdAt = assistant.createdAt)
            return checkpoint(n).copy(message = assistant.copy(blocks = blocks, historySegments = listOf(segment)),
                usageRequests = listOf(req))
        }
        val diag = app.daiyu.android.diagnostics.RuntimeDiagnostics
        val enabled = diag.enabled
        try {
            diag.enabled = true
            val c = checkNotNull(diag.checkpointPressure)
            fun count(key: String) = org.json.JSONObject().also { c.appendTo(it) }.getLong(key)
            runtime.commitCheckpoint(checkpoint())
            val second = next(2)
            runtime.commitCheckpoint(second)
            check(c.freshPayloadBytes.get() > ChatCacheBudget.CHECKPOINT_BYTES)
            check(second == runtime.readCommittedCheckpoint(second))
            // Valid JSON with one different (still valid) trailing whitespace byte:
            // same length and metadata must NOT authorize the cached preservation.
            db.compileStatement("UPDATE runtime_checkpoints SET payload=substr(payload,1,length(payload)-1)||char(9) " +
                "WHERE message_id='assistant' AND substr(payload,-1)=' '").use { check(it.executeUpdateDelete() == 1) }
            val misses = count("cp_mismatch_total")
            val third = next(3)
            runtime.commitCheckpoint(third)
            check(count("cp_mismatch_total") == misses + 1)
            check(third == runtime.readCommittedCheckpoint(third))
            val hits = count("cp_proven_total")
            val missing = runCatching { runtime.commitCheckpoint(next(4).copy(usageRequests = emptyList())) }.exceptionOrNull()
            check(missing is IllegalStateException && missing.message == "main_request_coverage_dropped")
            check(count("cp_proven_total") == hits + 1)
            check(third == runtime.readCommittedCheckpoint(third))
            val absent = count("cp_absent_total")
            val fourth = next(4)
            runtime.commitCheckpoint(fourth)
            check(count("cp_absent_total") == absent + 1)
            fun rejectTrigger(table: String, column: String, key: String) {
                db.execSQL("CREATE TRIGGER damage_stream AFTER UPDATE OF $column ON $table BEGIN " +
                    "UPDATE $table SET $column=CAST(substr(CAST($column AS BLOB),1,length(CAST($column AS BLOB))-1) AS TEXT)||'!' " +
                    "WHERE $key=NEW.$key; END")
                val failure = try { runCatching { runtime.commitCheckpoint(next(5)) }.exceptionOrNull() }
                    finally { db.execSQL("DROP TRIGGER damage_stream") }
                check(failure is Exception)
                check(fourth == runtime.readCommittedCheckpoint(fourth))
                check(fourth.message == rows().last())
            }
            // The first user of the freshly admitted recipe must still
            // recheck the *old* message after a checkpoint trigger.
            val proof = count("cp_proven_total")
            db.execSQL("CREATE TRIGGER damage_prior AFTER UPDATE ON runtime_checkpoints BEGIN " +
                "UPDATE messages SET history_segments='!' WHERE id=NEW.message_id; END")
            val corruptPrior = try { runCatching { runtime.commitCheckpoint(next(5)) }.exceptionOrNull() }
                finally { db.execSQL("DROP TRIGGER damage_prior") }
            check(corruptPrior is Exception && count("cp_proven_total") == proof + 1)
            check(fourth == runtime.readCommittedCheckpoint(fourth))
            check(fourth.message == rows().last())
            rejectTrigger("runtime_checkpoints", "payload", "message_id")
            rejectTrigger("messages", "history_segments", "id")
            val fifth = next(5)
            runtime.commitCheckpoint(fifth)
            check(fifth == runtime.readCommittedCheckpoint(fifth))
            android.util.Log.i("DyWide", "mismatch=1 preservation=1 rollback=3 durable=5")
        } finally { diag.enabled = enabled }
    }

    // Both columns change. The old assistant is different in every transaction,
    // so allowUnchanged can only enable a local proof, never suppress the UPDATE.
    fun testPostUpdateLargeTreesAllocationAndTriggerCrossover() {
        val db = database.writableDatabase
        val leaf = "x".repeat(48 * 1024) + "\u0000\"</尾🙂"
        val body = List(62) { MessageBlock.Text("part-$it", leaf) } + MessageBlock.Text("last", "pair-body-A")
        val history = body + List(56) { MessageBlock.Text("older-$it", leaf) }
        val items = List(2) { "{\"key\":$it,\"value\":\"" + "p".repeat(590000) + "\"}" }
        val segment = MessageHistorySegment(assistant.id, "assistant", history, items, createdAt = assistant.createdAt)
        val next = assistant.copy(blocks = body, protocolItems = items, historySegments = listOf(segment))
        fun allocated() = checkNotNull(android.os.Debug.getRuntimeStat("art.gc.bytes-allocated")?.toLongOrNull())
        fun sample(index: Int, trees: Boolean, changed: String? = null) {
            val writer = CheckpointJsonWriter()
            db.beginTransaction()
            try {
                // A same-size replacement in either physical column defeats the whole pair.
                if (changed != null) db.execSQL("CREATE TRIGGER alter_pair AFTER UPDATE ON messages " +
                    "WHEN NEW.id='assistant' AND instr(NEW.$changed,'pair-body-A')>0 BEGIN " +
                    "UPDATE messages SET $changed=replace(NEW.$changed,'pair-body-A','pair-body-B') WHERE id=NEW.id; END")
                CommitMessageDecodeReuse().use { reuse ->
                    check(database.runtimeMessage(db, next, reuse) == assistant)
                    val start = allocated()
                    val before = System.nanoTime()
                    database.writeRuntimeMessage(db, next, reuse, writer, allowUnchanged = trees, beforeCheckpoint = assistant)
                    val elapsed = System.nanoTime() - before
                    val delta = allocated() - start
                    val hits = reuse.verifiedTreePairs
                    check(hits == if (trees && changed == null) 1L else 0L)
                    val sizes = db.rawQuery("SELECT length(CAST(blocks AS BLOB)),length(CAST(history_segments AS BLOB)) " +
                        "FROM messages WHERE id='assistant'", null).use { c -> check(c.moveToFirst()); c.getLong(0) to c.getLong(1) }
                    check(sizes.first >= SQLiteText.CHUNK_BYTES && sizes.second in 6L * SQLiteText.CHUNK_BYTES..CommitMessageDecodeReuse.MAX_WITNESS_BYTES)
                    android.util.Log.i("DyPairTree", "i=$index trees=$trees changed=$changed hits=$hits body=${sizes.first} " +
                        "history=${sizes.second} allocated=$delta ns=$elapsed")
                    fun change(block: MessageBlock) = if (block is MessageBlock.Text && block.itemId == "last")
                        block.copy(text = "pair-body-B") else block
                    val expected = when (changed) {
                        "blocks" -> next.copy(blocks = body.map(::change))
                        "history_segments" -> next.copy(historySegments = listOf(segment.copy(blocks = history.map(::change))))
                        else -> next
                    }
                    val actual = database.runtimeMessage(db, next, reuse)
                    check(actual == expected && actual.blocks !== body && actual.historySegments.single().blocks !== history)
                    check(database.storedMessage(db, next.conversationId, next.id.value) == expected)
                }
            } finally { db.endTransaction(); writer.clear() }
            check(assistant == rows().last())
        }
        listOf(false, true, true, false, true, false, false, true).forEachIndexed { i, trees -> sample(i, trees) }
        sample(8, true, "blocks")
        sample(9, true, "history_segments")
    }

    // About 1.6 MiB across three fields, none individually reaches 1 MiB.
    // Include multibyte, escaped and supplementary characters across slabs.
    private fun mediumOwner(): Message {
        val leaf = "a".repeat(10 * 1024) + "界🙂\u0000\"</\\"
        val body = List(36) { MessageBlock.Text("part-$it", "$it:$leaf:body-A") }
        val protocol = List(45) { org.json.JSONObject().put("item", "$it:$leaf:item-A").toString() }
        val segment = MessageHistorySegment(assistant.id, "assistant", body, protocol, createdAt = assistant.createdAt)
        return assistant.copy(blocks = body, protocolItems = protocol, historySegments = listOf(segment))
    }

    // Isolate the three assistant reads, not payload encoding or transaction commit.
    // Same physical row, checks, paused caches and process. Withhold only the hint
    // for the original materializing reader. No forced GC or device heap changes.
    fun testPausedMediumRowReadCrossover() {
        val db = database.writableDatabase
        val owner = mediumOwner()
        val directory = java.io.File(instrumentation.targetContext.getExternalFilesDir(null),
            "visual-diagnostics/checkpoint-rows").apply { check(isDirectory || mkdirs()) }
        val report = java.io.File(directory, "pressure.csv")
        report.writeText("pass,proof,bytes,history,allocated,gc,ns,hits,heapBefore,heapAfter,heapHigh,samples\n")
        fun stat(key: String) = checkNotNull(android.os.Debug.getRuntimeStat("art.gc.$key")?.toLongOrNull())
        fun heap() = Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() }
        db.beginTransaction()
        try {
            database.writeRuntimeMessage(db, owner)
            val sizes = listOf("blocks", "protocol", "history_segments").map { name ->
                db.compileStatement("SELECT length(CAST($name AS BLOB)) FROM messages WHERE id='assistant'")
                    .use { it.simpleQueryForLong() }
            }
            check(sizes.all { it in 128L * 1024 until SQLiteText.CHUNK_BYTES.toLong() })
            check(sizes.sum() > 1600L * 1024)
            DmrCheckpoint().use { memory ->
                memory.gate.pause()
                CommitMessageDecodeReuse().use { reuse ->
                    reuse.enablePacking(rotatingRows = true, memory = memory)
                    fun run(pass: Int, proof: Boolean) {
                        check(reuse.rowCachePaused)
                        val baseline = reuse.oversizedProofs
                        val ready = java.util.concurrent.CountDownLatch(1)
                        val done = java.util.concurrent.atomic.AtomicBoolean(false)
                        var peak = 0L
                        var n = 0
                        val sampler = kotlin.concurrent.thread(isDaemon = true, name = "row-heap-sample") {
                            ready.countDown()
                            while (!done.get()) {
                                peak = maxOf(peak, heap()); n++
                                Thread.sleep(1L)
                            }
                        }
                        val before: Long; val after: Long; val elapsed: Long; val allocated: Long; val cycles: Long
                        val first: Message; val second: Message; val third: Message
                        try {
                            check(ready.await(5, java.util.concurrent.TimeUnit.SECONDS))
                            val gc = stat("gc-count")
                            val bytes = stat("bytes-allocated")
                            before = heap()
                            val start = System.nanoTime()
                            first = database.runtimeMessage(db, owner, reuse, compareExpected = proof)
                            second = database.storedMessage(db, owner.conversationId, owner.id.value, reuse,
                                runtimePoint = RuntimeRowRead.Point.AFTER_CHECKPOINT, proofSource = if (proof) first else null)
                            third = database.storedMessage(db, owner.conversationId, owner.id.value, reuse,
                                proofSource = if (proof) second else null)
                            elapsed = System.nanoTime() - start
                            after = heap()
                            allocated = stat("bytes-allocated") - bytes
                            cycles = stat("gc-count") - gc
                        } finally {
                            done.set(true); sampler.join(5000); check(!sampler.isAlive)
                        }
                        val hits = reuse.oversizedProofs - baseline
                        assertEquals(if (proof) 3 else 0, hits)
                        assertEquals(0, reuse.retainedEntries)
                        assertEquals(0L, reuse.textReads.retainedCharacters)
                        for (row in listOf(first, second, third)) {
                            assertTrue(row == owner)
                            assertNotSame(owner.blocks, row.blocks)
                            assertNotSame(owner.historySegments.single().blocks, row.historySegments.single().blocks)
                            if (proof) assertSame(owner.protocolItems.last(), row.protocolItems.last())
                        }
                        peak = maxOf(peak, before, after)
                        report.appendText("$pass,$proof,${sizes.sum()},${sizes.last()},$allocated,$cycles,$elapsed,$hits,$before,$after,$peak,$n\n")
                    }
                    run(-2, false); run(-1, true)
                    for (i in 0..7) run(i, i % 4 in 1..2)
                    // Same-length edits to each field must beat the proposed tree.
                    for ((column, marker) in listOf("blocks" to "body", "protocol" to "item", "history_segments" to "item")) {
                        val start = reuse.oversizedProofs
                        db.execSQL("UPDATE messages SET $column=replace($column,'$marker-A','$marker-B') WHERE id='assistant'")
                        val row = database.runtimeMessage(db, owner, reuse, compareExpected = true)
                        assertTrue(row != owner)
                        assertTrue(row == database.storedMessage(db, owner.conversationId, owner.id.value))
                        assertEquals(start, reuse.oversizedProofs)
                        db.execSQL("UPDATE messages SET $column=replace($column,'$marker-B','$marker-A') WHERE id='assistant'")
                    }
                    db.execSQL("UPDATE messages SET history_segments=CAST(history_segments||X'FF' AS TEXT) WHERE id='assistant'")
                    rejected { database.runtimeMessage(db, owner, reuse, compareExpected = true) }
                }
            }
        } finally { db.endTransaction() }
        assertEquals(assistant, rows().last())
    }

    // Real checkpoint, real triggers. Pause only this isolated test writer's row
    // cache; the payload path and normal compare-and-set logic stay unmodified.
    fun testPausedMediumRowCheckpointRollback() {
        val db = database.writableDatabase
        val owner = mediumOwner()
        val field = SQLiteRuntimeStore::class.java.declaredFields.single { it.type == CommitMessageDecodeReuse::class.java }
        field.isAccessible = true
        val reuse = field.get(runtime) as CommitMessageDecodeReuse
        val established = checkpoint(2).copy(message = owner)
        runtime.commitCheckpoint(checkpoint())
        runtime.commitCheckpoint(established)
        DmrCheckpoint().use { memory ->
            memory.gate.pause()
            reuse.clear()
            reuse.enablePacking(rotatingRows = true, memory = memory)
            val previous = reuse.oversizedProofs
            val same = established.copy(revision = 3)
            runtime.commitCheckpoint(same)
            assertEquals(3, reuse.oversizedProofs - previous)
            assertEquals(0, reuse.retainedEntries)
            val added = MessageBlock.Text("extra", "new text")
            val segment = owner.historySegments.single()
            val changed = same.copy(revision = 4, message = owner.copy(blocks = owner.blocks + added,
                historySegments = listOf(segment.copy(blocks = segment.blocks + added))))
            for (trigger in listOf(
                "AFTER UPDATE ON runtime_checkpoints BEGIN UPDATE messages SET history_segments=history_segments||'!' WHERE id=NEW.message_id; END",
                "AFTER UPDATE OF blocks ON messages WHEN NEW.id='assistant' BEGIN UPDATE messages SET protocol=protocol||'!' WHERE id=NEW.id; END")) {
                db.execSQL("CREATE TRIGGER break_medium $trigger")
                try { rejected { runtime.commitCheckpoint(changed) } }
                finally { db.execSQL("DROP TRIGGER break_medium") }
                assertTrue(same == runtime.readCommittedCheckpoint(same))
                assertTrue(owner == rows().last())
            }
            runtime.commitCheckpoint(changed)
            assertTrue(changed == runtime.readCommittedCheckpoint(changed))
            assertTrue(changed.message == rows().last())
        }
    }

    // Same row, cold cache on every arm. Include multibyte, escaped and
    // repeated leaves; compare full reads, not merely JSON construction.
    fun testColdCompositeThreeColumnProofAndAllocation() {
        val db = database.writableDatabase
        val leaf = "界".repeat(16 * 1024) + "\u0000\"</🙂"
        val body = List(44) { MessageBlock.Text("part-$it", "$it:$leaf") } + MessageBlock.Text("tail", "body-A")
        val history = body + List(54) { MessageBlock.Text("old-$it", "$it:$leaf") } + MessageBlock.Text("end", "history-A")
        val protocol = listOf("item-A", "p".repeat(320 * 1024))
        val segment = MessageHistorySegment(assistant.id, "assistant", history, protocol, createdAt = assistant.createdAt)
        val owner = assistant.copy(blocks = body, protocolItems = protocol, historySegments = listOf(segment))
        val writer = CheckpointJsonWriter(maxEntries = 0, retainUtf8Fragments = false)
        fun allocated() = checkNotNull(android.os.Debug.getRuntimeStat("art.gc.bytes-allocated")?.toLongOrNull())
        val modern = android.os.Build.VERSION.SDK_INT >= 35
        db.beginTransaction()
        try {
            database.writeRuntimeMessage(db, owner, writer = writer)
            val size = db.compileStatement("SELECT length(CAST(history_segments AS BLOB)) FROM messages WHERE id='assistant'")
                .use { it.simpleQueryForLong() }
            check(size in 4L * SQLiteText.CHUNK_BYTES..CommitMessageDecodeReuse.MAX_WITNESS_BYTES)
            for ((i, propose) in listOf(false, true, true, false).withIndex()) {
                CommitMessageDecodeReuse().use { reuse ->
                    val before = allocated()
                    val start = System.nanoTime()
                    val row = database.runtimeMessage(db, owner, reuse, compareExpected = propose)
                    val elapsed = System.nanoTime() - start
                    val delta = allocated() - before
                    assertEquals(owner, row)
                    assertNotSame(owner, row)
                    assertNotSame(body, row.blocks)
                    assertNotSame(segment.blocks, row.historySegments.single().blocks)
                    assertEquals(if (modern && propose) 1 else 0, reuse.oversizedProofs)
                    if (modern && propose) assertEquals(0, reuse.retainedEntries)
                    android.util.Log.i("DyColdProof", "i=$i propose=$propose size=$size allocated=$delta ns=$elapsed")
                }
            }
            CommitMessageDecodeReuse().use { reuse ->
                val prior = database.runtimeMessage(db, owner, reuse, owner, writer)
                database.writeRuntimeMessage(db, owner, reuse, writer, allowUnchanged = true, beforeCheckpoint = prior)
                if (modern) assertEquals(3, reuse.oversizedProofs)
            }
            for ((name, marker) in listOf("blocks" to "body", "protocol" to "item", "history_segments" to "history")) {
                db.execSQL("UPDATE messages SET $name=replace($name,'$marker-A','$marker-B') WHERE id='assistant'")
                CommitMessageDecodeReuse().use { reuse ->
                    val actual = database.runtimeMessage(db, owner, reuse, compareExpected = true)
                    assertEquals(0, reuse.oversizedProofs)
                    assertFalse(actual == owner)
                    assertEquals(database.storedMessage(db, owner.conversationId, owner.id.value), actual)
                }
                db.execSQL("UPDATE messages SET $name=replace($name,'$marker-B','$marker-A') WHERE id='assistant'")
            }
            db.execSQL("UPDATE messages SET history_segments=history_segments||'!' WHERE id='assistant'")
            CommitMessageDecodeReuse().use { reuse ->
                rejected { database.runtimeMessage(db, owner, reuse, compareExpected = true) }
                assertEquals(0, reuse.oversizedProofs)
            }
        } finally { db.endTransaction(); writer.clear() }
        assertEquals(assistant, rows().last())
    }

    // Exercise the actual CAS and all three reads, not just runtimeMessage().
    // Discard only this lease's message witnesses between samples. Keep the
    // checkpoint, its proof, SQL triggers, byte budgets and writer intact.
    fun testColdCompositeCheckpointTransactionCrossover() {
        if (android.os.Build.VERSION.SDK_INT < 35) return
        val db = database.writableDatabase
        val field = SQLiteRuntimeStore::class.java.declaredFields.single { it.type == CommitMessageDecodeReuse::class.java }
        field.isAccessible = true
        val reuse = field.get(runtime) as CommitMessageDecodeReuse
        val leaf = "界".repeat(16 * 1024) + "\u0000\"</🙂"
        val body = List(44) { MessageBlock.Text("part-$it", "$it:$leaf") }
        val protocol = listOf("{\"item\":\"A\"}", "{\"value\":\"" + "p".repeat(320 * 1024) + "\"}")
        val segment = MessageHistorySegment(assistant.id, "assistant",
            body + List(54) { MessageBlock.Text("old-$it", "$it:$leaf") }, protocol, createdAt = assistant.createdAt)
        val owner = assistant.copy(blocks = body, protocolItems = protocol, historySegments = listOf(segment))
        fun value(n: Long) = checkpoint(n).copy(message = owner)
        fun allocated() = checkNotNull(android.os.Debug.getRuntimeStat("art.gc.bytes-allocated")?.toLongOrNull())
        val diagnostics = app.daiyu.android.diagnostics.RuntimeDiagnostics
        val saved = diagnostics.enabled
        try {
            diagnostics.enabled = true
            val counters = checkNotNull(diagnostics.checkpointPressure)
            fun counts() = org.json.JSONObject().also { counters.appendTo(it) }
            runtime.commitCheckpoint(checkpoint())
            runtime.commitCheckpoint(value(2))
            val size = db.compileStatement("SELECT length(CAST(history_segments AS BLOB)) FROM messages WHERE id='assistant'")
                .use { it.simpleQueryForLong() }
            check(size in 4L * SQLiteText.CHUNK_BYTES..CommitMessageDecodeReuse.MAX_WITNESS_BYTES)
            // A legal extra space before the protocol array defeats byte matching
            // but not decoding. Neither arm may rewrite an equal logical message.
            fun spelling(exact: Boolean) {
                val expression = if (exact) "ltrim(protocol,' ')" else "' '||ltrim(protocol,' ')"
                db.execSQL("UPDATE messages SET protocol=$expression WHERE id='assistant'")
                reuse.retire(owner)
                check(!reuse.hasRow(owner.id.value))
            }
            val order = listOf(false, true, true, false, true, false, false, true)
            for ((i, exact) in order.withIndex()) {
                val cp = value(3L + i)
                spelling(exact)
                val before = counts()
                val hits = reuse.oversizedProofs
                val bytes = allocated()
                val start = System.nanoTime()
                runtime.commitCheckpoint(cp)
                val ns = System.nanoTime() - start
                val delta = allocated() - bytes
                val proofs = reuse.oversizedProofs - hits
                val after = counts()
                fun change(key: String) = after.getLong(key) - before.getLong(key)
                val expanded = change("cp_history_read_bytes_total")
                val payload = change("cp_new_payload_b") + change("cp_reuse_payload_b")
                android.util.Log.i("DyCommitProof", "i=$i exact=$exact proofs=$proofs reread=$expanded " +
                    "payload=$payload allocated=$delta ns=$ns")
                assertEquals(1L, change("cp_proven_total"))
                assertEquals(if (exact) 3 else 0, proofs)
                if (exact) assertEquals(0L, expanded) else assertTrue(expanded >= size)
                assertEquals(if (exact) "[" else " ", db.compileStatement(
                    "SELECT substr(protocol,1,1) FROM messages WHERE id='assistant'").use { it.simpleQueryForString() })
                assertEquals(cp, runtime.readCommittedCheckpoint(cp))
            }
            // A real append changes both large columns. The incoming graph
            // must miss the first read even with a proven checkpoint payload.
            spelling(true)
            val added = MessageBlock.Text("more", "appended")
            val updated = owner.copy(blocks = body + added,
                historySegments = listOf(segment.copy(blocks = segment.blocks + added)))
            val last = value(3L + order.size).copy(message = updated)
            val expandedBefore = counts().getLong("cp_history_read_bytes_total")
            val allocatedBefore = allocated()
            runtime.commitCheckpoint(last)
            val delta = allocated() - allocatedBefore
            val reread = counts().getLong("cp_history_read_bytes_total") - expandedBefore
            android.util.Log.i("DyCommitProof", "append=1 reread=$reread allocated=$delta")
            assertTrue(reread >= size)
            assertEquals(last, runtime.readCommittedCheckpoint(last))
            spelling(true)
            // No byte proof may survive a checkpoint trigger. Reject the bad tail
            // after the first successful read, rolling back both physical rows.
            db.execSQL("CREATE TRIGGER break_cold AFTER UPDATE ON runtime_checkpoints BEGIN " +
                "UPDATE messages SET history_segments=history_segments||'!' WHERE id=NEW.message_id; END")
            val hits = reuse.oversizedProofs
            try { rejected { runtime.commitCheckpoint(last.copy(revision = last.revision + 1)) } }
            finally { db.execSQL("DROP TRIGGER break_cold") }
            assertEquals(1, reuse.oversizedProofs - hits)
            assertEquals(last, runtime.readCommittedCheckpoint(last))
            assertEquals(updated, rows().last())
        } finally { diagnostics.enabled = saved }
    }

    // Same physical row, same archive rules. Contrast the original full-column
    // read with the action reader, then exercise the actual authorization path.
    fun testObsoleteActionReaderLeavesNextSnapshotAndColdCutIntact() {
        val service = app.daiyu.android.context.ContextService(context, database)
        val assets = app.daiyu.android.media.MessageImageAssetStore(java.io.File(context.cacheDir, "action-cold"))
        val store = MessageActionStore(database, service, assets)
        val id = assistant.conversationId
        val db = database.writableDatabase
        val text = "x".repeat(128 * 1024)
        val segments = List(12) { index ->
            MessageHistorySegment(assistant.id, assistant.role,
                listOf(MessageBlock.Text("part-$index", "$text$index")), listOf("$text$index"))
        }
        val row = assistant.copy(status = RunStatus.COMPLETED, blocks = segments.flatMap { it.blocks },
            protocolItems = segments.flatMap { it.protocolItems }, historySegments = segments)
        check(db.update("messages", app.daiyu.android.context.ContextService.messageValues(row),
            "id=?", arrayOf(row.id.value)) == 1)
        var calls = 0
        val cancelled = runCatching { store.snapshot(id, obsolete = { ++calls == 5 }) }.exceptionOrNull()
        check(cancelled is java.util.concurrent.CancellationException && calls == 5 && !db.inTransaction())
        val fresh = store.snapshot(id)
        check(fresh.revision == app.daiyu.android.domain.context.ContextRevision.digest(listOf(user, row)))
        val cold = RetainedHistory().add(row)
        val rows = listOf(user, cold)
        val blobs = app.daiyu.android.context.PrivateBlobs(context)
        val hash = blobs.putActionPrefix(rows, 2)
        check(blobs.putActionPrefix(rows, 2) == hash)
        check(blobs.read(hash).contentEquals(app.daiyu.android.context.ArchiveCodec.encodeDocument(rows, 2)))
        check(blobs.readArchive(hash, rows).messages == rows)
        db.beginTransaction()
        try {
            check(database.matchesStoredHistory(db, id, rows, strictBlocks = true))
            db.execSQL("UPDATE messages SET history_segments=replace(history_segments,'part-11','part-12') WHERE id=?",
                arrayOf(row.id.value))
            check(!database.matchesStoredHistory(db, id, rows, strictBlocks = true))
        } finally { db.endTransaction() }
    }

    fun testLargeActionOwnerStreamCrossoverAndStrictValidation() {
        val db = database.writableDatabase
        val id = assistant.conversationId
        val key = assistant.id.value
        val leaf = "x".repeat(96 * 1024) + "界\u0000\"\\</🙂"
        val text = List(30) { MessageBlock.Text("part-$it", "$it:$leaf") }
        fun tool(name: String) = MessageBlock.Tool(ToolInvocation(ToolCallId(name), "probe", "{}"), "done")
        val body = listOf(tool("call-a")) + text + listOf(tool("call-b"), MessageBlock.Text("tail", "owner-A"))
        val protocol = listOf("p".repeat(600_000), "q".repeat(600_000), "protocol-A")
        val segment = MessageHistorySegment(assistant.id, assistant.role,
            body.dropLast(1) + MessageBlock.Text("tail", "segment-A"), protocol.dropLast(1) + "history-A")
        val expected = assistant.copy(status = RunStatus.COMPLETED, blocks = body,
            protocolItems = protocol, historySegments = listOf(segment))
        val service = app.daiyu.android.context.ContextService(context, database)
        val assets = app.daiyu.android.media.MessageImageAssetStore(java.io.File(context.cacheDir, "action-stream"))
        val store = MessageActionStore(database, service, assets)
        fun allocated() = checkNotNull(android.os.Debug.getRuntimeStat("art.gc.bytes-allocated")?.toLongOrNull())
        db.beginTransaction()
        try {
            check(db.update("messages", app.daiyu.android.context.ContextService.messageValues(expected),
                "id=?", arrayOf(key)) == 1)
            val size = db.compileStatement("SELECT ${ChatHistoryPayload.RAW_BYTES_SQL} FROM messages WHERE id=?").use {
                it.bindString(1, key); it.simpleQueryForLong()
            }
            check(size > 7L * SQLiteText.CHUNK_BYTES)
            fun streamed() = database.storedActionMessage(db, id, key, size, compactRead = true)
            for ((i, stream) in listOf(false, true, true, false, false, true).withIndex()) {
                val before = allocated()
                val start = System.nanoTime()
                val row = if (stream) streamed() else database.storedMessage(db, id, key, strictBlocks = true)
                val elapsed = System.nanoTime() - start
                val delta = allocated() - before
                check(expected == row)
                if (stream) {
                    val actual = row.historySegments.single()
                    assertNotSame(actual.blocks, row.blocks)
                    assertSame((actual.blocks[1] as MessageBlock.Text).text, (row.blocks[1] as MessageBlock.Text).text)
                    assertSame(actual.protocolItems.first(), row.protocolItems.first())
                }
                android.util.Log.i("DyActionRow", "i=$i stream=$stream size=$size allocated=$delta ns=$elapsed")
            }
            val snapshot = store.snapshot(id)
            val target = snapshot.targets.getValue(key)
            check(snapshot.revision == app.daiyu.android.domain.context.ContextRevision.digest(listOf(user, expected)))
            check(snapshot.steps.keys == setOf("call-a", "call-b"))
            fun update(column: String, sql: String) = db.execSQL("UPDATE messages SET $column=$sql WHERE id=?", arrayOf(key))
            for ((column, marker) in listOf("blocks" to "owner", "protocol" to "protocol", "history_segments" to "segment")) {
                update(column, "replace($column,'$marker-A','$marker-B')")
                check(store.snapshot(id).revision != snapshot.revision)
                check(runCatching { store.validate(target) }.exceptionOrNull() is IllegalArgumentException)
                update(column, "replace($column,'$marker-B','$marker-A')")
            }
            update("blocks", "' '||blocks")
            update("protocol", "protocol||' '")
            store.validate(target)
            update("blocks", "replace(blocks,'call-b','call-a')")
            check(runCatching { streamed() }.exceptionOrNull() is IllegalArgumentException)
            update("blocks", "'[]'")
            check(streamed().blocks.isEmpty())
            update("protocol", "protocol||'!'")
            check(runCatching { streamed() }.exceptionOrNull() is Exception)
        } finally { db.endTransaction() }
        assertEquals(assistant, rows().last())
    }

    fun testPinnedSendColumnsCrossUtf8BoundariesAndObserveNewSql() {
        val db = database.writableDatabase
        val text = ("a".repeat(65535) + "🙂\u0000界").repeat(65)
        val previous = SQLiteText.replayLegacyDb
        db.beginTransaction()
        try {
            fun update(field: String, data: String) = db.execSQL(
                "UPDATE messages SET $field=? WHERE id=?", arrayOf(data, assistant.id.value))
            fun read(field: String): Int = checkNotNull(SQLiteText.withReader(db, "messages", field, "id", assistant.id.value) { source ->
                val scratch = CharArray(4111)
                var offset = 0
                while (true) {
                    val count = source.read(scratch)
                    if (count == -1) break
                    for (i in 0 until count) check(text[offset++] == scratch[i])
                }
                offset
            })
            for (field in listOf("blocks", "protocol", "history_segments")) update(field, text)
            fun allocated() = android.os.Debug.getRuntimeStat("art.gc.bytes-allocated")?.toLongOrNull() ?: 0L
            for ((i, legacy) in listOf(true, false, false, true).withIndex()) {
                SQLiteText.replayLegacyDb = if (legacy) db else null
                val start = allocated()
                val before = System.nanoTime()
                for (field in listOf("blocks", "protocol", "history_segments")) check(read(field) == text.length)
                val ns = System.nanoTime() - before
                val delta = allocated() - start
                android.util.Log.i("DySendColumn", "i=$i legacy=$legacy ns=$ns allocated=$delta")
                // A failed prefix comparison may stop early; the next read must
                // use the current SQL, and reject a malformed UTF-8 suffix.
                check(SQLiteText.withReader(db, "messages", "blocks", "id", assistant.id.value) { it.read() == -1 } == false)
                db.execSQL("UPDATE messages SET blocks=CAST(blocks || x'E282' AS BLOB) WHERE id=?", arrayOf(assistant.id.value))
                check(runCatching { read("blocks") }.exceptionOrNull() is java.io.IOException)
                update("blocks", text)
            }
        } finally {
            SQLiteText.replayLegacyDb = previous
            db.endTransaction()
        }
        assertEquals(assistant, rows().last())
    }

    fun testOversizedColumnAllocationCrossover() {
        if (android.os.Build.VERSION.SDK_INT < 35) return
        val db = database.writableDatabase
        val leaf = "界".repeat(48 * 1024) + "\u0000\"</🙂"
        val blocks = List(185) { MessageBlock.Text("item-$it", leaf) }
        val owner = assistant.copy(blocks = blocks.take(53), historySegments = listOf(
            MessageHistorySegment(assistant.id, "assistant", blocks, createdAt = assistant.createdAt)))
        val scratch = ByteArray(46 * 1024 * 1024) { 0x7f }
        fun allocated() = checkNotNull(android.os.Debug.getRuntimeStat("art.gc.bytes-allocated")?.toLongOrNull())
        // Same initial SQL row and checkpoint-sized buffer in both arms. Count
        // only the message stage, not the still-required checkpoint allocation.
        for ((i, loan) in listOf(false, true, true, false).withIndex()) {
            val counters = app.daiyu.android.diagnostics.CheckpointPressure()
            val writer = CheckpointJsonWriter(checkpointBuffers = RuntimeCheckpointReuse { counters })
            db.beginTransaction()
            try {
                CommitMessageDecodeReuse().use { reuse ->
                    val start = allocated()
                    val before = System.nanoTime()
                    database.writeRuntimeMessage(db, owner, reuse, writer, allowUnchanged = true,
                        beforeCheckpoint = assistant, releasedPayload = if (loan) scratch else null)
                    val elapsed = System.nanoTime() - before
                    val delta = allocated() - start
                    val fresh = counters.freshColumnBytes.get()
                    val borrowed = counters.reusedColumnBytes.get()
                    android.util.Log.i("DyColumnLoan", "i=$i loan=$loan new=$fresh reuse=$borrowed allocated=$delta ns=$elapsed")
                    check((if (loan) fresh else borrowed) == 0L && fresh + borrowed > 32L * 1024 * 1024)
                    check(reuse.oversizedProofs == 1)
                    check(owner == database.runtimeMessage(db, owner, reuse, owner, writer))
                }
            } finally { db.endTransaction(); writer.clear() }
            check(assistant == rows().last())
        }
    }

    fun testOversizedRunningRowUsesThreeIndependentProofsAndRejectsTriggerDamage() {
        if (android.os.Build.VERSION.SDK_INT < 35) return // Older SQLite retains the strict chunk decoder.
        val db = database.writableDatabase
        val text = "界".repeat(1_050_000) + "\u0000\"</🙂"
        val blocks = List(6) { MessageBlock.Text("part-$it", "$it:$text") }
        val protocol = listOf("{\"name\":\"alpha\"}")
        val original = assistant.copy(blocks = blocks.take(3), protocolItems = protocol,
            historySegments = listOf(MessageHistorySegment(assistant.id, "assistant", blocks, protocol,
                createdAt = assistant.createdAt)))
        val writer = CheckpointJsonWriter(maxEntries = 0, retainUtf8Fragments = false)
        fun column(name: String, tree: org.json.JSONArray) {
            val bytes = writer.writeRunningColumnUtf8(tree, RunCheckpointCodec.MAX_BYTES)
            db.compileStatement("UPDATE messages SET $name=CAST(? AS TEXT) WHERE id='assistant'").use {
                it.bindBlob(1, bytes); assertEquals(1, it.executeUpdateDelete())
            }
        }
        fun allocated() = checkNotNull(android.os.Debug.getRuntimeStat("art.gc.bytes-allocated")?.toLongOrNull())
        db.beginTransaction()
        try {
            column("blocks", database.encodeStoredBlocks(original.blocks))
            column("history_segments", MessageHistoryCodec.encode(original.historySegments))
            db.execSQL("UPDATE messages SET protocol=? WHERE id='assistant'", arrayOf<Any>(org.json.JSONArray(protocol).toString()))
            val size = db.compileStatement("SELECT length(CAST(history_segments AS BLOB)) FROM messages WHERE id='assistant'")
                .use { it.simpleQueryForLong() }
            assertTrue(size > CommitMessageDecodeReuse.MAX_WITNESS_BYTES)
            CommitMessageDecodeReuse().use { reuse ->
                fun measured(hint: Boolean) {
                    val startBytes = allocated()
                    val start = System.nanoTime()
                    val row = if (hint) database.runtimeMessage(db, original, reuse, original, writer)
                        else database.runtimeMessage(db, original, reuse)
                    val elapsed = System.nanoTime() - start
                    val delta = allocated() - startBytes
                    assertEquals(original, row)
                    assertNotSame(original, row)
                    assertNotSame(original.historySegments, row.historySegments)
                    assertEquals(0, reuse.retainedEntries)
                    android.util.Log.i("DyOversize", "history=$size hint=$hint allocated=$delta ns=$elapsed")
                }
                for (hint in listOf(false, true, true, false)) measured(hint)
                assertEquals(2, reuse.oversizedProofs)
                val prior = database.runtimeMessage(db, original, reuse, original, writer)
                database.writeRuntimeMessage(db, original, reuse, writer, allowUnchanged = true, beforeCheckpoint = prior)
                assertEquals(5, reuse.oversizedProofs)
                // A same-length edit after the first read must not become an unchanged write.
                db.execSQL("UPDATE messages SET protocol=replace(protocol,'alpha','omega') WHERE id='assistant'")
                database.writeRuntimeMessage(db, original, reuse, writer, allowUnchanged = true, beforeCheckpoint = prior)
                assertEquals(6, reuse.oversizedProofs)
                assertEquals(org.json.JSONArray(protocol).toString(), db.compileStatement(
                    "SELECT protocol FROM messages WHERE id='assistant'").use { it.simpleQueryForString() })
                // Corruption in the very last byte (after a valid prefix) must take
                // the independent decoder and fail. A failed write must roll back.
                db.execSQL("CREATE TRIGGER damage_large AFTER UPDATE OF blocks ON messages BEGIN " +
                    "UPDATE messages SET history_segments=CAST(substr(CAST(history_segments AS BLOB),1,length(CAST(history_segments AS BLOB))-1) AS TEXT) || '!' WHERE id=NEW.id; END")
                val changed = original.copy(blocks = original.blocks + MessageBlock.Text("tail", "more"))
                rejected { database.writeRuntimeMessage(db, changed, reuse, writer, allowUnchanged = true, beforeCheckpoint = prior) }
                assertEquals(7, reuse.oversizedProofs)
            }
        } finally { db.endTransaction(); writer.clear() }
        assertEquals(assistant, rows().last())
    }

    fun testTwoNativeReceiptsShareContextBudgetWithoutSkippingProofs() {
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
