package app.daiyu.android

import app.daiyu.android.domain.*
import app.daiyu.android.domain.runtime.*
import app.daiyu.android.domain.tools.*
import app.daiyu.android.storage.*
import app.daiyu.android.ui.RetainedToolOutcomes
import app.daiyu.android.ui.screens.chat.conversation.*

/** The flag has already crossed Dispatcher -> Runner -> durable ToolDisposition; do not parse JSON. */
@Suppress("DEPRECATION")
class RetainedToolOutcomesTest : android.test.AndroidTestCase() {
    private lateinit var scoped: android.content.Context
    private lateinit var database: ConversationDatabase
    override fun setUp() {
        super.setUp(); scoped = testContext(context, "tool-outcome-projection-${java.util.UUID.randomUUID()}-")
        database = ConversationDatabase(scoped)
    }
    override fun tearDown() {
        try { database.close(); scoped.deleteDatabase("conversations.db") } finally { super.tearDown() }
    }
    private fun run(receipts: List<DispatchOutcome>, key: String): Message {
        val conversation = database.create("default")
        val user = Message(MessageId("user-$key"), conversation.id, RunId(key), Message.USER_ROLE,
            listOf(MessageBlock.Text("user", "read")), RunStatus.COMPLETED)
        val assistant = user.copy(id = MessageId("assistant-$key"), role = Message.ASSISTANT_ROLE,
            status = RunStatus.RUNNING, blocks = emptyList())
        val calls = receipts.indices.map { ToolInvocation(ToolCallId("call-$it"), "read", "{}") }
        var round = 0
        SQLiteRuntimeStore.acquire(database).use { runtime ->
            runtime.recoverPending()
            database.send(user, assistant)
            val runner = ChatRunner(ModelPort { object : ModelSession {
                override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                    if (round++ == 0) calls.forEach { sink(ModelEvent.ToolReady(it)) }
                    else sink(ModelEvent.TextFinal("answer", "done"))
                }
                override fun cancel() {}
            } }, database, BatteryTool { error("not a legacy call") }, RunnerOptions(
                runtimeStore = runtime, receiptBatchExecutor = ReceiptBatchToolExecutor { _, batch, _ ->
                    batch.mapIndexed { index, call -> ToolDispatchResult(call.id, receipts[index]) }
                })) {}
            return runner.run(assistant, listOf(user))
        }
    }
    private fun project(message: Message) = ChatTurnMapper.map(listOf(message),
        toolState = RetainedToolOutcomes.stateReader(database, listOf(message))).single() as ChatTurnUi.Assistant

    fun testStructuredConfirmedErrorUsesDurableFlagNotModelJsonAndSurvivesReopen() {
        val json = "{\"ok\":false,\"error\":\"permission_denied\"}"
        val done = run(listOf(DispatchOutcome.Confirmed(json, true), DispatchOutcome.Confirmed(json, false)), "confirmed")
        assertEquals(RunStatus.COMPLETED, done.status)
        database.close(); database = ConversationDatabase(scoped)
        val stored = database.messages(done.conversationId).last().second
        val ui = project(stored)
        assertEquals(listOf(WorkStepState.FAILED, WorkStepState.OK), ui.workProcess!!.segments.flatMap { it.steps }.map { it.state })
        assertEquals("已完成", ui.workProcess.summary)
        val tool = stored.blocks.filterIsInstance<MessageBlock.Tool>().first()
        val reader = RetainedToolOutcomes.reader(database, listOf(stored))
        assertEquals(true, reader(stored, tool))
        assertNull(reader(stored.copy(role = Message.USER_ROLE), tool))
        assertNull(reader(stored.copy(conversationId = ConversationId("other-chat")), tool))
        assertNull(reader(stored, tool.copy(invocation = tool.invocation.copy(id = ToolCallId("other-call")))))
        assertNull(reader(stored, tool.copy(invocation = tool.invocation.copy(name = "other-tool"))))
        assertNull(reader(stored.copy(runId = RunId("other-run")), tool))
        assertNull(reader(stored, tool.copy(invocation = tool.invocation.copy(arguments = "{\"changed\":true}"))))
        assertNull(reader(stored, tool.copy(result = "changed result")))
        // A model/historical JSON string without matching trusted metadata stays unknown.
        val historicalId = MessageId("untrusted-history")
        val historical = stored.copy(id = historicalId,
            historySegments = stored.historySegments.map { segment ->
                if (segment.role == Message.ASSISTANT_ROLE) segment.copy(messageId = historicalId) else segment
            })
        assertEquals(WorkStepState.UNKNOWN, project(historical).workProcess!!.segments.first().steps.first().state)
    }

    fun testDisplayRowsReadDurableReceiptsWithoutAuthorityOrCrossOwnerReuse() {
        val done = run(listOf(DispatchOutcome.Confirmed("ok", false), DispatchOutcome.Confirmed("bad", true),
            DispatchOutcome.NotExecuted("cancelled_before_dispatch")), "display-row")
        val window = database.displayMessages(done.conversationId)
        val sources = RetainedToolOutcomes.sources(emptyList(), window)
        val key = RetainedToolOutcomes.ReadKey(done.conversationId, 3, 4, sources, null)
        val snapshot = RetainedToolOutcomes.Snapshot.read(database, emptyList(), window)
        val reader = snapshot.displayRowReader(key, key)
        val turn = ChatTurnMapper.mapDisplay(window, toolReceipt = reader).filterIsInstance<ChatTurnUi.Assistant>().single()
        assertEquals(listOf(WorkStepState.OK, WorkStepState.FAILED, WorkStepState.NOT_EXECUTED),
            turn.workProcess!!.segments.flatMap { it.steps }.map { it.state })
        val source = sources.single()
        val owner = WorkStepOwnerUi(source.conversation, source.run, source.message)
        val first = source.tools.first()
        assertEquals(WorkStepState.OK, reader(owner, first)?.state)
        assertNull(reader(owner.copy(conversationId = "other"), first))
        assertNull(reader(owner.copy(runId = "other"), first))
        assertNull(reader(owner.copy(messageId = "other"), first))
        assertNull(reader(owner, first.copy(result = "changed")))
        assertEquals(WorkStepState.OK, snapshot.displayRowReader(key, key.copy(generation = 5))(owner, first)?.state)
        val afterSend = key.copy(generation = 5, data = 4, execution =
            app.daiyu.android.domain.runtime.ExecutionState(app.daiyu.android.domain.runtime.ExecutionPhase.STREAMING))
        assertEquals(listOf(WorkStepState.OK, WorkStepState.FAILED, WorkStepState.NOT_EXECUTED),
            source.tools.map { snapshot.displayRowReader(key, afterSend)(owner, it)?.state })
        val loadedMessages = database.messages(done.conversationId).map { it.second }
        val fullKey = key.copy(sources = RetainedToolOutcomes.sources(loadedMessages))
        val full = RetainedToolOutcomes.Snapshot.read(database, loadedMessages)
        val afterFullSend = fullKey.copy(generation = 5, data = 4)
        val original = loadedMessages.last()
        assertEquals(listOf(WorkStepState.OK, WorkStepState.FAILED, WorkStepState.NOT_EXECUTED),
            fullKey.sources.single().tools.map {
                full.displayReader(fullKey, afterFullSend)(original, it)?.state })
        assertEquals(WorkStepState.OK, snapshot.displayRowReader(key, key.copy(data = 5))(owner, first)?.state)
        assertNull(snapshot.displayRowReader(key, key.copy(data = 2))(owner, first))
        assertNull(snapshot.displayRowReader(key, key.copy(conversation = ConversationId("other")))(owner, first))
        val changedSource = source.copy(tools = source.tools.mapIndexed { index, block ->
            if (index == 0) block.copy(result = "changed") else block })
        val changed = key.copy(sources = listOf(changedSource))
        val partial = snapshot.displayRowReader(key, changed)
        assertNull(partial(owner, changedSource.tools.first()))
        assertEquals(WorkStepState.FAILED, partial(owner, changedSource.tools[1])?.state)
        assertEquals(done, database.messages(done.conversationId).last().second)
    }

    fun testCompactEvidenceDoesNotDecodeAgainAndInvalidatesOnPayloadChange() {
        val done = run(listOf(DispatchOutcome.Confirmed("ok", false)), "compact-evidence")
        val source = RetainedToolOutcomes.sources(listOf(done)).single()
        val sql = database.writableDatabase
        val id = done.id.value
        val original = checkNotNull(SQLiteText.read(sql, "runtime_checkpoints", "payload", "message_id", id))
        fun read(budget: Long) = CheckpointDisplayEvidence.read(sql, source, CheckpointDisplayEvidence.LegacyBudget(budget))
        assertEquals(ToolDisposition.SUCCEEDED, read(0)!!.outcomes.values.single())
        sql.execSQL("DELETE FROM checkpoint_display_header WHERE message_id=?", arrayOf(id))
        assertNull(read(0))
        assertEquals(ToolDisposition.SUCCEEDED, read(16L * 1024 * 1024)!!.outcomes.values.single())
        assertEquals(ToolDisposition.SUCCEEDED, read(0)!!.outcomes.values.single())
        sql.execSQL("UPDATE runtime_checkpoints SET payload='{}' WHERE message_id=?", arrayOf(id))
        assertNull(read(0))
        sql.execSQL("UPDATE runtime_checkpoints SET payload=? WHERE message_id=?", arrayOf(original, id))
        assertEquals(ToolDisposition.SUCCEEDED, read(16L * 1024 * 1024)!!.outcomes.values.single())
    }

    fun testUnknownIsNotTurnedIntoConfirmedErrorOrSuccess() {
        val stopped = run(listOf(DispatchOutcome.Unknown("lost_receipt")), "unknown")
        val tool = stopped.blocks.filterIsInstance<MessageBlock.Tool>().single()
        assertNull(RetainedToolOutcomes.reader(database, listOf(stopped))(stopped, tool))
        val baseline = ChatTurnMapper.map(listOf(stopped)).single() as ChatTurnUi.Assistant
        assertEquals(baseline, project(stopped))
        assertEquals(WorkStepState.UNKNOWN, project(stopped).workProcess!!.segments.flatMap { it.steps }.single().state)
        database.close(); database = ConversationDatabase(scoped)
        assertEquals(WorkStepState.UNKNOWN, project(database.messages(stopped.conversationId).last().second)
            .workProcess!!.segments.flatMap { it.steps }.single().state)
        val snapshot = checkNotNull(SQLiteRuntimeStore.readCheckpointSnapshot(database.readableDatabase, stopped.id.value))
        assertEquals(ToolDisposition.UNKNOWN, snapshot.tools.single().disposition)
    }
    fun testNotExecutedRemainsNotExecutedAfterReopen() {
        val done = run(listOf(DispatchOutcome.NotExecuted("cancelled_before_dispatch")), "not-executed")
        database.close(); database = ConversationDatabase(scoped)
        val stored = database.messages(done.conversationId).last().second
        val step = project(stored).workProcess!!.segments.flatMap { it.steps }.single()
        assertEquals(WorkStepState.NOT_EXECUTED, step.state)
        val tool = stored.blocks.filterIsInstance<MessageBlock.Tool>().single()
        assertNull(RetainedToolOutcomes.reader(database, listOf(stored))(stored, tool))
    }


    fun testSixSettledReceiptsRemainStableWhileOnlyTheReplyAndRevisionGrow() {
        val conversation = database.create("default")
        val user = Message(MessageId("six-user"), conversation.id, RunId("six-run"), Message.USER_ROLE,
            listOf(MessageBlock.Text("question", "read")), RunStatus.COMPLETED)
        val tools = (0 until 6).map { index ->
            val call = ToolInvocation(ToolCallId("six-$index"), "screen", "{\"operation\":\"observe\",\"index\":$index}")
            ToolRecord(call, if (index < 2) ToolDisposition.SUCCEEDED else ToolDisposition.NOT_EXECUTED, "receipt-$index")
        }
        val assistant = user.copy(id = MessageId("six-assistant"), role = Message.ASSISTANT_ROLE,
            status = RunStatus.RUNNING, blocks = tools.map { MessageBlock.Tool(it.invocation, it.result) })
        val expected = listOf(WorkStepState.OK, WorkStepState.OK) + List(4) { WorkStepState.NOT_EXECUTED }
        SQLiteRuntimeStore.acquire(database).use { runtime ->
            runtime.recoverPending(); database.send(user, assistant)
            var physical = assistant
            repeat(12) { index ->
                val next = assistant.copy(blocks = assistant.blocks + MessageBlock.Text("reply", "数🙂".repeat(index * 1000)))
                val checkpoint = RunCheckpoint(next, listOf(user), ExecutionPhase.STREAMING, tools,
                    owner = "six-owner", revision = index + 1L)
                assertEquals(checkpoint, RunCheckpointCodec.decode(RunCheckpointCodec.encode(checkpoint)))
                runtime.commitCheckpoint(checkpoint)
                // UI rows may still show the neighboring revision; exact completed tool evidence is unchanged.
                for (shown in listOf(physical, next)) {
                    val receipt = RetainedToolOutcomes.projectionReader(database, listOf(shown),
                        liveState = { ExecutionState(ExecutionPhase.TOOL_EXECUTING, activeToolCalls = setOf(ToolCallId("other"))) })
                    val turn = ChatTurnMapper.map(listOf(shown), toolReceipt = receipt).single() as ChatTurnUi.Assistant
                    assertEquals(expected, turn.workProcess!!.segments.flatMap { it.steps }.map { it.state })
                    assertNull(receipt(shown.copy(runId = RunId("other-run")), shown.blocks.filterIsInstance<MessageBlock.Tool>().first()))
                }
                physical = next
            }
        }
        database.close(); database = ConversationDatabase(scoped)
        assertEquals(expected, project(database.messages(conversation.id).last().second)
            .workProcess!!.segments.flatMap { it.steps }.map { it.state })
    }

    fun testReusedSnapshotReadsCurrentActivityAtEveryPauseFrameWithoutPromotingUnknown() {
        val conversation = database.create("default")
        val user = Message(MessageId("live-user"), conversation.id, RunId("live-run"), Message.USER_ROLE,
            listOf(MessageBlock.Text("question", "read")), RunStatus.COMPLETED)
        val tools = listOf(ToolDisposition.SUCCEEDED, ToolDisposition.IN_FLIGHT, ToolDisposition.UNKNOWN)
            .mapIndexed { index, disposition -> ToolRecord(ToolInvocation(ToolCallId("live-$index"), "read", "{}"),
                disposition, if (disposition in setOf(ToolDisposition.IN_FLIGHT, ToolDisposition.UNKNOWN)) null else "receipt-$index") }
        val assistant = user.copy(id = MessageId("live-assistant"), role = Message.ASSISTANT_ROLE,
            status = RunStatus.RUNNING, blocks = tools.map { MessageBlock.Tool(it.invocation, it.result) })
        SQLiteRuntimeStore.acquire(database).use { runtime ->
            runtime.recoverPending(); database.send(user, assistant)
            runtime.commitCheckpoint(RunCheckpoint(assistant, listOf(user), ExecutionPhase.TOOL_EXECUTING,
                tools, owner = "live-owner", revision = 1))
            val snapshot = RetainedToolOutcomes.Snapshot.read(database, listOf(assistant))
            var live = ExecutionState(ExecutionPhase.TOOL_EXECUTING, activeToolCalls = tools.map { it.invocation.id }.toSet())
            val reader = snapshot.projectionReader(liveState = { live })
            for ((state, activities) in listOf(
                live to listOf(ToolActivityUi.SUCCESS, ToolActivityUi.RUNNING, ToolActivityUi.RUNNING),
                live.copy(pauseRequested = true) to listOf(ToolActivityUi.SUCCESS, ToolActivityUi.PAUSING, ToolActivityUi.PAUSING),
                live.copy(phase = ExecutionPhase.PAUSED, pauseRequested = true) to
                    listOf(ToolActivityUi.SUCCESS, ToolActivityUi.PAUSED, ToolActivityUi.UNKNOWN),
                live to listOf(ToolActivityUi.SUCCESS, ToolActivityUi.RUNNING, ToolActivityUi.RUNNING))) {
                live = state
                val receipts = assistant.blocks.filterIsInstance<MessageBlock.Tool>().map { checkNotNull(reader(assistant, it)) }
                assertEquals(listOf(WorkStepState.OK, WorkStepState.PENDING, WorkStepState.UNKNOWN), receipts.map { it.state })
                assertEquals(activities, receipts.map { it.activity })
            }
            assertEquals(tools, checkNotNull(SQLiteRuntimeStore.readCheckpointSnapshot(database.readableDatabase, assistant.id.value)).tools)
        }
    }

    fun testThirtyThreeConfirmedReceiptsStaySettledWhileOnlyTheNewReturnedToolWaits() {
        val conversation = database.create("default")
        val user = Message(MessageId("continuity-user"), conversation.id, RunId("continuity-run"),
            Message.USER_ROLE, listOf(MessageBlock.Text("user", "read")), RunStatus.COMPLETED)
        val tools = List(33) { index -> ToolRecord(ToolInvocation(ToolCallId("retained-$index"), "read", "{}"),
            ToolDisposition.SUCCEEDED, "receipt-$index") }
        val assistant = user.copy(id = MessageId("continuity-assistant"), role = Message.ASSISTANT_ROLE,
            status = RunStatus.RUNNING, blocks = tools.map { MessageBlock.Tool(it.invocation, it.result) })
        SQLiteRuntimeStore.acquire(database).use { runtime ->
            runtime.recoverPending(); database.send(user, assistant)
            runtime.commitCheckpoint(RunCheckpoint(assistant, listOf(user), ExecutionPhase.STREAMING,
                tools, owner = "continuity-owner", revision = 1))
            val snapshot = RetainedToolOutcomes.Snapshot.read(database, listOf(assistant))
            val loaded = RetainedToolOutcomes.ReadKey(conversation.id, 3, 4,
                RetainedToolOutcomes.sources(listOf(assistant)), null)
            val nextTool = MessageBlock.Tool(ToolInvocation(ToolCallId("new-call"), "read", "{}"), "new")
            val next = assistant.copy(blocks = assistant.blocks.map { (it as MessageBlock.Tool).copy() } + nextTool)
            val current = loaded.copy(sources = RetainedToolOutcomes.sources(listOf(next)))
            val retained = snapshot.displayReader(loaded, current)
            val turn = ChatTurnMapper.map(listOf(next), toolReceipt = { message, block ->
                retained(message, block) ?: RetainedToolOutcomes.pendingProjection(message, block)
            }).single() as ChatTurnUi.Assistant
            val steps = turn.workProcess!!.segments.flatMap { it.steps }
            assertEquals(List(33) { WorkStepState.OK } + WorkStepState.UNKNOWN, steps.map { it.state })
            assertEquals(List(33) { ToolActivityUi.SUCCESS } + ToolActivityUi.UNKNOWN, steps.map { it.activity })
            assertEquals(WorkStepState.OK, snapshot.displayReader(loaded, current.copy(data = 5))(next, next.blocks.first() as MessageBlock.Tool)?.state)
            assertNull(snapshot.displayReader(loaded, current.copy(data = 2))(next, next.blocks.first() as MessageBlock.Tool))
            val changed = next.copy(blocks = listOf((next.blocks.first() as MessageBlock.Tool).copy(result = "changed")))
            assertNull(snapshot.displayReader(loaded, current.copy(sources = RetainedToolOutcomes.sources(listOf(changed))))(
                changed, changed.blocks.single() as MessageBlock.Tool))
            assertEquals(tools, checkNotNull(SQLiteRuntimeStore.readCheckpointSnapshot(database.readableDatabase, assistant.id.value)).tools)
        }
    }

    fun testPendingReadNeverResurrectsAReturnedTool() {
        val returned = MessageBlock.Tool(ToolInvocation(ToolCallId("pending-read"), "read", "{}"), "done")
        for (status in listOf(RunStatus.RUNNING, RunStatus.COMPLETED)) {
            for (phase in ExecutionPhase.values()) {
                val live = ExecutionState(phase, activeToolCalls = setOf(returned.invocation.id))
                assertEquals(ToolReceiptUi(WorkStepState.UNKNOWN, ToolActivityUi.UNKNOWN),
                    RetainedToolOutcomes.pendingProjection(status, returned, live))
            }
        }
    }

    fun testReloadedEqualHistoryToolsNeverBorrowAnotherSegmentsDisposition() {
        val conversation = database.create("default")
        val user = Message(MessageId("history-user"), conversation.id, RunId("history-run"),
            Message.USER_ROLE, listOf(MessageBlock.Text("user", "read")), RunStatus.COMPLETED)
        val invocation = ToolInvocation(ToolCallId("same"), "read", "{}")
        val old = MessageBlock.Tool(invocation, "same")
        val now = old.copy()
        val unreported = ToolInvocation(ToolCallId("unreported"), "read", "{}")
        val tools = listOf(ToolRecord(unreported, ToolDisposition.UNKNOWN, null),
            ToolRecord(invocation, ToolDisposition.FAILED, "same"))
        val assistant = user.copy(id = MessageId("history-assistant"), role = Message.ASSISTANT_ROLE,
            status = RunStatus.RUNNING, blocks = listOf(MessageBlock.Tool(unreported), now),
            historySegments = listOf(old, now.copy()).map { tool ->
                MessageHistorySegment(MessageId("history-assistant"), Message.ASSISTANT_ROLE, listOf(tool)) })
        SQLiteRuntimeStore.acquire(database).use { runtime ->
            runtime.recoverPending(); database.send(user, assistant)
            runtime.commitCheckpoint(RunCheckpoint(assistant, listOf(user), ExecutionPhase.STREAMING,
                tools, owner = "history-owner", revision = 1))
            val snapshot = RetainedToolOutcomes.Snapshot.read(database, listOf(assistant))
            val loaded = RetainedToolOutcomes.ReadKey(conversation.id, 3, 4,
                RetainedToolOutcomes.sources(listOf(assistant)), null)
            val copied = assistant.copy(blocks = assistant.blocks.map { (it as MessageBlock.Tool).copy() },
                historySegments = assistant.historySegments.map { segment ->
                    segment.copy(blocks = segment.blocks.map { (it as MessageBlock.Tool).copy() }) })
            for (next in listOf(copied, copied.copy(status = RunStatus.COMPLETED))) {
                val current = loaded.copy(sources = RetainedToolOutcomes.sources(listOf(next)))
                val turn = ChatTurnMapper.map(listOf(next), toolReceipt = snapshot.displayReader(loaded, current))
                    .single() as ChatTurnUi.Assistant
                assertEquals(listOf(WorkStepState.UNKNOWN, WorkStepState.FAILED),
                    turn.workProcess!!.segments.flatMap { it.steps }.map { it.state })
            }
        }
    }

}
