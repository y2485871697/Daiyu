package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.domain.ConversationId
import app.daiyu.android.domain.Message
import app.daiyu.android.domain.MessageBlock
import app.daiyu.android.domain.MessageId
import app.daiyu.android.domain.MessageHistorySegment
import app.daiyu.android.domain.RunId
import app.daiyu.android.domain.RunStatus
import app.daiyu.android.domain.ToolCallId
import app.daiyu.android.domain.ToolInvocation
import app.daiyu.android.domain.runtime.ExecutionPhase
import app.daiyu.android.domain.runtime.ExecutionState
import app.daiyu.android.ui.RetainedToolOutcomes
import org.junit.Assert.*
import org.junit.Test

class ChatTurnMapperTest {
    private fun message(vararg blocks: MessageBlock, status: RunStatus = RunStatus.COMPLETED) = Message(
        MessageId("assistant"), ConversationId("conversation"), RunId("run"),
        Message.ASSISTANT_ROLE, blocks.toList(), status,
    )
    private fun text(id: String, value: String) = MessageBlock.Text(id, value)
    private fun tool(id: String, result: String? = "done") = MessageBlock.Tool(
        ToolInvocation(ToolCallId(id), "search", "{\"q\":\"test\"}"), result,
    )
    private fun mapped(message: Message) = ChatTurnMapper.map(listOf(message)).single() as ChatTurnUi.Assistant

    private val citation = "\uE200cite\uE202turn691462view0\uE202turn691462view1\uE201"

    @Test fun hiddenCitationsKeepMarkdownSourcesHistoryAndUserTextIntact() {
        val body = "**已确认**。"
        val links = "\n\n来源：\n\n1. [Releases](<https://example.org/releases>)"
        val raw = body + citation + links
        val reply = message(text("body", raw))
        val row = app.daiyu.android.storage.MessageDisplayRow(reply.id, reply.conversationId, reply.runId,
            reply.role, reply.blocks, reply.status, null, null, emptyList())
        val history = app.daiyu.android.storage.MessageDisplayWindow(listOf(1L to row))
        val loaded = ChatTurnMapper.mapDisplay(history).single() as ChatTurnUi.Assistant
        for (turn in listOf(mapped(reply), loaded)) {
            assertEquals(body + links, turn.finalText)
            assertEquals(body + links, turn.finalContent.single().text)
            assertSame(turn.finalContent.single().text, turn.finalText)
        }
        assertEquals(raw, (reply.blocks.single() as MessageBlock.Text).text)
        val user = ChatTurnMapper.map(listOf(reply.copy(role = Message.USER_ROLE))).single() as ChatTurnUi.User
        assertEquals(raw, user.text)
    }

    @Test fun streamingHidesEveryCitationPrefixWithoutSwallowingFollowingProse() {
        for (end in 1..citation.length) {
            val turn = mapped(message(text("part", "答复" + citation.take(end)), status = RunStatus.RUNNING))
            assertEquals("prefix $end", "答复", turn.finalContent.single().text)
        }
        val more = "\uE200cite\uE202turn2search12\uE201"
        val reply = mapped(message(text("a", "前$citation"), tool("one"), text("b", "中$more$citation"),
            tool("two"), text("c", "后${citation}续")))
        assertEquals(listOf("前", "中", "后续"), reply.content.filterIsInstance<MessageContentUi.Text>().map { it.text })
        assertEquals("前", reply.leadingContent.single().text)
        val literal = "cite turn2view0 \uE200other\uE201 \uE200cite\uE202turn2view0 普通文字"
        assertEquals(literal, mapped(message(text("literal", literal + citation))).finalText)
    }

    @Test fun reconnectCutsInsideCitationsKeepRawPositionsAndVisibleSuffix() {
        val raw = "甲${citation}乙${citation}丙"
        val events = listOf(4, 2 + citation.length, raw.length - 3).mapIndexed { index, cut ->
            app.daiyu.android.timeline.ChatTimelineEntry.Reconnect("cut-$index",
                app.daiyu.android.timeline.TimelineAnchor("conversation", "run", "assistant", 0),
                index.toLong(), "running", 10, "network", 0, "model", app.daiyu.android.timeline.ReconnectPosition(cut.toLong()))
        }
        val turn = ChatTurnMapper.map(listOf(message(text("body", raw))), reconnects = events).single() as ChatTurnUi.Assistant
        val parts = reconnectParts(turn, events)
        assertEquals(events.map { it.id }.toSet(), parts.placedIds)
        assertEquals(listOf("甲", "乙", "", "丙"), parts.parts.map { part ->
            part.turn.content.filterIsInstance<MessageContentUi.Text>().joinToString("") { it.text }
        })
    }

    @Test fun ordinaryBatchKeepsOnlyAdmittedCardsUntilTheirOwnReceipts() {
        val names = listOf("read_compacted_history", "browser_read", "read_text_file", "search_apps",
            "mcp_live_1_0_call", "future_tool", "wait_seconds")
        val calls = names.mapIndexed { i, name -> ToolInvocation(ToolCallId("call-$i"), name, "{}") }
        val queued = calls.first().copy(id = ToolCallId("later"))
        val live = message(*(calls + queued).map { MessageBlock.Tool(it) }.toTypedArray(), status = RunStatus.RUNNING)
        val active = ExecutionState(ExecutionPhase.TOOL_EXECUTING, activeToolCalls = calls.map { it.id }.toSet())
        val cleared = active.copy(activeToolCalls = emptySet())
        fun publish(owner: Message, previous: List<ChatTurnUi>, state: ExecutionState = cleared,
            receipt: ToolReceiptUi? = null): List<ChatTurnUi> {
            val mapped = ChatTurnMapper.map(listOf(owner), toolReceipt = { source, block ->
                if (block.invocation == queued) null else receipt ?: RetainedToolOutcomes.pendingProjection(source, block, state)
            })
            return ChatTurnMapper.withStreamingOwner(mapped, owner, phase = state.phase, previousTurns = previous)
        }
        fun visible(turns: List<ChatTurnUi>): List<WorkStepUi> {
            val workflow = (turns.single() as ChatTurnUi.Assistant).workflowContent().withResolvedTerminalCards()
            val steps = workflow.steps.filterIsInstance<MessageContentUi.Tool>().map { it.step }
            assertEquals(steps, workflow.work?.segments.orEmpty().flatMap { it.steps })
            return steps
        }
        fun progress(turns: List<ChatTurnUi>) = (turns.single() as ChatTurnUi.Assistant)
            .workflowContent().withResolvedTerminalCards().work!!.progressSummary
        val hidden = publish(live, emptyList())
        assertTrue(visible(hidden).isEmpty())
        val shown = publish(live, hidden, active)
        val initial = visible(shown)
        assertEquals(names, initial.map { it.toolName })
        assertTrue(initial.all { it.activity == ToolActivityUi.RUNNING && it.state == WorkStepState.PENDING })
        var gap = shown
        repeat(4) { pass ->
            val delayed = if (pass % 2 == 0) null else ToolReceiptUi(WorkStepState.PENDING, ToolActivityUi.QUEUED)
            gap = publish(live, gap, receipt = delayed)
            assertEquals(initial, visible(gap))
            assertEquals("已完成0步 · 执行中", progress(gap))
        }
        for (control in listOf(ToolActivityUi.PAUSING, ToolActivityUi.PAUSED, ToolActivityUi.STOPPING)) {
            val controlled = publish(live, gap, receipt = ToolReceiptUi(WorkStepState.PENDING, control, dispatched = false))
            assertEquals(names.map { control }, visible(controlled).map { it.activity })
            assertEquals("已完成0步 · ${control.label}", progress(controlled))
        }
        // Count actual results without losing the other running cards to the queued sibling.
        val partial = live.copy(blocks = listOf(MessageBlock.Tool(calls.first(), "{}")) + live.blocks.drop(1))
        val mapped = ChatTurnMapper.map(listOf(partial), toolReceipt = { _, block ->
            if (block.result == null) null else ToolReceiptUi(WorkStepState.OK)
        })
        val midway = ChatTurnMapper.withStreamingOwner(mapped, partial, phase = cleared.phase, previousTurns = gap)
        assertEquals("已完成1步 · 执行中", progress(midway))
        assertEquals(initial.map { it.renderKey }, visible(midway).map { it.renderKey })
        val returned = live.copy(blocks = calls.map { MessageBlock.Tool(it, "{}") } + MessageBlock.Tool(queued))
        for (outcome in listOf(WorkStepState.OK, WorkStepState.FAILED, WorkStepState.UNKNOWN)) {
            val completed = publish(returned, midway, receipt = ToolReceiptUi(outcome))
            assertEquals("已完成${calls.size}步 · 待派发", progress(completed))
            val result = visible(completed)
            assertEquals(initial.map { it.renderKey }, result.map { it.renderKey })
            assertTrue(result.all { it.state == outcome && it.activity == ToolActivityUi.from(outcome) })
        }
        assertTrue(visible(publish(returned, gap, receipt = ToolReceiptUi(WorkStepState.NOT_EXECUTED))).isEmpty())
    }

    @Test fun historyReadNeverInheritsAnotherOccurrenceOrAFinishedCard() {
        val call = ToolInvocation(ToolCallId("read"), "read_compacted_history", "{}")
        val live = message(MessageBlock.Tool(call), status = RunStatus.RUNNING)
        val active = ExecutionState(ExecutionPhase.TOOL_EXECUTING, activeToolCalls = setOf(call.id))
        fun shown(owner: Message) = ChatTurnMapper.map(listOf(owner), toolReceipt = { source, block ->
            RetainedToolOutcomes.pendingProjection(source, block, active)
        })
        fun hidden(owner: Message, previous: List<ChatTurnUi>) {
            val projected = ChatTurnMapper.withStreamingOwner(ChatTurnMapper.map(listOf(owner)), owner,
                phase = ExecutionPhase.TOOL_EXECUTING, previousTurns = previous)
            val flow = (projected.single() as ChatTurnUi.Assistant).workflowContent().withResolvedTerminalCards()
            assertTrue(flow.steps.isEmpty())
        }
        val previous = shown(live)
        hidden(live.copy(conversationId = ConversationId("other")), previous)
        hidden(live.copy(runId = RunId("other")), previous)
        hidden(live.copy(id = MessageId("other")), previous)
        hidden(live.copy(blocks = listOf(MessageBlock.Tool(call.copy(name = "browser_read")))), previous)
        hidden(live.copy(blocks = listOf(MessageBlock.Tool(call.copy(id = ToolCallId("later"))))), previous)
        val repeated = live.copy(blocks = live.blocks + MessageBlock.Tool(call))
        hidden(repeated, previous)
        hidden(live, shown(repeated))
        hidden(live, listOf(mapped(live.copy(blocks = listOf(MessageBlock.Tool(call, "{}"))))))
        hidden(live.copy(status = RunStatus.STOPPED), previous)
    }

    @Test fun screenCardStaysVisibleBetweenDispatchClearAndReceipt() {
        val call = ToolInvocation(ToolCallId("tail"), "screen", """{"operation":"observe"}""")
        val live = message(MessageBlock.Tool(call), status = RunStatus.RUNNING)
        val active = ExecutionState(phase = ExecutionPhase.TOOL_EXECUTING, activeToolCalls = setOf(call.id))
        val cleared = active.copy(activeToolCalls = emptySet())
        fun project(owner: Message, state: ExecutionState, previous: List<ChatTurnUi> = emptyList(),
            receipt: ToolReceiptUi? = null): List<ChatTurnUi> {
            val mapped = ChatTurnMapper.map(listOf(owner), toolReceipt = { source, block ->
                receipt ?: RetainedToolOutcomes.pendingProjection(source, block, state)
            })
            return ChatTurnMapper.withStreamingOwner(mapped, owner, phase = state.phase, previousTurns = previous)
        }
        fun visible(turns: List<ChatTurnUi>): WorkStepUi? {
            val workflow = (turns.single() as ChatTurnUi.Assistant).workflowContent().withResolvedTerminalCards()
            val step = workflow.steps.filterIsInstance<MessageContentUi.Tool>().singleOrNull()?.step
            assertEquals(step, workflow.work?.segments?.flatMap { it.steps }?.singleOrNull())
            return step
        }
        assertNull(visible(project(live, cleared)))
        val shown = project(live, active)
        val initial = checkNotNull(visible(shown))
        assertEquals(ToolActivityUi.RUNNING, initial.activity)
        val gap = project(live, cleared, shown)
        assertEquals(initial, visible(gap))
        val again = project(live, cleared, gap, ToolReceiptUi(WorkStepState.PENDING, ToolActivityUi.QUEUED))
        assertEquals(initial, visible(again))
        val returned = live.copy(blocks = listOf(MessageBlock.Tool(call, "{}")))
        for (outcome in listOf(WorkStepState.OK, WorkStepState.FAILED, WorkStepState.UNKNOWN)) {
            val finalStep = checkNotNull(visible(project(returned, cleared, again, ToolReceiptUi(outcome))))
            assertEquals(initial.renderKey, finalStep.renderKey)
            assertEquals(outcome, finalStep.state)
            assertEquals(ToolActivityUi.from(outcome), finalStep.activity)
        }
        assertNull(visible(project(returned, cleared, again, ToolReceiptUi(WorkStepState.NOT_EXECUTED))))
        assertNull(visible(project(live.copy(runId = RunId("other")), cleared, shown)))
        assertNull(visible(project(live.copy(id = MessageId("other")), cleared, shown)))
        val action = live.copy(blocks = listOf(MessageBlock.Tool(call.copy(name = "screen_action"))))
        assertNull(visible(project(action, cleared, shown)))
        val actionShown = project(action, active)
        assertEquals(visible(actionShown), visible(project(action, cleared, actionShown)))
    }

    @Test fun launchKeepsTheSameRowThroughDispatchGapAndFinalRefusal() {
        val call = ToolInvocation(ToolCallId("launch"), "launch_app", """{"package_name":"example.MixedCase"}""")
        val live = message(MessageBlock.Tool(call), status = RunStatus.RUNNING)
        val cleared = ExecutionState(phase = ExecutionPhase.TOOL_EXECUTING)
        fun project(owner: Message, previous: List<ChatTurnUi>, active: Boolean = false,
            receipt: ToolReceiptUi? = null): List<ChatTurnUi> {
            val state = if (active) cleared.copy(activeToolCalls = setOf(call.id)) else cleared
            val mapped = ChatTurnMapper.map(listOf(owner), toolReceipt = { source, block ->
                receipt ?: RetainedToolOutcomes.pendingProjection(source, block, state)
            })
            return ChatTurnMapper.withStreamingOwner(mapped, owner, phase = state.phase, previousTurns = previous)
        }
        fun visible(rows: List<ChatTurnUi>): WorkStepUi? {
            val flow = (rows.single() as ChatTurnUi.Assistant).workflowContent().withResolvedTerminalCards()
            val item = flow.steps.filterIsInstance<MessageContentUi.Tool>().singleOrNull()?.step
            assertEquals(item, flow.work?.segments?.flatMap { it.steps }?.singleOrNull())
            return item
        }
        assertNull(visible(project(live, emptyList())))
        val shown = project(live, emptyList(), active = true)
        val initial = checkNotNull(visible(shown))
        assertEquals(ToolActivityUi.RUNNING, initial.activity)
        val gap = project(live, shown)
        assertEquals(initial, visible(gap))
        assertNull(visible(project(live.copy(runId = RunId("another")), gap)))
        val returned = live.copy(blocks = listOf(MessageBlock.Tool(call, "VIRTUAL_SCREEN_LAUNCHER_NOT_FOUND")))
        val refusal = ToolReceiptUi(WorkStepState.NOT_EXECUTED)
        val final = checkNotNull(visible(project(returned, gap, receipt = refusal)))
        assertEquals(initial.renderKey, final.renderKey)
        assertTrue(final.awaitingDispatch)
        assertEquals(ToolActivityUi.NOT_EXECUTED, final.displayActivity)
        val history = ChatTurnMapper.map(listOf(returned.copy(status = RunStatus.COMPLETED)), toolReceipt = { _, _ -> refusal })
        assertEquals(final.renderKey, visible(history)?.renderKey)
    }

    @Test fun deliveryTailKeepsItsPlaceWithoutPublishingAFileBeforeTheReceipt() {
        val call = ToolInvocation(ToolCallId("delivery"), "deliver_files", """{"files":[{"path":"result.txt"}]}""")
        val preceding = List(18) { tool("done-$it") }
        val live = message(*preceding.toTypedArray(), MessageBlock.Tool(call), status = RunStatus.RUNNING)
        val cleared = ExecutionState(phase = ExecutionPhase.TOOL_EXECUTING)
        fun project(owner: Message, previous: List<ChatTurnUi> = emptyList(), state: ExecutionState = cleared,
            receipt: ToolReceiptUi? = null): List<ChatTurnUi> {
            val rows = ChatTurnMapper.map(listOf(owner), toolReceipt = { source, block ->
                if (block.invocation.id != call.id) ToolReceiptUi(WorkStepState.OK)
                else receipt ?: RetainedToolOutcomes.pendingProjection(source, block, state)
            })
            return ChatTurnMapper.withStreamingOwner(rows, owner, phase = state.phase, previousTurns = previous)
        }
        fun visible(rows: List<ChatTurnUi>): List<WorkStepUi> {
            val turn = rows.single() as ChatTurnUi.Assistant
            val workflow = turn.workflowContent().withResolvedTerminalCards()
            val steps = workflow.steps.filterIsInstance<MessageContentUi.Tool>().map { it.step }
            assertEquals(steps, workflow.work!!.segments.flatMap { it.steps })
            return steps
        }
        val before = visible(project(live))
        assertEquals(18, before.size)
        val active = project(live, state = cleared.copy(activeToolCalls = setOf(call.id)))
        val shown = visible(active)
        assertEquals(19, shown.size)
        assertEquals(ToolActivityUi.RUNNING, shown.last().activity)
        assertEquals(WorkStepState.PENDING, shown.last().state)
        assertNull(shown.last().deliveryReceipt)
        val gap = project(live, active)
        assertEquals(shown, visible(gap))
        val queued = project(live, gap, receipt = ToolReceiptUi(WorkStepState.PENDING, ToolActivityUi.QUEUED))
        assertEquals(shown, visible(queued))
        assertEquals(18, (queued.single() as ChatTurnUi.Assistant).workProcess!!.completedStepCount)
        assertFalse(hasDeliveries(queued.single() as ChatTurnUi.Assistant))
        assertEquals(18, visible(project(live.copy(runId = RunId("other")), active)).size)
        assertEquals(18, visible(project(live.copy(blocks = live.blocks + MessageBlock.Tool(call)), active)).size)
        val returned = live.copy(blocks = preceding + MessageBlock.Tool(call, "receipt"))
        for (outcome in listOf(WorkStepState.OK, WorkStepState.FAILED, WorkStepState.UNKNOWN)) {
            val steps = visible(project(returned, queued, receipt = ToolReceiptUi(outcome)))
            assertEquals(shown.map { it.renderKey }, steps.map { it.renderKey })
            assertEquals(outcome, steps.last().state)
            assertEquals("receipt".takeIf { outcome == WorkStepState.OK }, steps.last().deliveryReceipt)
        }
        assertEquals(before, visible(project(returned, queued, receipt = ToolReceiptUi(WorkStepState.NOT_EXECUTED))))
    }

    @Test fun liveReceiptIsSampledOncePerStepAndNotRetainedAcrossPublications() {
        val block = tool("edge", null)
        val live = message(block, status = RunStatus.RUNNING)
        var reads = 0
        fun publish(): WorkStepUi {
            val turn = ChatTurnMapper.map(listOf(live), toolState = { _, _ -> error("unexpected fallback") },
                toolReceipt = { _, actual ->
                    assertSame(block, actual)
                    reads++
                    when (reads) {
                        1 -> ToolReceiptUi(WorkStepState.PENDING, ToolActivityUi.PREPARING, dispatched = true)
                        2 -> ToolReceiptUi(WorkStepState.PENDING, ToolActivityUi.RUNNING)
                        else -> ToolReceiptUi(WorkStepState.OK)
                    }
                }).single() as ChatTurnUi.Assistant
            return turn.workProcess!!.segments.flatMap { it.steps }.single()
        }
        val preparing = publish()
        assertEquals(1, reads)
        assertTrue(preparing.isVisibleInWorkflow)
        assertEquals(ToolActivityUi.PREPARING, preparing.displayActivity)
        val running = publish()
        assertEquals(preparing.renderKey, running.renderKey)
        assertEquals(ToolActivityUi.RUNNING, running.displayActivity)
        val result = publish()
        assertEquals(WorkStepState.OK, result.state)
        assertEquals(ToolActivityUi.SUCCESS, result.displayActivity)
        assertEquals(3, reads)
    }

    @Test fun liveWaitTimingBelongsToTheCurrentCallAndEndsBeforeItsReceiptArrives() {
        val call = ToolInvocation(ToolCallId("wait"), "wait_seconds", """{"seconds":5}""")
        val live = message(MessageBlock.Tool(call), status = RunStatus.RUNNING)
        val turns = ChatTurnMapper.map(listOf(live), toolReceipt = { _, _ ->
            ToolReceiptUi(WorkStepState.PENDING, ToolActivityUi.RUNNING)
        })
        fun step(result: List<ChatTurnUi>): WorkStepUi =
            (result.single() as ChatTurnUi.Assistant).workProcess!!.segments.flatMap { it.steps }.single()
        val started = app.daiyu.android.domain.runtime.WaitTiming(100L)
        val running = ChatTurnMapper.withStreamingOwner(turns, live, waitTimings = mapOf(call to started))
        assertEquals(100L, step(running).waitStartedAtNanos)
        assertEquals(5_000L, step(running).waitTargetMillis)
        assertNull(step(running).liveWaitElapsedMillis)
        val finished = ChatTurnMapper.withStreamingOwner(running, live,
            waitTimings = mapOf(call to started.copy(elapsedMillis = 5001L)))
        assertNull(step(finished).waitStartedAtNanos)
        assertEquals(5001L, step(finished).liveWaitElapsedMillis)
        val switched = ChatTurnMapper.withStreamingOwner(finished, live.copy(id = MessageId("other")),
            waitTimings = mapOf(call to started))
        assertNull(step(switched).waitStartedAtNanos)
        assertNull(step(switched).liveWaitElapsedMillis)
    }

    @Test fun queuedVideoTransportTextNeverRendersInLiveOrStoredHistory() {
        val conversation = ConversationId("conversation")
        val run = RunId("run")
        val id = MessageId("queued-user")
        val owner = app.daiyu.android.media.video.MessageVideoOwner(conversation.value, id.value)
        val video = app.daiyu.android.media.video.MessageVideoReference(owner, "cbbb8e12-6671-4b28-9c03-eca1507e26d3", "video/mp4", 12L,
            "a".repeat(64), 1000L, 80, 60)
        val marker = text("queued-video-attachments", "internal MIME and digest")
        val blocks = listOf(text("user", "我的正文"), marker)
        val user = Message(id, conversation, run, Message.USER_ROLE, blocks, RunStatus.COMPLETED)
        val row = app.daiyu.android.storage.MessageDisplayRow(id, conversation, run, Message.USER_ROLE, blocks,
            RunStatus.COMPLETED, null, null, emptyList())
        val window = app.daiyu.android.storage.MessageDisplayWindow(listOf(1L to row),
            videosByOwner = mapOf((run to id) to listOf(video)))
        val live = ChatTurnMapper.map(listOf(user), messageVideos = { listOf(MessageVideoUi(owner, video)) })
        val persisted = ChatTurnMapper.mapDisplay(window)
        for (turn in (live + persisted).filterIsInstance<ChatTurnUi.User>()) {
            assertEquals("我的正文", turn.text)
            assertEquals(listOf("我的正文"), turn.content.filterIsInstance<MessageContentUi.Text>().map { it.text })
            assertEquals(listOf(MessageContentUi.Video(MessageVideoUi(owner, video))),
                turn.content.filterIsInstance<MessageContentUi.Video>())
            assertNull(turn.attachmentLabel)
        }
        assertEquals(2, (live + persisted).filterIsInstance<ChatTurnUi.User>().size)
        assertEquals(marker, user.blocks.last())
        val absent = ChatTurnMapper.mapDisplay(window.copy(videosByOwner = emptyMap())).single() as ChatTurnUi.User
        assertEquals("我的正文", absent.text)
        assertEquals("视频附件", absent.attachmentLabel)
        val attachmentOnly = ChatTurnMapper.mapDisplay(window.copy(rows = listOf(1L to row.copy(
            blocks = listOf(text("user", "[用户视频附件]"), marker))))).single() as ChatTurnUi.User
        assertEquals("", attachmentOnly.text)
        assertEquals(listOf(MessageContentUi.Video(MessageVideoUi(owner, video))), attachmentOnly.content)
        val inlineVideo = app.daiyu.android.storage.MessageVideoBlockCodec.fromAsset(video)
        val inline = ChatTurnMapper.mapDisplay(window.copy(rows = listOf(1L to row.copy(blocks = blocks + inlineVideo)),
            videosByOwner = emptyMap())).single() as ChatTurnUi.User
        assertEquals(listOf(MessageContentUi.Video(MessageVideoUi(owner, video))),
            inline.content.filterIsInstance<MessageContentUi.Video>())
        assertEquals("我的正文", inline.text)
        assertNull(inline.attachmentLabel)
    }

    @Test fun terminalReadOnlySettlesEarlierCommandWithMatchingFinalEvidence() {
        val job = "cbbb8e12-6671-4b28-9c03-eca1507e26d3"
        fun locator() = org.json.JSONObject().put("ok", true).put("job_id", job)
            .put("owner", "conversation").put("scope", "scope").put("session_id", "session")
            .put("backend", "linux:debian").put("mode", "sync").put("root", true)
        fun terminal(name: String, result: org.json.JSONObject) = MessageBlock.Tool(
            ToolInvocation(ToolCallId(name), name, org.json.JSONObject().put("job_id", job).toString()), result.toString())
        val waiting = terminal("terminal_exec", locator().put("outcome", "PENDING").put("execution", "in_progress")
            .put("snapshot_only", true).put("completed", false).put("replay_allowed", false).put("wait_state", "running"))
        fun final(code: Int) = locator().put("execution", "executed").put("state", "exited")
            .put("output_complete", true).put("scope_drain_confirmed", true).put("exit_code", code)
        fun steps(vararg messages: Message) = ChatTurnMapper.map(messages.toList()).filterIsInstance<ChatTurnUi.Assistant>()
            .flatMap { it.workProcess!!.segments.flatMap { segment -> segment.steps } }
        val original = message(waiting)
        for ((code, expected) in listOf(0 to ToolActivityUi.SUCCESS, 17 to ToolActivityUi.FAILED)) {
            val later = message(terminal("terminal_read", final(code))).copy(id = MessageId("reader"), runId = RunId("later"))
            val result = steps(original, later)
            assertEquals(listOf(expected, ToolActivityUi.OUTPUT_READ), result.map { it.activity })
            assertTrue(result.first().sections.any { it.title == "最终退出回执" && it.text.endsWith("退出码：$code") })
        }
        val unconfirmed = listOf(final(0).put("scope", "other"), final(0).put("output_complete", false),
            final(0).put("scope_drain_confirmed", false), final(0).put("session_id", "other"))
        for (receipt in unconfirmed) {
            assertEquals(ToolActivityUi.AWAITING_EXIT,
                steps(message(waiting, terminal("terminal_read", receipt))).first().activity)
        }
        assertEquals(ToolActivityUi.AWAITING_EXIT,
            steps(message(terminal("terminal_read", final(0)), waiting)).last().activity)
    }

    @Test fun positionedStoppedDisplayRowsKeepTheSameSourceWindowsAndPartKeys() {
        val text = text("body", "accepted suffix")
        val row = app.daiyu.android.storage.MessageDisplayRow(MessageId("assistant"), ConversationId("conversation"),
            RunId("run"), Message.ASSISTANT_ROLE, listOf(text), RunStatus.RUNNING, null, 12L, emptyList())
        val window = app.daiyu.android.storage.MessageDisplayWindow(listOf(1L to row))
        val anchor = app.daiyu.android.timeline.TimelineAnchor("conversation", "run", "assistant", 0)
        val event = app.daiyu.android.timeline.ChatTimelineEntry.Reconnect("reconnect", anchor, 1L,
            "running", 2L, "NETWORK", 0, "model", app.daiyu.android.timeline.ReconnectPosition(8))
        val before = ChatTurnMapper.mapDisplay(window, reconnects = listOf(event)).single() as ChatTurnUi.Assistant
        val stoppedWindow = window.copy(rows = listOf(1L to row.copy(status = RunStatus.STOPPED)))
        val timeline = app.daiyu.android.timeline.withStoppedDisplayRows(stoppedWindow, listOf(event))
        val cut = timeline.filterIsInstance<app.daiyu.android.timeline.ChatTimelineEntry.Reconnect>().single()
        assertFalse(cut.noticeVisible)
        assertEquals("stopped", cut.status)
        assertEquals(event.position, cut.position)
        val after = ChatTurnMapper.mapDisplay(stoppedWindow, reconnects = listOf(cut)).single() as ChatTurnUi.Assistant
        val beforeParts = reconnectParts(before, listOf(event)).parts
        val afterParts = reconnectParts(after, listOf(cut)).parts
        assertEquals(before.listKey, after.listKey)
        assertEquals(beforeParts.map { it.turn.listKey }, afterParts.map { it.turn.listKey })
        fun windows(parts: List<ReconnectPart>) = parts.flatMap { it.turn.content }
            .filterIsInstance<MessageContentUi.Text>().map { item ->
                Triple(item.text, item.markdownWindow!!.start, item.markdownWindow!!.end)
            }
        assertEquals(windows(beforeParts), windows(afterParts))
        assertEquals("accepted suffix", afterParts.flatMap { it.turn.content }
            .filterIsInstance<MessageContentUi.Text>().joinToString("") { it.text })
        assertTrue(beforeParts.flatMap { it.turn.content }.filterIsInstance<MessageContentUi.Text>()
            .none { it.markdownWindow!!.streaming })
        assertTrue(afterParts.flatMap { it.turn.content }.filterIsInstance<MessageContentUi.Text>()
            .none { it.markdownWindow!!.streaming })
        assertEquals(1, timeline.filterIsInstance<app.daiyu.android.timeline.ChatTimelineEntry.Stopped>().size)
        assertEquals(timeline, app.daiyu.android.timeline.withStoppedDisplayRows(stoppedWindow, timeline))
        assertEquals(RunStatus.RUNNING, row.status)
    }

    @Test fun stoppedDisplayTimelineMatchesMapperWithSupplementAndRepeatedSegments() {
        val question = text("q", "supplement")
        val row = app.daiyu.android.storage.MessageDisplayRow(MessageId("assistant"), ConversationId("conversation"),
            RunId("run"), Message.ASSISTANT_ROLE, emptyList(), RunStatus.STOPPED, null, 12L,
            listOf(app.daiyu.android.storage.MessageDisplaySegment(MessageId("assistant"), Message.ASSISTANT_ROLE,
                listOf(text("a", "first")), null, emptyList()),
                app.daiyu.android.storage.MessageDisplaySegment(MessageId("user"), Message.USER_ROLE,
                    listOf(question), null, emptyList()),
                app.daiyu.android.storage.MessageDisplaySegment(MessageId("assistant"), Message.ASSISTANT_ROLE,
                    listOf(text("b", "last")), null, emptyList())))
        val user = app.daiyu.android.storage.MessageDisplayRow(MessageId("user"), row.conversationId, row.runId,
            Message.USER_ROLE, listOf(question), RunStatus.COMPLETED, null, null, emptyList())
        val window = app.daiyu.android.storage.MessageDisplayWindow(listOf(1L to row, 2L to user))
        val anchor = app.daiyu.android.timeline.TimelineAnchor("conversation", "run", "assistant", 1)
        val reconnect = app.daiyu.android.timeline.ChatTimelineEntry.Reconnect("reconnect", anchor, 1L,
            "stopped", 2L, "NETWORK", 0, "model")
        val compression = app.daiyu.android.timeline.ChatTimelineEntry.Compression("compression", anchor.copy(segment = 0),
            1L, "summary", null, 2, null, null)
        val timeline = app.daiyu.android.timeline.withStoppedDisplayRows(window, listOf(reconnect, compression))
        assertEquals(listOf(compression), timeline.filterNot { it is app.daiyu.android.timeline.ChatTimelineEntry.Stopped })
        val stop = timeline.filterIsInstance<app.daiyu.android.timeline.ChatTimelineEntry.Stopped>().single()
        assertEquals(anchor, stop.anchor)
        assertEquals(12L, stop.created)
        val turns = ChatTurnMapper.mapDisplay(window)
        val keys = turns.flatMap { if (it is ChatTurnUi.Assistant) it.sourceListKeys else listOf(it.listKey) }.toSet()
        assertEquals(keys, app.daiyu.android.timeline.displayTimelineAnchors(window))
        assertTrue(stop.anchor.listKey in keys)
        assertEquals(timeline, app.daiyu.android.timeline.withStoppedDisplayRows(window, timeline))
        val completed = window.copy(rows = listOf(1L to row.copy(status = RunStatus.COMPLETED), 2L to user))
        assertEquals(listOf(compression), app.daiyu.android.timeline.withStoppedDisplayRows(completed, timeline))
        val succeeded = reconnect.copy(status = "succeeded")
        assertTrue(succeeded in app.daiyu.android.timeline.withStoppedDisplayRows(window, listOf(succeeded)))
    }

    @Test fun displayUsesExactReceiptStateAndActivityAcrossMergedHistorySegments() {
        val blocks = listOf(tool("repeat", "first"), tool("repeat", "second"), tool("unknown", null))
        val original = message(*blocks.toTypedArray())
        val row = app.daiyu.android.storage.MessageDisplayRow(original.id, original.conversationId, original.runId,
            original.role, emptyList(), original.status, null, null,
            listOf(app.daiyu.android.storage.MessageDisplaySegment(original.id, original.role, blocks.take(1), null, emptyList()),
                app.daiyu.android.storage.MessageDisplaySegment(original.id, original.role, blocks.drop(1), null, emptyList())))
        val window = app.daiyu.android.storage.MessageDisplayWindow(listOf(1L to row))
        val expected = listOf(ToolReceiptUi(WorkStepState.OK), ToolReceiptUi(WorkStepState.FAILED),
            ToolReceiptUi(WorkStepState.UNKNOWN))
        val owner = WorkStepOwnerUi(original.conversationId.value, original.runId.value, original.id.value)
        val turn = ChatTurnMapper.mapDisplay(window, toolReceipt = { identity, block ->
            assertEquals(owner, identity)
            expected[blocks.indexOfFirst { it === block }]
        }).single() as ChatTurnUi.Assistant
        val steps = turn.workProcess!!.segments.flatMap { it.steps }
        assertEquals(expected.map { it.state }, steps.map { it.state })
        assertEquals(expected.map { it.activity }, steps.map { it.activity })
        assertEquals(3, steps.map { it.renderKey }.distinct().size)
        val pending = ChatTurnMapper.mapDisplay(window, toolReceipt = { _, block ->
            if (block.result != null) ToolReceiptUi(WorkStepState.PENDING, ToolActivityUi.RUNNING) else null
        }).single() as ChatTurnUi.Assistant
        assertEquals(listOf(ToolActivityUi.RUNNING, ToolActivityUi.RUNNING, ToolActivityUi.UNKNOWN),
            pending.workProcess!!.segments.flatMap { it.steps }.map { it.activity })
    }

    @Test fun replyIdentityBelongsToEachMessageInsteadOfTheCurrentAssistant() {
        val a = message(text("a", "first"))
        val b = message(text("b", "second")).copy(id = MessageId("second"), runId = RunId("second-run"))
        val alice = app.daiyu.android.assistants.AssistantReplyIdentity("a", "甲")
        val bob = app.daiyu.android.assistants.AssistantReplyIdentity("b", "乙")
        val identities = mapOf(a.id.value to alice, b.id.value to bob)
        val turns = ChatTurnMapper.map(listOf(a, b), assistantIdentity = { _, owner -> identities[owner] })
            .filterIsInstance<ChatTurnUi.Assistant>()
        assertEquals(listOf(alice, bob), turns.map { it.assistantIdentity })
        assertNull(mapped(a).assistantIdentity)
        assertEquals(ChatTurnMapper.map(listOf(a, b)).map { it.listKey }, turns.map { it.listKey })
    }

    @Test fun repeatedMappingUsesCachedOperationMetadataButRefreshesReceiptState() {
        val block = MessageBlock.Tool(ToolInvocation(ToolCallId("capture"), "browser_read", "{\"action\":\"navigate\"}"), "{}")
        val original = message(block)
        var builds = 0
        val cache = ToolPresentationCache({ name, arguments, result ->
            builds++
            ToolCardPresentations.present(name, arguments, result).copy(
                operationGlyph = "webCamera", hasBrowserScreenshot = true)
        })
        for (state in listOf(WorkStepState.UNKNOWN, WorkStepState.OK, WorkStepState.FAILED)) {
            val turn = ChatTurnMapper.map(listOf(original), toolReceipt = { _, _ -> ToolReceiptUi(state) },
                presentations = cache).single() as ChatTurnUi.Assistant
            val step = turn.workProcess!!.segments.single().steps.single()
            assertEquals("webCamera", step.operationGlyph)
            assertTrue(step.hasBrowserScreenshot)
            assertEquals(state, step.state)
        }
        assertEquals(1, builds)
    }

    @Test fun browserScreenshotFlagUsesOnlyExactToolAndAction() {
        for (name in listOf("browser_read", "browser_write", "screen", "search")) {
            for (args in listOf("{\"action\":\"screenshot\"}", "{\"action\":\"navigate\"}", "bad json")) {
                val turn = mapped(message(MessageBlock.Tool(ToolInvocation(ToolCallId("capture"), name, args), "{}")))
                val step = turn.workProcess!!.segments.single().steps.single()
                assertEquals(name in setOf("browser_read", "browser_write") && args == "{\"action\":\"screenshot\"}",
                    step.hasBrowserScreenshot)
            }
        }
    }

    @Test fun observeVisualFallbackEnablesTheExistingScreenshotContentEntry() {
        val result = org.json.JSONObject().put("screen_read_mode", "visual_fallback").put("node_tree_available", false)
            .put("node_failure_code", "APPLICATION_WINDOW_NOT_ACTIVE_NOT_EXECUTED").put("visual_actions_available", true)
            .put("capture_id", "capture").put("mime_type", "image/png").put("data_base64", "native-png")
        fun flag(name: String = "screen", output: String? = result.toString(), args: String = """{"operation":"observe"}""") =
            mapped(message(MessageBlock.Tool(ToolInvocation(ToolCallId("capture"), name, args), output)))
                .workProcess!!.segments.single().steps.single().hasScreenScreenshot
        assertTrue(flag())
        assertFalse(flag(name = "other")); assertFalse(flag(output = null))
        assertFalse(flag(output = """{"observation_id":"nodes","nodes":[]}"""))
        assertFalse(flag(args = """{"operation":"observe","observation_id":"capture"}"""))
        for (key in listOf("screen_read_mode", "node_tree_available", "node_failure_code", "visual_actions_available", "capture_id", "data_base64")) {
            assertFalse(flag(output = org.json.JSONObject(result.toString()).apply { remove(key) }.toString()))
        }
        assertTrue(flag(output = null, args = """{"operation":"screenshot"}"""))
    }

    @Test fun singleTextRemapsUseTheCurrentVisibleStringInBothHistoryPaths() {
        val prompt = "合成问题🙂".repeat(128)
        val user = message(text("prompt", prompt)).copy(id = MessageId("u"), role = Message.USER_ROLE)
        val cache = ToolPresentationCache()
        for (body in listOf("合成回复".repeat(256), "合成回复".repeat(256) + "续")) {
            val reply = message(text("body", body), status = RunStatus.RUNNING)
            val rows = listOf(user, reply)
            val window = app.daiyu.android.storage.MessageDisplayWindow(rows.mapIndexed { i, m ->
                (i + 1L) to app.daiyu.android.storage.MessageDisplayRow(m.id, m.conversationId, m.runId,
                    m.role, m.blocks, m.status, m.error, m.createdAt, emptyList())
            })
            val full = ChatTurnMapper.map(rows, presentations = cache)
            val display = ChatTurnMapper.mapDisplay(window, presentations = cache)
            assertEquals(full, display)
            for (turns in listOf(full, display)) {
                assertSame(prompt, (turns.first() as ChatTurnUi.User).text)
                val tail = turns.last() as ChatTurnUi.Assistant
                assertSame(body, tail.finalText)
                assertSame(body, tail.finalContent.single().text)
                assertEquals(RunStatus.RUNNING, tail.status)
                assertNull(tail.workProcess)
                assertTrue(tail.content.isEmpty())
            }
        }
    }

    @Test fun equalToolsInJoinedSegmentsKeepExactSourcesAndFreshReceipts() {
        val a = tool("reused")
        val b = a.copy()
        val first = message(a)
        val second = message(b)
        val other = message(a.copy()).copy(runId = RunId("other"))
        val cache = ToolPresentationCache()
        for (current in listOf(WorkStepState.PENDING, WorkStepState.OK)) {
            val turns = ChatTurnMapper.map(listOf(first, second, other), presentations = cache,
                toolState = { source, block ->
                    assertSame(block, source.blocks.single())
                    when {
                        source === first -> WorkStepState.FAILED
                        source === second -> current
                        source === other -> WorkStepState.UNKNOWN
                        else -> error("Unexpected source")
                    }
                }).filterIsInstance<ChatTurnUi.Assistant>()
            assertEquals(listOf(listOf(0, 1), listOf(0)), turns.map { it.sourceSegmentIndices })
            val steps = turns.flatMap { it.workProcess!!.segments.flatMap { segment -> segment.steps } }
            assertEquals(listOf(WorkStepState.FAILED, current, WorkStepState.UNKNOWN), steps.map { it.state })
            assertEquals(3, steps.map { it.renderKey }.distinct().size)
        }
    }

    @Test fun displayToolOccurrencesStayLinearWithRepeatedIdsAndReconnects() {
        for (count in listOf(64, 512)) {
            val calls = List(count) { tool("repeat-${it % 7}") }
            var reads = 0
            val blocks = object : AbstractList<MessageBlock>() {
                override val size get() = calls.size
                override fun get(index: Int): MessageBlock { reads++; return calls[index] }
            }
            val original = message(*calls.toTypedArray())
            val row = app.daiyu.android.storage.MessageDisplayRow(original.id, original.conversationId, original.runId,
                original.role, blocks, original.status, null, null, emptyList())
            val window = app.daiyu.android.storage.MessageDisplayWindow(listOf(1L to row))
            val anchor = app.daiyu.android.timeline.TimelineAnchor("conversation", "run", "assistant", 0)
            val cut = app.daiyu.android.timeline.ChatTimelineEntry.Reconnect("cut", anchor, 1L,
                "succeeded", 2L, "NETWORK", 0, "model", app.daiyu.android.timeline.ReconnectPosition(8))
            val cache = ToolPresentationCache()
            val expected = (ChatTurnMapper.map(listOf(original), presentations = cache).single() as ChatTurnUi.Assistant)
                .workProcess!!.segments.single().steps.map { it.renderKey }
            assertEquals(count, expected.toSet().size)
            // The former prefix lookup alone, on the same synthetic list, as a reference.
            reads = 0
            calls.forEachIndexed { index, target ->
                val occurrence = blocks.asSequence().takeWhile { it !== target }
                    .filterIsInstance<MessageBlock.Tool>().count { it.invocation.id == target.invocation.id }
                assertEquals(index / 7, occurrence)
            }
            val prefixReads = reads
            assertEquals(count * (count + 1) / 2, prefixReads)
            reads = 0
            val turn = ChatTurnMapper.mapDisplay(window, presentations = cache,
                reconnects = listOf(cut)).single() as ChatTurnUi.Assistant
            val visits = reads
            assertEquals(expected, turn.workProcess!!.segments.single().steps.map { it.renderKey })
            assertEquals(expected, turn.reconnectSource!!.content.filterIsInstance<MessageContentUi.Tool>().map { it.step.renderKey })
            // Count synthetic list accesses, not elapsed time. Includes both complete projections.
            println("DISPLAY_TOOL_READS blocks=$count oldLookup=$prefixReads fullDisplay=$visits")
            assertTrue("$visits reads for $count blocks", visits in count..(24 * count))
        }
    }

    @Test fun displayOccurrenceIndexesBelongToTheirActualCoordinateLists() {
        val a = tool("same")
        val b = a.copy()
        val c = a.copy()
        val row = app.daiyu.android.storage.MessageDisplayRow(MessageId("assistant"), ConversationId("conversation"),
            RunId("run"), Message.ASSISTANT_ROLE, listOf(a, b, a, c), RunStatus.COMPLETED, null, null, emptyList(),
            coordinateBlocks = listOf(a.copy(), b.copy(), a.copy(), c.copy()))
        val anchor = app.daiyu.android.timeline.TimelineAnchor("conversation", "run", "assistant", 0)
        val cut = app.daiyu.android.timeline.ChatTimelineEntry.Reconnect("split", anchor, 1L, "succeeded", 2L,
            "NETWORK", 0, "model", app.daiyu.android.timeline.ReconnectPosition(2))
        val turn = ChatTurnMapper.mapDisplay(app.daiyu.android.storage.MessageDisplayWindow(listOf(1L to row)),
            reconnects = listOf(cut)).single() as ChatTurnUi.Assistant
        val keys = turn.reconnectSource!!.content.filterIsInstance<MessageContentUi.Tool>().map { it.step.renderKey }
        assertEquals(4, keys.toSet().size)
        assertEquals(listOf(keys[0], keys[1], keys[0], keys[3]),
            turn.workProcess!!.segments.single().steps.map { it.renderKey })
    }

    @Test fun groupedStepsRespectEmptyReasoningGroupsAndNeverMutateEarlierTurns() {
        fun thought(id: String, at: Int) = app.daiyu.android.domain.ReportedReasoning(id, id, blockOffset = at)
        val thoughts = listOf(thought("first", 2), thought("second", 2), thought("tail", 5))
        val row = message(tool("a"), tool("b"), tool("c"), text("middle", "between"), tool("d"),
            status = RunStatus.RUNNING).copy(reportedReasoning = thoughts)
        val cache = ToolPresentationCache()
        fun render(source: Message, state: WorkStepState) = ChatTurnMapper.map(listOf(source), presentations = cache,
            toolReceipt = { _, _ -> ToolReceiptUi(state) }).single() as ChatTurnUi.Assistant
        val first = render(row, WorkStepState.PENDING)
        val second = render(row.copy(blocks = row.blocks + tool("e")), WorkStepState.OK)
        val before = first.workProcess!!.segments
        val after = second.workProcess!!.segments
        assertEquals(thoughts, before.mapNotNull { it.reasoning })
        assertEquals(listOf(listOf("a", "b"), emptyList(), listOf("c", "d"), emptyList()),
            before.map { group -> group.steps.map { it.id } })
        assertEquals(listOf(2, 0, 2, 1), after.map { it.steps.size })
        assertTrue(before.flatMap { it.steps }.all { it.state == WorkStepState.PENDING })
        assertTrue(after.flatMap { it.steps }.all { it.state == WorkStepState.OK })
        assertEquals(after.flatMap { it.steps }, second.content.filterIsInstance<MessageContentUi.Tool>().map { it.step })
    }

    @Test fun textOnlyHasNoWorkCardAndPreservesAllText() {
        val turn = mapped(message(text("a", "Hello"), text("b", "world")))
        assertNull(turn.workProcess)
        assertEquals("Hello\n\nworld", turn.finalText)
        assertEquals(RunStatus.COMPLETED, turn.status)
    }

    @Test fun allProseStaysOutsideTheCardAndAllToolsStayInside() {
        val original = message(text("a", "First I search"), tool("one"), tool("two"),
            text("b", "Then I check"), tool("three"), text("c", "The answer"))
        val turn = mapped(original)
        val work = turn.workProcess!!
        assertEquals("Then I check\n\nThe answer", turn.finalText)
        assertEquals(MessageQuote("助手", "First I search\n\nThen I check\n\nThe answer", extras = "t"), turn.messageQuote())
        assertEquals(listOf("First I search"), turn.leadingContent.map { it.text })
        assertTrue(work.segments.none { it.narration != null })
        assertEquals(listOf("one", "two", "three"), work.segments.flatMap { it.steps }.map { it.id })
        assertTrue(work.segments.flatMap { it.steps }.all { it.state == WorkStepState.UNKNOWN })
        assertEquals(6, original.blocks.size)
    }

    @Test fun repeatedProviderToolIdsStillHaveDistinctWorkflowIdentities() {
        val turn = mapped(message(tool("same", "first"), tool("same", "second")))
        val steps = turn.workProcess!!.segments.flatMap { it.steps }
        assertEquals(listOf("same", "same"), steps.map { it.id })
        assertEquals(2, steps.map { it.renderKey }.toSet().size)
        assertNotEquals(steps[0].renderKey, steps[1].renderKey)
        assertEquals(listOf("tool:${steps[0].renderKey}", "tool:${steps[1].renderKey}"),
            turn.workflowContent().steps.map { it.workflowKey(0) })
    }

    @Test fun publicationSharesExpandedRowsWithoutLosingOwnersOrToolOccurrences() {
        val first = tool("same", "first")
        val second = tool("same", "second")
        val owner = message().copy(historySegments = listOf(
            MessageHistorySegment(MessageId("assistant"), Message.ASSISTANT_ROLE, listOf(first)),
            MessageHistorySegment(MessageId("supplement"), Message.USER_ROLE, listOf(text("q", "question"))),
            MessageHistorySegment(MessageId("assistant"), Message.ASSISTANT_ROLE, listOf(second)),
        ))
        val publication = ChatTurnMapper.Publication(listOf(owner))
        assertEquals(listOf("assistant", "supplement", "assistant"), publication.history.map { it.id.value })
        val tools = RetainedToolOutcomes.sources(publication.messages).single().tools
        assertSame(first, tools[0]); assertSame(second, tools[1])
        val seen = mutableListOf<Message>()
        val turns = ChatTurnMapper.map(publication, toolReceipt = { source, _ -> seen.add(source); null })
        assertTrue(seen.any { it === publication.history.first() })
        assertTrue(seen.any { it === publication.history.last() })
        assertEquals(ChatTurnMapper.map(listOf(owner)).map { it.listKey }, turns.map { it.listKey })
    }

    @Test fun receiptStateRemainsBoundWhenRepeatedToolIdsCrossHistorySegments() {
        val owner = message().copy(historySegments = listOf(
            MessageHistorySegment(MessageId("assistant"), Message.ASSISTANT_ROLE, listOf(tool("same", "first"))),
            MessageHistorySegment(MessageId("supplement"), Message.USER_ROLE, listOf(text("question", "Question"))),
            MessageHistorySegment(MessageId("assistant"), Message.ASSISTANT_ROLE, listOf(tool("same", "second"))),
        ))
        val turns = ChatTurnMapper.map(listOf(owner), toolState = { source, _ ->
            if (source.blocks.filterIsInstance<MessageBlock.Tool>().single().result == "first") {
                WorkStepState.OK
            } else {
                WorkStepState.FAILED
            }
        })
        val assistants = turns.filterIsInstance<ChatTurnUi.Assistant>()
        assertEquals(2, assistants.size)
        assertEquals(listOf(WorkStepState.OK, WorkStepState.FAILED),
            assistants.flatMap { it.workProcess!!.segments.flatMap { segment -> segment.steps } }.map { it.state })
    }

    @Test fun receiptStateRemainsBoundToEachDistinctToolBlock() {
        val first = tool("first", "one")
        val second = tool("second", "two")
        val turn = ChatTurnMapper.map(listOf(message(first, second)), toolState = { _, block ->
            if (block.invocation.id.value == "first") WorkStepState.OK else WorkStepState.FAILED
        }).single() as ChatTurnUi.Assistant
        assertEquals(listOf(WorkStepState.OK, WorkStepState.FAILED),
            turn.workProcess!!.segments.flatMap { it.steps }.map { it.state })
    }

    @Test fun pendingToolIsPendingOnlyWhileRunning() {
        for (status in RunStatus.entries) {
            val turn = mapped(message(tool("one", null), status = status))
            val work = turn.workProcess!!
            assertEquals(status == RunStatus.RUNNING, work.running)
            assertEquals(if (status == RunStatus.RUNNING) WorkStepState.PENDING else WorkStepState.UNKNOWN,
                work.segments.single().steps.single().state)
            assertEquals("", turn.finalText)
        }
    }

    @Test fun errorPrefixesAndEmptyResultsWithoutReceiptsStayUnknown() {
        listOf("ERROR: not found", "  error timeout", "失败：访问被拒绝", "", "  ").forEach { result ->
            val turn = mapped(message(tool("one", result), text("a", "Done")))
            assertEquals(WorkStepState.UNKNOWN, turn.workProcess!!.segments.single().steps.single().state)
            assertEquals("已完成", turn.workProcess.summary)
        }
    }

    @Test fun structuredFailureNeedsTrustedReceiptFlagAndDoesNotParseArbitraryJson() {
        val original = message(tool("one", "{\"ok\":false,\"error\":\"permission_denied\"}"), text("answer", "done"))
        assertEquals(WorkStepState.UNKNOWN, mapped(original).workProcess!!.segments.single().steps.single().state)
        val failed = ChatTurnMapper.map(listOf(original), confirmedToolError = { _, _ -> true })
            .single() as ChatTurnUi.Assistant
        assertEquals(WorkStepState.FAILED, failed.workProcess!!.segments.single().steps.single().state)
        assertEquals("已完成", failed.workProcess.summary)
        val unknown = ChatTurnMapper.map(listOf(original), confirmedToolError = { _, _ -> null })
            .single() as ChatTurnUi.Assistant
        assertEquals(mapped(original), unknown)
    }

    @Test fun retainsTrailingToolInsteadOfDroppingIt() {
        val turn = mapped(message(tool("one"), text("answer", "Partial answer"), tool("two", null), status = RunStatus.RUNNING))
        assertEquals("Partial answer", turn.finalText)
        assertTrue(turn.workProcess!!.segments.none { it.narration != null })
        assertEquals(listOf("one", "two"), turn.workProcess!!.segments.flatMap { it.steps }.map { it.id })
        assertEquals(WorkStepState.PENDING, turn.workProcess.segments.last().steps.last().state)
    }

    @Test fun userUnknownRoleTimestampAndErrorAreMappedWithoutAndroid() {
        val user = message(text("user", "Question")).copy(id = MessageId("user"), role = Message.USER_ROLE)
        val assistant = message().copy(status = RunStatus.FAILED, error = "Offline")
        val ignored = user.copy(role = "system")
        val turns = ChatTurnMapper.map(listOf(user, assistant, ignored), timestamp = { "12:34" })
        assertEquals(2, turns.size)
        val userTurn = turns.first() as ChatTurnUi.User
        assertEquals("user", userTurn.id)
        assertEquals("Question", userTurn.text)
        assertEquals("12:34", userTurn.timestamp)
        assertEquals("turn:12:conversation3:run4:user1:0", userTurn.listKey)
        assertEquals("12:34", turns.last().timestamp)
        assertEquals("Offline", (turns.last() as ChatTurnUi.Assistant).error)
    }

    @Test fun rawIdsCannotCollideWithLegacyOrCurrentSyntheticKeys() {
        val owner = message(text("answer", "Answer"))
        val singleKey = mapped(owner).listKey
        // The first id collided with the old global-index key for the first owner segment.
        // The second guards against mixing raw ids with even the new encoded keys.
        val legacyAlias = owner.copy(id = MessageId("conversation:run:assistant:0"))
        val encodedAlias = owner.copy(id = MessageId(singleKey))
        val messages = listOf(owner, owner, legacyAlias, encodedAlias)
        val turns = ChatTurnMapper.map(messages)

        assertEquals(turns.size, turns.map { it.listKey }.toSet().size)
        assertEquals(singleKey, turns.first().listKey)
        assertEquals(listOf(owner.id.value, legacyAlias.id.value, encodedAlias.id.value), turns.map { it.id })
        assertEquals(4, turns.filterIsInstance<ChatTurnUi.Assistant>().flatMap { it.sourceListKeys }.toSet().size)
        assertTrue(turns.all { it.listKey != it.id })
    }

    @Test fun identityEncodingIsUnambiguousForColonsAndLengthMarkers() {
        val identities = listOf(
            Triple("a:b", "c", "d"),
            Triple("a", "b:c", "d"),
            Triple("a", "b", "c:d"),
            Triple("1:a", "2:b", "3:c"),
            Triple("1", "a:2", "b:3:c"),
            Triple("会话:12:", "run:1:0", "turn:3:消息"),
        )
        val messages = identities.map { (conversation, run, id) ->
            message().copy(conversationId = ConversationId(conversation), runId = RunId(run), id = MessageId(id))
        }
        val turns = ChatTurnMapper.map(messages)

        assertEquals(messages.size, turns.map { it.listKey }.toSet().size)
        // Each different full identity starts at its own segment zero, even with shared ids.
        assertEquals(messages.map { mapped(it).listKey }, turns.map { it.listKey })
        assertEquals(messages.map { it.id.value }, turns.map { it.id })
    }

    private fun segmentedOwner() = message().copy(historySegments = listOf(
        MessageHistorySegment(MessageId("assistant"), Message.ASSISTANT_ROLE, listOf(text("before", "Before"))),
        MessageHistorySegment(MessageId("supplement"), Message.USER_ROLE, listOf(text("question", "Question"))),
        MessageHistorySegment(MessageId("assistant"), Message.ASSISTANT_ROLE, listOf(text("after", "After"))),
        MessageHistorySegment(MessageId("assistant"), Message.ASSISTANT_ROLE, listOf(text("final", "Final"))),
    ))

    @Test fun continuedReplyAndLegacyClockMatchAcrossBothDisplayPaths() {
        for (reply in listOf(100L, 350L)) {
            val source = segmentedOwner()
            val owner = source.copy(createdAt = 100L, historySegments = source.historySegments.mapIndexed { i, segment ->
                segment.copy(createdAt = when (i) { 0 -> 100L; 1 -> 200L; else -> reply })
            })
            val row = app.daiyu.android.storage.MessageDisplayRow(owner.id, owner.conversationId, owner.runId,
                owner.role, owner.blocks, owner.status, null, owner.createdAt, owner.historySegments.map {
                    app.daiyu.android.storage.MessageDisplaySegment(it.messageId, it.role, it.blocks, it.createdAt, emptyList())
                })
            val window = app.daiyu.android.storage.MessageDisplayWindow(listOf(1L to row))
            val expected = listOf("100", "200", if (reply == 100L) "" else "350")
            val full = ChatTurnMapper.map(listOf(owner), timestamp = { it.createdAt.toString() })
            val archived = ChatTurnMapper.mapDisplay(window, timestamp = { it.toString() })
            assertEquals(expected, full.map { it.timestamp })
            assertEquals(expected, archived.map { it.timestamp })
            assertEquals(full.map { it.listKey }, archived.map { it.listKey })
        }
    }

    @Test fun onlyMountedEmbeddedUsersSuppressPhysicalRowsAcrossThePageCut() {
        val owner = segmentedOwner()
        val embedded = ChatTurnMapper.map(listOf(owner))
        val part = owner.historySegments[1]
        val user = Message(part.messageId, owner.conversationId, owner.runId, part.role, part.blocks, RunStatus.COMPLETED)
        val recent = ChatTurnMapper.map(listOf(user, user.copy(runId = RunId("other")), user.copy(id = MessageId("later"))))
        val row = app.daiyu.android.storage.ChatHistoryIndex.Row(1L, owner.id.value, owner.runId.value, owner.role,
            1L, owner.historySegments.map { it.messageId.value }, embedded.first().listKey)
        val index = app.daiyu.android.storage.ChatHistoryIndex(owner.conversationId, listOf(row))
        fun archive(turns: List<ChatTurnUi>) = IndexedChatHistory.prepare(index, 1, {}, load = {
            IndexedChatHistory.Content(turns, emptyList(), emptyMap(), emptyList(), 1L)
        }, detail = { _, _ -> null })
        val history = archive(embedded)
        assertSame(recent, history.recentTurns(0, recent))
        assertSame(recent, archive(embedded.filterIsInstance<ChatTurnUi.Assistant>()).recentTurns(1, recent))
        assertEquals(recent.drop(1), history.recentTurns(1, recent))
        assertSame(embedded, history.recentTurns(1, embedded))
        assertSame(recent, history.visibleSuffix(1).recentTurns(0, recent))
    }

    @Test fun committedCompressionSealsOnlyThePrefixOfAnActiveRun() {
        val owner = message(status = RunStatus.RUNNING).copy(historySegments = listOf(
            MessageHistorySegment(MessageId("assistant"), Message.ASSISTANT_ROLE,
                listOf(text("leading", "Already visible"), tool("one"), text("body", "Before compression"))),
            MessageHistorySegment(MessageId("assistant"), Message.ASSISTANT_ROLE, listOf(text("new", "After compression"))),
        ))
        val key = app.daiyu.android.timeline.TimelineAnchor(owner.conversationId.value, owner.runId.value, owner.id.value, 0).listKey
        val rows = ChatTurnMapper.withStreamingOwner(ChatTurnMapper.map(listOf(owner), boundariesAfter = setOf(key)), owner)
            .filterIsInstance<ChatTurnUi.Assistant>()
        assertEquals(2, rows.size)
        assertEquals(key, rows.first().listKey)
        assertTrue(rows.first().workflowPrefixSealed)
        assertFalse(rows.first().isStreaming)
        assertEquals(false, rows.first().workflowContent().work?.running)
        assertEquals("Before compression", rows.first().workflowContent().body.single().let { (it as MessageContentUi.Text).text })
        assertFalse(rows.last().workflowPrefixSealed)
        assertTrue(rows.last().isStreaming)
        assertNull(presentationReply(rows.take(1)))
        assertEquals(rows.last(), presentationReply(rows))
    }

    @Test fun compressionProgressDecoratesAMergedWorkflowWithoutCreatingAnotherRow() {
        val owner = segmentedOwner()
        val timeline = emptyList<app.daiyu.android.timeline.ChatTimelineEntry>()
        val turns = ChatTurnMapper.map(listOf(owner), boundariesAfter = app.daiyu.android.timeline.workflowBoundaries(timeline))
        val last = turns.last() as ChatTurnUi.Assistant
        val anchor = app.daiyu.android.timeline.TimelineAnchor(owner.conversationId.value, owner.runId.value, owner.id.value, 2)
        assertNotEquals(last.listKey, anchor.listKey)
        assertTrue(anchor.listKey in last.sourceListKeys)
        val waiting = app.daiyu.android.timeline.CompressionActivity("compression", owner.conversationId.value,
            0, null, waiting = true, anchor = anchor)
        val running = waiting.copy(waiting = false, messages = 4)
        for (activity in listOf(waiting, running)) {
            assertEquals(mapOf(last.listKey to listOf(activity)), compressionNoticesForTurns(turns, listOf(activity), timeline))
        }
        val completed = app.daiyu.android.timeline.ChatTimelineEntry.Compression(waiting.id, anchor,
            1, "summary", null, 4, null, null)
        val failed = completed.copy(failure = "no safe range")
        assertTrue(app.daiyu.android.timeline.workflowBoundaries(listOf(failed)).isEmpty())
        assertEquals(setOf(anchor.listKey), app.daiyu.android.timeline.workflowBoundaries(listOf(completed)))
        assertTrue(compressionNoticesForTurns(turns, listOf(running), listOf(completed)).isEmpty())
    }

    @Test fun prependingEarlierOwnersKeepsExistingSegmentKeysStable() {
        val visible = listOf(segmentedOwner(), message().copy(id = MessageId("later")))
        val before = ChatTurnMapper.map(visible)
        val earlier = listOf(
            message().copy(runId = RunId("earlier:run")), // Same raw id, different owner identity.
            message().copy(conversationId = ConversationId("earlier:conversation")),
        )
        val after = ChatTurnMapper.map(earlier + visible)

        assertEquals(before.map { it.listKey }, after.drop(earlier.size).map { it.listKey })
        assertEquals(before.map { it.id }, after.drop(earlier.size).map { it.id })
        assertEquals(after.size, after.map { it.listKey }.toSet().size)
    }

    @Test fun multipleSegmentsOfOneOwnerHaveUniqueStableKeysAndOriginalActionIds() {
        val owner = segmentedOwner()
        val turns = ChatTurnMapper.map(listOf(owner))
        val assistantTurns = turns.filterIsInstance<ChatTurnUi.Assistant>()

        assertEquals(listOf("assistant", "supplement", "assistant"), turns.map { it.id })
        assertEquals(3, turns.map { it.listKey }.toSet().size)
        assertEquals(listOf("0", "1", "2").map { "turn:12:conversation3:run9:assistant1:$it" },
            assistantTurns.flatMap { it.sourceListKeys })
        assertEquals(listOf(0, 1), assistantTurns.map { it.segmentIndex })
        assertEquals("turn:12:conversation3:run9:assistant1:2", assistantTurns.last().actionKey)
        assertEquals(turns.map { it.listKey }, ChatTurnMapper.map(listOf(owner), timestamp = { "different timestamp" }).map { it.listKey })
    }

    @Test fun emptyListIsEmptyAndToolFirstCreatesOneSegment() {
        assertTrue(ChatTurnMapper.map(emptyList()).isEmpty())
        val turn = mapped(message(tool("one"), text("answer", "Answer")))
        assertNull(turn.workProcess!!.segments.single().narration)
        assertEquals("Answer", turn.finalText)
    }
    private fun question(id: String) = MessageBlock.Tool(
        ToolInvocation(ToolCallId(id), "ask_user", "{}"), null,
    )

    @Test fun dedicatedQuestionUsesSourceOrderWithoutImageAndMissingProjectionKeepsFallback() {
        val original = message(text("before", "Before"), question("q"), tool("ordinary"), text("after", "After"))
        val fallback = mapped(original)
        assertTrue(fallback.content.isEmpty())
        assertNull(fallback.workProcess!!.segments.flatMap { it.steps }.first().dedicatedKey)
        val turn = ChatTurnMapper.map(listOf(original), dedicatedTool = { _, block ->
            if (block.invocation.id.value == "q") "validated-question" else null
        }).single() as ChatTurnUi.Assistant
        assertEquals(listOf("Before", "q", "ordinary", "After"), turn.content.map { block -> when (block) {
            is MessageContentUi.Text -> block.text
            is MessageContentUi.Tool -> block.step.toolCallId
            is MessageContentUi.Image -> "image"
            is MessageContentUi.Video -> "video"
                is MessageContentUi.Reasoning -> "reasoning"
        } })
        val steps = turn.content.filterIsInstance<MessageContentUi.Tool>().map { it.step }
        assertEquals("validated-question", steps.first().dedicatedKey)
        assertNull(steps.last().dedicatedKey)
        assertEquals(WorkStepOwnerUi("conversation", "run", "assistant"), steps.first().owner)
        assertEquals(original, message(text("before", "Before"), question("q"), tool("ordinary"), text("after", "After")))
    }

    @Test fun dedicatedProjectionOnlyMatchesExactOwnerAndCallAcrossHistorySegments() {
        val original = message().copy(historySegments = listOf(
            MessageHistorySegment(MessageId("assistant"), Message.ASSISTANT_ROLE, listOf(question("first"))),
            MessageHistorySegment(MessageId("supplement"), Message.USER_ROLE, listOf(text("u", "Supplement"))),
            MessageHistorySegment(MessageId("assistant"), Message.ASSISTANT_ROLE, listOf(question("second"))),
        ))
        val otherRun = message(question("first")).copy(runId = RunId("other-run"))
        val turns = ChatTurnMapper.map(listOf(original, otherRun), dedicatedTool = { owner, block ->
            if (owner.conversationId.value == "conversation" && owner.runId.value == "run" &&
                owner.id.value == "assistant") "key-${block.invocation.id.value}" else null
        }).filterIsInstance<ChatTurnUi.Assistant>()
        assertEquals(listOf("first", "second"), turns.take(2).flatMap { it.content }
            .filterIsInstance<MessageContentUi.Tool>().map { it.step.toolCallId })
        assertEquals(listOf("key-first", "key-second"), turns.take(2).flatMap { it.content }
            .filterIsInstance<MessageContentUi.Tool>().map { it.step.dedicatedKey })
        assertEquals(listOf(0, 1), turns.take(2).map { it.segmentIndex })
        assertTrue(turns.last().content.isEmpty())
        assertNull(turns.last().workProcess!!.segments.single().steps.single().dedicatedKey)
    }


    @Test fun streamingOwnerMarksOnlyItsLastExactHistorySegmentAndCanBeClearedWithoutRows() {
        val active = message(text("live", "answer"), status = RunStatus.RUNNING)
        val history = ChatTurnMapper.map(listOf(active.copy(blocks = listOf(text("old", "before"))), active))
        val live = ChatTurnMapper.withStreamingOwner(history, active)
        assertEquals(listOf(true), live.filterIsInstance<ChatTurnUi.Assistant>().map { it.isStreaming })
        assertEquals(listOf(0, 1), (live.single() as ChatTurnUi.Assistant).sourceSegmentIndices)
        assertEquals(history.map { it.listKey }, live.map { it.listKey })
        val paused = ChatTurnMapper.withStreamingOwner(live, null)
        assertTrue(paused.filterIsInstance<ChatTurnUi.Assistant>().none { it.isStreaming })
        assertEquals(history, paused)
    }

    @Test fun streamingOwnerNeverBorrowsSameMessageIdFromAnotherRunOrConversation() {
        val active = message(text("live", "answer"), status = RunStatus.RUNNING)
        val turns = ChatTurnMapper.map(listOf(active))
        for (wrong in listOf(active.copy(runId = RunId("other-run")),
            active.copy(conversationId = ConversationId("other-conversation")), active.copy(status = RunStatus.COMPLETED))) {
            assertTrue(ChatTurnMapper.withStreamingOwner(turns, wrong).filterIsInstance<ChatTurnUi.Assistant>().none { it.isStreaming })
        }
    }

    @Test fun admittingUserSealsOldWorkflowWhileSameRunRemainsActive() {
        val active = message(tool("old"), status = RunStatus.RUNNING)
        val prior = mapped(active)
        val sealed = active.copy(historySegments = listOf(
            MessageHistorySegment(active.id, Message.ASSISTANT_ROLE, active.blocks),
            MessageHistorySegment(MessageId("queued"), Message.USER_ROLE, listOf(text("queued", "continue"))),
            MessageHistorySegment(active.id, Message.ASSISTANT_ROLE, listOf(tool("new"))),
        ))
        val turns = ChatTurnMapper.map(listOf(sealed))
        val old = turns.first() as ChatTurnUi.Assistant
        assertEquals(prior.listKey, old.listKey)
        assertEquals(RunStatus.RUNNING, old.status)
        assertFalse(old.workProcess!!.running)
        assertEquals("queued", turns[1].id)
        assertTrue((turns.last() as ChatTurnUi.Assistant).workProcess!!.running)
    }

    @Test fun settledToolProjectionVisitsEachUnchangedStepOnlyOnce() {
        for (count in listOf(64, 512)) {
            val blocks = List(count) { tool("call-$it") }
            val live = message(*blocks.toTypedArray(), status = RunStatus.RUNNING)
            val turn = mapped(live)
            val work = checkNotNull(turn.workProcess)
            val group = work.segments.single()
            var reads = 0
            val counted = object : AbstractList<WorkStepUi>() {
                override val size get() = group.steps.size
                override fun get(index: Int): WorkStepUi { reads++; return group.steps[index] }
            }
            val turns = listOf(turn.copy(workProcess = work.copy(segments = listOf(group.copy(steps = counted)))))
            // Reference only the former list passes for settled steps: collect keys, map, compare.
            val keys = mutableSetOf<String>()
            counted.forEach { keys += it.renderKey }
            assertEquals(count, keys.size)
            assertEquals(counted.map { it }, counted)
            val previousReads = reads
            reads = 0
            assertSame(turns, RunningTerminalTargets.project(turns, live, emptyMap()))
            println("SETTLED_STEP_READS steps=$count oldPasses=$previousReads newProjection=$reads")
            assertEquals(count * 3, previousReads)
            assertEquals(count, reads)
        }
    }

    @Test fun liveTimingCopiesOnlyAffectedBranchesAndClearsAfterTheLastResult() {
        val a = ToolInvocation(ToolCallId("a"), "wait_seconds", """{"seconds":1}""")
        val b = a.copy(id = ToolCallId("b"))
        val live = message(tool("done"), MessageBlock.Tool(a), text("middle", "text"), MessageBlock.Tool(b),
            status = RunStatus.RUNNING)
        val anchor = app.daiyu.android.timeline.TimelineAnchor("conversation", "run", "assistant", 0)
        val cut = app.daiyu.android.timeline.ChatTimelineEntry.Reconnect("cut", anchor, 1L, "succeeded", 2L,
            "NETWORK", 0, "model", app.daiyu.android.timeline.ReconnectPosition(1))
        val prior = mapped(message(tool("older")).copy(id = MessageId("prior")))
        val initial = listOf(prior) + ChatTurnMapper.map(listOf(live), reconnects = listOf(cut))
        val timings = mapOf(a to app.daiyu.android.domain.runtime.WaitTiming(11L),
            b to app.daiyu.android.domain.runtime.WaitTiming(22L))
        val running = RunningTerminalTargets.project(initial, live, emptyMap(), timings)
        assertSame(prior, running.first())
        assertSame(running, RunningTerminalTargets.project(running, live, emptyMap(), timings))
        fun allSteps(rows: List<ChatTurnUi>): List<List<WorkStepUi>> {
            val tail = rows.last() as ChatTurnUi.Assistant
            return listOf(tail.workProcess!!.segments.single().steps,
                tail.content.filterIsInstance<MessageContentUi.Tool>().map { it.step },
                tail.reconnectSource!!.content.filterIsInstance<MessageContentUi.Tool>().map { it.step })
        }
        val settled = live.copy(blocks = live.blocks.map { block ->
            if (block is MessageBlock.Tool) block.copy(result = "done") else block
        })
        val cleared = RunningTerminalTargets.project(running, settled, emptyMap(), timings)
        assertEquals(initial, cleared)
        assertSame(prior, cleared.first())
        for ((before, after) in allSteps(initial).zip(allSteps(running))) {
            assertSame(before.first(), after.first())
            assertEquals(listOf(null, 11L, 22L), after.map { it.waitStartedAtNanos })
            assertTrue(before.all { it.waitStartedAtNanos == null })
        }
        assertSame(cleared, RunningTerminalTargets.project(cleared, null, emptyMap()))
    }

    @Test fun streamingProjectionRetainsUnchangedListAndElementIdentity() {
        val user = message(text("question", "question")).copy(id = MessageId("user"), role = Message.USER_ROLE)
        val active = message(text("answer", "answer"), status = RunStatus.RUNNING)
        val turns = ChatTurnMapper.map(listOf(user, active))
        assertSame(turns, ChatTurnMapper.withStreamingOwner(turns, null))
        val live = ChatTurnMapper.withStreamingOwner(turns, active)
        assertNotSame(turns, live)
        assertSame(turns.first(), live.first())
        assertTrue((live.last() as ChatTurnUi.Assistant).isStreaming)
        assertSame(live, ChatTurnMapper.withStreamingOwner(live, active))
        val paused = ChatTurnMapper.withStreamingOwner(live, null)
        assertNotSame(live, paused)
        assertSame(live.first(), paused.first())
        assertFalse((paused.last() as ChatTurnUi.Assistant).isStreaming)
        assertSame(paused, ChatTurnMapper.withStreamingOwner(paused, null))
        val next = active.copy(id = MessageId("next"))
        val pair = ChatTurnMapper.map(listOf(active, next))
        val first = ChatTurnMapper.withStreamingOwner(pair, active)
        val switched = ChatTurnMapper.withStreamingOwner(first, next)
        assertEquals(listOf(false, true), switched.filterIsInstance<ChatTurnUi.Assistant>().map { it.isStreaming })
        assertSame(switched, ChatTurnMapper.withStreamingOwner(switched, next))
    }

    @Test fun outstandingReceiptReadNeverHidesGrowingTextOrInventsToolSuccess() {
        val completed = tool("completed", "{\"ok\":true}")
        val pending = tool("pending", null)
        val cache = ToolPresentationCache()
        repeat(100) { tick ->
            val value = message(completed, pending, text("answer", "stream-$tick"), status = RunStatus.RUNNING)
            val turn = ChatTurnMapper.map(listOf(value), presentations = cache,
                toolReceipt = { _, _ -> null }).single() as ChatTurnUi.Assistant
            assertEquals("stream-$tick", turn.finalText)
            assertEquals(listOf(WorkStepState.UNKNOWN, WorkStepState.PENDING),
                turn.workProcess!!.segments.flatMap { it.steps }.map { it.state })
        }
        val value = message(completed, pending, text("answer", "stream-100"), status = RunStatus.RUNNING)
        val ready = ChatTurnMapper.map(listOf(value), presentations = cache, toolReceipt = { _, block ->
            if (block.invocation.id == completed.invocation.id) ToolReceiptUi(WorkStepState.NOT_EXECUTED) else null
        }).single() as ChatTurnUi.Assistant
        assertEquals("stream-100", ready.finalText)
        assertEquals(WorkStepState.NOT_EXECUTED, ready.workProcess!!.segments.flatMap { it.steps }.first().state)
    }

    @Test fun displayQuestionAndFullMessageKeepDedicatedReceiptAndBodyActionsEquivalent() {
        val call = MessageBlock.Tool(ToolInvocation(ToolCallId("question"), "ask_user", "{}"), null)
        val original = message(call, status = RunStatus.STOPPED).copy(error = "interrupted")
        val row = app.daiyu.android.storage.MessageDisplayRow(original.id, original.conversationId, original.runId,
            original.role, original.blocks, original.status, original.error, null, emptyList())
        val window = app.daiyu.android.storage.MessageDisplayWindow(listOf(1L to row))
        val owner = WorkStepOwnerUi("conversation", "run", "assistant")
        val receipt = ToolReceiptUi(WorkStepState.UNKNOWN)
        val expected = ChatTurnMapper.map(listOf(original), dedicatedTool = { _, _ -> "exact-question" },
            toolReceipt = { _, _ -> receipt }).single() as ChatTurnUi.Assistant
        val actual = ChatTurnMapper.mapDisplay(window, dedicatedTool = { identity, block ->
            assertEquals(owner, identity); assertSame(call, block); "exact-question"
        }, toolReceipt = { identity, _ -> assertEquals(owner, identity); receipt }).single() as ChatTurnUi.Assistant
        assertEquals(expected, actual)
        assertFalse(actual.hasBodyTextActions())
        assertEquals("exact-question", actual.workProcess!!.segments.single().steps.single().dedicatedKey)
        assertEquals(WorkStepState.UNKNOWN, actual.workProcess!!.segments.single().steps.single().state)
    }

    @Test fun recoveredQuestionStaysVisibleWithoutMarkingDispatchAsProven() {
        val q = question("recovered")
        val unknown = ToolReceiptUi(WorkStepState.UNKNOWN, dispatched = null)
        val questionOnly = message(q, status = RunStatus.INTERRUPTED)
        fun visible(source: Message, hasProjection: Boolean): AssistantWorkflowContent =
            (ChatTurnMapper.map(listOf(source), dedicatedTool = { _, _ ->
                "recovered-key".takeIf { hasProjection }
            }, toolReceipt = { _, _ -> unknown }).single() as ChatTurnUi.Assistant)
                .workflowContent().withResolvedTerminalCards()

        val resolved = visible(questionOnly, hasProjection = true)
        val shown = resolved.steps.filterIsInstance<MessageContentUi.Tool>().single().step
        assertNotNull(resolved.work)
        assertEquals("recovered", shown.id)
        assertEquals("recovered-key", shown.dedicatedKey)
        assertEquals(WorkStepState.UNKNOWN, shown.state)
        assertTrue(shown.awaitingDispatch)
        assertNull(visible(questionOnly, hasProjection = false).work)
        assertNull(visible(message(tool("ordinary", result = null), status = RunStatus.INTERRUPTED),
            hasProjection = true).work)
    }

    @Test fun displayDedicatedKeysDoNotBorrowEvidenceFromRepeatedCallIds() {
        val oldCall = MessageBlock.Tool(ToolInvocation(ToolCallId("same-call"), "ask_user", "{\"old\":true}"), null)
        val provenCall = MessageBlock.Tool(oldCall.invocation.copy(arguments = "{}"), null)
        val id = MessageId("assistant")
        val row = app.daiyu.android.storage.MessageDisplayRow(id, ConversationId("conversation"),
            RunId("run"), Message.ASSISTANT_ROLE, emptyList(), RunStatus.STOPPED, null, null,
            listOf(app.daiyu.android.storage.MessageDisplaySegment(id, Message.ASSISTANT_ROLE, listOf(oldCall), null, emptyList()),
                app.daiyu.android.storage.MessageDisplaySegment(MessageId("supplement"), Message.USER_ROLE,
                    listOf(text("supplement", "follow up")), null, emptyList()),
                app.daiyu.android.storage.MessageDisplaySegment(id, Message.ASSISTANT_ROLE, listOf(provenCall), null, emptyList())))
        val owner = WorkStepOwnerUi("conversation", "run", id.value)
        val proven = mapOf((owner to provenCall.invocation) to "exact-question")
        val turns = ChatTurnMapper.mapDisplay(app.daiyu.android.storage.MessageDisplayWindow(listOf(1L to row)),
            dedicatedTool = { identity, block -> proven[identity to block.invocation] }).filterIsInstance<ChatTurnUi.Assistant>()
        assertEquals(listOf(null, "exact-question"), turns.map {
            it.workProcess!!.segments.single().steps.single().dedicatedKey
        })
        assertTrue(turns.all { !it.hasBodyTextActions() })
    }

    @Test fun cleanupWarningKeepsConfirmedDeliveryAcrossDrawerAndFullHistoryOnlyForExactOwner() {
        val call = MessageBlock.Tool(ToolInvocation(ToolCallId("files"), "deliver_files", "{}"), "receipt")
        val saved = message(call, text("body", "已交付"))
        val row = app.daiyu.android.storage.MessageDisplayRow(saved.id, saved.conversationId, saved.runId,
            saved.role, saved.blocks, saved.status, null, null, emptyList())
        val receipt = ToolReceiptUi(WorkStepState.OK, ToolActivityUi.SUCCESS)
        val drawer = ChatTurnMapper.mapDisplay(app.daiyu.android.storage.MessageDisplayWindow(listOf(1L to row)),
            toolReceipt = { _, _ -> receipt })
        val full = ChatTurnMapper.map(listOf(saved), toolReceipt = { _, _ -> receipt })
        fun project(rows: List<ChatTurnUi>, warning: Message?) = ChatTurnMapper.withStreamingOwner(rows, null,
            cleanupWarning = warning).single() as ChatTurnUi.Assistant
        for (rows in listOf(drawer, full)) {
            val turn = project(rows, saved)
            assertTrue(turn.cleanupUnconfirmed)
            assertNull(turn.error)
            assertEquals(RunStatus.COMPLETED, turn.status)
            assertTrue(hasDeliveries(turn))
            assertFalse(project(listOf(turn), null).cleanupUnconfirmed)
            assertFalse(project(rows, saved.copy(runId = RunId("other"))).cleanupUnconfirmed)
            assertFalse(project(rows, saved.copy(conversationId = ConversationId("other"))).cleanupUnconfirmed)
            assertFalse(project(rows, saved.copy(status = RunStatus.INTERRUPTED)).cleanupUnconfirmed)
            // Delivery belongs to the confirmed step, not the final status of later work.
            // The placeholder receipt is not a decodable file and must not render a card.
            val interrupted = turn.copy(status = RunStatus.INTERRUPTED)
            assertTrue(hasDeliveries(interrupted))
            assertNull(interrupted.workflowContent().delivery)
        }
        val noReceipt = saved.copy(blocks = listOf(MessageBlock.Tool(call.invocation), text("body", "未交付")),
            status = RunStatus.INTERRUPTED)
        val unconfirmed = ChatTurnMapper.map(listOf(noReceipt), toolReceipt = { _, _ ->
            ToolReceiptUi(WorkStepState.UNKNOWN, ToolActivityUi.INTERRUPTED)
        })
        assertFalse(hasDeliveries(project(unconfirmed, null)))
        assertEquals(project(drawer, saved).listKey, project(full, saved).listKey)
    }

    @Test fun exactFailedReconnectOwnsErrorNoticeWithoutHidingOtherOwners() {
        val error = "PROTOCOL\n\n模型服务未返回兼容的事件流。"
        val failed = message(text("p", "部分正文"), status = RunStatus.FAILED).copy(error = error)
        val reconnect = app.daiyu.android.timeline.ChatTimelineEntry.Reconnect("retry",
            app.daiyu.android.timeline.TimelineAnchor("conversation", "run", "assistant", 0), 1L,
            "failed", 10L, error, 0, "model")
        fun render(entries: List<app.daiyu.android.timeline.ChatTimelineEntry.Reconnect>) =
            ChatTurnMapper.map(listOf(failed), reconnects = entries).single() as ChatTurnUi.Assistant
        assertNull(render(listOf(reconnect)).error)
        assertEquals(error, render(emptyList()).error)
        assertEquals(error, render(listOf(reconnect.copy(anchor = reconnect.anchor.copy(runId = "other")))).error)
        assertEquals(error, render(listOf(reconnect.copy(status = "succeeded"))).error)
        assertEquals("部分正文", render(listOf(reconnect)).finalText)
    }

}
