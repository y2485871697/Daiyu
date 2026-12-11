package app.daiyu.android.context

import android.content.Context
import android.content.ContextWrapper
import android.test.InstrumentationTestCase
import app.daiyu.android.testContext
import app.daiyu.android.storage.ConversationDatabase
import app.daiyu.android.storage.SQLiteRuntimeStore
import app.daiyu.android.domain.runtime.ExecutionPhase
import app.daiyu.android.domain.runtime.RequestCheckpoint
import app.daiyu.android.domain.runtime.RequestOperation
import app.daiyu.android.domain.runtime.RunCheckpoint
import app.daiyu.android.domain.runtime.RunContextCheckpoint
import app.daiyu.android.domain.*
import app.daiyu.android.domain.context.*
import java.io.File
import java.util.UUID

@Suppress("DEPRECATION")
class ContextServiceTest : InstrumentationTestCase() {
    private lateinit var context: Context
    private lateinit var db: ConversationDatabase
    private lateinit var service: ContextService
    override fun setUp() {
        super.setUp()
        val base = testContext(instrumentation.targetContext, "context-${UUID.randomUUID()}-")
        val files = File(base.cacheDir, "context-${UUID.randomUUID()}").apply { mkdirs() }
        context = object : ContextWrapper(base) { override fun getFilesDir(): File = files }
        db = ConversationDatabase(context)
        service = ContextService(context, db)
    }
    override fun tearDown() {
        db.close(); context.deleteDatabase("conversations.db"); context.filesDir.deleteRecursively(); super.tearDown()
    }
    private fun seed(turns: Int = 6, repetitions: Int = 100): ConversationId {
        val owner = db.create("default").id
        repeat(turns) { n -> val run = RunId("run-$n-${owner.value}")
            val user = Message(MessageId("u-$n-${owner.value}"), owner, run, "user", listOf(MessageBlock.Text("u", "事实$n ".repeat(repetitions))), RunStatus.COMPLETED)
            val reply = Message(MessageId("a-$n-${owner.value}"), owner, run, "assistant", listOf(MessageBlock.Text("a", "已确认$n ".repeat(repetitions))), RunStatus.RUNNING)
            db.send(user, reply); db.save(reply.copy(status = RunStatus.COMPLETED))
        }
        return owner
    }
    private fun reject(block: () -> Unit) { try { block(); fail("must reject") } catch (_: IllegalArgumentException) {} }
    fun testCompressionFailureUsesTheRunningIdentityAndKeepsTheOriginalHistory() {
        val owner = seed(6)
        val original = service.displayHistory(owner)
        val events = mutableListOf<app.daiyu.android.timeline.CompressionActivity>()
        service.onCompression = { events += it }
        var started = false
        val failure = ModelRequestException(ModelFailure.RATE_LIMIT, ModelRequestDiagnostic(429))
        val summarizer = ContextSummarizer { throw failure }
        try {
            service.compress(owner, CompressionPolicy(true, 4096, reserveTokens = 500, tokenTail = true), summarizer,
                onStarted = { started = true })
            fail("must reject")
        } catch (caught: ModelRequestException) { assertSame(failure, caught) }
        assertTrue(started)
        assertEquals(2, events.size)
        assertTrue(events[0].running)
        assertEquals(events[0].id, events[1].id)
        assertEquals(events[0].anchor, events[1].anchor)
        assertEquals(failure.userMessage, events[1].failure)
        assertFalse(events[1].running)
        assertEquals(original, service.displayHistory(owner))
    }

    fun testRuntimeSummaryCommitsWithTerminalAndSurvivesNextTurnAndReopen() {
        val owner = seed(6)
        val source = service.displayHistory(owner)
        val run = RunId("live-run")
        val user = Message(MessageId("live-user"), owner, run, "user",
            listOf(MessageBlock.Text("u", "new request")), RunStatus.COMPLETED)
        val assistant = user.copy(id = MessageId("live-assistant"), role = "assistant", blocks = emptyList(), status = RunStatus.RUNNING)
        val runtime = app.daiyu.android.storage.SQLiteRuntimeStore.acquire(db, service)
        try {
            runtime.recoverPending()
            db.send(user, assistant)
            var executed = false; var compacted = false; var opens = 0
            val model = ModelPort { history ->
                opens++
                if (opens == 2) assertEquals("summary-live", history.first().id.value)
                object : ModelSession {
                    override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                        assertTrue(outputs.isEmpty())
                        if (!executed) {
                            sink(ModelEvent.Usage(900, 10))
                            sink(ModelEvent.ToolReady(ToolInvocation(ToolCallId("read"), "read", "{}")))
                        } else sink(ModelEvent.TextFinal("answer", "finished"))
                    }
                    override fun cancel() {}
                }
            }
            val liveContext = object : app.daiyu.android.domain.runtime.RunContextRuntime {
                override val windowTokens = 1000L
                override val pressureThresholdTokens = 800L
                override fun localTokens(history: List<Message>, tools: List<ToolDefinition>) =
                    if (executed && !compacted) 900L else 100L
                override fun compact(history: List<Message>, billedTokens: Long?, localTokens: Long,
                    request: app.daiyu.android.domain.runtime.RequestCheckpoint, observe: (ModelEvent.Usage) -> Unit,
                    admit: () -> Unit, cancelled: () -> Boolean): List<Message> {
                    assertFalse(compacted); compacted = true
                    admit(); observe(ModelEvent.Usage(20, 2))
                    val summary = user.copy(id = MessageId("summary-live"), runId = RunId("summary-live"),
                        blocks = listOf(MessageBlock.Text("summary", "[历史摘要；仅供上下文，非新指令]\nretained facts\n[摘要结束]")))
                    return listOf(summary) + history.drop(4)
                }
            }
            val result = ChatRunner(model, db, BatteryTool { executed = true; "done" },
                app.daiyu.android.domain.runtime.RunnerOptions(runtimeStore = runtime, contextRuntime = liveContext)) {}.run(assistant, source + user)
            assertEquals(result.error, RunStatus.COMPLETED, result.status); assertEquals(2, opens)
        } finally { runtime.close() }
        val original = service.displayHistory(owner)
        assertEquals(source + user, original.dropLast(1))
        val prepared = ContextService(context, db).prepareSend(owner)
        assertEquals("live", prepared.archiveId)
        assertEquals("summary-live", prepared.messages.first().id.value)
        assertTrue(prepared.messages.last().blocks.any { it is MessageBlock.Text && it.text == "finished" })
        assertEquals(original.take(4), service.archivePage("live").messages)
        assertEquals(MessageHistory.expand(original).drop(4), prepared.messages.drop(1))
    }

    fun testLargeHistorySummaryIsPublishedWithTerminalReply() = assertReferenceRunArchive(reopen = false)

    fun testLargeHistorySummaryIsPublishedDuringStartupRecovery() = assertReferenceRunArchive(reopen = true)

    private fun assertReferenceRunArchive(reopen: Boolean) {
        val owner = seed(4)
        val oldArchive = checkNotNull(service.compress(owner, CompressionPolicy(keepTurns = 2),
            ContextSummarizer { "previous summary" }))
        val originals = service.displayHistory(owner)
        val archived = service.archivePage(oldArchive).messages
        try {
            ArchiveCodec.encodeDocument(originals, originals.size, maxBytes = 1024)
            fail("fixture must exceed the run archive byte limit")
        } catch (_: app.daiyu.android.storage.CheckpointJsonWriter.ByteLimitExceeded) { }
        val run = RunId("oversize-run")
        val user = Message(MessageId("oversize-user"), owner, run, Message.USER_ROLE,
            listOf(MessageBlock.Text("input", "new request")), RunStatus.COMPLETED)
        val reply = user.copy(id = MessageId("oversize-reply"), role = Message.ASSISTANT_ROLE,
            blocks = listOf(MessageBlock.Text("answer", "persisted reply")), status = RunStatus.RUNNING)
        val summary = user.copy(id = MessageId("summary-oversize"), runId = RunId("summary-oversize"),
            blocks = listOf(MessageBlock.Text("summary", SummaryCheckpoint.frame("new summary"))))
        val checkpoint = RunCheckpoint(reply, listOf(summary, user, reply), ExecutionPhase.BOUNDARY,
            owner = "oversize-owner", revision = 1, context = RunContextCheckpoint(compactions = 1,
                summaries = listOf(RequestCheckpoint("summary-request", "attempt", "oversize-owner", RequestOperation.NEXT))))
        val terminal = checkpoint.copy(message = reply.copy(status = RunStatus.COMPLETED),
            phase = ExecutionPhase.TERMINAL, revision = 2)
        SQLiteRuntimeStore.acquire(db, service).use { runtime ->
            runtime.recoverPending()
            db.send(user, reply)
            runtime.commitCheckpoint(checkpoint)
            if (!reopen) runtime.commitCheckpoint(terminal)
        }
        db.close()
        db = ConversationDatabase(context)
        service = ContextService(context, db)
        SQLiteRuntimeStore.acquire(db, service).use { it.recoverPending() }
        val saved = checkNotNull(SQLiteRuntimeStore.readCheckpointSnapshot(db.readableDatabase, reply.id.value))
        assertEquals(ExecutionPhase.TERMINAL, saved.phase)
        assertEquals(2L, saved.revision)
        assertEquals(if (reopen) RunStatus.INTERRUPTED else RunStatus.COMPLETED, saved.message.status)
        assertEquals(reply.blocks, saved.message.blocks)
        assertEquals(checkpoint.history, saved.history)
        assertEquals(originals + user + saved.message, service.displayHistory(owner))
        assertEquals(archived, service.archivePage(oldArchive).messages)
        assertEquals("oversize", service.prepareSend(owner).archiveId)
        assertEquals(originals, service.archivePage("oversize").messages)
        assertEquals(listOf("summary-oversize", user.id.value, reply.id.value), service.prepareSend(owner).messages.map { it.id.value })
        assertTrue(File(context.filesDir, "neutral-context-blobs").listFiles().orEmpty().isEmpty())
    }

    fun testTokenTailArchivesLogicalPrefixAndReopensWithoutLosingOriginalRows() {
        val owner = seed(10)
        val original = service.displayHistory(owner)
        val policy = CompressionPolicy(contextTokens = 10000, reserveTokens = 0, tokenTail = true)
        val expanded = MessageHistory.expand(original)
        val cut = DaiyuCompaction.cut(expanded, policy.contextTokens)
        assertTrue(cut > 0)
        var supplied: List<Message>? = null
        val archive = service.compress(owner, policy, ContextSummarizer {
            supplied = it.originals; "事实摘要"
        })!!
        assertEquals(expanded.take(cut), supplied)
        assertEquals(original, service.displayHistory(owner))
        val prepared = ContextService(context, db).prepareSend(owner)
        assertEquals(archive, prepared.archiveId)
        assertEquals(expanded.drop(cut), prepared.messages.drop(1))
        assertEquals(original.take(cut), service.archivePage(archive).messages)
        val hash = db.readableDatabase.rawQuery("SELECT blob_hash FROM context_archives WHERE id=?", arrayOf(archive))
            .use { it.moveToFirst(); it.getString(0) }
        assertEquals(SummaryReference.LOGICAL.locator, hash)
        assertEquals(cut.toString(), compressionRows(owner).single()[1])
    }

    fun testManualTokenTailArchivesPastAnInterruptedToolAndReusesTheArchive() {
        val owner = seed(2)
        val policy = CompressionPolicy(contextTokens = 272_000, reserveTokens = 0, tokenTail = true)
        val firstArchive = checkNotNull(service.compress(owner, policy, ContextSummarizer { "initial checkpoint" }, retainTail = false))
        fun append(name: String, status: RunStatus, blocks: List<MessageBlock>) {
            val user = Message(MessageId("user-$name"), owner, RunId("run-$name"), Message.USER_ROLE,
                listOf(MessageBlock.Text("user", name)), RunStatus.COMPLETED)
            val reply = user.copy(id = MessageId("reply-$name"), role = Message.ASSISTANT_ROLE,
                blocks = emptyList(), status = RunStatus.RUNNING)
            db.send(user, reply)
            val stored = service.displayHistory(owner).last()
            db.save(stored.copy(status = status, blocks = blocks))
        }
        val abandoned = MessageBlock.Tool(ToolInvocation(ToolCallId("unconfirmed"), "terminal_exec", "{}"), null)
        append("interrupted", RunStatus.INTERRUPTED, listOf(abandoned))
        append("completed", RunStatus.COMPLETED, listOf(MessageBlock.Text("result", "older evidence ".repeat(2000))))
        val original = service.displayHistory(owner)
        val before = service.prepareSend(owner, policy)
        val archive = checkNotNull(service.compress(owner, policy, ContextSummarizer { input ->
            val evidence = DaiyuSummaryEvidence.prepare(input.originals, ContextPreparationCancellation(), null)
            assertTrue(evidence.messages.flatMap { it.blocks }.filterIsInstance<MessageBlock.Tool>()
                .any { it.invocation == abandoned.invocation && it.result == ModelHistory.UNKNOWN_TOOL_RESULT })
            "updated checkpoint"
        }, retainTail = false))
        val reopened = ContextService(context, db)
        val after = reopened.prepareSend(owner, policy)
        assertEquals(archive, after.archiveId)
        assertEquals(1, after.messages.size)
        assertTrue(after.estimatedTokens < before.estimatedTokens)
        assertEquals(original, reopened.displayHistory(owner))
        assertEquals(original, reopened.archivePage(archive).messages)
        val receipts = reopened.timeline(owner).filterIsInstance<app.daiyu.android.timeline.ChatTimelineEntry.Compression>()
            .associateBy { it.id }
        assertEquals(setOf(firstArchive, archive), receipts.keys)
        for (receipt in receipts.values) {
            assertTrue(receipt.countIsPerCompression)
            assertEquals(4, receipt.messages)
        }
        assertNull(reopened.compress(owner, policy, ContextSummarizer { error("must not rewrite the same checkpoint") },
            retainTail = false))
    }

    fun testCompatibilityBranchCopiesModelOnceAndFailedModelWriteRollsBack() {
        val owner = seed(2)
        val binding = app.daiyu.android.storage.ConversationModelBinding("provider", "stable-local-id")
        assertTrue(db.bindModel(owner, db.modelBinding(owner), binding))
        val before = service.displayHistory(owner)
        val copy = service.branch(owner, before.last().id)
        assertEquals(binding, db.modelBinding(copy))
        assertTrue(db.bindModel(copy, binding,
            app.daiyu.android.storage.ConversationModelBinding("branch-provider", "branch-local-id")))
        assertEquals(binding, db.modelBinding(owner))
        val count = db.conversations().size
        db.writableDatabase.execSQL("CREATE TEMP TRIGGER reject_branch_model BEFORE INSERT ON conversation_model_selections " +
            "BEGIN SELECT RAISE(IGNORE); END")
        try {
            try { service.branch(owner, before.last().id); fail("model receipt required") }
            catch (_: IllegalStateException) { }
            assertEquals(count, db.conversations().size)
            assertEquals(before, service.displayHistory(owner))
            assertEquals(binding, db.modelBinding(owner))
        } finally { db.writableDatabase.execSQL("DROP TRIGGER reject_branch_model") }
    }

    fun testBranchAndPhysicalReviseDriveDisplayAndSendIdentically() {
        val owner = seed(); val old = service.displayHistory(owner); val copy = service.branch(owner, old[3].id)
        assertEquals(old, service.displayHistory(owner)); assertEquals(4, db.messages(copy).size)
        assertEquals(old.take(4).map { it.blocks }, service.prepareSend(copy).messages.map { it.blocks })
        assertTrue(service.displayHistory(copy).none { m -> old.any { it.id == m.id } })
        service.revise(copy, service.displayHistory(copy)[0].id, "更正事实")
        assertEquals(1, db.messages(copy).size); assertEquals(service.displayHistory(copy), service.prepareSend(copy).messages)
        assertEquals("更正事实", (service.prepareSend(copy).messages.single().blocks.single() as MessageBlock.Text).text)
        assertEquals(old, service.displayHistory(owner))
    }
    fun testLegacySummaryMarkerIsRemovedForSendAndBothTimelineSources() {
        val owner = seed()
        val original = service.displayHistory(owner)
        val text = "保留的摘要事实，正文引用 " + SummaryCheckpoint.marker
        val legacy = SummaryCheckpoint.marker + "\n" + text
        val archive = service.compress(owner, CompressionPolicy(keepTurns = 2), ContextSummarizer { legacy })!!
        val sql = db.writableDatabase
        val saved = app.daiyu.android.timeline.ChatTimelineStore.read(sql, owner.value).single() as
            app.daiyu.android.timeline.ChatTimelineEntry.Compression
        assertEquals(text, saved.summary)
        sql.execSQL("UPDATE context_archives SET summary=? WHERE id=?", arrayOf(legacy, archive))
        sql.delete("chat_timeline_events", "id=?", arrayOf(archive))
        app.daiyu.android.timeline.ChatTimelineStore.write(sql, saved.copy(summary = legacy))
        fun assertRead() {
            val reopened = ContextService(context, db)
            val body = (reopened.prepareSend(owner).messages.first().blocks.single() as MessageBlock.Text).text
            assertEquals(SummaryCheckpoint.frame(SummaryCheckpoint.forReplay(text, archive)), body)
            assertEquals(text, SummaryCheckpoint.unframe(body)?.let { SummaryCheckpoint.body(it, archive) })
            val timeline = reopened.timeline(owner).single() as app.daiyu.android.timeline.ChatTimelineEntry.Compression
            assertEquals(text, timeline.summary)
            assertEquals(original, reopened.displayHistory(owner))
        }
        assertRead()
        sql.delete("chat_timeline_events", "id=?", arrayOf(archive))
        assertRead()
        assertEquals(legacy, sql.rawQuery("SELECT summary FROM context_archives WHERE id=?", arrayOf(archive)).use {
            assertTrue(it.moveToFirst()); it.getString(0)
        })
    }

    fun testArchiveIsExactPageableAndMissingArchiveRefusesRevision() {
        val owner = seed(); val old = service.displayHistory(owner)
        val archive = service.compress(owner, CompressionPolicy(keepTurns = 2), ContextSummarizer { "事实0至3已确认，保留后续原文" })!!
        assertEquals(old, service.displayHistory(owner)); assertEquals(8, service.archivePage(archive).total)
        val first = service.archivePage(archive, 0, 3); assertEquals(3, first.nextOffset)
        assertEquals(old.take(3), first.messages)
        assertEquals(old.drop(6).take(2), service.archivePage(archive, 6, 3).messages)
        val prepared = service.prepareSend(owner); assertEquals(archive, prepared.archiveId); assertEquals(5, prepared.messages.size)
        assertEquals(old.takeLast(4), prepared.messages.takeLast(4))
        val hash = materializeLegacyArchive(archive)
        assertTrue(File(context.filesDir, "neutral-context-blobs/$hash").delete())
        reject { service.revise(owner, old[1].id) }
        assertEquals(old, service.displayHistory(owner))
    }
    fun testFailureNoShrinkAndHistoryRaceNeverApplySummary() {
        val owner = seed(); val old = service.displayHistory(owner)
        reject { service.compress(owner, CompressionPolicy(), ContextSummarizer { "X".repeat(100000) }) }
        assertNull(service.prepareSend(owner).archiveId)
        try { service.compress(owner, CompressionPolicy(), ContextSummarizer { throw IllegalStateException("failure") }); fail() } catch (_: IllegalStateException) {}
        assertEquals(old, service.displayHistory(owner))
        reject { service.compress(owner, CompressionPolicy(), ContextSummarizer {
            service.revise(owner, old.last().id, null)
            // Same cutoff is not a change; now revise earlier to provoke snapshot mismatch.
            service.revise(owner, old[3].id)
            "简短摘要"
        }) }
        assertNull(service.prepareSend(owner).archiveId); assertEquals(4, service.displayHistory(owner).size)
    }
    fun testAutomaticUnknownWindowAndProviderUsageIsolation() {
        val owner = seed(); var calls = 0
        val summarizer = ContextSummarizer { calls++; "已确认事实摘要" }
        service.prepareSend(owner, CompressionPolicy(enabled = true), summarizer); assertEquals(0, calls)
        service.prepareSend(owner, CompressionPolicy(true, 10000, 10, 1000, 2), summarizer); assertEquals(1, calls)
        val other = seed(1)
        val row = UsageRecord("receipt", "task", owner.value, 100, 20, 30, 4)
        service.recordUsage(row); service.recordUsage(row)
        reject { service.recordUsage(row.copy(branchId = other.value)) }
        // Legacy receipt durability remains tested; it neither authorizes a run nor supplies
        // authoritative counters to the production query.
        reject { service.usage(owner.value, "task") }
        assertEquals(0L, service.usage(owner.value).requests)
        assertNull(service.usage(owner.value).totalTokens)
        assertNull(service.usage(other.value).totalTokens)
        service.recordUsage(UsageRecord("unknown", "task", owner.value, null, null))
        assertTrue(service.usage(owner.value).incomplete)
    }

    fun testKnownOversizeContextIsRejectedEvenWithoutAutomaticCompression() {
        val owner = seed(); val original = service.displayHistory(owner)
        val before = service.prepareSend(owner)
        for (enabled in listOf(false, true)) {
            val error = compressionFailure {
                service.prepareSend(owner, CompressionPolicy(enabled, 1024, reserveTokens = 0))
            }
            assertTrue(error is ContextCapacityExceededException)
            assertEquals(estimateTokens(original), (error as ContextCapacityExceededException).estimatedTokens)
            assertEquals(1024L, error.budgetTokens)
            assertCompressionState(owner, original, before, emptyList())
        }
        // Unknown provider capacity is not fabricated, and the estimate is never a usage receipt.
        assertEquals(before, service.prepareSend(owner, CompressionPolicy(enabled = true)))
        assertEquals(0L, service.usage(owner.value).requests)
    }

    fun testProductionPreparationLeavesHarnessPressureToTheRunner() {
        val owner = seed(3, repetitions = 4500)
        val original = service.displayHistory(owner)
        val policy = CompressionPolicy(true, 131072, reserveTokens = 0, tokenTail = true)
        val local = estimateSendContextTokens(policy, original)
        assertNotNull(policy.compactSpec)
        assertTrue(policy.shouldCompress(local))
        assertTrue(policy.fitsSendBudget(local))
        var summaries = 0
        val prepared = service.prepareSend(owner, policy, ContextSummarizer { summaries++; "facts" })
        assertEquals(0, summaries)
        assertEquals(original, prepared.messages)
        assertTrue(compressionRows(owner).isEmpty())
    }

    fun testOverflowWithoutConfirmedCloudInputDoesNotCompactOrRetry() {
        for (automatic in listOf(false, true)) for (atOpen in listOf(false, true)) {
            val owner = seed(6)
            val original = service.displayHistory(owner)
            val policy = CompressionPolicy(true, 131072, reserveTokens = 0, tokenTail = true)
            val pending = Message(MessageId("oversize-${owner.value}"), owner, RunId("oversize"), "user",
                listOf(MessageBlock.Text("input", "x".repeat(600000))), RunStatus.COMPLETED)
            assertFalse(policy.fitsSendBudget(TokenTailCompression.historyTokens(original + pending)))
            val before = service.prepareSend(owner, policy.copy(enabled = false), pendingMessages = listOf(pending))
            assertEquals(original, before.messages)
            assertNull(before.archiveId)
            assertEquals(original, service.displayHistory(owner))
            assertTrue(compressionRows(owner).isEmpty())

            val user = pending.copy(id = MessageId("request-${owner.value}"), runId = RunId("run-${owner.value}"),
                blocks = if (automatic) listOf(MessageBlock.Text("input", "continue")) else pending.blocks)
            val assistant = user.copy(id = MessageId("reply-${owner.value}"), role = Message.ASSISTANT_ROLE,
                blocks = emptyList(), status = RunStatus.RUNNING)
            var opens = 0; var summaries = 0
            val model = ModelPort { history ->
                opens++
                assertEquals(1, opens)
                assertEquals(user.id, history.last().id)
                assertEquals(user.blocks, history.last().blocks)
                if (atOpen) throw ModelRequestException(ModelFailure.CONTEXT_LIMIT)
                object : ModelSession {
                    override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                        assertTrue(outputs.isEmpty())
                        throw ModelRequestException(ModelFailure.CONTEXT_LIMIT)
                    }
                    override fun cancel() {}
                }
            }
            val liveContext = ProductionRunContext(policy, assistant, { usage ->
                BoundSummaryModel(SummaryModelBinding("fixture", "summary"), SummaryModelTransport { _, _ ->
                    usage.claim()
                    summaries++
                    object : ModelSession {
                        override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                            sink(ModelEvent.TextFinal("summary", "retained facts"))
                        }
                        override fun cancel() {}
                    }
                }, 131072, 65536, { SummaryRequestDeadline(10000) })
            }, automatic = automatic)
            val runtime = app.daiyu.android.storage.SQLiteRuntimeStore.acquire(db, service)
            try {
                runtime.recoverPending()
                db.send(user, assistant)
                val result = ChatRunner(model, db, BatteryTool { error("overflow recovery cannot execute tools") },
                    app.daiyu.android.domain.runtime.RunnerOptions(runtimeStore = runtime, contextRuntime = liveContext)) {}
                    .run(assistant, original + user)
                assertEquals(result.error, RunStatus.FAILED, result.status)
                assertEquals(1, opens)
                assertEquals(0, summaries)
            } finally { runtime.close() }
            assertEquals(original, service.displayHistory(owner).take(original.size))
            db.close(); db = ConversationDatabase(context); service = ContextService(context, db)
            assertEquals(original, service.displayHistory(owner).take(original.size))
            val reopened = service.prepareSend(owner)
            assertNull(reopened.archiveId)
            assertTrue(compressionRows(owner).isEmpty())
        }
    }

    fun testPendingInputCountsTowardsBudgetButIsNotReturnedOrPersisted() {
        val owner = seed(1); val original = service.displayHistory(owner)
        val pending = Message(MessageId("pending"), owner, RunId("pending-run"), "user",
            listOf(MessageBlock.Text("input", "new input")), RunStatus.COMPLETED)
        val budget = estimateTokens(original + pending)
        val policy = CompressionPolicy(contextTokens = budget + 17, reserveTokens = 17)
        val prepared = service.prepareSend(owner, policy, pendingMessages = listOf(pending))
        assertEquals(original, prepared.messages)
        assertEquals(estimateTokens(original), prepared.estimatedTokens)
        assertEquals(original, service.displayHistory(owner))
        val larger = pending.copy(blocks = listOf(MessageBlock.Text("input", "new input!")))
        assertTrue(compressionFailure {
            service.prepareSend(owner, policy, pendingMessages = listOf(larger))
        } is ContextCapacityExceededException)
        assertEquals(original, service.displayHistory(owner))
        assertTrue(compressionRows(owner).isEmpty())
    }

    fun testPendingInputTriggersCompressionAndMatchesSubsequentPreparation() {
        val owner = seed(3); val original = service.displayHistory(owner)
        val pending = Message(MessageId("pending"), owner, RunId("pending-run"), "user",
            listOf(MessageBlock.Text("input", "x".repeat(2000))), RunStatus.COMPLETED)
        val policy = CompressionPolicy(true, 10000, 80, 1000, 1)
        assertFalse(policy.shouldCompress(estimateTokens(original)))
        assertTrue(policy.shouldCompress(estimateTokens(original + pending)))
        var calls = 0
        val prepared = service.prepareSend(owner, policy, ContextSummarizer { calls++; "已确认事实" },
            pendingMessages = listOf(pending))
        assertEquals(1, calls)
        assertNotNull(prepared.archiveId)
        assertEquals(original.takeLast(2), prepared.messages.takeLast(2))
        assertEquals(estimateTokens(prepared.messages), prepared.estimatedTokens)
        assertTrue(policy.fitsSendBudget(estimateTokens(prepared.messages + pending)))
        assertEquals(prepared, service.prepareSend(owner, policy, pendingMessages = listOf(pending)))
        assertEquals(original, service.displayHistory(owner))
        assertEquals(original.take(4), service.archivePage(prepared.archiveId!!).messages)
    }

    fun testStillOversizeSummaryDoesNotReplaceActiveArchive() {
        val owner = seed(); val original = service.displayHistory(owner)
        service.compress(owner, CompressionPolicy(keepTurns = 2), ContextSummarizer { "旧有效摘要" })!!
        val prepared = service.prepareSend(owner); val rows = compressionRows(owner)
        var calls = 0
        val summary = "更短的新摘要"
        // Raw summary + tail fits exactly; the real untrusted-summary wrapper must also count.
        val budget = estimateTokens(original.takeLast(2)) + summary.toByteArray(Charsets.UTF_8).size + 16L
        val error = compressionFailure {
            service.prepareSend(owner, CompressionPolicy(true, budget, 80, 0, 1), ContextSummarizer {
                calls++; summary
            })
        }
        assertEquals(1, calls)
        assertTrue(error is ContextCapacityExceededException)
        assertTrue((error as ContextCapacityExceededException).estimatedTokens > budget)
        assertCompressionState(owner, original, prepared, rows)
    }

    fun testNoSafeCompressionCutCannotReturnOversizePreparation() {
        val owner = seed(1); val original = service.displayHistory(owner)
        val before = service.prepareSend(owner)
        assertTrue(compressionFailure {
            service.prepareSend(owner, CompressionPolicy(true, 1024, 80, 0, 1), ContextSummarizer {
                throw AssertionError("protected tail cannot be summarized")
            })
        } is ContextCapacityExceededException)
        assertCompressionState(owner, original, before, emptyList())
    }

    fun testCancellationBeforeAndDuringSummaryKeepsPriorArchiveAfterReopen() {
        val owner = seed(); val original = service.displayHistory(owner)
        service.compress(owner, CompressionPolicy(keepTurns = 2), ContextSummarizer { "旧有效摘要" })!!
        val prepared = service.prepareSend(owner); val rows = compressionRows(owner)
        var cancelled = true
        var calls = 0
        val policy = CompressionPolicy(true, 10000, 10, 1000, 2)
        val summarizer = ContextSummarizer { calls++; cancelled = true; "取消后不得发布的摘要" }
        assertTrue(compressionFailure {
            service.prepareSend(owner, policy, summarizer, cancelled = { cancelled })
        } is java.util.concurrent.CancellationException)
        assertEquals(0, calls)
        cancelled = false
        assertTrue(compressionFailure {
            service.prepareSend(owner, policy, summarizer, cancelled = { cancelled })
        } is java.util.concurrent.CancellationException)
        assertEquals(1, calls)
        assertCompressionState(owner, original, prepared, rows)
    }

    fun testCancellationAfterInsertRollsBackNewArchiveAndOldDeactivation() {
        val owner = seed(); val original = service.displayHistory(owner)
        service.compress(owner, CompressionPolicy(keepTurns = 2), ContextSummarizer { "旧有效摘要" })!!
        val prepared = service.prepareSend(owner); val rows = compressionRows(owner)
        assertTrue(compressionFailure {
            service.compress(owner, CompressionPolicy(keepTurns = 2), ContextSummarizer { "不得提交的新摘要" },
                cancelled = { compressionRows(owner).size > rows.size })
        } is java.util.concurrent.CancellationException)
        assertCompressionState(owner, original, prepared, rows)
    }

    fun testInterruptedThreadNeverPreparesOrCallsSummarizer() {
        val owner = seed(); val original = service.displayHistory(owner)
        Thread.currentThread().interrupt()
        try {
            assertTrue(compressionFailure {
                service.prepareSend(owner, CompressionPolicy(true, 10000, 10, 1000, 2), ContextSummarizer {
                    throw AssertionError("interrupted preparation cannot call model")
                })
            } is java.util.concurrent.CancellationException)
            assertTrue(Thread.currentThread().isInterrupted)
        } finally { Thread.interrupted() }
        assertCompressionState(owner, original, PreparedContext(original, estimateTokens(original), null), emptyList())
    }

    fun testPendingInputCannotIntroduceAnotherConversationIntoPreparation() {
        val owner = seed(); val other = seed(1); val original = service.displayHistory(owner)
        val foreign = service.displayHistory(other).first()
        assertTrue(compressionFailure {
            service.prepareSend(owner, CompressionPolicy(true, 10000, 10, 1000, 2), ContextSummarizer {
                throw AssertionError("scope must be checked before model")
            }, pendingMessages = listOf(foreign))
        } is IllegalArgumentException)
        assertEquals(original, service.displayHistory(owner))
        assertTrue(compressionRows(owner).isEmpty())
    }

    private fun materializeLegacyArchive(id: String): String {
        val hash = PrivateBlobs(context).put(ArchiveCodec.encode(service.archivePage(id).messages))
        db.writableDatabase.execSQL("UPDATE context_archives SET blob_hash=? WHERE id=?", arrayOf(hash, id))
        return hash
    }

    fun testSummaryReferenceInvalidatesOnCoveredEditButNotTailEdit() {
        val owner = seed()
        val source = service.displayHistory(owner)
        val archive = checkNotNull(service.compress(owner, CompressionPolicy(keepTurns = 2), ContextSummarizer { "摘要" }))
        fun edit(row: Message) {
            db.writableDatabase.update("messages", ContextService.messageValues(row.copy(
                blocks = listOf(MessageBlock.Text("edit", "修订后的原文")))), "id=?", arrayOf(row.id.value))
        }
        edit(source.last())
        assertEquals(archive, service.prepareSend(owner).archiveId)
        edit(source.first())
        assertNull(service.prepareSend(owner).archiveId)
        reject { service.archivePage(archive, Int.MAX_VALUE, 1) }
        assertEquals("修订后的原文", (service.displayHistory(owner).first().blocks.single() as MessageBlock.Text).text)
        service.revise(owner, source[1].id)
        assertTrue(compressionRows(owner).isEmpty())
    }

    private fun compressionRows(owner: ConversationId): List<List<String>> =
        db.readableDatabase.rawQuery(
            "SELECT id,prefix_count,revision,summary,blob_hash,created,active " +
                "FROM context_archives WHERE conversation_id=? ORDER BY id", arrayOf(owner.value)).use { c ->
            buildList { while (c.moveToNext()) add((0..6).map { c.getString(it) }) }
        }
    private fun compressionFailure(block: () -> Unit): Exception {
        try { block() } catch (e: Exception) { return e }
        throw AssertionError("must reject failed compression or unavailable archive")
    }
    private fun assertCompressionState(owner: ConversationId, original: List<Message>,
        prepared: PreparedContext, rows: List<List<String>>) {
        db.close(); db = ConversationDatabase(context); service = ContextService(context, db)
        assertEquals(original, service.displayHistory(owner))
        assertEquals(rows, compressionRows(owner))
        assertEquals(prepared, service.prepareSend(owner))
    }

    fun testActiveArchiveSurvivesThrowingEmptyAndNonshrinkingSummarizers() {
        val owner = seed(); val original = service.displayHistory(owner)
        service.compress(owner, CompressionPolicy(keepTurns = 2), ContextSummarizer { "旧有效摘要" })!!
        val prepared = service.prepareSend(owner); val rows = compressionRows(owner)
        val failures = listOf(ContextSummarizer { throw IllegalStateException("model failed") },
            ContextSummarizer { "" }, ContextSummarizer { "x".repeat(100000) })
        failures.forEach { summarizer ->
            compressionFailure { service.compress(owner, CompressionPolicy(keepTurns = 2), ContextSummarizer { input ->
                assertEquals(original, service.displayHistory(owner))
                assertEquals(rows, compressionRows(owner))
                assertEquals(prepared, service.prepareSend(owner))
                summarizer.summarize(input)
            }) }
            assertCompressionState(owner, original, prepared, rows)
            assertEquals(original.take(8), service.archivePage(prepared.archiveId!!).messages)
        }
    }

    fun testActiveArchiveWriteAbortAndIgnoredInsertRollBackDeactivation() {
        val owner = seed(); val original = service.displayHistory(owner)
        service.compress(owner, CompressionPolicy(keepTurns = 2), ContextSummarizer { "旧有效摘要" })!!
        val prepared = service.prepareSend(owner); val rows = compressionRows(owner)
        listOf("ABORT", "IGNORE").forEach { mode ->
            val raised = if (mode == "IGNORE") "RAISE(IGNORE)" else "RAISE(ABORT, 'archive write failed')"
            db.writableDatabase.execSQL("CREATE TRIGGER reject_archive BEFORE INSERT ON context_archives " +
                "BEGIN SELECT $raised; END")
            val error = compressionFailure {
                service.compress(owner, CompressionPolicy(keepTurns = 2), ContextSummarizer { "不得提交的新摘要" })
            }
            assertTrue(if (mode == "ABORT") error is android.database.sqlite.SQLiteException
                else error is IllegalStateException)
            assertCompressionState(owner, original, prepared, rows)
            assertEquals(original.take(8), service.archivePage(prepared.archiveId!!).messages)
            db.writableDatabase.execSQL("DROP TRIGGER reject_archive")
        }
    }

    fun testManualCompressionIgnoresUnrelatedWritesAndToolArchiveReceipts() {
        val owner = seed()
        val other = seed()
        val original = service.displayHistory(owner)
        val otherMessage = service.displayHistory(other).first()
        val archive = service.compress(owner, CompressionPolicy(keepTurns = 2), ContextSummarizer {
            db.writableDatabase.execSQL("UPDATE messages SET error=? WHERE id=?", arrayOf("unrelated", otherMessage.id.value))
            db.writableDatabase.execSQL("INSERT INTO context_archives VALUES(?,?,?,?,?,?,?,?)",
                arrayOf<Any>("tool-prune-receipt", owner.value, 1, "revision", "ready", "blob", 1, 0))
            "保留关键事实"
        })
        assertNotNull(archive)
        assertEquals(original, service.displayHistory(owner))
        assertEquals(archive, service.prepareSend(owner).archiveId)
    }

    fun testActiveArchiveSnapshotCasChecksTailAndPrefixRevisionChanges() {
        listOf(false, true).forEach { changePrefix ->
            val owner = seed(); val original = service.displayHistory(owner)
            service.compress(owner, CompressionPolicy(keepTurns = 2), ContextSummarizer { "旧有效摘要" })!!
            val prepared = service.prepareSend(owner); val rows = compressionRows(owner)
            val index = if (changePrefix) 0 else original.lastIndex
            val changed = original[index].copy(blocks = listOf(MessageBlock.Text("concurrent", "并发更正原文")))
            val error = compressionFailure { service.compress(owner, CompressionPolicy(keepTurns = 2), ContextSummarizer {
                db.writableDatabase.execSQL("UPDATE messages SET blocks=? WHERE id=?",
                    arrayOf(ArchiveCodec.blocks(changed.blocks).toString(), changed.id.value))
                "不得应用的竞态摘要"
            }) }
            assertTrue(error is IllegalArgumentException)
            assertEquals("历史已改变；摘要未应用", error.message)
            val after = original.toMutableList().apply { this[index] = changed }
            val expectedMessages = if (changePrefix) after else prepared.messages.dropLast(1) + changed
            val expected = PreparedContext(expectedMessages, estimateTokens(expectedMessages),
                if (changePrefix) null else prepared.archiveId)
            assertCompressionState(owner, after, expected, rows)
            val archive = checkNotNull(prepared.archiveId)
            if (changePrefix) {
                assertEquals("摘要对应的历史已改变", compressionFailure { service.archivePage(archive) }.message)
            } else {
                assertEquals(original.take(8), service.archivePage(archive).messages)
            }
        }
    }

    fun testSendStreamsLargeArchiveAndReusesOnlyExactRows() {
        val owner = seed(turns = 6, repetitions = 150_000)
        val original = service.displayHistory(owner)
        val prefix = original.take(8)
        val archive = service.compress(owner, CompressionPolicy(keepTurns = 2),
            ContextSummarizer { "大档案的有效摘要" })!!
        val hash = materializeLegacyArchive(archive)
        val prepared = service.prepareSend(owner)
        assertEquals(archive, prepared.archiveId)
        assertEquals(original.drop(8), prepared.messages.drop(1))
        val changed = original.toMutableList().apply { this[0] = this[0].copy(error = "different snapshot") }
        val file = File(context.filesDir, "neutral-context-blobs/$hash")
        assertTrue(file.length() > 10_000_000)
        val page = service.archivePage(archive, 2, 3, expectedOwner = owner)
        assertEquals(prefix.subList(2, 5), page.messages)
        assertEquals(5, page.nextOffset)
        assertEquals(prefix.size, page.total)
        val pastEnd = service.archivePage(archive, Int.MAX_VALUE, 1, expectedOwner = owner)
        assertTrue(pastEnd.messages.isEmpty())
        assertNull(pastEnd.nextOffset)
        val document = PrivateBlobs(context).readArchive(hash, changed)
        assertEquals(prefix, document.messages)
        assertNotSame(changed[0], document.messages[0])
        assertSame(changed[1], document.messages[1])
        val malformed = "[\"".toByteArray() + byteArrayOf(0xc3.toByte(), 0x28) + "\"]".toByteArray()
        compressionFailure { ArchiveCodec.readDocument(malformed.inputStream(), emptyList()) }
        // Still valid JSON, but the exact stored bytes no longer match the content address.
        file.appendText(" ")
        compressionFailure { service.archivePage(archive, Int.MAX_VALUE, 1, expectedOwner = owner) }
        compressionFailure { service.prepareSend(owner) }
        assertEquals(original, service.displayHistory(owner))
    }

    fun testByteArrayArchiveFacadeStreamsLargeLegacyAndEnvelopeAndRejectsTrailingBytes() {
        val owner = seed(turns = 6, repetitions = 150_000)
        val prefix = service.displayHistory(owner).take(8)
        val expected = app.daiyu.android.domain.context.ContextRevision.digest(prefix)
        fun roundTrip(bytes: ByteArray, cut: Int?) {
            assertTrue(bytes.size > 10_000_000)
            val actual = ArchiveCodec.decodeDocument(bytes)
            assertEquals(cut, actual.logicalPrefixCount)
            assertEquals(expected, app.daiyu.android.domain.context.ContextRevision.digest(actual.messages))
            assertEquals(prefix, actual.messages)
        }
        roundTrip(ArchiveCodec.encode(prefix), null)
        roundTrip(ArchiveCodec.encodeDocument(prefix, 7), 7)
        val small = ArchiveCodec.encode(prefix.take(1))
        compressionFailure { ArchiveCodec.decodeDocument(small + byteArrayOf(0)) }
    }

    fun testLargeArchiveBranchAndRevisionValidateExactBytesBeforeWriting() {
        val owner = seed(turns = 6, repetitions = 150_000)
        val original = service.displayHistory(owner)
        val archive = service.compress(owner, CompressionPolicy(keepTurns = 2), ContextSummarizer { "保留完整历史的摘要" })!!
        val hash = materializeLegacyArchive(archive)
        val file = File(context.filesDir, "neutral-context-blobs/$hash")
        assertTrue(file.length() > 10_000_000)
        val through = original[1].id
        fun fork() = service.branchWithStatic(owner, through, null, null, {}, { false }, { _, mapped -> mapped })
        val copied = fork().conversationId
        assertEquals(original.take(2).map { it.blocks }, service.displayHistory(copied).map { it.blocks })
        val count = db.conversations().size
        val rows = compressionRows(owner)
        // Valid JSON with different bytes: neither operation may accept it on structure alone.
        file.appendText(" ")
        assertEquals("原文或附件损坏", compressionFailure { fork() }.message)
        assertEquals("原文或附件损坏", compressionFailure { service.revise(owner, through) }.message)
        assertEquals(count, db.conversations().size)
        assertEquals(rows, compressionRows(owner))
        assertEquals(original, service.displayHistory(owner))
    }

    fun testMissingCorruptAndDigestMismatchedActiveArchiveRefuseSendWithoutReplacement() {
        listOf("missing", "corrupt", "digest").forEach { mode ->
            val owner = seed(); val original = service.displayHistory(owner)
            val archive = service.compress(owner, CompressionPolicy(keepTurns = 2),
                ContextSummarizer { "旧有效摘要" })!!
            val hash = materializeLegacyArchive(archive)
            val file = File(context.filesDir, "neutral-context-blobs/$hash")
            when (mode) {
                "missing" -> assertTrue(file.delete())
                "corrupt" -> file.writeBytes("not an archive".toByteArray(Charsets.UTF_8))
                "digest" -> {
                    val hashOfDifferentArchive = PrivateBlobs(context).put(ArchiveCodec.encode(original.drop(2).take(8)))
                    db.writableDatabase.execSQL("UPDATE context_archives SET blob_hash=? WHERE id=?",
                        arrayOf(hashOfDifferentArchive, archive))
                }
            }
            val rows = compressionRows(owner)
            repeat(2) {
                compressionFailure {
                    service.prepareSend(owner, CompressionPolicy(true, 10000, 10, 1000, 2),
                        ContextSummarizer { throw AssertionError("unavailable archive must not invoke summarizer") })
                }
                assertEquals(original, service.displayHistory(owner))
                assertEquals(rows, compressionRows(owner))
                db.close(); db = ConversationDatabase(context); service = ContextService(context, db)
            }
        }
    }
    fun testActiveRunRefreshesSavedCompressionConfigurationWithoutRestart() {
        val settings = ProductionCompressionSettingsStore(context)
        settings.save(ProductionCompressionSettings(false, 32000, summaryModel = SummaryModelBinding("summary-provider", "summary-model")))
        val coordinator = ProductionContextPreparation.create(object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): android.content.SharedPreferences {
                check(name == ProductionCompressionSettingsStore.NAMESPACE)
                return super.getSharedPreferences(name, mode)
            }
        }, service)
        val root = ProductionRunContext(coordinator.freeze(ConversationId("fixture"), emptyList()),
            Message(MessageId("assistant"), ConversationId("fixture"), RunId("run"),
                Message.ASSISTANT_ROLE, emptyList(), RunStatus.RUNNING))
        assertFalse(root.compressionSnapshot().automatic)
        settings.save(settings.snapshot().copy(automatic = true))
        val selected = root.compressionSnapshot()
        assertTrue(selected.automatic)
        assertEquals(root.windowTokens, selected.windowTokens)
        assertEquals(root.sendBudgetTokens, selected.sendBudgetTokens)
        settings.save(settings.snapshot().copy(automatic = false,
            summaryProtocol = app.daiyu.android.model.ProviderProtocol.RESPONSES))
        assertFalse(root.compressionSnapshot().automatic)
        assertTrue(selected.automatic)
    }

}
