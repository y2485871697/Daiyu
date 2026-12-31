package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.daiyu.android.MarkdownBlock
import app.daiyu.android.MarkdownParser
import java.util.concurrent.CountDownLatch
import app.daiyu.android.WiredActivityTestCase
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.domain.RunStatus
import app.daiyu.android.ui.app.AgentAppTheme
import top.yukonga.miuix.kmp.basic.Text

class ChatResumeScrollTest : WiredActivityTestCase() {
    override val requiresWindowDraw: Boolean = true
    private class Owner : LifecycleOwner {
        val registry = LifecycleRegistry(this)
        override val lifecycle: Lifecycle get() = registry
    }
    private lateinit var owner: Owner
    private var contentActive by mutableStateOf(true)
    private var height by mutableStateOf(600.dp)
    private var viewport by mutableStateOf(240.dp)
    private var request by mutableStateOf(ChatScrollRequest(1))
    private val formattedBody = "## 恢复前完整标题\n\n中文正文甲，包含 **粗体** 与一段已经完成的消息。\n\n- 第一项\n- 第二项"
    private var body by mutableStateOf("")

    private fun mount(formatted: Boolean = false, active: Boolean = true,
        parser: (String) -> List<MarkdownBlock> = defaultMarkdownParser,
        paintProbe: MarkdownPaintSlotsProbe? = null) {
        mainThread {
            contentActive = active
            if (formatted) body = formattedBody
            owner = Owner().apply { registry.currentState = Lifecycle.State.RESUMED }
            activity.setMarkdownClockContent({ (ui.mainClock.currentTime + 1L) * 1_000_000L }) {
                AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                    CompositionLocalProvider(LocalMarkdownParser provides parser, LocalLifecycleOwner provides owner,
                        app.daiyu.android.ui.navigation.LocalPageContentActive provides contentActive) {
                        Box(Modifier.size(320.dp, viewport)) {
                            ChatMessageList(
                                List(6) { ChatTurnUi.User("u$it", "history $it") } +
                                    ChatTurnUi.Assistant("tail", status = RunStatus.COMPLETED, finalText = body),
                                ChatScreenActions(), scrollRequest = request, turnExtras = { turn ->
                                    if (turn.listKey == "tail") paintProbe?.Capture("background-resume")
                                    Box(Modifier.height(height))
                                    Text("resume tail marker")
                                },
                            )
                        }
                    }
                }
            }
        }
        ui.waitForIdle()
        if (active) ui.onNodeWithText("resume tail marker").assertIsDisplayed()
    }

    fun testPausedActivityLetsBackgroundFinishWorkflowNarrationAndAnswer() {
        val answer = MessageContentUi.Text("background-answer", "这段正文应在后台完成。".repeat(6))
        fun tool(id: String) = MessageContentUi.Tool(WorkStepUi(id, "测试工具", "", WorkStepState.OK))
        val first = tool("first")
        val second = tool("second")
        val narration = MessageContentUi.Text("narration", "两次工具之间的说明。")
        val running = ChatTurnUi.Assistant("background-workflow-tail", status = RunStatus.RUNNING,
            isStreaming = true, content = listOf(first, narration, second))
        val terminal = running.copy(status = RunStatus.COMPLETED, isStreaming = false, content = running.content + answer)
        val control = ReplyPresentationControl(running.listKey, initiallyLive = true)
        val playback = ReplyPlayback(control, runtimePaused = false)
        var shown by mutableStateOf<ChatTurnUi.Assistant?>(null)
        val ready = java.util.concurrent.atomic.AtomicBoolean()
        val rowDetached = java.util.concurrent.atomic.AtomicBoolean()
        val backgroundFinished = java.util.concurrent.atomic.AtomicBoolean()
        val settled = app.daiyu.android.diagnostics.ChatGeometryTrace.observe { row ->
            if (row.optString("event") == "background_reply_handoff" &&
                row.optString("phase") == "release" && row.optBoolean("background") &&
                !row.optBoolean("viewport_detached") && !row.optBoolean("running") &&
                row.optBoolean("workflow_closed") && row.optInt("body_display_chars") > 0 &&
                row.optInt("body_remaining_chars", -1) == 0) backgroundFinished.set(true)
        }
        try {
            mainThread {
                owner = Owner().apply { registry.currentState = Lifecycle.State.RESUMED }
                activity.setMarkdownClockContent({ (ui.mainClock.currentTime + 1L) * 1_000_000L }) {
                    AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                        CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                            Box(Modifier.size(320.dp, 420.dp)) {
                                val question = ChatTurnUi.User("background-workflow-question", "问题")
                                val turns = listOf(question) + listOfNotNull(shown)
                                ChatMessageList(turns, ChatScreenActions(readBackgroundReply = { key ->
                                    shown?.takeIf { it.listKey == key }
                                }), scrollRequest = request, replyPlayback = playback,
                                    onPresentationReady = { ready.set(it) }, turnExtras = {
                                        val detached = LocalReplyCursorDetached.current
                                        androidx.compose.runtime.SideEffect { rowDetached.set(detached) }
                                    })
                            }
                        }
                    }
                }
            }
            ui.waitUntil(5_000) { ready.get() }
            mainThread { shown = running; request = ChatScrollRequest(2) }
            ui.onNodeWithTag("chat-turn:${running.id}").assertExists()
            assertFalse(rowDetached.get())
            mainThread { owner.registry.currentState = Lifecycle.State.CREATED }
            ui.waitForIdle()
            assertTrue("The mounted row must yield narration ownership as soon as its Activity pauses", rowDetached.get())
            mainThread { shown = terminal }
            ui.waitUntil(12_000) { backgroundFinished.get() }
            mainThread {
                assertEquals(Lifecycle.State.CREATED, owner.lifecycle.currentState)
                assertFalse("Background completion must not forge a foreground draw receipt", control.hasTerminalDrawReceipt(terminal))
                owner.registry.currentState = Lifecycle.State.RESUMED
            }
            ui.waitForIdle()
            assertFalse("The same row must reclaim its cursor on resume", rowDetached.get())
        } finally { settled.close() }
    }

    fun testResumeMountsRunningSecondCardWithoutTouchOrAnotherUpdate() = checkSecondCardOnResume(streaming = true)

    fun testResumeRunningWorkflowBetweenTextStreamsNeedsNoTouch() = checkSecondCardOnResume(streaming = false)

    private fun checkSecondCardOnResume(streaming: Boolean) {
        fun tool(id: String) = MessageContentUi.Tool(WorkStepUi(id, "测试工具", "", WorkStepState.OK))
        val first = tool("before-pause")
        val prose = MessageContentUi.Text("between", "这段正文在后台完成。".repeat(5))
        val initial = ChatTurnUi.Assistant("resume-running", status = RunStatus.RUNNING,
            isStreaming = true, content = listOf(first))
        val next = initial.copy(isStreaming = streaming, content = listOf(first, prose,
            MessageContentUi.Tool(WorkStepUi("after-pause", "测试工具", "", WorkStepState.AWAITING_EXIT))))
        val resumed = if (streaming) next else next.copy(workProcess = next.workflowContent().work)
        assertTrue(resumed.workflowContent().work?.running == true)
        var shown by mutableStateOf<ChatTurnUi.Assistant?>(null)
        var background by mutableStateOf(initial)
        val control = ReplyPresentationControl(initial.listKey, initiallyLive = true)
        val playback = ReplyPlayback(control, runtimePaused = false)
        val ready = java.util.concurrent.atomic.AtomicBoolean()
        val reached = java.util.concurrent.atomic.AtomicBoolean()
        val resumeObservationArmed = java.util.concurrent.atomic.AtomicBoolean()
        val firstResumeEndSeen = java.util.concurrent.atomic.AtomicBoolean()
        val resumeAlignedAfterSections = java.util.concurrent.atomic.AtomicBoolean()
        val bodyDrawn = java.util.concurrent.atomic.AtomicBoolean()
        val latestDraw = java.util.concurrent.atomic.AtomicReference<String>("no foreground body draw")
        val trace = app.daiyu.android.diagnostics.ChatGeometryTrace.observe { row ->
            if (resumeObservationArmed.get() && row.optString("event") == "reply_text_draw" &&
                row.optInt("source_chars", -1) == prose.text.length) {
                latestDraw.set(row.toString())
                // source_drawn is a narration handoff, not published for ordinary
                // body-only sections. Require a foreground glyph and the full layout.
                val length = prose.text.length
                if (row.optString("lane") == "body" && !row.optBoolean("detached_cursor", true) &&
                    row.optBoolean("has_painted_glyph") && row.optInt("parsed_chars", -1) == length &&
                    row.optInt("visible_chars", -1) >= length && row.optInt("ink_cursor_chars", -1) == length &&
                    row.optInt("layout_cursor_chars", -1) == length) bodyDrawn.set(true)
            }
            if (row.optString("event") == "resume_follow_end" && resumeObservationArmed.get() &&
                firstResumeEndSeen.compareAndSet(false, true))
                resumeAlignedAfterSections.set(row.optBoolean("resume_sections_laid_out"))
            if (row.optString("event") == "background_reply_handoff" && row.optString("phase") == "release" &&
                row.optLong("reply") == control.diagnosticId && row.optBoolean("background") &&
                row.optBoolean("running") && row.optBoolean("workflow_closed") &&
                row.optInt("body_display_chars") == prose.text.length && row.optInt("body_remaining_chars", -1) == 0)
                reached.set(true)
        }
        try {
            mainThread {
                owner = Owner().apply { registry.currentState = Lifecycle.State.RESUMED }
                activity.setMarkdownClockContent({ (ui.mainClock.currentTime + 1L) * 1_000_000L }) {
                    AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                        CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                            Box(Modifier.size(320.dp, 310.dp)) {
                                ChatMessageList(List(5) { ChatTurnUi.User("old-$it", "历史消息") } + listOfNotNull(shown),
                                    ChatScreenActions(readBackgroundReply = { key -> background.takeIf { it.listKey == key } }),
                                    composerBottomInset = 90.dp, scrollRequest = request, replyPlayback = playback,
                                    onPresentationReady = { ready.set(it) })
                            }
                        }
                    }
                }
            }
            ui.waitUntil(5_000) { ready.get() }
            mainThread { shown = initial; request = ChatScrollRequest(2) }
            ui.onNodeWithTag("tool-step:before-pause").assertIsDisplayed()
            mainThread { owner.registry.currentState = Lifecycle.State.CREATED; background = resumed }
            ui.waitUntil(12_000) { reached.get() }
            ui.mainClock.autoAdvance = false
            mainThread {
                assertFalse(control.hasTerminalDrawReceipt(resumed))
                shown = resumed
                resumeObservationArmed.set(true)
                owner.registry.currentState = Lifecycle.State.RESUMED
            }
            ui.waitUntil(5_000) {
                ui.mainClock.advanceTimeByFrame()
                ui.waitForIdle()
                firstResumeEndSeen.get()
            }
            assertTrue("The first resume alignment must wait until every background-admitted section is laid out",
                resumeAlignedAfterSections.get())
            // The scroll callback is not a paint fence. With autoAdvance off, let the
            // foreground publish its draw receipt without a touch or another reply.
            var remainingFrames = 60
            while (remainingFrames-- > 0 && (!bodyDrawn.get() ||
                    !ui.onNodeWithTag("tool-step:after-pause", useUnmergedTree = true).isDisplayed())) {
                ui.mainClock.advanceTimeByFrame()
                awaitNativeWindowDraw(activity.window.decorView)
            }
            assertTrue("No complete body draw after resume: ${latestDraw.get()}", bodyDrawn.get())
            ui.onNodeWithText(prose.text, substring = true, useUnmergedTree = true).assertExists()
            ui.onNodeWithTag("tool-step:after-pause", useUnmergedTree = true).assertIsDisplayed()
            val alignedBubbleTop = top("chat-turn:resume-running")
            repeat(12) { frameIndex ->
                ui.mainClock.advanceTimeByFrame()
                ui.waitForIdle()
                val bubbleTop = top("chat-turn:resume-running")
                assertEquals("Bubble must not keep scrolling upward after its first resume alignment (frame ${frameIndex + 1})",
                    alignedBubbleTop, bubbleTop, 1f)
            }
        } finally {
            ui.mainClock.autoAdvance = true
            trace.close()
        }
    }

    fun testBrowserDismissKeepsMountedWorkflowOnEveryReturnDraw() {
        val key = "browser-running-tail"
        var browser by mutableStateOf(false)
        val reply = ChatTurnUi.Assistant(key, status = RunStatus.RUNNING, isStreaming = true,
            content = listOf(MessageContentUi.Tool(WorkStepUi("browser-tool", "测试步骤", "", WorkStepState.OK))))
        val state = ChatScreenState("浏览器返回", conversationKey = "browser-chat",
            scrollRequest = ChatScrollRequest(1), turns = listOf(ChatTurnUi.User("prior", "上一条消息"), reply),
            composer = ComposerUi(phase = ComposerPhase.RUNNING, controlOwnerKey = key))
        val rows = java.util.concurrent.CopyOnWriteArrayList<org.json.JSONObject>()
        val lease = app.daiyu.android.diagnostics.ChatGeometryTrace.observe { row ->
            if (row.optString("event") == "chat_list_draw" && row.optBoolean("page_active") &&
                row.optBoolean("presentation_active") && row.optBoolean("drawing")) rows += row
        }
        fun frames(n: Int) = repeat(n) {
            ui.mainClock.advanceTimeByFrame()
            awaitNativeWindowDraw(activity.window.decorView)
        }
        try {
            mainThread {
                activity.setMarkdownClockContent({ (ui.mainClock.currentTime + 1L) * 1_000_000L }) {
                    AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                        // Browser covers chat but, unlike a full settings page, leaves it placed.
                        app.daiyu.android.ui.navigation.PageRetainedContent(visible = true, active = !browser) { active ->
                            CompositionLocalProvider(LocalChatPresentationActive provides active) {
                                DaiyuChatScreen(state, ChatScreenActions(), turnExtras = {
                                    // Put the previous message above the viewport without relying on tool animation timing.
                                    Box(Modifier.height(1100.dp))
                                })
                            }
                        }
                    }
                }
            }
            ui.waitForIdle()
            ui.mainClock.autoAdvance = false
            frames(4)
            val before = rows.last()
            assertTrue(before.toString(), before.getInt("tail_measured_px") > 0)
            assertEquals(before.toString(), 1, before.getInt("first_index"))
            mainThread { browser = true }
            frames(4)
            mainThread { rows.clear(); browser = false }
            frames(10)
            assertTrue("No return draw", rows.isNotEmpty())
            for (draw in rows) {
                assertEquals(draw.toString(), before.getInt("tail_measured_px"), draw.getInt("tail_measured_px"))
                assertEquals(draw.toString(), before.getInt("tail_offset_px"), draw.getInt("tail_offset_px"))
            }
        } finally {
            ui.mainClock.autoAdvance = true
            lease.close()
        }
    }

    fun testStoppedActivityReturnsThroughRetainedPageAndMeasuredChatHost() = checkMeasuredReturn(false)

    fun testStoppedActivityDoesNotSpendReturnOnOldPageBinding() = checkMeasuredReturn(true)

    fun testActivityRefreshRestoresWithoutChildLifecycleEdge() = checkMeasuredReturn(true, hostOnly = true)

    fun testResumeAlignsWholeRetainedWorkflowBeforeLiveFollowing() = checkMeasuredReturn(false, longTail = true)

    fun testResumeShortPrefixWaitsForSecondWorkflowLayout() = checkMeasuredReturn(false, shortPrefix = true)

    fun testCompressionDuringStopRestoresNewTailBeforeLivePaint() = checkMeasuredReturn(false, split = true)

    fun testCompressionDuringStopWaitsForNewSegmentBinding() = checkMeasuredReturn(true, split = true)

    fun testAlreadySealedPrefixBeforeStopRestoresReceivedSegment() =
        checkMeasuredReturn(false, split = true, sealedAtStop = true)

    fun testAlreadySealedPrefixBeforeStopProtectsDelayedBinding() =
        checkMeasuredReturn(true, split = true, sealedAtStop = true)

    fun testAcceptedSendStopRequiresMatchingLiveControlAndCommittedDestination() {
        val previous = ChatTurnUi.Assistant("previous", finalText = "上条回复")
        val preview = ChatSubmissionPreview("pending", "发送", settledAssistantId = "new", settledUserId = "user")
        val sending = ChatScreenState("chat", conversationKey = "chat", turns = listOf(previous),
            submissionPreview = preview, contentRevision = 1L,
            composer = ComposerUi(phase = ComposerPhase.RUNNING, controlOwnerKey = "new"))
        val next = ChatTurnUi.Assistant("new", status = RunStatus.RUNNING)
        val published = sending.copy(submissionPreview = null, turns = listOf(next), contentRevision = 2L)
        mainThread {
            val returns = ChatActivityReturns()
            val waits = checkNotNull(returns.placementGuard(sending, previous))
            fun accepted(start: ChatScreenState = sending, end: ChatScreenState = published): Boolean {
                returns.stop(start)
                returns.resumed(end)
                return waits()
            }
            assertTrue(accepted())
            assertFalse(accepted(sending.copy(submissionPreview = preview.copy(settledAssistantId = null))))
            assertFalse(accepted(sending.copy(submissionPreview = preview.copy(settledAssistantId = "other"))))
            assertFalse(accepted(sending.copy(submissionPreview = preview.copy(replaceFromKey = "previous"))))
            assertFalse(accepted(sending.copy(composer = ComposerUi())))
            assertFalse(accepted(sending.copy(turns = listOf(next.copy(stopRequested = true)))))
            assertFalse(accepted(end = published.copy(conversationKey = "other")))
            assertFalse(accepted(end = published.copy(submissionPreview = preview)))
            assertFalse(accepted(end = published.copy(composer = published.composer.copy(controlOwnerKey = "other"))))
            assertFalse(accepted(end = published.copy(turns = listOf(next.copy(ownerMessageId = "other")))))
            assertFalse(accepted(end = published.copy(turns = listOf(next.copy(stopRequested = true)))))
            assertTrue(accepted())
            returns.clear()
            assertFalse(waits())
        }
    }

    fun testAcceptedSendBeforeFirstReplyRowReturnsAllThreeSectionsTogether() {
        // Acknowledged send, old reply still mounted, then 9 + 14 + 3 tools while away.
        val conversation = "accepted-return"
        val previous = ChatTurnUi.Assistant("previous", finalText = "上一次核对已完成。")
        val history = List(40) { ChatTurnUi.User("prior-$it", "上一组记录 $it") } + previous
        val preview = ChatSubmissionPreview("preview", "请继续核对", settledAssistantId = "new", settledUserId = "user")
        var page by mutableStateOf(ChatScreenState("核对进度", conversationKey = conversation,
            turns = history, submissionPreview = preview, scrollRequest = ChatScrollRequest(1), contentRevision = 1L,
            composer = ComposerUi(phase = ComposerPhase.RUNNING, controlOwnerKey = "new")))
        fun tool(n: Int) = MessageContentUi.Tool(WorkStepUi("card-$n", "核对记录 $n", "", WorkStepState.OK))
        fun thought(n: Int) = MessageContentUi.Reasoning(
            app.daiyu.android.domain.ReportedReasoning("thought-$n", "检查第 $n 组。"))
        val received = ChatTurnUi.Assistant("new", status = RunStatus.RUNNING, content = buildList {
            for (n in 1..26) {
                if (n in listOf(1, 3, 5, 7, 10, 13, 16, 19, 24)) add(thought(n))
                add(tool(n))
                if (n == 9) {
                    add(MessageContentUi.Text("first", "第一批记录已核对。"))
                    add(MessageContentUi.Text("second", "接下来查看第二批。"))
                }
                if (n == 23) add(MessageContentUi.Text("third", "前两批结果一致，继续核对余下记录。"))
            }
        })
        val returns = ChatActivityReturns()
        val retention = ChatReplyPresentationRetention()
        val feedback = java.util.concurrent.CopyOnWriteArrayList<String>()
        val actions = ChatScreenActions(onVisibleToolCard = { _, id -> feedback += id; true })
        val rows = java.util.concurrent.CopyOnWriteArrayList<org.json.JSONObject>()
        val watched = setOf("tail", "follow", "resume_follow_end", "workflow_reopen_snapshot", "reply_presentation_state",
            "workflow_node_animation_start", "workflow_progress_frontier", "reply_activity_return")
        val lease = app.daiyu.android.diagnostics.ChatGeometryTrace.observe { row ->
            if (row.optString("event") in watched) rows += row
        }
        fun events(name: String) = rows.filter { it.optString("event") == name }
        fun frames(n: Int) = repeat(n) {
            ui.mainClock.advanceTimeByFrame()
            awaitNativeWindowDraw(activity.window.decorView)
        }
        ui.mainClock.autoAdvance = false
        try {
            mainThread {
                owner = Owner().apply { registry.currentState = Lifecycle.State.RESUMED }
                activity.setMarkdownClockContent({ (ui.mainClock.currentTime + 1L) * 1_000_000L }) {
                    AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                        CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                            app.daiyu.android.ui.navigation.PageRetainedContent(true, true) { _ ->
                                val bound = page
                                ChatPageHost(owner = conversation) { _, ready ->
                                    androidx.compose.foundation.layout.BoxWithConstraints {
                                        DaiyuChatScreen(bound, actions, Modifier.height(maxHeight),
                                            onPresentationReady = ready, presentationRetention = retention,
                                            activityReturns = returns)
                                    }
                                }
                            }
                        }
                    }
                }
            }
            frames(20)
            assertTrue(events("reply_presentation_state").any { it.optString("status") == "COMPLETED" &&
                it.optString("runtime_phase") == "RUNNING" })
            rows.clear()
            mainThread {
                owner.registry.currentState = Lifecycle.State.CREATED
                returns.stop(page)
                page = page.copy(turns = history + ChatTurnUi.User("user", "请继续核对") + received,
                    submissionPreview = null, contentRevision = 2L)
                returns.resumed(page)
                owner.registry.currentState = Lifecycle.State.RESUMED
            }
            frames(30)
            val image = ui.onNodeWithTag("chat-messages", useUnmergedTree = true).captureToImage()
            val folder = java.io.File(activity.getExternalFilesDir(null), "visual-diagnostics/return-binding")
            check(folder.isDirectory || folder.mkdirs())
            java.io.File(folder, "accepted.png").outputStream().use {
                check(image.asAndroidBitmap().compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
            }
            java.io.File(folder, "accepted.txt").writeText("feedback=$feedback\n" + rows.joinToString("\n"))
            val entry = events("reply_presentation_state").single { it.optBoolean("activity_return") }
            assertEquals(38, entry.getInt("parts"))
            assertEquals(3, events("workflow_reopen_snapshot").single().getInt("sections"))
            val end = events("resume_follow_end").single()
            assertEquals(entry.getLong("row"), end.getLong("row"))
            assertTrue(end.toString(), end.getBoolean("resume_sections_laid_out"))
            val last = events("tail").last { it.getLong("row") == entry.getLong("row") }
            assertEquals(end.toString(), last.getInt("body") + last.getInt("reserve") + last.getInt("handoff"),
                end.getInt("tail_measured_px"))
            assertTrue(events("follow").none { it.getDouble("consumed") > 0 && !it.getBoolean("alignment") })
            assertTrue(events("workflow_node_animation_start").isEmpty())
            assertTrue("replayed feedback: $feedback", feedback.isEmpty())
            ui.onNodeWithTag("tool-step:card-26").assertIsDisplayed()
            mainThread {
                page = page.copy(turns = page.turns.dropLast(1) + received.copy(content = received.content + tool(27)),
                    contentRevision = 3L)
            }
            for (frame in 1..80) {
                frames(1)
                if (feedback.isNotEmpty()) break
            }
            frames(3)
            assertEquals(listOf(tool(27).step.toolCallId), feedback.toList())
            assertEquals(1, events("workflow_reopen_snapshot").size)
        } finally {
            ui.mainClock.autoAdvance = true
            lease.close()
        }
    }

    fun testStopDuringEmptyHistoryRemapKeepsLastBoundRunningReply() {
        val reply = ChatTurnUi.Assistant("reply", ownerMessageId = "owner", status = RunStatus.RUNNING)
        val page = ChatScreenState("chat", conversationKey = "chat", turns = listOf(reply), contentRevision = 1L,
            composer = ComposerUi(phase = ComposerPhase.RUNNING, controlOwnerKey = "owner"))
        val refreshed = page.copy(contentRevision = 3L, turns = listOf(reply.copy(content =
            listOf(MessageContentUi.Tool(WorkStepUi("received", "已收到", "", WorkStepState.OK))))))
        val gap = page.copy(contentRevision = 2L, turns = emptyList())
        mainThread {
            val returns = ChatActivityReturns()
            val waits = checkNotNull(returns.placementGuard(page, reply))
            returns.stop(gap)
            returns.resumed(refreshed)
            assertTrue("same live control must carry the stop across an empty remap", waits())
            val wrongControl = ChatActivityReturns()
            val replacementWait = checkNotNull(wrongControl.placementGuard(page, reply))
            wrongControl.stop(gap)
            wrongControl.resumed(refreshed.copy(composer = page.composer.copy(controlOwnerKey = "replacement")))
            assertFalse("a replacement run must not inherit the stale return", replacementWait())
        }
    }

    fun testCompressionReturnRejectsReplacementOwners() {
        val old = ChatTurnUi.Assistant("before", ownerMessageId = "owner", status = RunStatus.RUNNING)
        val next = old.copy(id = "after", listKey = "after", segmentIndex = 1)
        val page = ChatScreenState("chat", conversationKey = "chat", turns = listOf(old), contentRevision = 1L,
            composer = ComposerUi(phase = ComposerPhase.RUNNING, controlOwnerKey = "owner"))
        val current = page.copy(turns = listOf(next), contentRevision = 2L)
        mainThread {
            val returns = ChatActivityReturns()
            val waits = checkNotNull(returns.placementGuard(page, old))
            fun accepted(candidate: ChatScreenState): Boolean {
                returns.stop(page)
                returns.resumed(candidate)
                return waits()
            }
            assertTrue(accepted(current))
            assertFalse(accepted(current.copy(conversationKey = "another")))
            assertFalse(accepted(current.copy(turns = listOf(next.copy(ownerMessageId = "other")))))
            assertFalse(accepted(current.copy(composer = page.composer.copy(controlOwnerKey = "new"))))
            assertFalse(accepted(current.copy(turns = listOf(next.copy(workflowPrefixSealed = true)))))
            assertFalse(accepted(current.copy(turns = listOf(next.copy(stopRequested = true)))))
            val sealedPage = page.copy(turns = listOf(old.copy(workflowPrefixSealed = true)))
            val guard = checkNotNull(returns.placementGuard(sealedPage, null))
            fun resumesFromPrefix(candidate: ChatScreenState): Boolean {
                returns.stop(sealedPage)
                returns.resumed(candidate)
                return guard()
            }
            assertTrue(resumesFromPrefix(current))
            assertFalse(resumesFromPrefix(page.copy(contentRevision = 2L)))
            assertFalse(resumesFromPrefix(current.copy(conversationKey = "other")))
            assertFalse(resumesFromPrefix(current.copy(composer = page.composer.copy(controlOwnerKey = "other"))))
            assertFalse(resumesFromPrefix(current.copy(turns = listOf(next.copy(ownerMessageId = "other")))))
            assertFalse(resumesFromPrefix(current.copy(turns = listOf(next.copy(workflowPrefixSealed = true)))))
            assertNull(returns.placementGuard(sealedPage.copy(composer = page.composer.copy(controlOwnerKey = null)), null))
            assertNull(returns.placementGuard(sealedPage.copy(turns = listOf(old.copy(workflowPrefixSealed = true, stopRequested = true))), null))
        }
    }

    private fun checkMeasuredReturn(deferBinding: Boolean, hostOnly: Boolean = false, longTail: Boolean = false,
                                    split: Boolean = false, shortPrefix: Boolean = false, sealedAtStop: Boolean = false) {
        val conversation = "retained-stop-chat"
        val anchor = app.daiyu.android.timeline.TimelineAnchor(conversation, "run", "retained-stop-reply", 0)
        val key = if (split) anchor.listKey else anchor.messageId
        fun tool(n: Int) = MessageContentUi.Tool(WorkStepUi("card-$n", "核对记录 $n", "", WorkStepState.OK))
        fun thought(n: Int) = MessageContentUi.Reasoning(
            app.daiyu.android.domain.ReportedReasoning("check-$n", "已经读取第 $n 组，继续核对。"))
        val control = ReplyPresentationControl(key, initiallyLive = true)
        val retention = ChatReplyPresentationRetention().apply { retain(conversation, key, control) }
        val initial = ChatTurnUi.Assistant(anchor.messageId, listKey = key, status = RunStatus.RUNNING, isStreaming = true,
            content = if (shortPrefix) listOf(tool(1)) else if (hostOnly || split) (1..3).map(::tool) else (1..10).map(::tool) + MessageContentUi.Text("before", "前一批已经读取完成。") +
                (if (longTail) (101..142).map(::tool) else emptyList()) + (11..16).map(::tool))
        // Production trace: a short live card grows into two sections (24 parts),
        // with a Markdown table and a 12-entry tail that was never mounted before.
        val table = "后台核对完成。\n\n|分组|结果|\n|---|---|\n|第一批|已完成|\n|第二批|已完成|"
        // Received behind a compression boundary: one tool, prose, then 16 tools and five ended thoughts.
        val received = if (sealedAtStop) initial.copy(listKey = anchor.copy(segment = 1).listKey, segmentIndex = 1,
            content = (6..12).map(::tool) + thought(13) + tool(13) + MessageContentUi.Text("between", "已核对完第一批。") +
                tool(14) + (15..21).flatMap { listOf(thought(it), tool(it)) })
        else if (split) initial.copy(listKey = anchor.copy(segment = 1).listKey, segmentIndex = 1,
            content = listOf(tool(5), MessageContentUi.Text("middle", "压缩后已经核对完这一批。")) +
                (6..16).map(::tool) + (17..21).flatMap { listOf(thought(it), tool(it)) })
        // Retained short row, followed by a closed prefix and a tall second
        // section. 26 tools + 5 thoughts + 1 prose block; no later delta to wake placement.
        else if (shortPrefix) initial.copy(content = initial.content + MessageContentUi.Text("between", "第一批核对完成。") +
            (2..16).map(::tool) + (101..105).map(::tool) + (17..21).flatMap { listOf(thought(it), tool(it)) })
        else if (hostOnly) initial.copy(content = (1..11).map(::tool) +
            MessageContentUi.Text("table", table) + (12..19).map(::tool) +
            thought(20) + tool(20) + thought(21) + tool(21))
        else initial.copy(content = initial.content + (17..20).flatMap { listOf(thought(it), tool(it)) } + tool(21))
        val sealed = initial.copy(workflowPrefixSealed = true, isStreaming = false)
        val boundary = app.daiyu.android.timeline.ChatTimelineEntry.Compression(
            "boundary", anchor, 1L, "已压缩上下文", null, 8, 100L, 30L)
        val previous = if (shortPrefix || sealedAtStop) List(86) { ChatTurnUi.User("prior-$it", "请核对第 $it 批记录。") } else emptyList()
        var page by mutableStateOf(ChatScreenState("确认进度", conversationKey = conversation,
            scrollRequest = ChatScrollRequest(1), turns = previous + (if (sealedAtStop) sealed else initial), contentRevision = 1L,
            timeline = if (sealedAtStop) listOf(boundary) else emptyList(),
            composer = ComposerUi(phase = ComposerPhase.RUNNING, controlOwnerKey = initial.ownerMessageId)))
        val returns = ChatActivityReturns()
        var published = page
        val feedback = java.util.concurrent.CopyOnWriteArrayList<String>()
        val actions = ChatScreenActions(onVisibleToolCard = { _, id -> feedback += id; true })
        val rows = java.util.concurrent.CopyOnWriteArrayList<org.json.JSONObject>()
        val watched = setOf("tail", "follow", "resume_follow_end", "reply_text_draw", "reply_activity_return", "workflow_reopen_snapshot", "reply_presentation_state", "workflow_progress_frontier",
            "workflow_node_animation_start", "reply_presentation_binding")
        val lease = app.daiyu.android.diagnostics.ChatGeometryTrace.observe { row ->
            if (row.optString("event") in watched) rows += row
        }
        fun events(name: String) = rows.filter { it.optString("event") == name }
        fun frames(n: Int) = repeat(n) {
            ui.mainClock.advanceTimeByFrame()
            awaitNativeWindowDraw(activity.window.decorView)
        }
        fun untilTool(n: Int) {
            repeat(80) { frames(1); if (ui.onNodeWithTag("tool-step:card-$n").isDisplayed()) return }
            throw ComposeTimeoutException("Missing $n: ${rows.toList().takeLast(8)}")
        }
        ui.mainClock.autoAdvance = false
        try {
            mainThread {
                owner = Owner().apply { registry.currentState = Lifecycle.State.RESUMED }
                activity.setMarkdownClockContent({ (ui.mainClock.currentTime + 1L) * 1_000_000L }) {
                    AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                        CompositionLocalProvider(LocalLifecycleOwner provides owner,
                            androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(.75f)) {
                            app.daiyu.android.ui.navigation.PageRetainedContent(true, true) { _ ->
                                // Production reads the page outside the measured subcomposition.
                                val bound = page
                                ChatPageHost(owner = conversation) { _, ready ->
                                    androidx.compose.foundation.layout.BoxWithConstraints {
                                        DaiyuChatScreen(bound, actions, Modifier.height(maxHeight),
                                            onPresentationReady = ready, presentationRetention = retention,
                                            activityReturns = returns)
                                    }
                                }
                            }
                        }
                    }
                }
            }
            if (sealedAtStop) {
                frames(12)
                assertTrue(events("reply_presentation_state").any { it.optBoolean("active") &&
                    it.isNull("row") && it.optString("runtime_phase") == "RUNNING" })
            } else untilTool(if (shortPrefix) 1 else if (hostOnly || split) 3 else 16)
            frames(6)
            rows.clear()
            feedback.clear()
            mainThread {
                // In production the measured child may not observe the Activity stop at all.
                if (!hostOnly) owner.registry.currentState = Lifecycle.State.CREATED
                returns.stop(published)
                published = if (split) page.copy(contentRevision = 2L, turns = previous + sealed + received,
                    timeline = listOf(boundary))
                else page.copy(turns = if (shortPrefix) previous + received else if (longTail) listOf(received) else
                    listOf(ChatTurnUi.User("history", "请核对记录"), received), contentRevision = 2L)
                if (!deferBinding) page = published
                returns.resumed(published)
                // An unrelated revision overtakes the published return, as in the device trace.
                if (shortPrefix) page = published.copy(contentRevision = 3L)
                if (!hostOnly) owner.registry.currentState = Lifecycle.State.RESUMED
            }
            if (deferBinding) {
                // The publisher has already advanced. Only the measured child is two frames behind.
                frames(2)
                assertFalse(events("reply_presentation_state").any { it.optBoolean("activity_return") })
                mainThread { page = published }
            }
            frames(5)
            val entry = events("reply_presentation_state").single { it.optBoolean("activity_return") }
            assertEquals(2L, entry.getLong("resume_revision"))
            assertEquals(if (shortPrefix) 3L else 2L, entry.getLong("content_revision"))
            untilTool(21)
            val folder = java.io.File(activity.getExternalFilesDir(null), "visual-diagnostics/return-binding")
            check(folder.isDirectory || folder.mkdirs())
            val label = if (sealedAtStop) "sealed" else if (shortPrefix) "short-prefix" else if (split) "compressed" else if (longTail) "same-tail" else if (hostOnly) "host-only" else if (deferBinding) "delayed" else "together"
            val image = ui.onNodeWithTag("chat-messages", useUnmergedTree = true).captureToImage()
            java.io.File(folder, "$label.png").outputStream().use {
                check(image.asAndroidBitmap().compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
            }
            java.io.File(folder, "$label.txt").writeText("feedback=$feedback\n" + rows.joinToString("\n"))
            val snapshots = events("workflow_reopen_snapshot")
            assertEquals("feedback=$feedback states=${events("reply_presentation_state")} snapshots=$snapshots",
                listOf(if (sealedAtStop) 24 else if (shortPrefix) 31 else if (split) 22 else if (longTail) 67 else if (hostOnly) 23 else 25), snapshots.map { it.getInt("steps") })
            mainThread {
                val live = checkNotNull(retention.find(conversation, received.listKey))
                if (split) {
                    assertNotSame(control, live)
                    assertEquals(if (sealedAtStop) 25 else 23, entry.getInt("parts"))
                    assertEquals(sealedAtStop, events("reply_activity_return").single { it.optString("phase") == "publish" }
                        .getBoolean("sealed_origin"))
                    assertEquals(live.diagnosticId, snapshots.single().getLong("reply"))
                    assertTrue(events("reply_activity_return").single { it.optString("phase") == "publish" }
                        .getBoolean("continued_on_new_row"))
                } else assertSame(control, live)
                for (n in (if (sealedAtStop) 6 else if (shortPrefix) 2 else if (split) 5 else if (hostOnly) 4 else 17)..21) assertFalse("old card $n must not request feedback",
                    live.workflowScope.awaitsToolPaint(tool(n).step.renderKey))
                assertTrue(live.workflowScope.awaitsToolPaint(tool(22).step.renderKey))
                assertFalse(live.hasTerminalDrawReceipt(received))
            }
            assertTrue("old cards requested feedback: $feedback", feedback.isEmpty())
            if (split) assertEquals(1, events("reply_presentation_binding").count { it.optString("phase") == "mount" })
            else assertTrue(events("reply_presentation_binding").isEmpty())
            assertTrue(events("workflow_node_animation_start").toString(), events("workflow_node_animation_start").isEmpty())
            val first = events("workflow_progress_frontier").first { it.optBoolean("active") &&
                it.optBoolean("running") && it.optInt("header_total") == (if (sealedAtStop) 8 else if (shortPrefix) 25 else if (split) 16 else if (longTail) 53 else if (hostOnly) 10 else 11) }
            assertEquals(first.toString(), if (sealedAtStop) 15 else if (shortPrefix) 30 else if (split) 21 else if (longTail) 57 else if (hostOnly) 12 else 15, first.getInt("admitted_entries"))
            if (longTail) {
                // 59 -> 68 parts, same long live section. Eventual visibility alone
                // would pass even if alignment stopped at the first of four thoughts.
                assertEquals(68, entry.getInt("parts"))
            }
            // Even when document overflow would mask the bug with an immediate
            // scroll, placement must belong to the refreshed page, not the old one.
            run {
                assertTrue(first.toString(), first.getBoolean("reasoning_ready"))
                frames(6)
                val end = events("resume_follow_end").single()
                assertTrue("entry=$entry end=$end", end.getLong("seq") > entry.getLong("seq"))
                val measured = end.getInt("tail_measured_px")
                assertEquals(end.toString(), measured, end.getInt("tail_content_px"))
                assertTrue(end.toString(), end.getBoolean("resume_sections_laid_out"))
                // The sealed prefix may remeasure after alignment. Check the last height of the
                // resumed row (including any handoff), not the last measurement of any row.
                val resumedRow = entry.getLong("row")
                assertEquals(end.toString(), resumedRow, end.getLong("row"))
                val heights = events("tail").filter { it.getLong("row") == resumedRow }.map {
                    it.getInt("body") + it.getInt("reserve") + it.getInt("handoff")
                }
                assertEquals("end=$end heights=$heights", heights.last(), measured)
                val moves = events("follow").filter { it.getDouble("consumed") > 0.0 }
                assertTrue("moves=$moves", moves.isNotEmpty() && moves.all { it.getBoolean("alignment") })
                if (shortPrefix) {
                    assertEquals(32, entry.getInt("parts"))
                    assertTrue("expected a multi-screen return: $measured", measured > image.height * 2)
                }
                if (split || shortPrefix) assertEquals(2, snapshots.single().getInt("sections"))
            }
            if (hostOnly) {
                assertEquals(24, entry.getInt("parts"))
                val draw = events("reply_text_draw").first { it.optString("lane") == "body" &&
                    it.optInt("source_chars") == table.length }
                assertTrue(draw.toString(), draw.getInt("visible_chars") > 0)
                assertEquals(draw.toString(), draw.getInt("visible_chars"), draw.getInt("ink_cursor_chars"))
            }
            mainThread {
                page = page.copy(turns = page.turns.dropLast(1) + received.copy(content = received.content + tool(22)),
                    contentRevision = page.contentRevision + 1L)
            }
            untilTool(22)
            // A placed row is not a painted header. Its connector runs before the first ink.
            for (frame in 1..80) {
                frames(1)
                if (feedback.isNotEmpty()) break
            }
            frames(3)
            assertEquals("live paint: ${rows.toList().takeLast(6)}", listOf(tool(22).step.toolCallId), feedback.toList())
            assertEquals(1, events("workflow_reopen_snapshot").size)
        } finally {
            ui.mainClock.autoAdvance = true
            lease.close()
        }
    }

    fun testStoppedActivityRestoresReceivedWorkflowOnceWithoutCoverOrBackgroundFrames() {
        val key = "stop-return"
        val conversation = "stopped-chat"
        val received = "后台已读完全部记录。"
        fun tool(n: Int) = MessageContentUi.Tool(WorkStepUi("step-$n", "读取记录 $n", "", WorkStepState.OK))
        fun thought(n: Int) = MessageContentUi.Reasoning(
            app.daiyu.android.domain.ReportedReasoning("thought-$n", "已核对第 $n 组"))
        val control = ReplyPresentationControl(key, initiallyLive = true)
        val retention = ChatReplyPresentationRetention().apply { retain(conversation, key, control) }
        var source by mutableStateOf(ChatTurnUi.Assistant(key, status = RunStatus.RUNNING,
            content = (1..33).map(::tool) + MessageContentUi.Text("start", "已读取第一批。") + tool(34)))
        val rows = java.util.concurrent.CopyOnWriteArrayList<org.json.JSONObject>()
        val watched = setOf("workflow_reopen_snapshot", "workflow_reopen_section", "workflow_progress_frontier",
            "reply_presentation_binding", "workflow_node_animation_start", "reply_text_draw", "reply_body_blocked")
        val lease = app.daiyu.android.diagnostics.ChatGeometryTrace.observe { row ->
            if (row.optString("event") in watched) rows += row
        }
        fun events(name: String) = rows.filter { it.optString("event") == name }
        fun frames(n: Int) = repeat(n) {
            ui.mainClock.advanceTimeByFrame()
            awaitNativeWindowDraw(activity.window.decorView)
        }
        fun until(label: String, condition: () -> Boolean) {
            repeat(100) { frames(1); if (condition()) return }
            throw ComposeTimeoutException("$label: ${rows.toList().takeLast(12)}")
        }
        fun capture(label: String) {
            val folder = java.io.File(activity.getExternalFilesDir(null), "visual-diagnostics/activity-return")
            check(folder.isDirectory || folder.mkdirs())
            val image = ui.onNodeWithTag("chat-messages", useUnmergedTree = true).captureToImage()
            java.io.File(folder, "$label.png").outputStream().use {
                check(image.asAndroidBitmap().compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
            }
        }
        ui.mainClock.autoAdvance = false
        try {
            mainThread {
                owner = Owner().apply { registry.currentState = Lifecycle.State.RESUMED }
                activity.setMarkdownClockContent({ (ui.mainClock.currentTime + 1L) * 1_000_000L }) {
                    AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                        CompositionLocalProvider(LocalLifecycleOwner provides owner,
                            androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(.75f)) {
                            app.daiyu.android.ui.navigation.PageRetainedContent(true, true) { active ->
                                CompositionLocalProvider(LocalChatPresentationActive provides active) {
                                    DaiyuChatScreen(ChatScreenState("核对进度", conversationKey = conversation,
                                        scrollRequest = ChatScrollRequest(1), turns = listOf(source),
                                        composer = ComposerUi(phase = ComposerPhase.RUNNING, controlOwnerKey = key)),
                                        ChatScreenActions(), presentationRetention = retention)
                                }
                            }
                        }
                    }
                }
            }
            until("initial live workflow") { ui.onNodeWithTag("tool-step:step-34").isDisplayed() }
            frames(6)
            capture("01-before")
            rows.clear()
            // Pausing without stopping (e.g. a transient dialog) is not a new baseline.
            mainThread { owner.registry.currentState = Lifecycle.State.STARTED }
            frames(2)
            mainThread { owner.registry.currentState = Lifecycle.State.RESUMED }
            frames(5)
            assertTrue(events("workflow_reopen_snapshot").isEmpty())
            rows.clear()
            // Publish a dense backlog on resume, with no frame or background tick in between.
            mainThread {
                owner.registry.currentState = Lifecycle.State.CREATED
                source = source.copy(content = source.content + (35..46).map(::tool) + thought(1) +
                    MessageContentUi.Text("middle", "第二批也已完成。") + (47..59).map(::tool) +
                    MessageContentUi.Text("received", received) + thought(2) + tool(60))
                owner.registry.currentState = Lifecycle.State.RESUMED
            }
            until("latest tool and received prose") {
                events("reply_text_draw").any { it.optString("lane") == "body" && it.optInt("source_chars") == received.length } &&
                    ui.onNodeWithTag("tool-step:step-60").isDisplayed()
            }
            capture("02-return")
            val snapshot = events("workflow_reopen_snapshot").single()
            assertEquals(control.diagnosticId, snapshot.getLong("reply"))
            assertEquals(4, snapshot.getInt("sections"))
            assertEquals(62, snapshot.getInt("steps"))
            assertEquals(60, events("workflow_reopen_section").sumOf { it.getInt("completed_tools") })
            val first = events("workflow_progress_frontier").first { it.optBoolean("active") && it.optBoolean("running") }
            assertEquals(2, first.getInt("admitted_entries"))
            val bodyDraw = events("reply_text_draw").first { it.optString("lane") == "body" &&
                it.optInt("source_chars") == received.length }
            assertEquals(bodyDraw.toString(), received.length, bodyDraw.getInt("visible_chars"))
            assertEquals(bodyDraw.toString(), received.length, bodyDraw.getInt("ink_cursor_chars"))
            assertTrue(events("reply_presentation_binding").isEmpty())
            val replayed = events("workflow_node_animation_start")
            assertTrue(replayed.toString(), replayed.isEmpty())
            assertTrue(events("reply_body_blocked").isEmpty())
            mainThread {
                assertSame(control, retention.find(conversation, key))
                assertFalse(control.hasTerminalDrawReceipt(source))
                source = source.copy(content = source.content + tool(61), isStreaming = true)
            }
            until("new tool enters live") { ui.onNodeWithTag("tool-step:step-61").isDisplayed() }
            frames(40)
            capture("03-live")
            val live = events("workflow_progress_frontier").filter { it.optBoolean("active") && it.optBoolean("running") &&
                it.optInt("header_total") == 2 }
            assertTrue(live.toString(), live.any { it.optInt("admitted_entries") == 2 })
            assertTrue(live.toString(), live.any { it.optInt("admitted_entries") == 3 })
            assertEquals(1, events("workflow_reopen_snapshot").size)
            mainThread {
                owner.registry.currentState = Lifecycle.State.CREATED
                source = source.copy(content = source.content + tool(62))
                owner.registry.currentState = Lifecycle.State.RESUMED
            }
            until("second stop independently restores") { ui.onNodeWithTag("tool-step:step-62").isDisplayed() }
            assertEquals(listOf(62, 64), events("workflow_reopen_snapshot").map { it.getInt("steps") })
        } finally {
            ui.mainClock.autoAdvance = true
            lease.close()
        }
    }

    fun testRetainedRouteReturnSkipsReceivedWorkflowButKeepsNewStepsLive() {
        val key = "retained-route-reply"
        val text = "离开聊天页面时已经收到的正文。"
        fun tool(id: String) = MessageContentUi.Tool(WorkStepUi(id, "测试步骤", "", WorkStepState.OK))
        var source by mutableStateOf(ChatTurnUi.Assistant(key, status = RunStatus.RUNNING, isStreaming = true))
        var covered by mutableStateOf(false)
        val retention = ChatReplyPresentationRetention()
        val trace = app.daiyu.android.diagnostics.ChatGeometryTrace
        val rows = java.util.concurrent.CopyOnWriteArrayList<org.json.JSONObject>()
        val lease = trace.observe { row ->
            if (row.optString("event") in setOf("reply_presentation_binding", "workflow_reopen_snapshot",
                    "workflow_progress_frontier", "workflow_node_animation_start", "reply_text_draw")) rows += row
        }
        fun frames(n: Int) = repeat(n) {
            ui.mainClock.advanceTimeByFrame()
            awaitNativeWindowDraw(activity.window.decorView)
        }
        fun until(label: String, condition: () -> Boolean) {
            repeat(160) { frames(1); if (condition()) return }
            throw ComposeTimeoutException("$label: ${rows.toList().takeLast(12)}")
        }
        fun events(name: String) = rows.filter { it.optString("event") == name }
        ui.mainClock.autoAdvance = false
        try {
            mainThread {
                activity.setMarkdownClockContent({ (ui.mainClock.currentTime + 1L) * 1_000_000L }) {
                    AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                        app.daiyu.android.ui.navigation.PageRetainedContent(!covered, !covered) { active ->
                            CompositionLocalProvider(LocalChatPresentationActive provides active) {
                                // The diagnostic emulator is only 320x640 px. Keep both cards, the
                                // prose and the appended row in the window without a manual scroll.
                                CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides
                                    androidx.compose.ui.unit.Density(.75f)) {
                                    DaiyuChatScreen(ChatScreenState("保留聊天", conversationKey = "route-chat",
                                        scrollRequest = ChatScrollRequest(1), turns = listOf(source),
                                        composer = ComposerUi(phase = ComposerPhase.RUNNING, controlOwnerKey = key)),
                                        ChatScreenActions(), presentationRetention = retention)
                                }
                            }
                        }
                    }
                }
            }
            until("live reply mounted") { events("reply_presentation_binding").isNotEmpty() }
            lateinit var control: ReplyPresentationControl
            mainThread { control = checkNotNull(retention.find("route-chat", key)) }
            mainThread { source = source.copy(content = listOf(tool("route-first"))) }
            until("first tool painted") { ui.onNodeWithTag("tool-step:route-first").isDisplayed() }
            mainThread { covered = true }
            frames(4)
            mainThread {
                source = source.copy(content = source.content + listOf(tool("route-second"),
                    MessageContentUi.Text("route-body", text), tool("route-third"),
                    MessageContentUi.Reasoning(app.daiyu.android.domain.ReportedReasoning("route-ended", "结束的摘要")),
                    tool("route-fourth")))
            }
            frames(6)
            rows.clear()
            mainThread { covered = false }
            until("received workflow restored") {
                events("workflow_progress_frontier").any { it.optBoolean("active") && it.optBoolean("running") &&
                    it.optBoolean("reasoning_ready") && it.optInt("admitted_entries") == 3 } &&
                    events("reply_text_draw").any { it.optString("lane") == "body" && it.optInt("source_chars") == text.length }
            }
            mainThread { assertSame(control, retention.find("route-chat", key)) }
            val snapshot = events("workflow_reopen_snapshot").single()
            assertEquals(control.diagnosticId, snapshot.getLong("reply"))
            assertEquals(5, snapshot.getInt("steps"))
            frames(6)
            ui.onNodeWithTag("tool-step:route-fourth", useUnmergedTree = true).assertIsDisplayed()
            val first = events("workflow_progress_frontier").filter { it.optBoolean("active") }.distinctBy { it.getLong("row") }
            assertEquals(2, first.size)
            assertEquals(5, first.sumOf { it.optInt("admitted_entries") })
            assertFalse(first.first { it.optInt("header_total") == 2 && !it.optBoolean("running") }.optBoolean("expanded"))
            assertTrue(events("reply_text_draw").first { it.optString("lane") == "body" }.optInt("visible_chars") >= text.length)
            assertTrue(events("workflow_node_animation_start").isEmpty())
            assertTrue(events("reply_presentation_binding").isEmpty())
            mainThread { source = source.copy(content = source.content + tool("route-new")) }
            until("new tool admitted normally") {
                events("workflow_progress_frontier").any { it.optBoolean("active") && it.optBoolean("running") &&
                    it.optInt("header_total") == 3 && it.optInt("admitted_entries") == 4 }
            }
            frames(48)
            ui.onNodeWithTag("tool-step:route-new", useUnmergedTree = true).assertIsDisplayed()
            assertTrue(events("workflow_progress_frontier").any { it.optBoolean("active") && it.optBoolean("running") &&
                it.optInt("header_total") == 3 && it.optInt("admitted_entries") == 3 })
            assertEquals(1, events("workflow_reopen_snapshot").size)
        } finally {
            ui.mainClock.autoAdvance = true
            lease.close()
        }
    }

    fun testReopenInterludeWaitsForNextThoughtAndOnlyRestoresReceivedPrefix() {
        val key = "interlude-reply"
        val old = "返回前收到的步骤说明，后面还有一段新文字。"
        val suffix = "这是刚刚追加的内容。"
        val thought = "正在核对下一项。"
        val tool = MessageContentUi.Tool(WorkStepUi("first", "核对资料", "", WorkStepState.OK))
        val prose = MessageContentUi.Text("middle", old)
        var source by mutableStateOf(ChatTurnUi.Assistant(key, status = RunStatus.RUNNING, isStreaming = true))
        var covered by mutableStateOf(false)
        val retention = ChatReplyPresentationRetention()
        val rows = java.util.concurrent.CopyOnWriteArrayList<org.json.JSONObject>()
        val lease = app.daiyu.android.diagnostics.ChatGeometryTrace.observe { row ->
            if (row.optString("event") in setOf("workflow_reopen_snapshot", "reply_text_draw", "reasoning_disclosure_state",
                    "reply_body_state", "reply_reveal_source"))
                rows += row
        }
        fun frame() {
            ui.mainClock.advanceTimeByFrame()
            awaitNativeWindowDraw(activity.window.decorView)
        }
        fun until(label: String, condition: () -> Boolean) {
            repeat(180) { frame(); if (condition()) return }
            throw ComposeTimeoutException("$label: ${rows.toList().takeLast(10)}")
        }
        fun bodyDraws() = rows.filter { it.optString("event") == "reply_text_draw" && it.optString("lane") == "body" }
        fun capture(label: String) {
            val folder = java.io.File(activity.getExternalFilesDir(null), "visual-diagnostics/interlude")
            check(folder.isDirectory || folder.mkdirs())
            val image = ui.onNodeWithTag("chat-messages", useUnmergedTree = true).captureToImage()
            java.io.File(folder, "$label.png").outputStream().use {
                check(image.asAndroidBitmap().compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
            }
        }
        ui.mainClock.autoAdvance = false
        try {
            mainThread {
                activity.setMarkdownClockContent({ (ui.mainClock.currentTime + 1L) * 1_000_000L }) {
                    AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                        app.daiyu.android.ui.navigation.PageRetainedContent(!covered, !covered) { active ->
                            CompositionLocalProvider(LocalChatPresentationActive provides active) {
                                DaiyuChatScreen(ChatScreenState("核对进度", conversationKey = "interlude",
                                    scrollRequest = ChatScrollRequest(1), turns = listOf(source),
                                    composer = ComposerUi(phase = ComposerPhase.RUNNING, controlOwnerKey = key)),
                                    ChatScreenActions(), presentationRetention = retention)
                            }
                        }
                    }
                }
            }
            repeat(4) { frame() }
            mainThread { source = source.copy(content = listOf(tool)) }
            until("first step") { ui.onNodeWithTag("tool-step:first").isDisplayed() }
            mainThread { covered = true }
            repeat(4) { frame() }
            mainThread { source = source.copy(content = listOf(tool, prose)) }
            repeat(6) { frame() }
            rows.clear()
            mainThread { covered = false }
            until("returned to live step") { rows.any { it.optString("event") == "workflow_reopen_snapshot" } &&
                ui.onNodeWithTag("tool-step:first").isDisplayed() }
            repeat(4) { frame() }
            capture("pending")
            assertTrue("unconfirmed answer must stay protected", bodyDraws().isEmpty())
            val reopened = rows.single { it.optString("event") == "workflow_reopen_snapshot" }
            assertTrue(reopened.toString(), reopened.getBoolean("interlude_candidate"))
            mainThread {
                source = source.copy(content = listOf(tool, prose.copy(text = old + suffix),
                    MessageContentUi.Reasoning(app.daiyu.android.domain.ReportedReasoning("later", thought,
                        elapsedMillis = 0L, activeSinceNanos = System.nanoTime()))))
            }
            until("first interlude paint") { bodyDraws().isNotEmpty() }
            val first = bodyDraws().first()
            capture("prefix")
            assertEquals(first.toString(), old.length + suffix.length, first.getInt("source_chars"))
            val binding = rows.filter { it.optLong("owner") == first.optLong("owner") &&
                it.optString("event") in setOf("reply_body_state", "reply_reveal_source") }.takeLast(4)
            assertTrue("$first binding=$binding", first.getInt("visible_chars") >= old.length)
            assertTrue(first.toString(), first.getDouble("ink_cursor_chars").toInt() in old.length until old.length + suffix.length)
            until("suffix painted, live thought admitted") {
                bodyDraws().any { it.optDouble("ink_cursor_chars") >= old.length + suffix.length } &&
                    rows.any { it.optString("event") == "reasoning_disclosure_state" && it.optBoolean("active") && it.optBoolean("thinking") }
            }
            repeat(36) { frame() }
            capture("next")
            assertEquals(1, rows.count { it.optString("event") == "workflow_reopen_snapshot" })
        } finally {
            ui.mainClock.autoAdvance = true
            lease.close()
        }
    }

    fun testReopenRunningConversationDoesNotReplayReceivedBodyOrWorkflow() = assertReopenRunningReply(replacedRow = false)

    fun testReopenOnCacheRowMismatchRestoresBodyCardsAndEndedThought() = assertReopenRunningReply(replacedRow = true)

    private fun assertReopenRunningReply(replacedRow: Boolean) {
        val conversation = "reopen-running-a"
        val other = "reopen-running-b"
        val reply = "reopen-running-reply"
        val shownText = "切走前已画完的正文。"
        val awayText1 = "切到另一会话后收到的第一段正文。"
        val awayText2 = "仍在另一会话时收到的第二段正文，应在返回时整体可见。"
        val receivedText = listOf(shownText, awayText1, awayText2)
        fun prose(id: String, text: String) = MessageContentUi.Text(id, text)
        fun tool(id: String) = MessageContentUi.Tool(WorkStepUi(id, "测试步骤", "", WorkStepState.OK))
        val thoughtText = "切回前已经结束的思考摘要，不应重新打开。"
        val endedThought = MessageContentUi.Reasoning(app.daiyu.android.domain.ReportedReasoning("reopen-ended-thought", thoughtText))
        val initial = listOf(prose("reopen-body-0", shownText), tool("reopen-tool-0"))
        val earlierThoughtText = "前一个工作流程已经结束的思考。"
        val earlierThought = MessageContentUi.Reasoning(app.daiyu.android.domain.ReportedReasoning("reopen-earlier-thought", earlierThoughtText))
        val expectedSteps = if (replacedRow) 6 else 5
        val awayBatches = listOf(
            listOf(earlierThought, tool("reopen-tool-1")),
            listOf(prose("reopen-body-1", awayText1), tool("reopen-tool-2")),
            listOfNotNull(prose("reopen-body-2", awayText2), endedThought.takeIf { replacedRow }, tool("reopen-tool-3")),
        )
        kotlinx.coroutines.runBlocking {
            projectMarkdown(receivedText)
            projectMarkdown(receivedText, parser = streamingMarkdownParser)
            if (replacedRow) {
                projectMarkdown(listOf(thoughtText))
                projectMarkdown(listOf(thoughtText), parser = streamingMarkdownParser)
            }
        }
        var source by mutableStateOf(ChatTurnUi.Assistant(reply, status = RunStatus.RUNNING, isStreaming = true))
        var selected by mutableStateOf(conversation)
        var presentationActive by mutableStateOf(true)
        val retention = ChatReplyPresentationRetention()
        val trace = app.daiyu.android.diagnostics.ChatGeometryTrace
        val rows = java.util.concurrent.CopyOnWriteArrayList<org.json.JSONObject>()
        val lease = trace.observe { row ->
            if (row.optString("event") in setOf("reply_presentation_binding", "workflow_reopen_snapshot",
                    "workflow_progress_frontier", "workflow_node_animation_start", "reply_text_draw",
                    "reasoning_disclosure_state", "reply_retention_lookup", "workflow_reopen_section",
                    "workflow_extent_animation_start")) rows += row
        }
        var conversationTrace = -1L
        var replyTrace = -1L
        fun binding(row: org.json.JSONObject, phase: String) =
            row.optString("event") == "reply_presentation_binding" && row.optString("phase") == phase &&
                row.optLong("conversation", -2L) == conversationTrace
        fun textDraw(row: org.json.JSONObject, text: String) =
            row.optString("event") == "reply_text_draw" && row.optString("lane") == "body" &&
                row.optInt("source_chars", -1) == text.length
        fun fullyDrawn(row: org.json.JSONObject, text: String): Boolean {
            val ink = row.optDouble("ink_cursor_chars", Double.NaN)
            return row.optInt("visible_chars", -1) >= text.length && (ink.isNaN() || ink >= text.length)
        }
        fun frame() {
            ui.mainClock.advanceTimeByFrame()
            awaitNativeWindowDraw(activity.window.decorView)
        }
        fun until(label: String, condition: () -> Boolean) {
            repeat(180) {
                frame()
                if (condition()) return
            }
            throw ComposeTimeoutException("$label: ${rows.toList().takeLast(20)}")
        }
        ui.mainClock.autoAdvance = false
        try {
            mainThread {
                conversationTrace = checkNotNull(trace.replayOwnerId(conversation))
                activity.setMarkdownClockContent({ (ui.mainClock.currentTime + 1L) * 1_000_000L }) {
                    AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                        val page = selected
                        androidx.compose.runtime.key(page) {
                            CompositionLocalProvider(LocalChatPresentationActive provides presentationActive) {
                                val isReplyPage = page == conversation
                                val state = ChatScreenState(page, conversationKey = page,
                                    turns = if (isReplyPage) listOf(source) else listOf(ChatTurnUi.User("reopen-other-user", "另一会话")),
                                    composer = if (isReplyPage) ComposerUi(phase = ComposerPhase.RUNNING, controlOwnerKey = source.listKey)
                                        else ComposerUi(),
                                    scrollRequest = ChatScrollRequest(1, allowPendingProjection = true))
                                DaiyuChatScreen(state, ChatScreenActions(readBackgroundReply = { key ->
                                    source.takeIf { it.listKey == key }
                                }), presentationRetention = retention)
                            }
                        }
                    }
                }
            }
            until("A mounted with its live reply") { rows.any { binding(it, "mount") } }
            replyTrace = rows.first { binding(it, "mount") }.getLong("reply")
            mainThread { source = source.copy(content = initial) }
            until("A painted its original body and completed tool before leaving") {
                rows.any { textDraw(it, shownText) && fullyDrawn(it, shownText) } &&
                    ui.onNodeWithTag("tool-step:reopen-tool-0").isDisplayed()
            }
            mainThread { selected = other }
            until("B is drawn and A is unmounted") {
                rows.any { binding(it, "unmount") } && ui.onNodeWithText("另一会话").isDisplayed()
            }
            for (batch in awayBatches) {
                mainThread { source = source.copy(content = source.content + batch) }
                repeat(8) { frame() }
            }
            repeat(32) { frame() }
            mainThread {
                assertEquals(3 + expectedSteps, source.content.size)
                // The cached reply still points at the prior row while the offscreen reply is already populated.
                if (replacedRow) source = source.copy(listKey = "reopen-replacement-row")
            }
            val reopenAt = rows.size
            mainThread { presentationActive = false; selected = conversation }
            fun reopened() = rows.toList().drop(reopenAt)
            until("A remounted and seeded its already received steps from the running snapshot") {
                val mount = reopened().firstOrNull { binding(it, "mount") }
                mount != null && mount.optBoolean("retention_hit") == !replacedRow &&
                    (mount.optLong("reply") == replyTrace) == !replacedRow &&
                    (!replacedRow || reopened().any { it.optString("event") == "reply_retention_lookup" &&
                        it.optLong("conversation") == conversationTrace && it.optString("result") == "other_row" }) &&
                    reopened().any {
                        it.optString("event") == "workflow_reopen_snapshot" && it.optLong("reply") == mount.optLong("reply") &&
                            it.optInt("steps") == expectedSteps && it.optInt("sections") == 3
                    }
            }
            mainThread { presentationActive = true }
            until("Returned page drew the body received before and during the other conversation") {
                receivedText.all { text -> reopened().any { textDraw(it, text) && fullyDrawn(it, text) } } &&
                    reopened().any { it.optString("event") == "workflow_progress_frontier" && it.optBoolean("active") }
            }
            val returned = reopened()
            val returnScope = returned.first { binding(it, "mount") }.getLong("scope")
            val failures = mutableListOf<String>()
            for (text in receivedText) {
                val firstDraw = returned.first { textDraw(it, text) }
                if (!fullyDrawn(firstDraw, text))
                    failures += "Already received body was replayed on its first draw: chars=${text.length}, frame=$firstDraw"
            }
            val firstByCard = returned.filter {
                it.optString("event") == "workflow_progress_frontier" && it.optBoolean("active") && it.optLong("scope") == returnScope
            }.distinctBy { it.getLong("row") }
            if (firstByCard.size != 3 || firstByCard.sumOf { it.optInt("admitted_entries", 0) } != expectedSteps)
                failures += "Expected three cards and $expectedSteps steps on first active presentation: $firstByCard"
            val completedCards = returned.filter {
                it.optString("event") == "workflow_reopen_section" && it.optLong("scope") == returnScope &&
                    it.optInt("section") < 2
            }.map { it.getLong("row") }.toSet()
            if (completedCards.size != 2 || firstByCard.any { it.getLong("row") in completedCards && it.optBoolean("expanded") } ||
                returned.any { it.optString("event") == "workflow_extent_animation_start" &&
                    it.optLong("scope") == returnScope && it.optLong("row") in completedCards && !it.optBoolean("expanded") }) {
                failures += "Completed workflow cards reopened or replayed their exit: $completedCards, $firstByCard"
            }
            if (replacedRow) {
                val thought = returned.filter { it.optString("event") == "reasoning_disclosure_state" &&
                    it.optLong("scope") == returnScope && it.optInt("source_chars") == thoughtText.length }
                if (thought.none { it.optBoolean("active") && it.optInt("reopened_ended_summaries") == 1 } ||
                    thought.any { it.optBoolean("expanded") || it.optInt("first_presentation_summaries") > 0 })
                    failures += "Already ended reasoning was missing or replayed: $thought"
            }
            val returnedCardRows = firstByCard.map { it.getLong("row") }.toSet()
            val animations = returned.filter {
                it.optString("event") == "workflow_node_animation_start" && it.optLong("row") in returnedCardRows
            }
            if (animations.isNotEmpty()) failures += "Received workflow nodes played an animation on return: $animations"
            assertTrue(failures.joinToString("\n"), failures.isEmpty())
        } finally {
            ui.mainClock.autoAdvance = true
            lease.close()
        }
    }

    fun testBoundedWaitingTailBodyKeepsEveryDrawAnchorAcrossResume() {
        val samples = java.util.Collections.synchronizedList(mutableListOf<Float>())
        var markerCoordinates: androidx.compose.ui.layout.LayoutCoordinates? = null
        var listCoordinates: androidx.compose.ui.layout.LayoutCoordinates? = null
        var observe = false
        mainThread {
            owner = Owner().apply { registry.currentState = Lifecycle.State.RESUMED }
            activity.setMarkdownClockContent({ (ui.mainClock.currentTime + 1L) * 1_000_000L }) {
                AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                    CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                        Box(Modifier.size(320.dp, 240.dp)) {
                            ChatMessageList(
                                listOf(ChatTurnUi.User("question-user", "waiting question"),
                                    ChatTurnUi.Assistant("waiting-tail", status = RunStatus.RUNNING)),
                                ChatScreenActions(),
                                modifier = Modifier.onPlaced { listCoordinates = it },
                                scrollRequest = ChatScrollRequest(1),
                                turnExtras = {
                                    Box(Modifier.height(700.dp).testTag("waiting-body-marker")
                                        .onPlaced { markerCoordinates = it }.drawWithContent {
                                            drawContent()
                                            val marker = markerCoordinates
                                            val list = listCoordinates
                                            if (observe && marker != null && list != null && marker.isAttached && list.isAttached) {
                                                samples.add(list.localPositionOf(marker, androidx.compose.ui.geometry.Offset.Zero).y)
                                            }
                                        })
                                    Text("waiting option marker")
                                })
                        }
                    }
                }
            }
        }
        ui.waitForIdle()
        ui.onNodeWithText("waiting option marker").assertIsDisplayed()
        val initial = ui.onNodeWithTag("waiting-body-marker").fetchSemanticsNode()
            .layoutInfo.coordinates.positionInRoot().y
        val outer = top("chat-turn:waiting-tail")
        var relativeBefore = 0f
        mainThread {
            relativeBefore = checkNotNull(listCoordinates).localPositionOf(checkNotNull(markerCoordinates),
                androidx.compose.ui.geometry.Offset.Zero).y
        }
        repeat(3) {
            mainThread { owner.registry.currentState = Lifecycle.State.CREATED }
            ui.waitForIdle()
            mainThread { samples.clear(); observe = true }
            ui.mainClock.autoAdvance = false
            try {
                ui.runOnUiThread { owner.registry.currentState = Lifecycle.State.RESUMED }
                repeat(12) {
                    ui.mainClock.advanceTimeByFrame()
                    ui.waitForIdle()
                    assertEquals("Outer anchor", outer, top("chat-turn:waiting-tail"), 1f)
                    val marker = ui.onNodeWithTag("waiting-body-marker").fetchSemanticsNode()
                        .layoutInfo.coordinates.positionInRoot().y
                    assertEquals("A bounded waiting body cannot jump inside an unchanged item", initial, marker, 1f)
                }
            } finally { ui.mainClock.autoAdvance = true }
            mainThread { observe = false }
            val draws = synchronized(samples) { samples.toList() }
            assertTrue("Must observe draw callbacks, not only settled semantics", draws.isNotEmpty())
            draws.forEach { assertEquals("Every drawn inner origin matches the pre-pause anchor", relativeBefore, it, 1f) }
        }
        assertEquals(0, fixture.opens.get())
    }

    fun testInactiveInitialPositionResumesWithoutLifecycleOrNewRequest() {
        mount(active = false)
        mainThread { contentActive = true }
        ui.waitForIdle()
        ui.onNodeWithText("resume tail marker").assertIsDisplayed()
        val before = top("chat-turn:tail")
        mainThread { contentActive = false }
        ui.waitForIdle()
        mainThread { contentActive = true }
        ui.waitForIdle()
        ui.onNodeWithText("resume tail marker").assertIsDisplayed()
        assertEquals(before, top("chat-turn:tail"), 1f)
    }

    private fun top(tag: String): Float = ui.onNodeWithTag(tag).fetchSemanticsNode()
        .layoutInfo.coordinates.positionInRoot().y

    private fun frame(): Float {
        ui.mainClock.advanceTimeByFrame()
        ui.waitForIdle()
        return top("chat-turn:tail")
    }

    fun testInactivePageGrowthAlignsOnceWithoutLifecycleOrNewRequest() {
        mount()
        mainThread { contentActive = false }
        val stopped = top("chat-turn:tail")
        mainThread { height += 300.dp }
        ui.waitForIdle()
        assertEquals(stopped, top("chat-turn:tail"), 1f)
        ui.mainClock.autoAdvance = false
        try {
            ui.runOnUiThread { contentActive = true }
            val density = activity.resources.displayMetrics.density
            var corrections = 0
            var previous = stopped
            repeat(12) {
                val current = frame()
                if (kotlin.math.abs(current - previous) > 1f) corrections++
                val movement = stopped - current
                assertTrue("Inactive page growth cannot restart easing: $movement",
                    kotlin.math.abs(movement) <= 1f || kotlin.math.abs(movement - 300f * density) <= 2f)
                previous = current
            }
            assertEquals(1, corrections)
            assertEquals(300f * density, stopped - previous, 2f)
        } finally { ui.mainClock.autoAdvance = true }
        ui.onNodeWithText("resume tail marker").assertIsDisplayed()
    }

    fun testResumeDiagnosticsDoNotRecomposeTheChatBody() {
        // A redraw inside clipToBounds need not invalidate its parent. Count
        // the actual layer draw, not executions of the outer screen modifier.
        val hostDraws = java.util.concurrent.atomic.AtomicInteger()
        val previousProbe = ChatPageHostProbe.observer
        try {
            mainThread {
                ChatPageHostProbe.observer = ChatPageHostProbe.Observer(onDraw = { key, _, _ ->
                    if (key == "chat") hostDraws.incrementAndGet()
                })
            }
            verifyResumeLayer(hostDraws)
        } finally {
            mainThread { ChatPageHostProbe.observer = previousProbe }
        }
    }

    private fun verifyResumeLayer(hostDraws: java.util.concurrent.atomic.AtomicInteger) {
        val commits = java.util.concurrent.atomic.AtomicInteger()
        val draws = java.util.concurrent.atomic.AtomicInteger()
        val reported = java.util.concurrent.atomic.AtomicInteger()
        val presented = java.util.concurrent.atomic.AtomicInteger()
        val flags = java.util.concurrent.atomic.AtomicLong()
        var message by mutableStateOf("first")
        mainThread {
            owner = Owner().apply { registry.currentState = Lifecycle.State.RESUMED }
            activity.setMarkdownClockContent({ (ui.mainClock.currentTime + 1L) * 1_000_000L }) {
                AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                    CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                        ChatPageHost("chat", onPresentedDraw = { presented.incrementAndGet() },
                            onPresentationProgress = { _, snapshot -> flags.set(snapshot.flags) },
                            onSidebarSwitchListDraw = { reported.incrementAndGet() }) { _, ready ->
                            val report = LocalSidebarSwitchListDraw.current
                            val rendered = message
                            androidx.compose.runtime.SideEffect { commits.incrementAndGet(); ready(true) }
                            Box(Modifier.size(120.dp).testTag("resume-diagnostic-body").drawWithContent {
                                drawContent()
                                draws.incrementAndGet()
                                report?.invoke { rendered }
                            }) { Text(rendered) }
                        }
                    }
                }
            }
        }
        ui.waitUntil(5_000) { presented.get() > 0 && reported.get() > 0 }
        ui.waitForIdle()
        fun capture() = captureScreenNode(ui.onNodeWithTag("resume-diagnostic-body")).asAndroidBitmap()
        repeat(2) {
            val original = capture()
            val host = hostDraws.get()
            val before = commits.get()
            val drawn = draws.get()
            val paused = reported.get()
            val shown = presented.get()
            mainThread { owner.registry.currentState = Lifecycle.State.CREATED }
            // The host still draws the committed layer while waiting. A new
            // native body draw is required on resume, not on pause.
            try {
                ui.waitUntil(5_000) { (flags.get() and 512L) == 0L && hostDraws.get() > host }
            } catch (e: ComposeTimeoutException) {
                throw AssertionError("Pause $it flags=${flags.get()} host=$host/${hostDraws.get()} " +
                    "body=$drawn/${draws.get()} commits=$before/${commits.get()}", e)
            }
            ui.waitForIdle()
            assertEquals(before, commits.get())
            assertEquals(drawn, draws.get())
            mainThread { message = "updated $it" }
            ui.waitUntil(5_000) { commits.get() > before }
            ui.waitForIdle()
            assertTrue("Paused layer must keep the previous pixels", original.sameAs(capture()))
            assertEquals(drawn, draws.get())
            assertEquals(paused, reported.get())
            assertEquals(shown, presented.get())
            val updated = commits.get()
            mainThread { owner.registry.currentState = Lifecycle.State.RESUMED }
            ui.waitUntil(5_000) {
                (flags.get() and 512L) != 0L && draws.get() > drawn &&
                    reported.get() > paused && presented.get() > shown
            }
            ui.waitForIdle()
            assertFalse("Resume must present the updated pixels", original.sameAs(capture()))
            assertEquals(updated, commits.get())
            ui.onNodeWithText("updated $it").assertIsDisplayed()
        }
    }

    fun testLimitedCompilerProbesKeepFrameLeaseAndResetOnNewReturn() {
        var now = 0L
        var reads = 0
        val recorder = app.daiyu.android.diagnostics.BackPerformanceRecorder(
            clock = { reads++; now }, epoch = { 1L }, emit = {})
        val kind = app.daiyu.android.diagnostics.BackPerformanceRecorder.Kind.CUSTOM_SWIPE
        assertFalse(recorder.hasCompositionBudget())
        val token = recorder.start(Any(), kind)
        val samples = app.daiyu.android.diagnostics.BackCompositionSamples(
            clock = { now }, observed = recorder::compositionObserved, limited = recorder::compositionLimited,
            completed = recorder::composition, callBudget = 1)
        samples.start(token, "parent")
        samples.start(token, "child")
        val limitReads = reads
        repeat(1000) { if (recorder.hasCompositionBudget()) recorder.compositionToken() }
        assertEquals(limitReads, reads)
        assertEquals(token, recorder.compositionToken())
        now += 100L
        val next = recorder.start(Any(), kind)
        assertTrue(recorder.hasCompositionBudget())
        assertTrue(samples.enabled(recorder.compositionToken()))
        recorder.compositionLimited(token)
        assertTrue(recorder.hasCompositionBudget())
        assertEquals(next, recorder.compositionToken())
    }

    fun testCoveredReturnRestartsFollowOnceAndKeepsReaderPosition() {
        val epochs = java.util.concurrent.CopyOnWriteArrayList<Long>()
        app.daiyu.android.diagnostics.ChatGeometryTrace.observe { row ->
            if (row.optString("event") == "chat_follow_collector_start") epochs.add(row.getLong("epoch"))
        }.use {
            mount()
            mainThread { request = ChatScrollRequest(2, messageId = "u1", followBottom = false) }
            ui.waitForIdle()
            val before = top("chat-turn:u1")
            assertEquals(listOf(0L), epochs.toList())
            var previous = epochs.last()
            for (pageFirst in listOf(true, false)) {
                mainThread { contentActive = false; owner.registry.currentState = Lifecycle.State.CREATED }
                ui.waitForIdle()
                mainThread { height += 100.dp; epochs.clear() }
                ui.waitForIdle()
                mainThread {
                    if (pageFirst) contentActive = true else owner.registry.currentState = Lifecycle.State.RESUMED
                }
                ui.waitForIdle()
                mainThread {
                    if (pageFirst) owner.registry.currentState = Lifecycle.State.RESUMED else contentActive = true
                }
                ui.waitUntil(5_000) { epochs.any { it > previous } }
                ui.waitForIdle()
                assertEquals("Duplicated return: $epochs", listOf(previous + 1L), epochs.toList())
                assertEquals(before, top("chat-turn:u1"), 1f)
                ui.onNodeWithText("history 1").assertIsDisplayed()
                previous = epochs.last()
            }
        }
    }

    fun testInactivePageGrowthPreservesManualReadingOwnership() {
        mount()
        mainThread { request = ChatScrollRequest(2, messageId = "u1", followBottom = false) }
        ui.waitForIdle()
        val before = top("chat-turn:u1")
        mainThread { contentActive = false; height += 300.dp }
        ui.waitForIdle()
        mainThread { contentActive = true }
        ui.waitForIdle()
        assertEquals(before, top("chat-turn:u1"), 1f)
        ui.onNodeWithText("history 1").assertIsDisplayed()
    }

    fun testStreamingPrefixResumesFollowingBeforeTheLatestProjectionCompletes() {
        val first = "Streaming **body**."
        val second = first + "\n\n" + "New paragraph.\n\n".repeat(18)
        val third = second + "Latest paragraph."
        val secondEntered = CountDownLatch(1)
        val thirdEntered = CountDownLatch(1)
        val releaseSecond = CountDownLatch(1)
        val releaseThird = CountDownLatch(1)
        val parser: (String) -> List<MarkdownBlock> = { text ->
            if (text == second) { secondEntered.countDown(); releaseSecond.await() }
            if (text == third) { thirdEntered.countDown(); releaseThird.await() }
            MarkdownParser.parse(text)
        }
        var text by mutableStateOf(first)
        try {
            mainThread {
                owner = Owner().apply { registry.currentState = Lifecycle.State.RESUMED }
                activity.setMarkdownClockContent({ (ui.mainClock.currentTime + 1L) * 1_000_000L }) {
                    AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                        CompositionLocalProvider(LocalLifecycleOwner provides owner, LocalMarkdownParser provides parser) {
                            Box(Modifier.size(320.dp, 240.dp)) {
                                ChatMessageList(List(6) { ChatTurnUi.User("u$it", "history $it") } +
                                    ChatTurnUi.Assistant("tail", status = RunStatus.RUNNING,
                                        isStreaming = true, finalText = text),
                                    ChatScreenActions(), scrollRequest = ChatScrollRequest(1), turnExtras = {
                                        Text("resume prefix marker")
                                    })
                            }
                        }
                    }
                }
            }
            ui.waitUntil(5_000) { ui.onAllNodes(hasText("Streaming body."), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithText("resume prefix marker").assertIsDisplayed()
            mainThread { owner.registry.currentState = Lifecycle.State.CREATED; text = second }
            ui.waitUntil(5_000) { secondEntered.count == 0L }
            mainThread { text = third }
            releaseSecond.countDown()
            ui.waitUntil(5_000) { thirdEntered.count == 0L }
            mainThread { owner.registry.currentState = Lifecycle.State.RESUMED }
            ui.waitForIdle()
            ui.onNodeWithText("resume prefix marker").assertIsDisplayed()
            ui.onAllNodes(hasText("New paragraph."), useUnmergedTree = true).assertCountEquals(18)
            assertEquals("Following cannot require the blocked exact projection", 1L, releaseThird.count)
        } finally { releaseSecond.countDown(); releaseThird.countDown() }
        assertEquals(0, fixture.opens.get())
    }

    fun testStoppedGrowthDoesNotScrollAndResumeAlignsWithoutAnEasingTail() {
        mount()
        mainThread { owner.registry.currentState = Lifecycle.State.CREATED }
        val stopped = top("chat-turn:tail")
        mainThread { height += 300.dp }
        ui.waitForIdle()
        assertEquals("Stopped content cannot start following", stopped, top("chat-turn:tail"), 1f)
        ui.mainClock.autoAdvance = false
        try {
            ui.runOnUiThread { owner.registry.currentState = Lifecycle.State.RESUMED }
            val density = activity.resources.displayMetrics.density
            var corrections = 0
            var previous = stopped
            repeat(12) {
                val current = frame()
                if (kotlin.math.abs(current - previous) > 1f) corrections++
                val movement = stopped - current
                assertTrue("No partial easing on resume: $movement",
                    kotlin.math.abs(movement) <= 1f || kotlin.math.abs(movement - 300f * density) <= 2f)
                previous = current
            }
            assertEquals("Background growth must align exactly once", 1, corrections)
            assertEquals(300f * density, stopped - previous, 2f)
        } finally {
            ui.mainClock.autoAdvance = true
        }
        ui.onNodeWithText("resume tail marker").assertIsDisplayed()
        assertEquals(0, fixture.opens.get())
    }

    fun testCompletedTextAndConsumedRequestStayStillAcrossRepeatedResume() {
        mount(formatted = true)
        val before = top("chat-turn:tail")
        repeat(2) {
            mainThread { owner.registry.currentState = Lifecycle.State.CREATED }
            ui.mainClock.autoAdvance = false
            try {
                ui.runOnUiThread { owner.registry.currentState = Lifecycle.State.RESUMED }
                repeat(12) {
                    assertEquals("Consumed serial cannot jump even for one frame", before, frame(), 1f)
                    ui.onNodeWithText("恢复前完整标题").assertExists()
                    ui.onNodeWithText("**恢复前完整标题**").assertDoesNotExist()
                    ui.onNodeWithTag("markdown-pending").assertDoesNotExist()
                }
            } finally {
                ui.mainClock.autoAdvance = true
            }
        }
        assertEquals(0, fixture.opens.get())
    }

    fun testBackgroundMarkdownReplacementIsCompleteBeforeResumeAlignment() {
        val replacement = "## 后台替换后的完整标题\n\n" +
            "中文正文丙，包含 **粗体** 与一段完整替换的消息。\n\n" +
            "- 替换第一项\n- 替换第二项\n\n" +
            "后台新增正文乙，这段内容在返回前已经收到。"
        assertFalse("This case must replace complete Markdown, not append to its old prefix",
            replacement.startsWith(formattedBody))
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val parseCalls = java.util.concurrent.atomic.AtomicInteger()
        val parseReturns = java.util.concurrent.atomic.AtomicInteger()
        val parseFailure = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
        val parser: (String) -> List<MarkdownBlock> = { text ->
            if (text == replacement) {
                parseCalls.incrementAndGet()
                entered.countDown()
                release.await()
                try {
                    MarkdownParser.parse(text).also { parseReturns.incrementAndGet() }
                } catch (failure: Throwable) {
                    parseFailure.compareAndSet(null, failure)
                    throw failure
                }
            } else MarkdownParser.parse(text)
        }
        val paintProbe = MarkdownPaintSlotsProbe()
        try {
            mount(formatted = true, parser = parser, paintProbe = paintProbe)
            ui.waitUntil(5_000) {
                ui.onAllNodesWithContentDescription("复制回答", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }
            mainThread { owner.registry.currentState = Lifecycle.State.CREATED }
            val before = top("chat-turn:tail")
            mainThread { body = replacement }
            ui.waitUntil(5_000) { entered.count == 0L }
            ui.waitForIdle()
            assertEquals("Pending replacement must retain the occupied action slot", before, top("chat-turn:tail"), 1f)
            ui.onAllNodesWithText("恢复前完整标题", useUnmergedTree = true).assertCountEquals(0)
            ui.onAllNodesWithText(replacement, useUnmergedTree = true).assertCountEquals(0)
            ui.mainClock.autoAdvance = false
            release.countDown()
            val samples = java.util.ArrayDeque<String>()
            val startedAt = ui.mainClock.currentTime
            var frames = 0
            try {
                ui.waitUntil(5_000) {
                    ui.mainClock.advanceTimeByFrame()
                    frames++
                    val hasText = ui.onAllNodesWithText("后台新增正文乙，这段内容在返回前已经收到。", useUnmergedTree = true)
                        .fetchSemanticsNodes().isNotEmpty()
                    val hasActions = hasText && ui.onAllNodesWithContentDescription("复制回答", useUnmergedTree = true)
                        .fetchSemanticsNodes().isNotEmpty()
                    samples.addLast("frame=$frames virtualMs=${ui.mainClock.currentTime - startedAt} " +
                        "parsed=${parseReturns.get()}/${parseCalls.get()} text=$hasText actions=${if (hasText) hasActions else "not-sampled"}")
                    if (samples.size > 8) samples.removeFirst()
                    hasText && hasActions
                }
            } catch (failure: Throwable) {
                var paintDump = "<not sampled>"
                instrumentation.runOnMainSync {
                    paintDump = runCatching { paintProbe.sample("background-resume") }
                        .getOrElse { "probe failed: $it" }
                }
                failure.addSuppressed(AssertionError("Background parse publication before resume: " +
                    "entered=${entered.count == 0L} released=${release.count == 0L} " +
                    "calls=${parseCalls.get()} returns=${parseReturns.get()} parserFailure=${parseFailure.get()}\n" +
                    samples.joinToString("\n") + "\n$paintDump"))
                throw failure
            }
            ui.waitForIdle()
            assertEquals(before, top("chat-turn:tail"), 1f)
            ui.mainClock.autoAdvance = false
            ui.runOnUiThread { owner.registry.currentState = Lifecycle.State.RESUMED }
            var previous = before
            var corrections = 0
            repeat(12) {
                val current = frame()
                if (kotlin.math.abs(current - previous) > 1f) corrections++
                previous = current
                ui.onNodeWithText("后台新增正文乙，这段内容在返回前已经收到。").assertExists()
                ui.onNodeWithTag("markdown-pending").assertDoesNotExist()
            }
            assertEquals("Formatted background growth must align without partial motion", 1, corrections)
            assertTrue(previous < before - 1f)
        } finally {
            release.countDown()
            ui.mainClock.autoAdvance = true
        }
        ui.onNodeWithText("resume tail marker").assertIsDisplayed()
        assertEquals(0, fixture.opens.get())
    }

    fun testInactiveTerminalAppendIsPresentationReadyBeforeReveal() {
        val replyId = "inactive-terminal-append"
        val terminalAdvances = java.util.concurrent.atomic.AtomicInteger()
        val first = "已经显示的正文甲。"
        val appended = first + "后".repeat(80)
        assertTrue(appended.startsWith(first))
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val advances = java.util.concurrent.atomic.AtomicInteger()
        val completed = java.util.concurrent.atomic.AtomicInteger()
        var text by mutableStateOf(first)
        var awaitingAppend by mutableStateOf(false)
        var releaseReady by mutableStateOf(false)
        var presentationReady by mutableStateOf(false)
        val parser: (String) -> List<MarkdownBlock> = { source ->
            if (source == appended) {
                entered.countDown()
                release.await()
            }
            MarkdownParser.parse(source)
        }
        val paintProbe = MarkdownPaintSlotsProbe()
        var geometry: () -> String = { "not captured" }
        var ticksStarted = 0
        var ticksFinished = 0
        var advanceNanos = 0L
        var maximumAdvanceNanos = 0L
        var fetchNanos = 0L
        var maximumFetchNanos = 0L
        var scanNanos = 0L
        fun timingSummary() = "advanceMs=${advanceNanos / 1_000_000L} " +
            "maxAdvanceMs=${maximumAdvanceNanos / 1_000_000L} " +
            "fetchMs=${fetchNanos / 1_000_000L} maxFetchMs=${maximumFetchNanos / 1_000_000L} " +
            "scanMs=${scanNanos / 1_000_000L}"
        fun tick() {
            ticksStarted++
            ui.mainClock.advanceTimeByFrame()
            ui.waitForIdle()
            ticksFinished++
        }
        fun hasActions(): Boolean =
            ui.onAllNodesWithContentDescription("复制回答", useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        fun visible(): Int =
            ui.onAllNodes(hasText(first, substring = true), useUnmergedTree = true)
                .fetchSemanticsNodes()
                .flatMap { it.config[androidx.compose.ui.semantics.SemanticsProperties.Text] }
                .map { it.text }
                .filter { it.startsWith(first) }
                .maxOf { it.length }
        data class PresentationSample(val visibleLength: Int, val hasCopy: Boolean, val hasAppended: Boolean)
        val prefixMatcher = hasText(first, substring = true)
        val copyMatcher = hasContentDescription("复制回答")
        val appendedMatcher = hasText(appended)
        fun presentationSample(): PresentationSample {
            val fetchStart = System.nanoTime()
            val nodes = ui.onAllNodes(prefixMatcher or copyMatcher,
                useUnmergedTree = true).fetchSemanticsNodes()
            val scanStart = System.nanoTime()
            val fetchElapsed = scanStart - fetchStart
            fetchNanos += fetchElapsed
            maximumFetchNanos = maxOf(maximumFetchNanos, fetchElapsed)
            var length = -1
            var hasCopy = false
            var hasAppended = false
            for (node in nodes) {
                if (prefixMatcher.matches(node)) {
                    for (text in node.config[androidx.compose.ui.semantics.SemanticsProperties.Text]) {
                        if (text.text.startsWith(first)) length = maxOf(length, text.text.length)
                    }
                }
                hasCopy = hasCopy || copyMatcher.matches(node)
                hasAppended = hasAppended || appendedMatcher.matches(node)
            }
            check(length >= 0) { "The presented prefix disappeared" }
            scanNanos += System.nanoTime() - scanStart
            return PresentationSample(length, hasCopy, hasAppended)
        }
        fun sampledTick(): PresentationSample {
            ticksStarted++
            val advanceStart = System.nanoTime()
            ui.mainClock.advanceTimeByFrame()
            val advanceElapsed = System.nanoTime() - advanceStart
            advanceNanos += advanceElapsed
            maximumAdvanceNanos = maxOf(maximumAdvanceNanos, advanceElapsed)
            // Fetch performs the idle/draw synchronization for this observation.
            val sample = presentationSample()
            ticksFinished++
            return sample
        }
        fun assertNotCompleted(sample: PresentationSample? = null) {
            assertEquals("Unread suffix must not acknowledge completion", 0, completed.get())
            if (sample == null) ui.onNodeWithContentDescription("复制回答").assertDoesNotExist()
            else assertFalse("Unread suffix cannot expose copy actions", sample.hasCopy)
        }
        try {
            mainThread {
                owner = Owner().apply { registry.currentState = Lifecycle.State.RESUMED }
                activity.setMarkdownClockContent({ (ui.mainClock.currentTime + 1L) * 1_000_000L }) {
                    AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                        CompositionLocalProvider(
                            LocalLifecycleOwner provides owner,
                            LocalMarkdownParser provides parser,
                            LocalChatPresentationActive provides
                                (!awaitingAppend || releaseReady && presentationReady),
                        ) {
                            Box(Modifier.size(320.dp, 240.dp)) {
                                ChatMessageList(
                                    listOf(ChatTurnUi.Assistant(
                                        replyId,
                                        status = RunStatus.COMPLETED,
                                        finalText = text,
                                    )),
                                    ChatScreenActions(
                                        onVisibleTextAdvance = {
                                            if (it == replyId) advances.incrementAndGet()
                                        },
                                        onTerminalTextAdvance = {
                                            if (it == replyId) terminalAdvances.incrementAndGet()
                                        },
                                        onVisibleCompleted = {
                                            if (replyId in it) completed.incrementAndGet()
                                        },
                                    ),
                                    scrollRequest = ChatScrollRequest(1),
                                    turnExtras = { turn ->
                                        if (turn.id == replyId) {
                                            paintProbe.Capture(replyId)
                                            val viewport = LocalWorkflowDisclosureContext.current?.viewport
                                            val clearance = LocalStreamingTextClearance.current
                                            val playback = LocalReplyPlayback.current
                                            val active = LocalChatPresentationActive.current
                                            androidx.compose.runtime.SideEffect {
                                                geometry = {
                                                    "paused=${playback?.paused} observedActive=$active " +
                                                        "held=${clearance?.held} ${viewport?.diagnostics?.invoke()}"
                                                }
                                            }
                                        }
                                    },
                                    onPresentationReady = { presentationReady = it },
                                )
                            }
                        }
                    }
                }
            }
            ui.waitUntil(5_000) {
                hasActions() && presentationReady && completed.get() > 0
            }
            ui.onNodeWithText(first).assertExists()
            ui.mainClock.autoAdvance = false
            mainThread {
                awaitingAppend = true
                text = appended
                advances.set(0)
                completed.set(0)
            }
            ui.waitUntil(5_000) {
                tick()
                entered.count == 0L && !presentationReady
            }
            assertNotCompleted()
            release.countDown()
            ui.waitUntil(5_000) {
                tick()
                presentationReady
            }
            assertFalse(releaseReady)
            repeat(12) {
                tick()
                assertTrue(presentationReady)
                val sample = presentationSample()
                assertEquals("Inactive append must retain its displayed prefix", first.length, sample.visibleLength)
                assertEquals("Inactive append cannot emit typing advances", 0, advances.get())
                assertFalse("Inactive append cannot expose its full suffix", sample.hasAppended)
                assertNotCompleted(sample)
            }
            instrumentation.runOnMainSync { releaseReady = true }
            var previous = first.length
            val startTicks = ticksStarted
            val finishTicks = ticksFinished
            val startClock = ui.mainClock.currentTime
            advanceNanos = 0L
            maximumAdvanceNanos = 0L
            fetchNanos = 0L
            maximumFetchNanos = 0L
            scanNanos = 0L
            val startWall = System.nanoTime()
            try {
                fun checkDeadline() {
                    assertTrue("W3 timed out after 5000 ms", System.nanoTime() - startWall <= 5_000_000_000L)
                }
                while (true) {
                    checkDeadline()
                    val sample = sampledTick()
                    val current = sample.visibleLength
                    assertTrue("A released snapshot never rewinds or passes its input", current in previous..appended.length)
                    if (current < appended.length) assertNotCompleted(sample)
                    previous = current
                    checkDeadline()
                    if (current == appended.length && sample.hasCopy && completed.get() > 0) break
                }
            } catch (failure: Throwable) {
                val endClock = ui.mainClock.currentTime
                val wallMs = (System.nanoTime() - startWall) / 1_000_000L
                val semantics = runCatching { "visible=${visible()} actions=${hasActions()}" }
                    .getOrElse { "semanticsFailure=${it.javaClass.simpleName}" }
                var paint = "not sampled"
                var viewport = "not sampled"
                runCatching {
                    instrumentation.runOnMainSync {
                        paint = runCatching { paintProbe.sample(replyId) }
                            .getOrElse { "probeFailure=${it.javaClass.simpleName}" }
                        viewport = runCatching { androidx.compose.runtime.snapshots.Snapshot.withoutReadObservation { geometry() } }
                            .getOrElse { "geometryFailure=${it.javaClass.simpleName}" }
                    }
                }.onFailure { failure.addSuppressed(it) }
                failure.addSuppressed(AssertionError("W3 original wait failed: " +
                    "ticksStarted=${ticksStarted - startTicks} ticksFinished=${ticksFinished - finishTicks} " +
                    "clock=$startClock..$endClock wallMs=$wallMs previous=$previous " +
                    "${timingSummary()} " +
                    "advances=${advances.get()} completed=${completed.get()} ready=$presentationReady " +
                    "requestedPresentationActive=${!awaitingAppend || releaseReady && presentationReady} " +
                    "postFailure $semantics geometry=$viewport\n$paint"))
                throw failure
            }
            assertEquals("A historical completed reply cannot emit live feedback", 0, advances.get())
            assertEquals("Revealing a historical suffix cannot arm terminal feedback", 0, terminalAdvances.get())
            ui.onNodeWithText(appended).assertExists()
        } finally {
            release.countDown()
            ui.mainClock.autoAdvance = true
        }
        assertEquals(0, fixture.opens.get())
    }

    fun testTouchOwnershipSurvivesResumeAndTemporaryViewportChanges() {
        mount()
        // A stationary bottom tap intentionally preserves follow. Move into history
        // and stop before releasing so a fling cannot change the sampled anchor.
        ui.onNodeWithTag("chat-messages").performTouchInput {
            down(center.copy(y = this.height * .15f))
            moveTo(center.copy(y = this.height * .85f), delayMillis = 160)
            advanceEventTime(200)
            up()
        }
        ui.waitForIdle()
        ui.onNodeWithText("resume tail marker").assertIsNotDisplayed()
        mainThread { owner.registry.currentState = Lifecycle.State.CREATED; viewport = 320.dp }
        ui.waitForIdle()
        val before = top("chat-turn:tail")
        mainThread { height += 300.dp }
        ui.waitForIdle()
        assertEquals("Stopped growth cannot reclaim a touched reading position", before, top("chat-turn:tail"), 1f)
        mainThread { owner.registry.currentState = Lifecycle.State.RESUMED; viewport = 240.dp }
        ui.waitForIdle()
        assertEquals("Resume cannot reclaim a touched reading position", before, top("chat-turn:tail"), 1f)
        ui.onNodeWithText("resume tail marker").assertIsNotDisplayed()
        mainThread { request = ChatScrollRequest(2) }
        ui.waitForIdle()
        ui.onNodeWithText("resume tail marker").assertIsDisplayed()
        assertEquals(0, fixture.opens.get())
    }

    fun testFinishedHistoryDragCannotRearmFollowOnLaterLayoutOnlyChanges() {
        mount()
        ui.onNodeWithTag("chat-messages").performTouchInput { swipeDown() }
        ui.waitForIdle()
        ui.onNodeWithText("resume tail marker").assertIsNotDisplayed()
        // Temporarily fit the tail after the user has finished reading away from the bottom.
        mainThread { height = 0.dp; viewport = 600.dp }
        ui.waitForIdle()
        ui.onNodeWithText("resume tail marker").assertIsDisplayed()
        val before = top("chat-turn:tail")
        mainThread { height = 600.dp }
        ui.waitForIdle()
        assertEquals("Layout-only end-of-list must not rearm a finished drag", before, top("chat-turn:tail"), 1f)
        assertEquals(0, fixture.opens.get())
    }

    fun testCompressionPrefixDoesNotReplayWhenSplitOrScrolledBackIntoView() {
        val prefixKey = "sealed-prefix"
        val prefixText = "压缩前已经显示的正文"
        val mounted = java.util.concurrent.atomic.AtomicBoolean(false)
        val advances = java.util.concurrent.atomic.AtomicInteger()
        val control = ReplyPresentationControl(prefixKey, initiallyLive = true)
        val step = WorkStepUi("before-compression-tool", "测试工具", "", WorkStepState.OK)
        val before = ChatTurnUi.Assistant(prefixKey, status = RunStatus.RUNNING, isStreaming = true,
            content = listOf(MessageContentUi.Text("prior-body", prefixText), MessageContentUi.Tool(step)),
            workProcess = WorkProcessUi(listOf(WorkSegmentUi(steps = listOf(step))), "进行中", running = true))
        var rows by mutableStateOf<List<ChatTurnUi>>(listOf(ChatTurnUi.User("sealed-user", "问题"), before))
        var navigation by mutableStateOf(ChatScrollRequest(1))
        mainThread {
            activity.setMarkdownClockContent({ (ui.mainClock.currentTime + 1L) * 1_000_000L }) {
                AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                    Box(Modifier.size(320.dp, 240.dp)) {
                        ChatMessageList(rows, ChatScreenActions(onVisibleTextAdvance = { if (it == prefixKey) advances.incrementAndGet() }),
                            scrollRequest = navigation, replyPlayback = ReplyPlayback(control, runtimePaused = false), turnExtras = { turn ->
                                if (turn.listKey == prefixKey) androidx.compose.runtime.DisposableEffect(Unit) {
                                    mounted.set(true)
                                    onDispose { mounted.set(false) }
                                }
                            })
                    }
                }
            }
        }
        ui.waitForIdle()
        assertTrue(mounted.get())
        mainThread {
            rows = listOf(rows.first(), before.copy(workflowPrefixSealed = true, isStreaming = false,
                workProcess = before.workProcess?.copy(running = false, summary = "已完成"))) +
                List(48) { ChatTurnUi.User("sealed-history-$it", "history $it") }
            navigation = ChatScrollRequest(2)
        }
        val list = ui.onNodeWithTag("chat-messages")
        ui.waitForIdle()
        list.performScrollToIndex(49)
        ui.onNodeWithTag("chat-turn:sealed-history-47").assertIsDisplayed()
        ui.waitUntil(5_000) { !mounted.get() }
        val advanceCount = advances.get()
        // Route the return through the real keyed navigation owner. A raw index scroll
        // leaves tail-follow armed and can be undone by the next native layout pass.
        mainThread { navigation = ChatScrollRequest(3, followBottom = false, listKey = prefixKey) }
        ui.waitUntil(5_000) { mounted.get() }
        ui.onNodeWithTag("chat-turn:$prefixKey").assertIsDisplayed()
        ui.onNodeWithText(prefixText).assertIsDisplayed()
        ui.onNodeWithTag("work-process-header").assert(SemanticsMatcher.expectValue(
            androidx.compose.ui.semantics.SemanticsProperties.StateDescription, "已折叠"))
        assertEquals(advanceCount, advances.get())
    }

    fun testCompletedReplyDoesNotReplayAfterLazyDisposalAndTailReplacement() {
        exerciseReplyHistoryRemount(partial = false)
    }

    fun testPartialReplyKeepsItsFrontierAndPacesOffscreenSuffixAfterLazyDisposal() {
        exerciseReplyHistoryRemount(partial = true)
    }

    private fun exerciseReplyHistoryRemount(partial: Boolean) {
        val replyId = "scroll-retained-reply"
        val text = if (partial) "字".repeat(80) else "已经显示的正文不能因为滑动聊天记录而再次播放。"
        val initial = if (partial) text.take(12) else text
        val oldControl = ReplyPresentationControl(replyId, initiallyLive = true)
        var turns by mutableStateOf<List<ChatTurnUi>>(listOf(ChatTurnUi.User("scroll-question", "question")))
        var playback by mutableStateOf<ReplyPlayback?>(null)
        var navigation by mutableStateOf(ChatScrollRequest(1))
        val mounted = java.util.concurrent.atomic.AtomicBoolean(false)
        val mounts = java.util.concurrent.atomic.AtomicInteger()
        val advances = java.util.concurrent.atomic.AtomicInteger()
        var suppliedControl: ReplyPresentationControl? = null
        mainThread {
            activity.setMarkdownClockContent({ (ui.mainClock.currentTime + 1L) * 1_000_000L }) {
                AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                    Box(Modifier.size(320.dp, 240.dp)) {
                        ChatMessageList(turns, ChatScreenActions(onVisibleTextAdvance = {
                            if (it == replyId) advances.incrementAndGet()
                        }), scrollRequest = navigation, replyPlayback = playback, turnExtras = { turn ->
                            if (turn.listKey == replyId) {
                                val supplied = LocalReplyPlayback.current?.control
                                androidx.compose.runtime.SideEffect { suppliedControl = supplied }
                                androidx.compose.runtime.DisposableEffect(Unit) {
                                    mounts.incrementAndGet()
                                    mounted.set(true)
                                    onDispose { mounted.set(false) }
                                }
                            }
                        })
                    }
                }
            }
        }
        ui.waitForIdle()
        ui.mainClock.autoAdvance = false
        fun tick(count: Int = 1) { repeat(count) {
            ui.mainClock.advanceTimeByFrame()
            ui.waitForIdle()
            awaitNativeWindowDraw(activity.window.decorView)
        } }
        try {
            mainThread {
                playback = ReplyPlayback(oldControl, runtimePaused = false)
                turns = turns + ChatTurnUi.Assistant(replyId, status = RunStatus.RUNNING, isStreaming = true)
            }
            tick(8)
            mainThread {
                turns = turns.dropLast(1) + ChatTurnUi.Assistant(replyId, finalText = initial,
                    status = RunStatus.RUNNING, isStreaming = true)
            }
            val parser = MarkdownParserIdentity(defaultMarkdownParser)
            lateinit var lane: ReplyTypingLane
            var frontier = 0
            for (frame in 0 until 120) {
                tick()
                mainThread {
                    lane = oldControl.lane("body:$replyId", parser, 0L) { error("Production body lane must exist") }
                    lane.motion.target?.let { target ->
                        frontier = lane.motion.visible(target)
                    }
                }
                if (frontier == initial.length && lane.inks["final"]?.paintedLength(0) == initial.length) break
            }
            assertEquals("The received snapshot must be shown before disposal", initial.length, frontier)
            val retainedInk = checkNotNull(lane.inks["final"])
            assertEquals("Wait for the actual visible prefix, not only admission", initial.length,
                retainedInk.paintedLength(0))
            ui.waitUntil(5_000) { advances.get() > 0 }
            assertSame(oldControl, suppliedControl)
            ui.onNodeWithTag("chat-messages").performTouchInput { click(center) }
            val beforeDisposal = advances.get()
            mainThread {
                turns = turns.map { turn -> if (turn is ChatTurnUi.Assistant && turn.listKey == replyId)
                    turn.copy(status = RunStatus.COMPLETED, isStreaming = false) else turn } +
                    List(48) { ChatTurnUi.User("scroll-history-$it", "history row $it") } +
                    ChatTurnUi.Assistant("scroll-new-reply", status = RunStatus.RUNNING, isStreaming = true)
                playback = ReplyPlayback(ReplyPresentationControl("scroll-new-reply", true), runtimePaused = true)
                navigation = ChatScrollRequest(2)
            }
            tick(24)
            assertFalse("The old lazy item must actually be disposed", mounted.get())
            val suffix = if (partial) "后".repeat(80) else ""
            mainThread {
                turns = turns.map { turn -> if (turn is ChatTurnUi.Assistant && turn.listKey == replyId)
                    turn.copy(finalText = text + suffix) else turn }
            }
            ui.mainClock.advanceTimeBy(10_000L)
            ui.waitForIdle()
            val frozen = lane.motion.target!!.let(lane.motion::visible)
            assertTrue("Disposal must preserve the already shown prefix", frozen >= frontier)
            ui.onNodeWithTag("chat-messages").performTouchInput { click(center) }
            ui.onNodeWithTag("chat-messages").performScrollToIndex(1)
            tick()
            assertTrue(mounted.get())
            assertTrue("Must remount rather than only recompose", mounts.get() >= 2)
            assertSame("History must reconnect its actual former control", oldControl, suppliedControl)
            val restored = oldControl.lane("body:$replyId", parser, 0L) { error("No new history lane") }
            assertSame(lane, restored)
            val remounted = restored.motion.target!!.let(restored.motion::visible)
            assertTrue("The shown prefix must never rewind", remounted >= frozen)
            if (partial) {
                var painted = retainedInk.paintedLength(0)
                var sawIntermediate = false
                for (frame in 0 until (text.length + suffix.length) * 4 + 24) {
                    tick()
                    val ink = checkNotNull(restored.inks["final"])
                    assertSame("Remount must retain the actual previously painted ink", retainedInk, ink)
                    val next = ink.paintedLength(0)
                    assertTrue("Offscreen suffix cannot rewind or pass its received input", next in painted..(text.length + suffix.length))
                    if (next in (initial.length + 1) until (text.length + suffix.length)) sawIntermediate = true
                    painted = next
                    if (painted == text.length + suffix.length) break
                    if (frame > 0 && frame % 24 == 0) {
                        val row = ui.onNodeWithTag("chat-turn:$replyId", useUnmergedTree = true).fetchSemanticsNode()
                        val list = ui.onNodeWithTag("chat-messages")
                        val safeBottom = list.fetchSemanticsNode().boundsInRoot.bottom -
                            28f * activity.resources.displayMetrics.density
                        val overflow = row.positionInRoot.y + row.size.height - safeBottom
                        if (overflow > 0f) list.performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.ScrollBy) { scroll ->
                            assertTrue("Growing history must remain scrollable to its new last line", scroll(0f, overflow))
                        }
                    }
                }
                assertEquals("Remounted suffix must drain through real draw frames", text.length + suffix.length, painted)
                assertTrue("Offscreen suffix must remain paced rather than jump to its end", sawIntermediate)
                assertEquals("Historical growth cannot emit live feedback", beforeDisposal, advances.get())
                // The legacy action-bar projection is published independently of the drawn document.
                ui.waitUntil(5_000) {
                    tick()
                    restored.motion.target?.let { it.total == text.length + suffix.length && restored.motion.visible(it) == it.total } == true
                }
                assertEquals("Settling the footer must not replay live feedback", beforeDisposal, advances.get())
                assertEquals(text.length + suffix.length, restored.motion.target!!.let(restored.motion::visible))
                assertEquals("The offscreen suffix must enter the production target", text.length + suffix.length,
                    restored.motion.target!!.total)
                val shown = restored.motion.target!!.let(restored.motion::visible)
                ui.onNodeWithText((text + suffix).take(shown)).assertExists()
            } else {
                tick(8)
                assertEquals("Historical characters must not emit fresh advances", beforeDisposal, advances.get())
                ui.onNodeWithText(text).assertExists()
            }
        } finally { ui.mainClock.autoAdvance = true }
        assertEquals(0, fixture.opens.get())
    }


    fun testScrollingAwayFromFinishedReplyKeepsComposerIdle() = checkFinishedHistoryScroll()

    private fun checkFinishedHistoryScroll() {
        val history = List(60) { ChatTurnUi.User("history-$it", "History row $it") }
        val live = ChatTurnUi.Assistant("last-reply", status = RunStatus.RUNNING, isStreaming = true, finalText = "done")
        var active by mutableStateOf(true)
        var nav by mutableStateOf(ChatScrollRequest(1))
        mainThread {
            activity.setMarkdownClockContent({ (ui.mainClock.currentTime + 1L) * 1_000_000L }) {
                AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                    DaiyuChatScreen(ChatScreenState("history", conversationKey = "history-scroll",
                        turns = history + if (active) live else live.copy(status = RunStatus.COMPLETED, isStreaming = false),
                        composer = ComposerUi(phase = if (active) ComposerPhase.RUNNING else ComposerPhase.IDLE),
                        scrollRequest = nav), ChatScreenActions())
                }
            }
        }
        ui.onNodeWithTag("chat-control").assertContentDescriptionEquals("暂停")
        mainThread { active = false }
        ui.waitUntil(10_000) { ui.onAllNodesWithTag("chat-send").fetchSemanticsNodes().size == 1 }
        ui.onNodeWithText("done").assertIsDisplayed()
        ui.onNodeWithTag("chat-messages").performTouchInput { swipeDown() }
        mainThread { nav = ChatScrollRequest(2, listKey = "history-0", followBottom = false) }
        ui.waitUntil(10_000) { ui.onAllNodesWithTag("chat-turn:history-0").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("History row 0").assertIsDisplayed()
        ui.onNodeWithText("done").assertDoesNotExist()
        ui.onNodeWithTag("chat-control").assertDoesNotExist()
        ui.onNodeWithTag("chat-send").assertContentDescriptionEquals("发送")
        mainThread { nav = ChatScrollRequest(3, listKey = "last-reply", followBottom = false) }
        ui.waitUntil(10_000) { ui.onAllNodesWithTag("chat-turn:last-reply").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("done").assertIsDisplayed()
        ui.onNodeWithTag("chat-control").assertDoesNotExist()
    }

    fun testPagedCompletedHistoryGetsASilentProductionScope() = verifyCompletedHistoryScope(asTail = false)

    fun testLateCompletedHistoryTailWithUnarmedControlStaysSilent() = verifyCompletedHistoryScope(asTail = true)

    private fun verifyCompletedHistoryScope(asTail: Boolean) {
        val advances = java.util.concurrent.atomic.AtomicInteger()
        var turns by mutableStateOf<List<ChatTurnUi>>(listOf(ChatTurnUi.User("initial", "initial")))
        var navigation by mutableStateOf(ChatScrollRequest(1))
        var checked = false
        var animated = true
        mainThread {
            activity.setMarkdownClockContent({ (ui.mainClock.currentTime + 1L) * 1_000_000L }) {
                AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                    Box(Modifier.size(320.dp, 240.dp)) {
                        val tail = turns.lastOrNull() as? ChatTurnUi.Assistant
                        val control = androidx.compose.runtime.remember(tail?.listKey) {
                            ReplyPresentationControl(tail?.listKey, initiallyLive = false)
                        }
                        val playback = ReplyPlayback(control, runtimePaused = false)
                        ChatMessageList(turns, ChatScreenActions(onVisibleTextAdvance = { advances.incrementAndGet() }),
                            scrollRequest = navigation, replyPlayback = playback, turnExtras = { turn ->
                            if (turn.listKey == "paged-completed") {
                                val scope = LocalWorkflowVisualScope.current!!
                                androidx.compose.runtime.SideEffect {
                                    if (!checked) {
                                        animated = scope.claimReasoning("paged-completed", "test-only-claim")
                                        checked = true
                                    }
                                }
                            }
                        })
                    }
                }
            }
        }
        ui.waitForIdle()
        mainThread {
            val history = ChatTurnUi.Assistant("paged-completed", finalText = "已完成的历史正文",
                status = RunStatus.COMPLETED)
            turns = if (asTail) turns + history else listOf(history) + turns
            navigation = ChatScrollRequest(2, listKey = "paged-completed")
        }
        ui.waitForIdle()
        ui.onNodeWithTag("chat-messages").performScrollToIndex(if (asTail) turns.lastIndex else 0)
        ui.waitForIdle()
        assertTrue("The actual paged history item must compose", checked)
        assertFalse("Paging history must not grant a fresh typing ticket", animated)
        assertEquals("An unarmed history control cannot fabricate live typing", 0, advances.get())
        ui.onNodeWithText("已完成的历史正文").assertExists()
        assertEquals(0, fixture.opens.get())
    }

    fun testCompletedLazyRemountRejectsColdEmptyProjection() {
        exerciseColdProjectionRemount(partial = false)
    }

    fun testPartialLazyRemountRejectsColdPrefixAndPacesOnlyTheSuffix() {
        exerciseColdProjectionRemount(partial = true)
    }

    private fun exerciseColdProjectionRemount(partial: Boolean) {
        val first = "字".repeat(500)
        val latest = first + if (partial) "后".repeat(500) else ""
        val control = ReplyPresentationControl("cold-lazy", initiallyLive = true)
        val playback = ReplyPlayback(control, runtimePaused = false)
        val lane = control.lane("body:cold-lazy", MarkdownParserIdentity(defaultMarkdownParser), 0L) { emptyList() }
        val mounted = java.util.concurrent.atomic.AtomicBoolean(false)
        val mounts = java.util.concurrent.atomic.AtomicInteger()
        val advances = java.util.concurrent.atomic.AtomicInteger()
        fun projection(text: String) = MarkdownProjection(listOf(text), mapOf(text to MarkdownParser.parse(text)), defaultMarkdownParser)
        var received by mutableStateOf(first)
        var parsed by mutableStateOf(projection(first))
        var streaming by mutableStateOf(true)
        ui.mainClock.autoAdvance = false
        try {
            mainThread {
                activity.setMarkdownClockContent({ (ui.mainClock.currentTime + 1L) * 1_000_000L }) {
                    AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                        CompositionLocalProvider(LocalReplyPlayback provides playback) {
                            androidx.compose.foundation.lazy.LazyColumn(Modifier.size(320.dp, 240.dp).testTag("cold-lazy-list")) {
                                items(count = 64, key = { it }) { index ->
                                    if (index == 0) {
                                        val reveal = rememberMarkdownReveal(listOf(MarkdownTypingSource("final", received)), parsed,
                                            streaming = streaming, terminal = !streaming, live = streaming, paceTerminal = true,
                                            initialBaseline = emptyList(), presentationLane = "body:cold-lazy",
                                            onVisibleAdvance = { advances.incrementAndGet() })
                                        androidx.compose.runtime.DisposableEffect(Unit) {
                                            mounts.incrementAndGet(); mounted.set(true)
                                            onDispose { mounted.set(false) }
                                        }
                                        Text(received.take(reveal.limit("final")), Modifier.testTag("cold-lazy-body"))
                                    } else Box(Modifier.height(100.dp)) { Text("cold filler $index") }
                                }
                            }
                        }
                    }
                }
            }
            fun tick(count: Int = 1) { repeat(count) { ui.mainClock.advanceTimeByFrame(); ui.waitForIdle() } }
            fun visible(): Int {
                val beforeRead = ui.mainClock.currentTime
                var shown = 0
                instrumentation.runOnMainSync { lane.motion.target?.let { shown = lane.motion.visible(it) } }
                assertEquals("Reading the saved frontier must not advance the animation clock", beforeRead, ui.mainClock.currentTime)
                return shown
            }
            val initialFrames = if (partial) 120 else first.length
            for (frame in 0 until initialFrames) {
                tick()
                val shown = visible()
                if (partial && shown > 0 || !partial && shown == first.length) break
            }
            if (partial) assertTrue(visible() in 1 until first.length) else assertEquals(first.length, visible())
            mainThread { control.pause(true) }
            tick()
            val frozen = visible()
            val before = advances.get()
            ui.onNodeWithTag("cold-lazy-list").performScrollToIndex(63)
            tick(24)
            assertFalse("The real Lazy item must dispose", mounted.get())
            mainThread {
                received = latest; streaming = false
                parsed = if (partial) projection(first.take(7)) else MarkdownProjection(emptyList(), emptyMap(), defaultMarkdownParser)
            }
            ui.mainClock.advanceTimeBy(10_000L); ui.waitForIdle()
            ui.onNodeWithTag("cold-lazy-list").performScrollToIndex(0)
            tick()
            assertTrue(mounted.get()); assertTrue(mounts.get() >= 2)
            assertEquals("A cold parse cannot rewind the saved frontier", frozen, visible())
            ui.onNodeWithTag("cold-lazy-body").assertTextEquals(latest.take(frozen))
            assertEquals(before, advances.get())
            mainThread { parsed = projection(latest) }
            tick(3)
            assertEquals(frozen, visible()); assertEquals(before, advances.get())
            ui.mainClock.advanceTimeBy(60_000L); ui.waitForIdle()
            assertEquals("Pause must freeze every displayed character", frozen, visible())
            mainThread { control.pause(false) }
            tick()
            if (partial) {
                assertEquals("Offscreen time buys no catch-up", frozen + 1, visible())
                var previous = visible()
                val suffixFrames = mutableListOf(previous)
                var continued = false
                repeat(12) {
                    tick(); val shown = visible()
                    suffixFrames += shown
                    assertTrue("The saved frontier cannot rewind: $suffixFrames", shown >= previous)
                    if (shown > previous && shown < latest.length) continued = true
                    previous = shown
                }
                assertTrue("Only the undisplayed suffix must actually type: $suffixFrames", continued)
                assertTrue("Twelve frames must not flush the suffix: $suffixFrames", previous < latest.length)
            } else {
                tick(12)
                assertEquals(first.length, visible())
                assertEquals("Completed history must not emit new typing advances", before, advances.get())
            }
        } finally { ui.mainClock.autoAdvance = true }
        assertEquals(0, fixture.opens.get())
    }

}
