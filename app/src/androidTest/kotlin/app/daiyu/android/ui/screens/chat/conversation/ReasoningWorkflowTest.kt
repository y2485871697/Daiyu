package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.remember
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import app.daiyu.android.WiredActivityTestCase
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.domain.*
import app.daiyu.android.ui.app.AgentAppTheme
import kotlinx.coroutines.runBlocking
import top.yukonga.miuix.kmp.basic.Text

/** Production mapper and AssistantTurn; offline component regression, no tool execution. */
class ReasoningWorkflowTest : WiredActivityTestCase() {
    override val requiresWindowDraw: Boolean = true
    private fun tool(id: String) = MessageBlock.Tool(ToolInvocation(ToolCallId(id), "lookup", "{}"), "done")
    private fun message(blocks: List<MessageBlock>, summaries: List<ReportedReasoning>) = Message(
        MessageId("a"), ConversationId("c"), RunId("r"), "assistant", blocks, RunStatus.COMPLETED, reportedReasoning = summaries)
    private fun mapped(message: Message) = ChatTurnMapper.map(listOf(message)).single() as ChatTurnUi.Assistant
    private fun toolEntryTag(id: String): String {
        val item = mapped(message(listOf(tool(id)), emptyList())).workflowContent().steps
            .withIndex().single { it.value is MessageContentUi.Tool }
        return "workflow-entry:${item.value.workflowKey(item.index)}"
    }
    private fun prepare() = runBlocking {
        val sources = listOf("first summary", "second summary", "answer")
        projectMarkdown(sources)
        projectMarkdown(sources, parser = streamingMarkdownParser)
    }
    private fun awaitHeader() = ui.waitUntil(5_000) { ui.onAllNodesWithTag("work-process-header").fetchSemanticsNodes().size == 1 }
    // Only active plain-BMP fixture tails use frame budgets; admission and control waits keep their bounds.
    private fun awaitActiveDrain(
        expected: String,
        shown: () -> String,
        feedback: () -> Int,
        checkFrame: (String) -> Boolean,
    ) {
        check(!ui.mainClock.autoAdvance)
        ui.waitForIdle()
        awaitNativeWindowDraw(activity.window.decorView)
        var previous = shown()
        var previousFeedback = feedback()
        var previousFeedbackTime = android.os.SystemClock.uptimeMillis()
        assertTrue("Drain must start from a received prefix", expected.startsWith(previous))
        val remaining = expected.length - previous.length
        val maxFrames = remaining * 4 + 24
        val clockAtStart = ui.mainClock.currentTime
        repeat(maxFrames) {
            val previousTime = ui.mainClock.currentTime
            ui.mainClock.advanceTimeByFrame()
            ui.waitForIdle()
            awaitNativeWindowDraw(activity.window.decorView)
            val frameSeconds = ((ui.mainClock.currentTime - previousTime) / 1000.0).coerceAtMost(.05)
            val maxGlyphs = kotlin.math.ceil(frameSeconds * 240.0).toInt()
            val current = shown()
            val currentFeedback = feedback()
            assertTrue("Only received text may be revealed", expected.startsWith(current))
            assertTrue("Drain cannot retract its prefix", current.startsWith(previous))
            if (current.length - previous.length !in 0..maxGlyphs) {
                throw AssertionError("Fixture must stay within 240 graphemes/s: ${previous.length}->${current.length} " +
                    "clock=$previousTime->${ui.mainClock.currentTime} seconds=$frameSeconds limit=$maxGlyphs " +
                    "feedback=$previousFeedback->$currentFeedback\n" +
                    ui.onAllNodes(isRoot(), useUnmergedTree = true).printToString(maxDepth = 24).take(65_536))
            }
            val feedbackTime = android.os.SystemClock.uptimeMillis()
            val maxFeedback = ((feedbackTime - previousFeedbackTime) / ReplyCharacterTicks.PERIOD).toInt() + 1
            assertTrue("Visible feedback must respect the native tick period: $previousFeedback->$currentFeedback",
                currentFeedback - previousFeedback in 0..maxFeedback)
            previousFeedbackTime = feedbackTime
            val complete = checkFrame(current)
            previous = current
            previousFeedback = currentFeedback
            if (complete) return
        }
        throw ComposeTimeoutException("Active drain exhausted $maxFrames frames; remainingAtStart=$remaining, " +
            "shown=${previous.length}/${expected.length}, feedback=$previousFeedback, " +
            "virtualMs=${ui.mainClock.currentTime - clockAtStart}")
    }

    private fun assertDisclosure(tag: String, expanded: Boolean) {
        ui.onNodeWithTag(tag).assert(SemanticsMatcher.expectValue(
            SemanticsProperties.StateDescription, if (expanded) "已展开" else "已折叠"))
    }

    private fun drawWorkflowFrame() {
        ui.mainClock.advanceTimeByFrame()
        awaitNativeWindowDraw(activity.window.decorView)
    }

    private fun awaitDrawnWorkflowState(description: String, maxFrames: Int = 160, condition: () -> Boolean) {
        repeat(maxFrames) {
            drawWorkflowFrame()
            if (condition()) return
        }
        throw ComposeTimeoutException("$description did not settle in $maxFrames drawn frames " +
            "(clock=${ui.mainClock.currentTime} ms)\n" +
            ui.onAllNodes(isRoot(), useUnmergedTree = true).printToString(maxDepth = 16).take(20_000))
    }

    private fun awaitWorkflowDetailUnmounted(tag: String) {
        ui.waitUntil(5_000) {
            ui.mainClock.advanceTimeByFrame()
            ui.onAllNodesWithTag(tag).fetchSemanticsNodes().isEmpty()
        }
        ui.mainClock.advanceTimeByFrame()
        ui.waitForIdle()
    }

    fun testLeadingBodyStaysOutsideTheWorkflowWhenToolsArriveAndTheCardToggles() {
        var source by mutableStateOf(message(listOf(MessageBlock.Text("intro", "开头正文")), emptyList()))
        mainThread { activity.setMarkdownClockContent({ (ui.mainClock.currentTime + 1L) * 1_000_000L }) { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
            AssistantTurn(mapped(source), ChatScreenActions())
        } } }
        ui.waitUntil(5_000) { ui.onAllNodesWithText("开头正文", useUnmergedTree = true).fetchSemanticsNodes().size == 1 }
        mainThread { source = source.copy(blocks = source.blocks + tool("leading"), status = RunStatus.RUNNING) }
        awaitHeader()
        fun assertLeading() {
            ui.onAllNodesWithText("开头正文", useUnmergedTree = true).assertCountEquals(1)
            val intro = ui.onNodeWithText("开头正文", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
            val work = ui.onNodeWithTag("work-process-surface", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
            assertTrue("Leading body must be above the workflow, never inside it", intro.bottom <= work.top)
        }
        assertLeading()
        repeat(2) {
            ui.onNodeWithTag("work-process-header").performClick()
            ui.waitForIdle()
            assertLeading()
        }
        mainThread { source = source.copy(blocks = source.blocks + MessageBlock.Text("answer", "最终结论"), status = RunStatus.COMPLETED) }
        ui.waitUntil(5_000) { ui.onAllNodesWithText("最终结论", useUnmergedTree = true).fetchSemanticsNodes().size == 1 }
        assertLeading()
        ui.onAllNodesWithContentDescription("复制回答").assertCountEquals(1)
    }

    fun testMiddleBodyWaitsForFirstCardToCloseAndPrecedesTheNextCard() {
        val text = "中间正文" + "甲".repeat(28)
        runBlocking {
            projectMarkdown(listOf(text))
            projectMarkdown(listOf(text), parser = streamingMarkdownParser)
        }
        var source by mutableStateOf(message(listOf(tool("first")), emptyList()).copy(status = RunStatus.RUNNING))
        val firstTag = toolEntryTag("first")
        val secondTag = toolEntryTag("second")
        mainThread { activity.setMarkdownClockContent({ (ui.mainClock.currentTime + 1L) * 1_000_000L }) {
            AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                val turn = mapped(source).copy(isStreaming = source.status == RunStatus.RUNNING)
                CompositionLocalProvider(LocalWorkflowVisualScope provides remember { WorkflowVisualScope(baseline = false) }) {
                    AssistantTurn(turn, ChatScreenActions())
                }
            }
        } }
        awaitHeader()
        ui.waitUntil(5_000) { ui.onAllNodesWithTag(firstTag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        ui.mainClock.autoAdvance = false
        try {
            mainThread { source = source.copy(blocks = source.blocks + MessageBlock.Text("middle", text) + tool("second")) }
            val middleBody = ui.onNodeWithText(text, useUnmergedTree = true)
            awaitDrawnWorkflowState("Middle body then second workflow card") {
                val cards = ui.onAllNodesWithTag("work-process-header").fetchSemanticsNodes()
                val complete = middleBody.isDisplayed()
                if (!complete) assertEquals("A later card must wait for the middle body", 1, cards.size)
                complete && cards.size == 2
            }
            val surfaces = ui.onAllNodesWithTag("work-process-surface", useUnmergedTree = true).fetchSemanticsNodes()
            val body = ui.onNodeWithText(text, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
            assertEquals(2, surfaces.size)
            assertTrue(surfaces[0].boundsInRoot.bottom <= body.top)
            assertTrue(body.bottom <= surfaces[1].boundsInRoot.top)
            assertEquals("已折叠", ui.onAllNodesWithTag("work-process-header").fetchSemanticsNodes()[0].config[SemanticsProperties.StateDescription])
            ui.onAllNodesWithTag(firstTag, useUnmergedTree = true).assertCountEquals(0)
            awaitDrawnWorkflowState("Second tool entry is displayed") {
                ui.onNodeWithTag(secondTag, useUnmergedTree = true).isDisplayed()
            }
        } finally { ui.mainClock.autoAdvance = true }
    }

    fun testNewTerminalReasoningTypesOnceAndNeverReactivatesOnReopen() {
        val text = "新终态摘要" + "甲".repeat(96)
        runBlocking {
            projectMarkdown(listOf(text))
            projectMarkdown(listOf(text), parser = streamingMarkdownParser)
        }
        val finalMessage = message(emptyList(), listOf(ReportedReasoning("first-final", text, 1100L, blockOffset = 0)))
        val owner = mapped(finalMessage).listKey
        val playback = ReplyPlayback(ReplyPresentationControl(owner, initiallyLive = true), runtimePaused = false)
        val bodyTag = "reported-reasoning-content:$owner:reasoning:first-final"
        val inner = "reported-reasoning-header:$owner:reasoning:first-final"
        val advances = java.util.concurrent.atomic.AtomicInteger()
        var source by mutableStateOf<Message?>(null)
        fun body(): String = ui.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Text) and
            (hasTestTag(bodyTag) or hasAnyAncestor(hasTestTag(bodyTag))), useUnmergedTree = true)
            .fetchSemanticsNodes().flatMap { it.config[SemanticsProperties.Text] }.joinToString("") { it.text }
        fun completed() {
            ui.onAllNodesWithText("正在思考", substring = true, useUnmergedTree = true).assertCountEquals(0)
            ui.onAllNodesWithText("正在显示", substring = true, useUnmergedTree = true).assertCountEquals(0)
            ui.onAllNodesWithTag("reasoning-step-state:first-final", useUnmergedTree = true).fetchSemanticsNodes().forEach {
                assertEquals("Completed reasoning must keep its completed state during reveal",
                    "已思考", it.config[SemanticsProperties.StateDescription])
            }
        }
        mainThread { activity.setMarkdownClockContent({ (ui.mainClock.currentTime + 1L) * 1_000_000L }) {
            AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                source?.let { SideEffect { playback.control.updateFeedback(mapped(it)) } }
                Box(Modifier.size(320.dp, 480.dp)) {
                    ChatMessageList(listOf<ChatTurnUi>(ChatTurnUi.User("history", "历史")) +
                        (source?.let { listOf(mapped(it)) } ?: emptyList()),
                        ChatScreenActions(onVisibleTextAdvance = { advances.incrementAndGet() }), scrollRequest = ChatScrollRequest(1),
                        replyPlayback = playback)
                }
            }
        } }
        ui.waitForIdle()
        ui.mainClock.autoAdvance = false
        try {
            mainThread { source = finalMessage.copy(reportedReasoning = emptyList(), status = RunStatus.RUNNING) }
            repeat(24) { ui.mainClock.advanceTimeByFrame(); awaitNativeWindowDraw(activity.window.decorView) }
            mainThread { source = finalMessage }
            var partialFrames = 0
            val terminalFrames = ArrayDeque<String>()
            fun checkTerminalFrame(shown: String) {
                completed()
                terminalFrames.addLast("clock=${ui.mainClock.currentTime} shown=${shown.length}/${text.length} " +
                    "feedback=${advances.get()} partialFrames=$partialFrames")
                if (terminalFrames.size > 8) terminalFrames.removeFirst()
                assertTrue("Only received terminal text may be revealed", text.startsWith(shown))
                if (shown.length in 1 until text.length) {
                    partialFrames++
                    assertDisclosure("work-process-header", true)
                    assertDisclosure(inner, true)
                }
            }
            try {
                ui.waitUntil(5_000) {
                    ui.mainClock.advanceTimeByFrame()
                    awaitNativeWindowDraw(activity.window.decorView)
                    val shown = body()
                    checkTerminalFrame(shown)
                    shown.isNotEmpty()
                }
                assertTrue("Admission must expose a strict prefix", body().length in 1 until text.length)
                awaitActiveDrain(text, ::body, advances::get) { shown ->
                    checkTerminalFrame(shown)
                    shown == text
                }
            } catch (timeout: ComposeTimeoutException) {
                throw AssertionError("New terminal reasoning drain timed out: frames=$terminalFrames", timeout)
            }
            assertTrue("New terminal output must actually reveal a prefix", partialFrames > 0)
            awaitNativeWindowDraw(activity.window.decorView)
            ui.waitUntil(5_000) { advances.get() > 0 }
            assertTrue(advances.get() > 0)
            ui.waitUntil(5_000) {
                ui.mainClock.advanceTimeByFrame()
                completed()
                ui.onNodeWithTag("work-process-header").fetchSemanticsNode().config[SemanticsProperties.StateDescription] == "已折叠"
            }
            ui.waitUntil(5_000) {
                ui.mainClock.advanceTimeByFrame()
                ui.onAllNodesWithTag(bodyTag).fetchSemanticsNodes().isEmpty()
            }
            val once = advances.get()
            fun staticFrame() {
                ui.mainClock.advanceTimeByFrame()
                completed()
                ui.onAllNodesWithTag("reasoning-step-state:first-final", useUnmergedTree = true).fetchSemanticsNodes().forEach {
                    assertEquals("Reopening must not reactivate completed reasoning", "已思考", it.config[SemanticsProperties.StateDescription])
                }
                assertEquals("Reopening must not replay typing or feedback", once, advances.get())
                if (body().isNotEmpty()) assertEquals(text, body())
            }
            repeat(2) {
                ui.onNodeWithTag("work-process-header").performClick()
                repeat(24) { staticFrame() }
                if (ui.onNodeWithTag(inner).fetchSemanticsNode().config[SemanticsProperties.StateDescription] == "已折叠") {
                    ui.onNodeWithTag(inner).performClick()
                    repeat(24) { staticFrame() }
                }
                assertEquals(text, body())
                ui.onNodeWithTag("reported-reasoning-duration:$owner:reasoning:first-final", useUnmergedTree = true).assertTextEquals("1.1s")
                ui.onNodeWithTag("work-process-header").performClick()
                repeat(24) { staticFrame() }
            }
        } finally { ui.mainClock.autoAdvance = true }
    }

    fun testLegacyTerminalAnswerStartsTypingOnlyAfterWorkflowDisposal() = verifyAnswerAdmission(mixed = false, terminal = true)
    fun testMixedTerminalAnswerStartsTypingOnlyAfterWorkflowDisposal() = verifyAnswerAdmission(mixed = true, terminal = true)
    fun testConfirmedRequestAnswerUsesReceivedPrefixBeforeTurnEndAfterWorkflowDisposal() = verifyAnswerAdmission(mixed = true, terminal = false)

    fun testLegacyTerminalBodyTypesWithoutAStreamingSnapshot() = verifyAnswerAdmission(mixed = false, terminal = true, streamed = false)
    fun testMixedTerminalBodyTypesWithoutAStreamingSnapshot() = verifyAnswerAdmission(mixed = true, terminal = true, streamed = false)

    fun testPureFinalBodyFollowsReceivedOutputWhenCompletionArrives() =
        verifyAnswerAdmission(mixed = false, terminal = true, workflow = false)
    fun testCompletedHistoryDoesNotReplayTypewriterOrFeedback() =
        verifyAnswerAdmission(mixed = false, terminal = true, workflow = false, history = true)

    fun testLegacyListFinalBodyKeepsTypingAfterWorkflowDisposal() =
        verifyAnswerAdmission(mixed = false, terminal = true, streamed = false, listEntry = true)
    fun testMixedListFinalBodyKeepsTypingAfterWorkflowDisposal() =
        verifyAnswerAdmission(mixed = true, terminal = true, streamed = false, listEntry = true)
    fun testListCompletedHistoryDoesNotReplayTypewriterOrFeedback() =
        verifyAnswerAdmission(mixed = false, terminal = true, workflow = false, history = true, listEntry = true)

    fun testReconnectFinalBodyTypesAfterWorkflowDisposal() =
        verifyAnswerAdmission(mixed = true, terminal = true, streamed = false, reconnect = true)
    fun testReconnectListFinalBodyTypesAfterWorkflowDisposal() =
        verifyAnswerAdmission(mixed = true, terminal = true, streamed = false, listEntry = true, reconnect = true)
    fun testReconnectCompletedHistoryDoesNotReplayTypewriterOrFeedback() =
        verifyAnswerAdmission(mixed = true, terminal = true, workflow = false, history = true, reconnect = true)

    private fun verifyAnswerAdmission(mixed: Boolean, terminal: Boolean, streamed: Boolean = true,
        workflow: Boolean = true, history: Boolean = false, listEntry: Boolean = false, reconnect: Boolean = false,
        interleaved: Boolean = false) {
        prepare()
        val paintSlots = MarkdownPaintSlotsProbe()
        fun paintDump(): String {
            var result = "not sampled"
            instrumentation.runOnMainSync {
                result = runCatching { paintSlots.sample("body") }.getOrElse { "probeFailure=${it.javaClass.simpleName}" }
            }
            return result
        }
        val answer = "ANSWER " + "visible text ".repeat(18)
        runBlocking {
            projectMarkdown(listOf(answer))
            projectMarkdown(listOf(answer), parser = streamingMarkdownParser)
            if (reconnect) projectMarkdown(listOf(answer), windows = listOf(
                app.daiyu.android.MarkdownSourceWindow(answer, 0, answer.length)))
        }
        val firstChunk = answer.take(8)
        var delivered by mutableStateOf(if (history) answer else firstChunk)
        var ready by mutableStateOf(history)
        var done by mutableStateOf(history)
        val advances = java.util.concurrent.atomic.AtomicInteger()
        val settled = java.util.concurrent.atomic.AtomicBoolean()
        val viewportReady = java.util.concurrent.atomic.AtomicBoolean()
        val playback = ReplyPlayback(ReplyPresentationControl(mapped(message(emptyList(), emptyList())).listKey, initiallyLive = !history), runtimePaused = false)
        val reconnectScope = WorkflowVisualScope(baseline = history)
        ui.mainClock.autoAdvance = false
        try {
            mainThread { activity.setMarkdownClockContent({ (ui.mainClock.currentTime + 1L) * 1_000_000L }) { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                if (!listEntry) paintSlots.Capture("body")
                val blocks = (if (workflow) listOf(tool("t1")) else emptyList()) +
                    (if (ready) listOf(MessageBlock.Text("body", delivered)) else emptyList()) +
                    (if (ready && interleaved) listOf(tool("t2")) else emptyList())
                val source = message(blocks, emptyList())
                    .copy(status = if (done) RunStatus.COMPLETED else RunStatus.RUNNING)
                val reconnects = if (reconnect) listOf(app.daiyu.android.timeline.ChatTimelineEntry.Reconnect(
                    "cut", app.daiyu.android.timeline.TimelineAnchor(source.conversationId.value, source.runId.value, source.id.value, 0),
                    1L, "running", 10L, "network", 0, "model", app.daiyu.android.timeline.ReconnectPosition(0))) else emptyList()
                val turn = (ChatTurnMapper.map(listOf(source), reconnects = reconnects,
                    dedicatedTool = { _, _ -> if (mixed && interleaved) "probe" else null }).single() as ChatTurnUi.Assistant)
                    .let { if (mixed) it else it.copy(content = emptyList()) }
                val displayed = turn.copy(isStreaming = streamed && !done)
                val actions = ChatScreenActions(replyAdmissionKeys = if (ready && !terminal) setOf(turn.listKey) else emptySet())
                if (listEntry) SideEffect { playback.control.updateFeedback(displayed) }
                if (listEntry) Box(Modifier.size(320.dp, 480.dp)) {
                    ChatMessageList(listOf(displayed), actions.copy(
                        onVisibleTextAdvance = { advances.incrementAndGet() },
                        onTerminalTextAdvance = { advances.incrementAndGet() },
                        onVisibleCompleted = { settled.set(it.isNotEmpty()) }),
                        turnExtras = { paintSlots.Capture("body") }, timeline = reconnects, replyPlayback = playback,
                        onViewportReady = { viewportReady.set(it) })
                } else if (reconnect) {
                    CompositionLocalProvider(LocalWorkflowVisualScope provides reconnectScope) {
                        ReconnectedAssistantTurn(displayed, reconnectParts(displayed, reconnects), actions,
                            onVisibleAdvance = { advances.incrementAndGet() }, onRevealSettled = { settled.set(it) })
                    }
                } else AssistantTurn(displayed, actions,
                    onVisibleAdvance = { advances.incrementAndGet() }, onRevealSettled = { settled.set(it) })
            } } }
            ui.mainClock.advanceTimeBy(if (history) 128 else 400)
            if (reconnect) ui.onNodeWithTag("timeline:cut").assertIsDisplayed()
            if (history) {
                ui.onNodeWithText(answer, useUnmergedTree = true).assertIsDisplayed()
                assertEquals(0, advances.get())
                ui.waitUntil(5_000) {
                    ui.mainClock.advanceTimeByFrame()
                    ui.onNodeWithText(answer, useUnmergedTree = true).assertIsDisplayed()
                    assertEquals("History must remain a silent baseline until its completion callback", 0, advances.get())
                    settled.get()
                }
                return
            }
            if (listEntry) ui.waitUntil(5_000) {
                ui.mainClock.advanceTimeByFrame()
                awaitNativeWindowDraw(activity.window.decorView)
                viewportReady.get()
            }
            if (workflow) ui.onNodeWithTag("tool-step:t1").assertIsDisplayed()
            mainThread { ready = true; done = terminal }
            val textMatcher = (hasTestTag("message-content-text:0") or
                hasAnyAncestor(hasTestTag("message-content-text:0"))) and SemanticsMatcher.keyIsDefined(SemanticsProperties.Text)
            var firstVisible: String? = null
            val admissionFrames = ArrayDeque<String>()
            val admissionPaints = ArrayDeque<String>()
            var lastPaintFeedback = advances.get()
            try {
                ui.waitUntil(5_000) {
                    ui.mainClock.advanceTimeByFrame()
                    awaitNativeWindowDraw(activity.window.decorView)
                    val bodies = ui.onAllNodes(textMatcher, useUnmergedTree = true).fetchSemanticsNodes()
                    val currentText = bodies.firstOrNull()?.config?.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }
                    val workflowExists = ui.onAllNodesWithTag("tool-step:t1").fetchSemanticsNodes().isNotEmpty()
                    admissionFrames.addLast("clock=${ui.mainClock.currentTime} workflow=$workflowExists " +
                        "shown=${currentText?.length} feedback=${advances.get()} settled=${settled.get()} viewport=${viewportReady.get()}")
                    if (admissionFrames.size > 24) admissionFrames.removeFirst()
                    val feedback = advances.get()
                    if (feedback != lastPaintFeedback && currentText.isNullOrEmpty()) {
                        lastPaintFeedback = feedback
                        admissionPaints.addLast("clock=${ui.mainClock.currentTime} feedback=$feedback\n${paintDump()}")
                        if (admissionPaints.size > 8) admissionPaints.removeFirst()
                    }
                    if (workflowExists) {
                        assertTrue("No answer text may overlap the closing workflow", currentText.isNullOrEmpty())
                        assertEquals("No body feedback during workflow exit", 0, advances.get())
                        assertFalse("Hidden body is not fully revealed", settled.get())
                    } else if (!currentText.isNullOrEmpty() && firstVisible == null) firstVisible = currentText
                    firstVisible != null && advances.get() > 0
                }
            } catch (timeout: androidx.compose.ui.test.ComposeTimeoutException) {
                throw AssertionError("Answer admission timed out: trace=$admissionFrames\n$admissionPaints\n${paintDump()}", timeout)
            }
            assertTrue("The first received chunk must actually type after workflow disposal: first=$firstVisible trace=$admissionFrames\n$admissionPaints",
                firstVisible!!.length in 1 until firstChunk.length)
            assertTrue(firstChunk.startsWith(firstVisible!!))
            if (!terminal) assertFalse("The confirmed prefix must paint before turn completion", done)
            assertTrue(advances.get() > 0)
            ui.waitUntil(5_000) {
                ui.mainClock.advanceTimeByFrame()
                awaitNativeWindowDraw(activity.window.decorView)
                val shown = ui.onAllNodes(textMatcher, useUnmergedTree = true).fetchSemanticsNodes()
                    .firstOrNull()?.config?.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }.orEmpty()
                assertTrue(firstChunk.startsWith(shown))
                shown == firstChunk
            }
            ui.waitUntil(5_000) {
                ui.mainClock.advanceTimeByFrame()
                awaitNativeWindowDraw(activity.window.decorView)
                var painted = 0
                instrumentation.runOnMainSync { paintSlots.sampleInk("body") { painted = maxOf(painted, it.painted) } }
                painted >= firstChunk.length
            }
            val feedbackDeadline = android.os.SystemClock.uptimeMillis() + ReplyCharacterTicks.BURST * ReplyCharacterTicks.PERIOD
            ui.waitUntil(5_000) { android.os.SystemClock.uptimeMillis() >= feedbackDeadline }
            val beforeFeedback = advances.get()
            ui.mainClock.advanceTimeBy(512)
            val unchanged = ui.onAllNodes(textMatcher, useUnmergedTree = true).fetchSemanticsNodes()
                .single().config[SemanticsProperties.Text].joinToString("") { it.text }
            assertEquals("Elapsed time cannot reveal output that has not arrived", firstChunk, unchanged)
            assertEquals("No fabricated visible feedback between received chunks", beforeFeedback, advances.get())
            mainThread { delivered = answer; done = true }
            var suffixTyped = false
            val drainFrames = ArrayDeque<String>()
            try {
                val readShown: () -> String = {
                    ui.onAllNodes(textMatcher, useUnmergedTree = true).fetchSemanticsNodes()
                        .firstOrNull()?.config?.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }.orEmpty()
                }
                awaitActiveDrain(answer, readShown, { advances.get() }) { shown ->
                    assertTrue(answer.startsWith(shown))
                    if (shown.length in firstChunk.length + 1 until answer.length) suffixTyped = true
                    drainFrames.addLast("clock=${ui.mainClock.currentTime} shown=${shown.length}/${answer.length} feedback=${advances.get()}" + " settled=${settled.get()}")
                    if (drainFrames.size > 8) drainFrames.removeFirst()
                    shown == answer
                }
                ui.waitUntil(5_000) {
                    ui.mainClock.advanceTimeByFrame()
                    assertEquals("Completion wait cannot change the fully shown answer", answer, readShown())
                    settled.get()
                }
            } catch (timeout: androidx.compose.ui.test.ComposeTimeoutException) {
                throw AssertionError("answer suffix drain timed out: frames=$drainFrames" + "\n${paintDump()}", timeout)
            }
            assertTrue("Appended received text must also type", suffixTyped)
            ui.onNodeWithText(answer, useUnmergedTree = true).assertIsDisplayed()
            if (workflow) {
                val headers = ui.onAllNodesWithTag("work-process-header")
                headers.assertCountEquals(if (mixed && interleaved) 2 else 1)
                if (mixed && interleaved) {
                    val body = ui.onNodeWithText(answer, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
                    val beforeBody = headers.fetchSemanticsNodes().withIndex().single { it.value.boundsInRoot.bottom <= body.top }
                    headers[beforeBody.index].performClick()
                    ui.mainClock.advanceTimeBy(400)
                    headers[beforeBody.index].assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "已展开"))
                } else {
                    headers[0].performClick()
                    ui.mainClock.advanceTimeBy(400)
                }
                ui.onNodeWithText(answer, useUnmergedTree = true).assertIsDisplayed()
            }
        } finally { ui.mainClock.autoAdvance = true }
    }

    fun testLegacyInterleavedProseStartsTypingOnlyAfterWorkflowDisposal() =
        verifyAnswerAdmission(mixed = false, terminal = true, interleaved = true)

    fun testMixedInterleavedProseStartsTypingOnlyAfterWorkflowDisposal() =
        verifyAnswerAdmission(mixed = true, terminal = false, interleaved = true)

    fun testFinalAnswerAppendsLeaveTheOpenedWorkflowIdleButUpdateTextLeaves() {
        prepare()
        val owner = WorkStepOwnerUi("c", "r", "a")
        val step = WorkStepUi("probe", "probe tool", "result", WorkStepState.OK, owner = owner, dedicatedKey = "probe")
        val thought = ReportedReasoning("r1", "first summary", 100)
        val work = WorkProcessUi(listOf(WorkSegmentUi(steps = listOf(step), reasoning = thought)), "已完成", false)
        var turn by mutableStateOf(ChatTurnUi.Assistant("a", finalText = "answer", status = RunStatus.COMPLETED,
            isStreaming = true, reportedReasoning = listOf(thought), workProcess = work,
            content = listOf(MessageContentUi.Reasoning(thought), MessageContentUi.Tool(step), MessageContentUi.Text("final", "answer"))))
        val toolCommits = java.util.concurrent.atomic.AtomicInteger()
        val actions = ChatScreenActions()
        val dedicated: @androidx.compose.runtime.Composable (WorkStepUi) -> Boolean = {
            androidx.compose.runtime.SideEffect { toolCommits.incrementAndGet() }
            Text("stable dedicated probe")
            true
        }
        mainThread { activity.setMarkdownClockContent({ (ui.mainClock.currentTime + 1L) * 1_000_000L }) { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
            AssistantTurn(turn, actions, dedicatedTool = dedicated)
        } } }
        awaitHeader()
        ui.waitForIdle()
        ui.onNodeWithTag("work-process-header").performClick()
        ui.onNodeWithText("stable dedicated probe").assertIsDisplayed()
        ui.waitForIdle()
        val before = toolCommits.get()
        repeat(8) { index ->
            val answer = "answer update $index"
            runBlocking { projectMarkdown(listOf(answer), parser = defaultMarkdownParser) }
            mainThread { turn = turn.copy(finalText = answer, content = turn.content.dropLast(1) + MessageContentUi.Text("final", answer)) }
            ui.waitUntil(5_000) { ui.onNodeWithText(answer).isDisplayed() }
            ui.onNodeWithText(answer).assertIsDisplayed()
            assertEquals("Final answer updates must not recompose the unchanged dedicated workflow", before, toolCommits.get())
        }
        mainThread { turn = turn.copy(content = turn.content.map {
            if (it is MessageContentUi.Tool) it.copy(step = step.copy(detail = "changed result")) else it
        }) }
        ui.waitForIdle()
        assertTrue("Changed workflow data must still reach its dedicated content", toolCommits.get() > before)
    }

    fun testWorkflowOrderIndependentDisclosureAndNoDuplicateTopCard() {
        prepare()
        val turn = mapped(message(listOf(tool("t1"), tool("t2"), MessageBlock.Text("a", "answer")),
            listOf(ReportedReasoning("r1", "first summary", 100, blockOffset = 0), ReportedReasoning("r2", "second summary", 200, blockOffset = 1))))
        mainThread { activity.setMarkdownClockContent({ (ui.mainClock.currentTime + 1L) * 1_000_000L }) { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) { AssistantTurn(turn, ChatScreenActions()) } } }
        awaitHeader()
        ui.onNodeWithTag("reported-reasoning:${turn.listKey}").assertDoesNotExist()
        ui.onNodeWithTag("work-process-header").performClick()
        val tags = listOf("work-reasoning:r1", "tool-step:t1", "work-reasoning:r2", "tool-step:t2")
        assertWorkflowRowsDoNotOverlap(tags)
        ui.onNodeWithTag("work-process-header").assertIsDisplayed()
        val first = "reported-reasoning-header:${turn.listKey}:reasoning:r1"
        val second = "reported-reasoning-header:${turn.listKey}:reasoning:r2"
        ui.onNodeWithTag(first).performClick()
        ui.onNodeWithText("first summary").assertIsDisplayed()
        ui.onNodeWithText("second summary").assertDoesNotExist()
        ui.onNodeWithTag(second).performClick()
        ui.onNodeWithTag(first).performClick()
        ui.onNodeWithText("first summary").assertDoesNotExist()
        ui.onNodeWithText("second summary").assertIsDisplayed()
        ui.onNodeWithText("answer").assertIsDisplayed()
        assertDisclosure(first, expanded = false)
        assertDisclosure(second, expanded = true)
        ui.onNodeWithTag("work-process-header").performClick()
        assertDisclosure("work-process-header", expanded = false)
        ui.onNodeWithText("second summary").assertDoesNotExist()
        ui.onNodeWithText("answer").assertIsDisplayed()
        awaitWorkflowDetailUnmounted(second)
        ui.onNodeWithTag("work-process-header").performClick()
        assertDisclosure("work-process-header", expanded = true)
        assertDisclosure(first, expanded = false)
        assertDisclosure(second, expanded = false)
        ui.onNodeWithText("second summary").assertDoesNotExist()
        ui.onNodeWithText("first summary").assertDoesNotExist()
        ui.onNodeWithText("answer").assertIsDisplayed()
        ui.onNodeWithTag(second).performClick()
        assertDisclosure(second, expanded = true)
        ui.onNodeWithText("second summary").assertExists().assertIsDisplayed()
        ui.onNodeWithText("first summary").assertDoesNotExist()
        ui.onNodeWithText("answer").assertIsDisplayed()
    }

    fun testAppendingStepsKeepsTheExistingDisclosureIdentity() {
        prepare()
        val first = message(listOf(tool("t1")), listOf(ReportedReasoning("r1", "first summary", blockOffset = 0)))
        var turn by mutableStateOf(mapped(first))
        mainThread { activity.setMarkdownClockContent({ (ui.mainClock.currentTime + 1L) * 1_000_000L }) { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) { AssistantTurn(turn, ChatScreenActions()) } } }
        awaitHeader()
        ui.onNodeWithTag("work-process-header").performClick()
        ui.onNodeWithTag("reported-reasoning-header:${turn.listKey}:reasoning:r1").performClick()
        ui.onNodeWithText("first summary").assertIsDisplayed()
        mainThread { turn = mapped(first.copy(blocks = first.blocks + tool("t2"), reportedReasoning = first.reportedReasoning +
            ReportedReasoning("r2", "second summary", blockOffset = 1))) }
        ui.onNodeWithText("first summary").assertIsDisplayed()
        ui.onNodeWithText("second summary").assertDoesNotExist()
        val tags = listOf("work-reasoning:r1", "tool-step:t1", "work-reasoning:r2", "tool-step:t2")
        // First expand the existing thought and append while it is still expanded. Then
        // remove its extra height so the geometry assertions are about overlap, not viewport size.
        val firstHeader = "reported-reasoning-header:${turn.listKey}:reasoning:r1"
        assertDisclosure(firstHeader, expanded = true)
        ui.onNodeWithTag(firstHeader).performClick()
        assertDisclosure(firstHeader, expanded = false)
        ui.mainClock.autoAdvance = false
        try {
            awaitDrawnWorkflowState("All four workflow rows are displayed after the thought closes") {
                tags.all { ui.onNodeWithTag(it).isDisplayed() }
            }
            assertWorkflowRowsDoNotOverlap(tags)
        } finally { ui.mainClock.autoAdvance = true }
    }

    private fun assertWorkflowRowsDoNotOverlap(tags: List<String>) {
        val bounds = tags.map { ui.onNodeWithTag(it).assertIsDisplayed().fetchSemanticsNode().boundsInRoot }
        bounds.zipWithNext().forEachIndexed { index, (upper, lower) ->
            assertTrue("${tags[index]} $upper overlaps ${tags[index + 1]} $lower", upper.bottom <= lower.top + 1f)
        }
    }

    fun testDedicatedInteractionStaysDirectlyAvailableInMixedOrder() {
        prepare()
        val source = message(listOf(tool("question"), MessageBlock.Text("a", "answer")),
            listOf(ReportedReasoning("r1", "first summary", blockOffset = 0), ReportedReasoning("r2", "second summary", blockOffset = 1)))
        val turn = ChatTurnMapper.map(listOf(source), dedicatedTool = { _, _ -> "verified" }).single() as ChatTurnUi.Assistant
        mainThread { activity.setMarkdownClockContent({ (ui.mainClock.currentTime + 1L) * 1_000_000L }) { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
            AssistantTurn(turn, ChatScreenActions(), dedicatedTool = { Text("direct question"); true })
        } } }
        awaitHeader()
        ui.onNodeWithTag("work-process-header").performClick()
        ui.waitUntil(5_000) { ui.onAllNodesWithText("direct question").fetchSemanticsNodes().size == 1 }
        ui.onNodeWithText("direct question").assertIsDisplayed()
        ui.onNodeWithTag("reported-reasoning:${turn.listKey}").assertDoesNotExist()
        val r1 = ui.onNodeWithTag("work-reasoning:r1").fetchSemanticsNode().boundsInRoot.top
        val q = ui.onNodeWithText("direct question").fetchSemanticsNode().boundsInRoot.top
        val r2 = ui.onNodeWithTag("work-reasoning:r2").fetchSemanticsNode().boundsInRoot.top
        assertTrue(r1 < q && q < r2)
    }

    fun testPureAnswerKeepsItsSingleThoughtInsideTheWorkflow() {
        prepare()
        val turn = mapped(message(listOf(MessageBlock.Text("a", "answer")), listOf(ReportedReasoning("r1", "first summary"))))
        mainThread { activity.setMarkdownClockContent({ (ui.mainClock.currentTime + 1L) * 1_000_000L }) { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) { AssistantTurn(turn, ChatScreenActions()) } } }
        awaitHeader()
        ui.onNodeWithTag("reported-reasoning:${turn.listKey}").assertDoesNotExist()
        assertDisclosure("work-process-header", expanded = false)
        ui.onNodeWithTag("work-process-header").performClick()
        ui.onNodeWithTag("reported-reasoning-header:${turn.listKey}:reasoning:r1").performClick()
        ui.onNodeWithText("first summary").assertIsDisplayed()
        ui.onNodeWithText("answer").assertIsDisplayed()
    }

    fun testLiveReasoningOpensItsWorkflowAndCollapsesAtCompletion() {
        prepare()
        var reported by mutableStateOf(ReportedReasoning("r1", "first summary", 0L, System.nanoTime(), blockOffset = 1))
        var running by mutableStateOf(true)
        ui.mainClock.autoAdvance = false
        try {
            mainThread { activity.setMarkdownClockContent({ (ui.mainClock.currentTime + 1L) * 1_000_000L }) { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                val turn = mapped(message(listOf(tool("t1")), listOf(reported)).copy(status = if (running) RunStatus.RUNNING else RunStatus.COMPLETED))
                    .copy(isStreaming = running)
                AssistantTurn(turn, ChatScreenActions())
            } } }
            ui.mainClock.advanceTimeBy(300)
            ui.onNodeWithTag("work-process-header").assert(SemanticsMatcher.expectValue(
                androidx.compose.ui.semantics.SemanticsProperties.StateDescription, "已展开"))
            ui.onNodeWithText("first summary").assertIsDisplayed()
            ui.onNodeWithText("first summary").performTouchInput { click() }
            ui.mainClock.advanceTimeBy(300)
            ui.onNodeWithText("first summary").assertDoesNotExist()
            ui.onNodeWithTag("tool-step:t1").assertIsDisplayed()
            mainThread { reported = reported.copy(elapsedMillis = 5_400L, activeSinceNanos = null) }
            ui.mainClock.advanceTimeBy(300)
            assertDisclosure("work-process-header", expanded = true)
            ui.onNodeWithTag("reasoning-step-state:r1", useUnmergedTree = true).assert(SemanticsMatcher.expectValue(
                androidx.compose.ui.semantics.SemanticsProperties.StateDescription, "已思考"))
            ui.onNodeWithContentDescription("思考完成", useUnmergedTree = true).assertExists()
            ui.onNodeWithTag("work-process-header").performClick()
            ui.mainClock.advanceTimeBy(300)
            mainThread { running = false }
            ui.mainClock.advanceTimeBy(300)
            ui.onNodeWithTag("work-process-header").assert(SemanticsMatcher.expectValue(
                androidx.compose.ui.semantics.SemanticsProperties.StateDescription, "已折叠"))
            ui.onNodeWithTag("work-process-header").performClick()
            ui.mainClock.advanceTimeBy(300)
            ui.onNodeWithText("已思考").assertExists()
            ui.onNodeWithText("5.4s").assertExists()
            ui.onNodeWithText("first summary").assertDoesNotExist()
        } finally { ui.mainClock.autoAdvance = true }
    }
    fun testProtocolTailAndThoughtCompletionKeepOneExpandedWorkflow() {
        prepare()
        val first = MessageHistorySegment(MessageId("a"), "assistant", listOf(tool("t1")),
            reportedReasoning = listOf(ReportedReasoning("r1", "first summary", 100, blockOffset = 0)))
        val tail = MessageHistorySegment(MessageId("a"), "assistant", emptyList(),
            reportedReasoning = listOf(ReportedReasoning("r2", "second summary", 0, 0, blockOffset = 0)))
        var source by mutableStateOf(message(emptyList(), emptyList()).copy(status = RunStatus.RUNNING,
            historySegments = listOf(first, tail)))
        fun awaitFrame(condition: () -> Boolean) {
            ui.waitUntil(5_000) {
                ui.mainClock.advanceTimeBy(32)
                condition()
            }
        }
        ui.mainClock.autoAdvance = false
        try {
            mainThread { activity.setMarkdownClockContent({ (ui.mainClock.currentTime + 1L) * 1_000_000L }) { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                val turn = ChatTurnMapper.withStreamingOwner(ChatTurnMapper.map(listOf(source)), source).single() as ChatTurnUi.Assistant
                AssistantTurn(turn, ChatScreenActions())
            } } }
            awaitFrame {
                ui.onAllNodesWithTag("work-process-header").fetchSemanticsNodes().size == 1 &&
                    ui.onAllNodesWithText("second summary", useUnmergedTree = true).fetchSemanticsNodes().size == 1
            }
            ui.onAllNodesWithTag("work-process-header").assertCountEquals(1)
            val owner = mapped(source).listKey
            ui.onNodeWithTag("reported-reasoning-header:$owner:reasoning:r1").performClick()
            ui.mainClock.advanceTimeBy(300)
            ui.onAllNodesWithTag("markdown-pending", useUnmergedTree = true).assertCountEquals(0)
            ui.onNodeWithText("first summary", useUnmergedTree = true).assertIsDisplayed()
            mainThread { source = source.copy(historySegments = listOf(first,
                tail.copy(reportedReasoning = tail.reportedReasoning.map { it.frozen() }))) }
            awaitFrame {
                ui.onAllNodesWithText("second summary", useUnmergedTree = true).fetchSemanticsNodes().isEmpty()
            }
            ui.onNodeWithText("answer", useUnmergedTree = true).assertDoesNotExist()
            ui.onAllNodesWithTag("work-process-header").assertCountEquals(1)
            ui.onNodeWithText("first summary", useUnmergedTree = true).assertIsDisplayed()
            ui.onNodeWithText("second summary", useUnmergedTree = true).assertDoesNotExist()
            ui.onAllNodesWithTag("markdown-pending", useUnmergedTree = true).assertCountEquals(0)
            mainThread { source = source.copy(status = RunStatus.COMPLETED,
                historySegments = source.historySegments.mapIndexed { index, part ->
                    part.copy(blocks = if (index == source.historySegments.lastIndex)
                        listOf(MessageBlock.Text("answer", "answer")) else part.blocks,
                        reportedReasoning = part.reportedReasoning.map { it.frozen() })
                }) }
            awaitFrame { ui.onNodeWithTag("work-process-header").fetchSemanticsNode().config[
                androidx.compose.ui.semantics.SemanticsProperties.StateDescription] == "已折叠" }
            awaitFrame { ui.onNodeWithText("answer", useUnmergedTree = true).isDisplayed() }
            ui.onNodeWithText("answer", useUnmergedTree = true).assertIsDisplayed()
            awaitWorkflowDetailUnmounted("work-reasoning:r1")
            ui.onNodeWithTag("work-process-header").performClick()
            ui.mainClock.advanceTimeBy(300)
            val key = mapped(source).listKey
            assertDisclosure("reported-reasoning-header:$key:reasoning:r1", expanded = false)
            assertDisclosure("reported-reasoning-header:$key:reasoning:r2", expanded = false)
            ui.onNodeWithText("first summary", useUnmergedTree = true).assertDoesNotExist()
            ui.onNodeWithText("second summary", useUnmergedTree = true).assertDoesNotExist()
            ui.onNodeWithTag("reported-reasoning-header:$key:reasoning:r1").performClick()
            ui.mainClock.advanceTimeBy(300)
            ui.onNodeWithText("first summary", useUnmergedTree = true).assertIsDisplayed()
            ui.onNodeWithTag("reported-reasoning-header:$key:reasoning:r2").performClick()
            ui.mainClock.advanceTimeBy(300)
            awaitFrame { ui.onAllNodesWithText("second summary", useUnmergedTree = true).fetchSemanticsNodes().size == 1 }
            ui.onNodeWithText("first summary", useUnmergedTree = true).assertIsDisplayed()
            ui.onAllNodesWithTag("markdown-pending", useUnmergedTree = true).assertCountEquals(0)
        } finally { ui.mainClock.autoAdvance = true }
    }

    fun testRunningFlowStartsExpandedAndFullClosureResetsInnerDisclosure() {
        var source by mutableStateOf(message(listOf(tool("t1")), emptyList()).copy(status = RunStatus.RUNNING))
        mainThread { activity.setMarkdownClockContent({ (ui.mainClock.currentTime + 1L) * 1_000_000L }) { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
            AssistantTurn(mapped(source), ChatScreenActions(), toolContent = { Text("unique tool detail") })
        } } }
        awaitHeader()
        assertDisclosure("work-process-header", expanded = true)
        ui.onNodeWithTag("tool-step:t1").assertIsDisplayed()
        ui.onNodeWithText("unique tool detail").assertDoesNotExist()
        ui.onNodeWithTag("tool-step-header:t1").performClick()
        ui.onNodeWithText("unique tool detail").assertIsDisplayed()
        ui.onNodeWithTag("tool-step-header:t1").performClick()
        ui.onNodeWithTag("tool-step-header:t1").performClick()
        ui.onNodeWithTag("work-process-header").performClick()
        awaitWorkflowDetailUnmounted("tool-step:t1")
        ui.onNodeWithTag("work-process-header").performClick()
        assertDisclosure("work-process-header", expanded = true)
        ui.onNodeWithTag("tool-step-header:t1").assert(SemanticsMatcher("manual full closure resets tool disclosure") {
            it.config[SemanticsProperties.StateDescription].endsWith("已折叠")
        })
        ui.onNodeWithText("unique tool detail").assertDoesNotExist()
        ui.onNodeWithTag("tool-step-header:t1").performClick()
        ui.onNodeWithText("unique tool detail").assertIsDisplayed()
        mainThread { source = source.copy(status = RunStatus.COMPLETED) }
        ui.waitUntil(5_000) { ui.onNodeWithTag("work-process-header").fetchSemanticsNode().config[
            androidx.compose.ui.semantics.SemanticsProperties.StateDescription] == "已折叠" }
        awaitWorkflowDetailUnmounted("tool-step:t1")
        ui.onNodeWithTag("work-process-header").performClick()
        ui.onNodeWithTag("tool-step-header:t1").assert(SemanticsMatcher("terminal full closure resets tool disclosure") {
            it.config[SemanticsProperties.StateDescription].endsWith("已折叠")
        })
        ui.onNodeWithText("unique tool detail").assertDoesNotExist()
        ui.onNodeWithTag("tool-step-header:t1").performClick()
        ui.onNodeWithTag("tool-step-header:t1").assert(SemanticsMatcher("tool can explicitly reopen after reset") {
            it.config[SemanticsProperties.StateDescription].endsWith("已展开")
        })
        ui.onNodeWithText("unique tool detail").assertIsDisplayed()
        mainThread { source = source.copy(error = "updated terminal receipt") }
        assertDisclosure("work-process-header", expanded = true)
    }

    fun testMixedContentKeepsDisclosureAcrossPrefixChangesAndCollapsesOnlyAtTerminal() {
        prepare()
        val step = mapped(message(listOf(tool("t1")), emptyList())).workProcess!!.segments.single().steps.single()
        val first = MessageContentUi.Reasoning(ReportedReasoning("r1", "first summary"))
        val second = MessageContentUi.Reasoning(ReportedReasoning("r2", "second summary"))
        val initial = listOf(first, MessageContentUi.Tool(step), second)
        var content by mutableStateOf(initial)
        var running by mutableStateOf(true)
        mainThread { activity.setMarkdownClockContent({ (ui.mainClock.currentTime + 1L) * 1_000_000L }) { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
            MessageContent(content, null, markdown = true, flowRunning = running,
                toolContent = { Text("mixed tool detail") },
                reasoningBody = { reasoning, connector -> ReasoningStepRow("mixed", reasoning, connector,
                    generationComplete = !running) })
        } } }
        val firstHeader = "reported-reasoning-header:mixed:reasoning:r1"
        val secondHeader = "reported-reasoning-header:mixed:reasoning:r2"
        ui.waitUntil(5_000) { ui.onAllNodesWithTag(secondHeader).fetchSemanticsNodes().size == 1 }
        ui.onNodeWithTag(firstHeader).performClick()
        ui.onNodeWithTag(secondHeader).performClick()
        ui.onNodeWithText("first summary").assertIsDisplayed()
        ui.onNodeWithText("second summary").assertIsDisplayed()
        ui.onNodeWithTag("tool-step-header:t1").performClick()
        ui.onNodeWithText("mixed tool detail").assertIsDisplayed()
        ui.onNodeWithTag(firstHeader).performClick()
        ui.onNodeWithTag("tool-step-header:t1").performClick()
        mainThread { content = listOf(MessageContentUi.Text("prefix", "prefix")) + initial }
        assertDisclosure(firstHeader, false)
        assertDisclosure(secondHeader, true)
        ui.onNodeWithTag("tool-step-header:t1").assert(SemanticsMatcher("same tool stays collapsed") {
            it.config[SemanticsProperties.StateDescription].endsWith("已折叠")
        })
        mainThread { content = initial }
        assertDisclosure(firstHeader, false)
        assertDisclosure(secondHeader, true)
        ui.onNodeWithTag("tool-step-header:t1").performClick()
        mainThread { running = false }
        assertDisclosure(firstHeader, false)
        assertDisclosure(secondHeader, true)
        ui.onNodeWithTag("tool-step-header:t1").assert(SemanticsMatcher("terminal retains explicit tool disclosure") {
            it.config[SemanticsProperties.StateDescription].endsWith("已展开")
        })
        ui.onNodeWithTag(secondHeader).performClick()
        ui.onNodeWithTag("tool-step-header:t1").performClick()
        assertDisclosure(secondHeader, false)
    }

    fun testGroupedReplyActionBarAddressesTheExactFinalSource() {
        prepare()
        val source = message(emptyList(), emptyList()).copy(historySegments = listOf(
            MessageHistorySegment(MessageId("a"), "assistant", listOf(tool("t1"))),
            MessageHistorySegment(MessageId("a"), "assistant", listOf(MessageBlock.Text("answer", "answer")))))
        val turn = mapped(source)
        val received = mutableListOf<String>()
        mainThread { activity.setMarkdownClockContent({ (ui.mainClock.currentTime + 1L) * 1_000_000L }) { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
            AssistantTurn(turn, ChatScreenActions(onBranch = { received += it }))
        } } }
        ui.waitUntil(5_000) { ui.onAllNodesWithContentDescription("分支").fetchSemanticsNodes().size == 1 }
        ui.onNodeWithContentDescription("分支").performClick()
        assertEquals(listOf(turn.sourceListKeys.last()), received)
        assertTrue(received.single() != turn.listKey)
    }

    fun testUnifiedHeaderTracksOnlyCompletedToolStepsAndCurrentPhaseWithoutReopening() {
        prepare()
        val before = ReportedReasoning("before", "first summary", blockOffset = 0)
        val after = ReportedReasoning("after", "second summary", 0, 1, blockOffset = 1)
        val source = message(listOf(tool("t1")), listOf(before)).copy(status = RunStatus.RUNNING)
        fun project(message: Message, receipt: ToolReceiptUi) =
            ChatTurnMapper.map(listOf(message), toolReceipt = { _, _ -> receipt }).single() as ChatTurnUi.Assistant
        var turn by mutableStateOf(project(source, ToolReceiptUi(WorkStepState.PENDING, ToolActivityUi.RUNNING)))
        mainThread { activity.setMarkdownClockContent({ (ui.mainClock.currentTime + 1L) * 1_000_000L }) { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
            AssistantTurn(turn, ChatScreenActions())
        } } }
        awaitHeader()
        ui.onNodeWithText("工作流程").assertIsDisplayed()
        ui.onNodeWithText("已完成0步 · 执行中").assertIsDisplayed()
        assertDisclosure("work-process-header", expanded = true)
        ui.onNodeWithTag("work-process-header").performClick()
        assertDisclosure("work-process-header", expanded = false)
        val thinking = source.copy(reportedReasoning = listOf(before, after))
        mainThread { turn = project(thinking, ToolReceiptUi(WorkStepState.OK)) }
        ui.onNodeWithText("已完成1步 · 思考中").assertIsDisplayed()
        assertDisclosure("work-process-header", expanded = false)
        mainThread { turn = project(thinking.copy(status = RunStatus.COMPLETED,
            reportedReasoning = listOf(before, after.copy(activeSinceNanos = null))), ToolReceiptUi(WorkStepState.OK)) }
        ui.onNodeWithText("工作流程").assertIsDisplayed()
        ui.onNodeWithText("已完成1步").assertIsDisplayed()
        ui.onNodeWithText("已完成1步 · 思考中").assertDoesNotExist()
        assertDisclosure("work-process-header", expanded = false)
    }

    fun testUnifiedHeaderKeepsLifecycleWithoutRepeatingToolOutcomeHints() {
        prepare()
        for ((status, state, label) in listOf(
            Triple(RunStatus.COMPLETED, WorkStepState.UNKNOWN, "已完成1步"),
            Triple(RunStatus.COMPLETED, WorkStepState.FAILED, "已完成1步"),
            Triple(RunStatus.FAILED, WorkStepState.UNKNOWN, "已完成1步 · 流程失败"),
            Triple(RunStatus.STOPPED, WorkStepState.UNKNOWN, "已完成1步 · 已停止"),
            Triple(RunStatus.INTERRUPTED, WorkStepState.UNKNOWN, "已完成1步 · 已中断"))) {
            val source = message(listOf(tool("t1")), listOf(ReportedReasoning("r1", "first summary"))).copy(status = status)
            val turn = ChatTurnMapper.map(listOf(source), toolState = { _, _ -> state }).single() as ChatTurnUi.Assistant
            mainThread { activity.setMarkdownClockContent({ (ui.mainClock.currentTime + 1L) * 1_000_000L }) { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                AssistantTurn(turn, ChatScreenActions())
            } } }
            awaitHeader()
            ui.onNodeWithText("工作流程").assertIsDisplayed()
            ui.onNodeWithText(label).assertIsDisplayed()
            assertEquals(state, turn.workProcess!!.segments.flatMap { it.steps }.single().state)
        }
    }


    fun testCompletedHeaderOmitsUnfinishedHintButKeepsPendingToolState() {
        prepare()
        val source = message(listOf(tool("t1")), listOf(ReportedReasoning("r1", "first summary", blockOffset = 0)))
        val turn = ChatTurnMapper.map(listOf(source), toolReceipt = { _, _ -> ToolReceiptUi(WorkStepState.PENDING, dispatched = true) })
            .single() as ChatTurnUi.Assistant
        assertEquals(0, turn.workProcess!!.completedStepCount)
        assertEquals(WorkStepState.PENDING, turn.workProcess.segments.flatMap { it.steps }.single().state)
        mainThread { activity.setMarkdownClockContent({ (ui.mainClock.currentTime + 1L) * 1_000_000L }) { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
            AssistantTurn(turn, ChatScreenActions())
        } } }
        awaitHeader()
        ui.onNodeWithText("已完成0步").assertIsDisplayed()
        ui.onNodeWithText("含未完成步骤", substring = true).assertDoesNotExist()
        ui.onNodeWithTag("work-process-header").performClick()
        ui.onNodeWithTag("tool-step-header:t1").assert(SemanticsMatcher.expectValue(
            SemanticsProperties.StateDescription, "已折叠"))
    }

    fun testMixedResultCountsUpdateWithoutReopeningOrDuplicatingRows() {
        prepare()
        val source = message(listOf(tool("ok-1"), tool("ok-2"), tool("unknown"), tool("failed")),
            listOf(ReportedReasoning("r1", "first summary")))
        fun project(unknown: WorkStepState, failed: WorkStepState) = ChatTurnMapper.map(listOf(source), toolState = { _, block ->
            when (block.invocation.id.value) {
                "unknown" -> unknown
                "failed" -> failed
                else -> WorkStepState.OK
            }
        }).single() as ChatTurnUi.Assistant
        var turn by mutableStateOf(project(WorkStepState.UNKNOWN, WorkStepState.NOT_EXECUTED))
        mainThread { activity.setMarkdownClockContent({ (ui.mainClock.currentTime + 1L) * 1_000_000L }) { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
            AssistantTurn(turn, ChatScreenActions())
        } } }
        awaitHeader()
        ui.onNodeWithText("已完成3步").assertIsDisplayed()
        assertDisclosure("work-process-header", expanded = false)
        mainThread { turn = project(WorkStepState.UNKNOWN, WorkStepState.FAILED) }
        ui.onNodeWithText("已完成4步").assertIsDisplayed()
        assertDisclosure("work-process-header", expanded = false)
        ui.onNodeWithTag("work-process-header").performClick()
        ui.onNodeWithTag("tool-step-header:unknown").assertIsDisplayed()
        ui.onNodeWithTag("tool-step-header:failed").assertIsDisplayed()
        ui.onNodeWithTag("work-process-header").performClick()
        mainThread { turn = project(WorkStepState.NOT_EXECUTED, WorkStepState.FAILED) }
        ui.onNodeWithText("已完成3步").assertIsDisplayed()
        ui.onNodeWithText("已完成4步 · 结果未确认").assertDoesNotExist()
        assertDisclosure("work-process-header", expanded = false)
    }
    fun testToolOnlyRunningWorkflowStartsExpanded() {
        val turn = mapped(message(listOf(tool("t1")), emptyList()).copy(status = RunStatus.RUNNING)).copy(isStreaming = true)
        mainThread { activity.setMarkdownClockContent({ (ui.mainClock.currentTime + 1L) * 1_000_000L }) { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
            AssistantTurn(turn, ChatScreenActions())
        } } }
        awaitHeader()
        ui.onNodeWithTag("work-process-header").assert(SemanticsMatcher.expectValue(
            androidx.compose.ui.semantics.SemanticsProperties.StateDescription, "已展开"))
        ui.onNodeWithTag("tool-step:t1").assertIsDisplayed()
        ui.onNodeWithTag("tool-step-header:t1").assert(SemanticsMatcher("leaf remains collapsed") {
            it.config[SemanticsProperties.StateDescription].endsWith("已折叠")
        })
    }

    fun testStopAcrossFreshRunningRemapBeforeSavedHistory() {
        val source = message(listOf(tool("t1"), tool("t2")), emptyList()).copy(status = RunStatus.RUNNING)
        val header = "work-process-header"
        val dir = java.io.File(activity.getExternalFilesDir(null), "visual-diagnostics/workflow-stop").apply { mkdirs() }
        var rows by mutableStateOf(ChatTurnMapper.withStreamingOwner(ChatTurnMapper.map(listOf(source)), source))
        mainThread { activity.setMarkdownClockContent({ (ui.mainClock.currentTime + 1L) * 1_000_000L }) {
            AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                AssistantTurn(rows.single() as ChatTurnUi.Assistant, ChatScreenActions())
            }
        } }
        awaitHeader()
        val surface = ui.onNodeWithTag("work-process-surface", useUnmergedTree = true)
        val trace = java.io.File(dir, "frames.tsv")
        trace.writeText("phase\tclock\trequested\tstatus\tdisclosure\theight\n")
        var previousHeight = Float.POSITIVE_INFINITY
        fun sample(phase: String, picture: Boolean = false) {
            val state = ui.onNodeWithTag(header).fetchSemanticsNode().config[SemanticsProperties.StateDescription]
            val row = rows.single() as ChatTurnUi.Assistant
            val height = surface.fetchSemanticsNode().boundsInRoot.height
            trace.appendText("$phase\t${ui.mainClock.currentTime}\t${row.stopRequested}\t${row.status}\t$state\t$height\n")
            if (phase != "live") {
                assertEquals("Reopened during $phase", "已折叠", state)
                val label = if (row.status == RunStatus.STOPPED) "已停止" else "停止中"
                ui.onNode(hasAnyAncestor(hasTestTag(header)) and hasText(label, substring = true),
                    useUnmergedTree = true).assertIsDisplayed()
                assertTrue("Grew during $phase: $previousHeight -> $height", height <= previousHeight)
            }
            previousHeight = height
            if (picture) java.io.File(dir, "$phase.png").outputStream().use {
                captureScreenNode(surface, advanceAnimationClock = false).asAndroidBitmap()
                    .compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
            }
        }
        fun publish(message: Message, owner: Message?, stop: Boolean = false) = mainThread {
            // Full publication rebuilds the rows even while the history reader is still outstanding.
            rows = ChatTurnMapper.withStreamingOwner(ChatTurnMapper.map(listOf(message)), owner,
                stopRequested = stop, previousTurns = rows)
        }
        assertDisclosure(header, true)
        ui.mainClock.autoAdvance = false
        try {
            sample("live", true)
            publish(source, source, stop = true)
            repeat(6) { drawWorkflowFrame(); sample("closing", it == 5) }
            assertDisclosure(header, false)
            publish(source, null)
            repeat(12) { drawWorkflowFrame(); sample("waiting", it == 11) }
            publish(source, null)
            repeat(4) { drawWorkflowFrame(); sample("refresh") }
            publish(source.copy(status = RunStatus.STOPPED), null)
            awaitDrawnWorkflowState("Stopped workflow closes without reversing") {
                sample("terminal")
                ui.onAllNodesWithTag("tool-step:t1").fetchSemanticsNodes().isEmpty()
            }
            sample("saved", true)
            assertDisclosure(header, false)
        } finally { ui.mainClock.autoAdvance = true }
        ui.onNodeWithTag(header).performClick()
        ui.onNodeWithTag("tool-step:t1").assertIsDisplayed()
    }

    fun testStoppingBeforeAnyToolKeepsReasoningInsideTheCollapsedWorkflow() {
        prepare()
        var source by mutableStateOf(message(emptyList(), listOf(
            ReportedReasoning("r1", "first summary", 0L, System.nanoTime(), blockOffset = 0))).copy(status = RunStatus.RUNNING))
        var requested by mutableStateOf(false)
        mainThread { activity.setMarkdownClockContent({ (ui.mainClock.currentTime + 1L) * 1_000_000L }) { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
            val turn = ChatTurnMapper.withStreamingOwner(ChatTurnMapper.map(listOf(source)), source,
                stopRequested = requested).single() as ChatTurnUi.Assistant
            AssistantTurn(turn, ChatScreenActions())
        } } }
        val owner = mapped(source).listKey
        ui.waitUntil(5_000) { ui.onAllNodesWithTag("reported-reasoning-content:$owner:reasoning:r1").fetchSemanticsNodes().isNotEmpty() }
        mainThread { requested = true }
        ui.onNodeWithTag("reported-reasoning-content:$owner:reasoning:r1").assertDoesNotExist()
        mainThread { source = source.copy(status = RunStatus.STOPPED,
            reportedReasoning = source.reportedReasoning.map { it.frozen() }) }
        awaitHeader()
        assertDisclosure("work-process-header", expanded = false)
        ui.onNodeWithTag("reported-reasoning:$owner").assertDoesNotExist()
        ui.onNodeWithText("first summary").assertDoesNotExist()
        ui.onNodeWithTag("work-process-header").performClick()
        ui.onNodeWithTag("work-reasoning:r1").assertIsDisplayed()
        ui.onNodeWithTag("reported-reasoning-header:$owner:reasoning:r1").performClick()
        ui.onNodeWithText("first summary").assertIsDisplayed()
    }

    fun testStoppedReasoningNeverRestoresAPreStopExpandedOverride() {
        prepare()
        var mounted by mutableStateOf(true)
        var stopped by mutableStateOf(false)
        mainThread { activity.setMarkdownClockContent({ (ui.mainClock.currentTime + 1L) * 1_000_000L }) { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
            val holder = rememberSaveableStateHolder()
            if (mounted) holder.SaveableStateProvider("reasoning-state") {
                ReportedReasoningCard("restored-stop", listOf(ReportedReasoning("r1", "first summary", 0L, 1L)),
                    allowLiveTiming = true, stopped = stopped)
            }
        } } }
        val header = "reported-reasoning-header:restored-stop"
        ui.onNodeWithTag(header).performClick()
        ui.onNodeWithTag(header).performClick()
        assertDisclosure(header, expanded = true)
        mainThread { mounted = false }
        ui.onNodeWithTag(header).assertDoesNotExist()
        mainThread { stopped = true; mounted = true }
        assertDisclosure(header, expanded = false)
        ui.onNodeWithTag(header).performClick()
        assertDisclosure(header, expanded = true)
        mainThread { mounted = false }
        ui.onNodeWithTag(header).assertDoesNotExist()
        mainThread { mounted = true }
        assertDisclosure(header, expanded = true)
    }

    fun testReturningToLiveWorkflowKeepsSeparatorsOutOfToolBoundary() {
        fun live(count: Int) = message(buildList<MessageBlock> {
            repeat(count) { i ->
                add(MessageBlock.Text("gap-$i", if (i % 2 == 0) " " else "\n"))
                add(tool("step-$i"))
            }
        }, emptyList()).copy(status = RunStatus.RUNNING)
        val header = "work-process-header"
        val dir = java.io.File(activity.getExternalFilesDir(null), "visual-diagnostics/workflow-return").apply { mkdirs() }
        var mounted by mutableStateOf(true)
        var source by mutableStateOf(live(2))
        var boundary by mutableStateOf(false)
        mainThread { activity.setMarkdownClockContent({ (ui.mainClock.currentTime + 1L) * 1_000_000L }) {
            AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                val holder = rememberSaveableStateHolder()
                if (mounted) holder.SaveableStateProvider("return") {
                    val turn = mapped(source).copy(isStreaming = !boundary)
                    AssistantTurn(turn, ChatScreenActions(replyAdmissionKeys = if (boundary) setOf(turn.listKey) else emptySet()))
                }
            }
        } }
        fun sample(label: String, open: Boolean) {
            assertDisclosure(header, expanded = open)
            val surface = ui.onNodeWithTag("work-process-surface", useUnmergedTree = true)
            java.io.File(dir, "$label.png").outputStream().use {
                captureScreenNode(surface).asAndroidBitmap().compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
            }
        }
        awaitHeader()
        mainThread { mounted = false }
        ui.onNodeWithTag(header).assertDoesNotExist()
        mainThread { source = live(7); mounted = true }
        awaitHeader()
        sample("returned", true)
        mainThread { source = live(8); boundary = true }
        ui.mainClock.advanceTimeBy(600)
        sample("eighth", true)
        val row = mapped(source)
        assertTrue(row.content.isEmpty())
        assertEquals(listOf("gap-0"), row.leadingContent.map { it.itemId })
        assertTrue(row.workflowContent().admitAnswerTail(true).body.isEmpty())
        ui.onNodeWithTag(header).performClick()
        mainThread { source = live(9); boundary = false }
        ui.mainClock.advanceTimeBy(600)
        sample("manual", false)
        ui.onNodeWithTag(header).performClick()
        assertDisclosure(header, expanded = true)
        mainThread {
            source = source.copy(blocks = source.blocks + MessageBlock.Text("answer", "answer"))
            boundary = true
        }
        ui.waitUntil(5_000) { ui.onAllNodesWithText("answer").fetchSemanticsNodes().isNotEmpty() }
        sample("answer", false)
    }

    fun testRequestDisplayBoundariesAndNewStepsDoNotToggleWorkflowDisclosure() {
        var source by mutableStateOf(message(listOf(tool("t1")), emptyList()).copy(status = RunStatus.RUNNING))
        var requestComplete by mutableStateOf(false)
        mainThread { activity.setMarkdownClockContent({ (ui.mainClock.currentTime + 1L) * 1_000_000L }) {
            AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                val turn = mapped(source)
                AssistantTurn(turn, ChatScreenActions(replyAdmissionKeys = if (requestComplete) setOf(turn.listKey) else emptySet()))
            }
        } }
        awaitHeader()
        ui.mainClock.autoAdvance = false
        try {
            for (expanded in listOf(true, false, true)) {
                assertDisclosure("work-process-header", expanded)
                repeat(3) { round ->
                    mainThread { requestComplete = true }
                    repeat(20) { ui.mainClock.advanceTimeByFrame(); assertDisclosure("work-process-header", expanded) }
                    mainThread {
                        requestComplete = false
                        source = source.copy(blocks = source.blocks + tool("step-$expanded-$round-${source.blocks.size}"))
                    }
                    repeat(20) { ui.mainClock.advanceTimeByFrame(); assertDisclosure("work-process-header", expanded) }
                }
                ui.onNodeWithTag("work-process-header").performClick()
                ui.mainClock.advanceTimeBy(300)
            }
            mainThread { source = source.copy(status = RunStatus.COMPLETED) }
            ui.mainClock.advanceTimeBy(300)
            assertDisclosure("work-process-header", expanded = false)
            ui.onNodeWithTag("work-process-header").performClick()
            ui.mainClock.advanceTimeBy(300)
            assertDisclosure("work-process-header", expanded = true)
            assertEquals(0, fixture.opens.get())
        } finally { ui.mainClock.autoAdvance = true }
    }

    fun testAutomaticClosureDoesNotReopenWhenContentSettlementChanges() {
        val step = mapped(message(listOf(tool("t1")), emptyList())).workProcess!!.segments.single().steps.single()
        var running by mutableStateOf(true)
        var settled by mutableStateOf(true)
        mainThread { activity.setMarkdownClockContent({ (ui.mainClock.currentTime + 1L) * 1_000_000L }) {
            AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                WorkProcessCard(WorkProcessUi(listOf(WorkSegmentUi(steps = listOf(step))), "流程", running),
                    "settled-flow", workflowTextSettled = settled)
            }
        } }
        awaitHeader()
        ui.mainClock.autoAdvance = false
        try {
            assertDisclosure("work-process-header", expanded = true)
            mainThread { running = false }
            ui.mainClock.advanceTimeBy(300)
            assertDisclosure("work-process-header", expanded = false)
            repeat(3) {
                mainThread { settled = false }
                repeat(20) { ui.mainClock.advanceTimeByFrame(); assertDisclosure("work-process-header", expanded = false) }
                mainThread { settled = true }
                ui.mainClock.advanceTimeBy(100)
                assertDisclosure("work-process-header", expanded = false)
            }
            ui.onNodeWithTag("work-process-header").performClick()
            ui.mainClock.advanceTimeBy(300)
            for (value in listOf(false, true, false)) {
                mainThread { settled = value }
                ui.mainClock.advanceTimeBy(100)
                assertDisclosure("work-process-header", expanded = true)
            }
            assertEquals(0, fixture.opens.get())
        } finally { ui.mainClock.autoAdvance = true }
    }

    fun testTerminalWorkflowRestoresOnlyAnOverrideFromItsCurrentPhase() {
        var mounted by mutableStateOf(true)
        var running by mutableStateOf(true)
        val step = mapped(message(listOf(tool("t1")), emptyList())).workProcess!!.segments.single().steps.single()
        mainThread { activity.setMarkdownClockContent({ (ui.mainClock.currentTime + 1L) * 1_000_000L }) { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
            val holder = rememberSaveableStateHolder()
            if (mounted) holder.SaveableStateProvider("workflow-state") {
                WorkProcessCard(WorkProcessUi(listOf(WorkSegmentUi(steps = listOf(step))), "已完成", running), "restored-flow")
            }
        } } }
        awaitHeader()
        ui.onNodeWithTag("work-process-header").performClick()
        ui.onNodeWithTag("work-process-header").performClick()
        assertDisclosure("work-process-header", expanded = true)
        mainThread { mounted = false }
        ui.onNodeWithTag("work-process-header").assertDoesNotExist()
        mainThread { running = false; mounted = true }
        assertDisclosure("work-process-header", expanded = false)
        ui.onNodeWithTag("work-process-header").performClick()
        mainThread { mounted = false }
        ui.onNodeWithTag("work-process-header").assertDoesNotExist()
        mainThread { mounted = true }
        assertDisclosure("work-process-header", expanded = true)
    }

    fun testInterleavedProseWaitsForTheRequestBoundaryAndWorkflowExit() {
        prepare()
        val narration = "工具之间的文字在卡片外显示"
        var source by mutableStateOf(message(listOf(tool("before")), emptyList()).copy(status = RunStatus.RUNNING))
        mainThread { activity.setMarkdownClockContent({ (ui.mainClock.currentTime + 1L) * 1_000_000L }) {
            AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                val turn = mapped(source).copy(isStreaming = true)
                AssistantTurn(turn, ChatScreenActions())
            }
        } }
        awaitHeader()
        ui.mainClock.autoAdvance = false
        try {
            mainThread { source = source.copy(blocks = source.blocks + MessageBlock.Text("narration", narration)) }
            repeat(40) {
                ui.mainClock.advanceTimeByFrame()
                assertDisclosure("work-process-header", expanded = true)
                ui.onNodeWithText(narration, useUnmergedTree = true).assertDoesNotExist()
            }
            mainThread { source = source.copy(blocks = source.blocks + tool("after")) }
            // A later tool proves this is inter-card narration, not the request's final answer.
            val headers = ui.onAllNodesWithTag("work-process-header")
            val body = ui.onNodeWithText(narration, useUnmergedTree = true)
            ui.waitUntil(5_000) {
                ui.mainClock.advanceTimeByFrame()
                awaitNativeWindowDraw(activity.window.decorView)
                if (!body.isDisplayed()) headers.assertCountEquals(1)
                body.isDisplayed() && headers.fetchSemanticsNodes().size == 2
            }
            val cards = headers.fetchSemanticsNodes().sortedBy { it.boundsInRoot.top }
            val textBounds = body.fetchSemanticsNode().boundsInRoot
            assertEquals("已折叠", cards.first().config[SemanticsProperties.StateDescription])
            assertTrue(cards.first().boundsInRoot.bottom <= textBounds.top)
            assertTrue(textBounds.bottom <= cards.last().boundsInRoot.top)
        } finally { ui.mainClock.autoAdvance = true }
    }

    fun testReleasedAnswerSurvivesAdmissionGapUntilTerminalPublication() {
        val answer = "ANSWER " + "visible text ".repeat(18).trimEnd()
        runBlocking { projectMarkdown(listOf(answer)) }
        val running = message(listOf(tool("t1"), MessageBlock.Text("body", answer)), emptyList())
            .copy(status = RunStatus.RUNNING)
        var source by mutableStateOf(running)
        var boundary by mutableStateOf(false)
        val slots = MarkdownPaintSlotsProbe()
        val body = (hasTestTag("message-content-text:0") or hasAnyAncestor(hasTestTag("message-content-text:0"))) and
            SemanticsMatcher.keyIsDefined(SemanticsProperties.Text)
        fun frame(): Int {
            ui.mainClock.advanceTimeByFrame()
            awaitNativeWindowDraw(activity.window.decorView)
            val shown = ui.onAllNodes(body, useUnmergedTree = true).fetchSemanticsNodes().singleOrNull()
                ?.config?.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }.orEmpty()
            assertTrue(answer.startsWith(shown))
            var painted = 0
            instrumentation.runOnMainSync { slots.sampleInk("body") { painted = maxOf(painted, it.painted) } }
            return minOf(shown.length, painted)
        }
        ui.mainClock.autoAdvance = false
        try {
            mainThread { activity.setMarkdownClockContent({ (ui.mainClock.currentTime + 1L) * 1_000_000L }) {
                AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                    slots.Capture("body")
                    val turn = mapped(source).copy(isStreaming = false)
                    AssistantTurn(turn, ChatScreenActions(replyAdmissionKeys = if (boundary) setOf(turn.listKey) else emptySet()))
                }
            } }
            ui.mainClock.advanceTimeBy(300)
            assertDisclosure("work-process-header", expanded = true)
            ui.onAllNodes(body, useUnmergedTree = true).assertCountEquals(0)
            mainThread { boundary = true }
            var seen = 0
            ui.waitUntil(8_000) { seen = frame(); seen >= 16 }
            assertTrue(seen < answer.length)
            mainThread { boundary = false }
            val before = seen
            repeat(52) {
                val now = frame()
                assertDisclosure("work-process-header", expanded = false)
                ui.onNodeWithTag("tool-step:t1").assertDoesNotExist()
                assertTrue("Body regressed during publication: $seen -> $now", now >= seen)
                seen = now
            }
            assertTrue(seen > before)
            mainThread { source = running.copy(status = RunStatus.COMPLETED) }
            ui.waitUntil(8_000) {
                val now = frame()
                assertDisclosure("work-process-header", expanded = false)
                assertTrue(now >= seen)
                seen = now
                now == answer.length
            }
            ui.onNodeWithTag("work-process-header").performClick()
            ui.mainClock.advanceTimeBy(600)
            ui.onNodeWithTag("tool-step:t1").assertIsDisplayed()
        } finally { ui.mainClock.autoAdvance = true }
    }

    fun testAnswerWaitsForRequestBoundaryAndOuterExitButNotTurnEnd() {
        prepare()
        var source by mutableStateOf(message(listOf(tool("t1")), listOf(
            ReportedReasoning("r1", "first summary", 0L, System.nanoTime(), blockOffset = 0))).copy(status = RunStatus.RUNNING))
        var requestComplete by mutableStateOf(false)
        ui.mainClock.autoAdvance = false
        try {
            mainThread { activity.setMarkdownClockContent({ (ui.mainClock.currentTime + 1L) * 1_000_000L }) { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                val turn = mapped(source).copy(isStreaming = true)
                AssistantTurn(turn, ChatScreenActions(replyAdmissionKeys = if (requestComplete) setOf(turn.listKey) else emptySet()))
            } } }
            ui.mainClock.advanceTimeBy(300)
            ui.onNodeWithText("first summary").assertIsDisplayed()
            assertDisclosure("work-process-header", expanded = true)
            mainThread { source = source.copy(blocks = source.blocks + MessageBlock.Text("answer", "answer")) }
            ui.mainClock.advanceTimeBy(600)
            ui.onNodeWithText("answer").assertDoesNotExist()
            assertDisclosure("work-process-header", expanded = true)
            mainThread { source = source.copy(reportedReasoning = source.reportedReasoning.map { it.frozen() }) }
            repeat(40) {
                ui.mainClock.advanceTimeByFrame()
                assertDisclosure("work-process-header", expanded = true)
                ui.onNodeWithText("answer").assertDoesNotExist()
            }
            mainThread { requestComplete = true }
            ui.mainClock.advanceTimeByFrame()
            ui.waitUntil(5_000) {
                ui.mainClock.advanceTimeByFrame()
                ui.onNodeWithText("answer").assertDoesNotExist()
                ui.onNodeWithTag("work-process-header").fetchSemanticsNode().config[
                    SemanticsProperties.StateDescription] == "已折叠"
            }
            ui.mainClock.advanceTimeBy(48)
            ui.onNodeWithTag("tool-step:t1").assertExists()
            ui.onNodeWithText("answer").assertDoesNotExist()
            ui.waitUntil(5_000) {
                ui.mainClock.advanceTimeByFrame()
                if (ui.onAllNodesWithTag("tool-step:t1").fetchSemanticsNodes().isNotEmpty()) {
                    ui.onNodeWithText("answer").assertDoesNotExist()
                    false
                } else ui.onNodeWithText("answer").isDisplayed()
            }
            assertEquals(RunStatus.RUNNING, source.status)
            ui.onNodeWithText("first summary").assertDoesNotExist()
            ui.onNodeWithTag("work-process-header").performClick()
            ui.mainClock.advanceTimeBy(300)
            assertDisclosure("work-process-header", expanded = true)
            ui.onNodeWithText("answer").assertIsDisplayed()
        } finally { ui.mainClock.autoAdvance = true }
    }

    fun testToolOnlyAnswerWaitsForOuterExitInBothContentPaths() {
        prepare()
        ui.mainClock.autoAdvance = false
        try {
            for (mixed in listOf(false, true)) {
                var answer by mutableStateOf(false)
                val id = if (mixed) "mixed" else "legacy"
                mainThread { activity.setMarkdownClockContent({ (ui.mainClock.currentTime + 1L) * 1_000_000L }) { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                    val base = mapped(message(listOf(tool(id)), emptyList()).copy(status = RunStatus.RUNNING))
                    val step = base.workProcess!!.segments.flatMap { it.steps }.single()
                    val body = if (answer) "answer" else ""
                    androidx.compose.runtime.key(id) {
                        AssistantTurn(base.copy(finalText = body, isStreaming = true,
                            content = if (mixed) listOf(MessageContentUi.Tool(step)) +
                                if (answer) listOf(MessageContentUi.Text("a", body)) else emptyList() else emptyList()),
                            ChatScreenActions(replyAdmissionKeys = if (answer) setOf(base.listKey) else emptySet()))
                    }
                } } }
                ui.mainClock.advanceTimeBy(300)
                ui.onNodeWithTag("tool-step:$id").assertIsDisplayed()
                assertDisclosure("work-process-header", expanded = true)
                mainThread { answer = true }
                ui.waitUntil(5_000) {
                    ui.mainClock.advanceTimeByFrame()
                    ui.onNodeWithText("answer").assertDoesNotExist()
                    ui.onNodeWithTag("work-process-header").fetchSemanticsNode().config[
                        SemanticsProperties.StateDescription] == "已折叠"
                }
                ui.onNodeWithTag("tool-step:$id").assertExists()
                ui.onNodeWithText("answer").assertDoesNotExist()
                ui.mainClock.advanceTimeBy(48)
                ui.onNodeWithTag("tool-step:$id").assertExists()
                ui.onNodeWithText("answer").assertDoesNotExist()
                ui.waitUntil(5_000) {
                    ui.mainClock.advanceTimeByFrame()
                    val nodes = ui.onAllNodes(hasTestTag("tool-step:$id") or hasText("answer"),
                        useUnmergedTree = true).fetchSemanticsNodes()
                    val hasTool = nodes.any { it.config.getOrNull(SemanticsProperties.TestTag) == "tool-step:$id" }
                    val hasAnswer = nodes.any { it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == "answer" } == true }
                    assertFalse("Answer cannot mount before the tool exit ($id)", hasTool && hasAnswer)
                    !hasTool && hasAnswer
                }
                ui.onNodeWithTag("work-process-header").performClick()
                ui.mainClock.advanceTimeBy(300)
                ui.onNodeWithTag("tool-step:$id").assertIsDisplayed()
                ui.onNodeWithText("answer").assertIsDisplayed()
            }
        } finally { ui.mainClock.autoAdvance = true }
    }

    fun testStopImmediatelyRemovesAnUnfinishedReasoningRevealAndAllowsManualReopen() {
        prepare()
        var stopped by mutableStateOf(false)
        var text by mutableStateOf("first summary")
        var advances = 0
        var ready = false
        ui.mainClock.autoAdvance = false
        try {
            mainThread { activity.setMarkdownClockContent({ (ui.mainClock.currentTime + 1L) * 1_000_000L }) { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                ReportedReasoningCard("stop-reveal", listOf(ReportedReasoning("r1", text, 0L, 1L)),
                    allowLiveTiming = true, stopped = stopped, onVisibleAdvance = { advances++ },
                    onHandoffReady = { ready = it })
            } } }
            ui.mainClock.advanceTimeBy(300)
            mainThread { text += " still revealing".repeat(200) }
            ui.mainClock.advanceTimeBy(32)
            mainThread { stopped = true }
            ui.mainClock.advanceTimeByFrame()
            ui.onNodeWithTag("reported-reasoning-content:stop-reveal").assertDoesNotExist()
            val stoppedAdvances = advances
            ui.mainClock.advanceTimeBy(1000)
            assertEquals(stoppedAdvances, advances)
            assertTrue(ready)
            ui.onNodeWithTag("reported-reasoning-header:stop-reveal").performClick()
            ui.mainClock.advanceTimeBy(300)
            ui.waitUntil(5_000) { ui.onAllNodesWithTag("reported-reasoning-content:stop-reveal").fetchSemanticsNodes().size == 1 }
            mainThread { text += " terminal update" }
            ui.mainClock.advanceTimeBy(300)
            assertDisclosure("reported-reasoning-header:stop-reveal", expanded = true)
        } finally { ui.mainClock.autoAdvance = true }
    }

    fun testSingleThoughtWorkflowWaitsForTheLiveReasoningToFinishClosing() {
        prepare()
        var reported by mutableStateOf(ReportedReasoning("r1", "first summary", elapsedMillis = 0L, activeSinceNanos = System.nanoTime()))
        var done by mutableStateOf(false)
        ui.mainClock.autoAdvance = false
        try {
            mainThread { activity.setMarkdownClockContent({ (ui.mainClock.currentTime + 1L) * 1_000_000L }) { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                val source = message(if (done) listOf(MessageBlock.Text("a", "answer")) else emptyList(), listOf(reported))
                    .copy(status = if (done) RunStatus.COMPLETED else RunStatus.RUNNING)
                AssistantTurn(mapped(source).copy(isStreaming = !done), ChatScreenActions())
            } } }
            ui.mainClock.advanceTimeBy(300)
            ui.onNodeWithText("first summary").assertIsDisplayed()
            mainThread { reported = reported.copy(activeSinceNanos = null, elapsedMillis = 100L); done = true }
            ui.mainClock.advanceTimeByFrame()
            ui.onNodeWithText("answer").assertDoesNotExist()
            ui.waitUntil(5_000) {
                ui.mainClock.advanceTimeBy(32)
                ui.onAllNodesWithText("first summary").fetchSemanticsNodes().isEmpty() &&
                    ui.onNodeWithText("answer").isDisplayed()
            }
            ui.onNodeWithText("first summary").assertDoesNotExist()
            ui.onNodeWithText("answer").assertIsDisplayed()
        } finally { ui.mainClock.autoAdvance = true }
    }


    fun testRevealEpochDoesNotReleaseAClosingReasoningHandoff() {
        prepare()
        var reported by mutableStateOf(ReportedReasoning("r1", "first summary", elapsedMillis = 0L,
            activeSinceNanos = System.nanoTime()))
        var done by mutableStateOf(false)
        var epoch by mutableStateOf(0L)
        ui.mainClock.autoAdvance = false
        try {
            mainThread { activity.setMarkdownClockContent({ (ui.mainClock.currentTime + 1L) * 1_000_000L }) { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                val source = message(if (done) listOf(MessageBlock.Text("a", "answer")) else emptyList(), listOf(reported))
                    .copy(status = if (done) RunStatus.COMPLETED else RunStatus.RUNNING)
                AssistantTurn(mapped(source).copy(isStreaming = !done), ChatScreenActions(), revealResetEpoch = epoch)
            } } }
            ui.mainClock.advanceTimeBy(300)
            ui.onNodeWithText("first summary").assertIsDisplayed()
            mainThread { reported = reported.copy(activeSinceNanos = null, elapsedMillis = 100L); done = true; epoch++ }
            ui.mainClock.advanceTimeByFrame()
            ui.onNodeWithText("answer").assertDoesNotExist()
            ui.waitUntil(5_000) {
                ui.mainClock.advanceTimeBy(32)
                ui.onAllNodesWithText("first summary").fetchSemanticsNodes().isEmpty() &&
                    ui.onNodeWithText("answer").isDisplayed()
            }
            ui.onNodeWithText("first summary").assertDoesNotExist()
            ui.onNodeWithText("answer").assertIsDisplayed()
        } finally { ui.mainClock.autoAdvance = true }
    }

    fun testManualWorkflowCollapseFinishesBeforeTheLegacyAnswerMounts() {
        prepare()
        var reported by mutableStateOf(ReportedReasoning("r1", "first summary", elapsedMillis = 0L,
            activeSinceNanos = System.nanoTime(), blockOffset = 0))
        var done by mutableStateOf(false)
        ui.mainClock.autoAdvance = false
        try {
            mainThread { activity.setMarkdownClockContent({ (ui.mainClock.currentTime + 1L) * 1_000_000L }) { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                val source = message(listOf(tool("t1")) + if (done) listOf(MessageBlock.Text("a", "answer")) else emptyList(),
                    listOf(reported)).copy(status = if (done) RunStatus.COMPLETED else RunStatus.RUNNING)
                AssistantTurn(mapped(source).copy(content = emptyList(), isStreaming = !done), ChatScreenActions())
            } } }
            ui.mainClock.advanceTimeBy(300)
            ui.onNodeWithText("first summary").assertIsDisplayed()
            ui.onNodeWithTag("work-process-header").performClick()
            mainThread { reported = reported.copy(activeSinceNanos = null, elapsedMillis = 100L); done = true }
            ui.mainClock.advanceTimeByFrame()
            ui.onNodeWithText("answer").assertDoesNotExist()
            ui.waitUntil(5_000) {
                ui.mainClock.advanceTimeBy(32)
                ui.onAllNodesWithText("first summary").fetchSemanticsNodes().isEmpty() &&
                    ui.onNodeWithText("answer").isDisplayed()
            }
            ui.onNodeWithText("first summary").assertDoesNotExist()
            ui.onNodeWithText("answer").assertIsDisplayed()
        } finally { ui.mainClock.autoAdvance = true }
    }

    fun testTerminalAutoCollapseAndManualReopenDoNotBlockTheAnswer() {
        prepare()
        var reported by mutableStateOf(ReportedReasoning("r1", "first summary", 0L,
            System.nanoTime(), blockOffset = 0))
        var done by mutableStateOf(false)
        ui.mainClock.autoAdvance = false
        try {
            mainThread { activity.setMarkdownClockContent({ (ui.mainClock.currentTime + 1L) * 1_000_000L }) { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                val source = message(listOf(tool("t1")) + if (done) listOf(MessageBlock.Text("a", "answer")) else emptyList(),
                    listOf(reported)).copy(status = if (done) RunStatus.COMPLETED else RunStatus.RUNNING)
                AssistantTurn(mapped(source).copy(content = emptyList(), isStreaming = !done), ChatScreenActions())
            } } }
            ui.mainClock.advanceTimeBy(300)
            assertDisclosure("work-process-header", expanded = true)
            ui.onNodeWithTag("work-process-header").performClick()
            ui.mainClock.advanceTimeBy(300)
            ui.onNodeWithTag("work-process-header").performClick()
            ui.mainClock.advanceTimeBy(300)
            assertDisclosure("work-process-header", expanded = true)
            mainThread { reported = reported.copy(activeSinceNanos = null); done = true }
            ui.waitUntil(5_000) {
                ui.mainClock.advanceTimeBy(32)
                ui.onNodeWithText("answer").isDisplayed()
            }
            ui.waitUntil(5_000) {
                ui.mainClock.advanceTimeBy(32)
                ui.onNodeWithTag("work-process-header").fetchSemanticsNode().config[SemanticsProperties.StateDescription] == "已折叠"
            }
            ui.onNodeWithTag("work-process-header").performClick()
            ui.mainClock.advanceTimeBy(300)
            assertDisclosure("work-process-header", expanded = true)
            ui.onNodeWithText("answer").assertIsDisplayed()
            ui.onNodeWithTag("work-process-header").performClick()
            ui.mainClock.advanceTimeBy(300)
            ui.onNodeWithText("answer").assertIsDisplayed()
        } finally { ui.mainClock.autoAdvance = true }
    }

    fun testLaterReasoningOpensAfterAToolOnlyStartAndEmptySummaryDoesNotLockTheAnswer() {
        prepare()
        var summaries by mutableStateOf<List<ReportedReasoning>>(emptyList())
        var done by mutableStateOf(false)
        mainThread { activity.setMarkdownClockContent({ (ui.mainClock.currentTime + 1L) * 1_000_000L }) { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
            val source = message(listOf(tool("t1")) + if (done) listOf(MessageBlock.Text("a", "answer")) else emptyList(), summaries)
                .copy(status = if (done) RunStatus.COMPLETED else RunStatus.RUNNING)
            AssistantTurn(mapped(source).copy(isStreaming = !done), ChatScreenActions())
        } } }
        awaitHeader()
        ui.onNodeWithTag("tool-step:t1").assertIsDisplayed()
        mainThread { summaries = listOf(ReportedReasoning("later", "first summary", elapsedMillis = 0L, activeSinceNanos = System.nanoTime(), blockOffset = 1)) }
        ui.waitUntil(5_000) { ui.onAllNodesWithText("first summary").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("first summary").assertIsDisplayed()
        mainThread { summaries = summaries.map { it.copy(activeSinceNanos = null) } +
            ReportedReasoning("empty", "...", elapsedMillis = 0L, activeSinceNanos = System.nanoTime(), blockOffset = 1) }
        mainThread { summaries = summaries.map { it.copy(activeSinceNanos = null) }; done = true }
        ui.waitUntil(5_000) { ui.onAllNodesWithText("answer").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("answer").assertIsDisplayed()
    }

    fun testFirstThoughtIsAlreadyInTheWorkflowAndKeepsItsBodyWhenToolsAndMixedContentArrive() {
        prepare()
        var source by mutableStateOf(message(emptyList(), listOf(
            ReportedReasoning("r1", "first summary", 0L, System.nanoTime(), blockOffset = 0))).copy(status = RunStatus.RUNNING))
        var dedicated by mutableStateOf(false)
        mainThread { activity.setMarkdownClockContent({ (ui.mainClock.currentTime + 1L) * 1_000_000L }) { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
            val turn = ChatTurnMapper.map(listOf(source), dedicatedTool = { _, _ -> if (dedicated) "verified" else null })
                .single() as ChatTurnUi.Assistant
            AssistantTurn(turn.copy(isStreaming = true), ChatScreenActions())
        } } }
        awaitHeader()
        assertDisclosure("work-process-header", expanded = true)
        val owner = mapped(source).listKey
        val body = "reported-reasoning-content:$owner:reasoning:r1"
        ui.waitUntil(5_000) { ui.onNodeWithText("first summary").isDisplayed() }
        val original = ui.onNodeWithTag(body).fetchSemanticsNode().id
        ui.onNodeWithTag("reported-reasoning:$owner").assertDoesNotExist()
        mainThread { source = source.copy(blocks = listOf(tool("t1"))) }
        ui.onNodeWithTag("work-process-header").assertExists()
        assertEquals(original, ui.onNodeWithTag(body).fetchSemanticsNode().id)
        ui.onNodeWithTag("tool-step:t1").assertDoesNotExist()
        mainThread { dedicated = true }
        assertEquals(original, ui.onNodeWithTag(body).fetchSemanticsNode().id)
        ui.onAllNodesWithTag("work-process-header").assertCountEquals(1)
        ui.onAllNodesWithText("first summary").assertCountEquals(1)
    }

    fun testAReleasedToolUsesStableIdentityWithoutPerStepEntranceAnimation() {
        prepare()
        var reported by mutableStateOf(ReportedReasoning("r1", "first summary", 0L, System.nanoTime(), blockOffset = 0))
        val entryTag = toolEntryTag("t1")
        ui.mainClock.autoAdvance = false
        try {
            mainThread { activity.setMarkdownClockContent({ (ui.mainClock.currentTime + 1L) * 1_000_000L }) { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                val source = message(listOf(tool("t1")), listOf(reported)).copy(status = RunStatus.RUNNING)
                AssistantTurn(mapped(source).copy(isStreaming = true), ChatScreenActions())
            } } }
            ui.mainClock.advanceTimeBy(300)
            ui.onNodeWithText("first summary").assertIsDisplayed()
            ui.onNodeWithTag(entryTag).assertDoesNotExist()
            mainThread { reported = reported.frozen() }
            ui.mainClock.advanceTimeByFrame()
            ui.onNodeWithTag(entryTag).assertDoesNotExist()
            ui.waitUntil(5_000) {
                ui.mainClock.advanceTimeByFrame()
                ui.onAllNodesWithTag(entryTag).fetchSemanticsNodes().isNotEmpty()
            }
            ui.onNodeWithText("first summary").assertDoesNotExist()
            val firstHeight = ui.onNodeWithTag(entryTag).fetchSemanticsNode().boundsInRoot.height
            ui.mainClock.advanceTimeBy(48)
            val nextFrameHeight = ui.onNodeWithTag(entryTag).fetchSemanticsNode().boundsInRoot.height
            ui.mainClock.advanceTimeBy(300)
            val settledHeight = ui.onNodeWithTag(entryTag).fetchSemanticsNode().boundsInRoot.height
            assertEquals("Live tool additions do not animate each row", firstHeight, nextFrameHeight, 1f)
            assertEquals("Released tool mounts at its measured height", firstHeight, settledHeight, 1f)
            ui.onNodeWithTag("tool-step:t1").assertIsDisplayed()
            assertDisclosure("work-process-header", expanded = true)
        } finally { ui.mainClock.autoAdvance = true }
    }

    fun testEntranceRegistrySurvivesContentUnmountAndDoesNotReplayOnReopen() {
        var mounted by mutableStateOf(true)
        ui.mainClock.autoAdvance = false
        try {
            mainThread { activity.setMarkdownClockContent({ (ui.mainClock.currentTime + 1L) * 1_000_000L }) { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                val entrances = remember { WorkflowEntrances() }
                if (mounted) WorkflowEntry("fixture", entrances, animate = true) { Box(Modifier.size(100.dp)) }
            } } }
            ui.mainClock.advanceTimeBy(64)
            val intermediate = ui.onNodeWithTag("workflow-entry:fixture").fetchSemanticsNode().boundsInRoot.height
            ui.mainClock.advanceTimeBy(300)
            val complete = ui.onNodeWithTag("workflow-entry:fixture").fetchSemanticsNode().boundsInRoot.height
            assertTrue(intermediate > 0f && intermediate < complete)
            mainThread { mounted = false }
            ui.mainClock.advanceTimeByFrame()
            ui.onNodeWithTag("workflow-entry:fixture").assertDoesNotExist()
            mainThread { mounted = true }
            ui.mainClock.advanceTimeByFrame()
            assertEquals(complete, ui.onNodeWithTag("workflow-entry:fixture").fetchSemanticsNode().boundsInRoot.height, 1f)
        } finally { ui.mainClock.autoAdvance = true }
    }

    fun testTimingPermissionDoesNotCompleteOrReactivateAThought() {
        prepare()
        var handoffReady = true
        var timing by mutableStateOf(true)
        var reported by mutableStateOf(ReportedReasoning("phase", "first summary", 0L, System.nanoTime()))
        ui.mainClock.autoAdvance = false
        try {
            mainThread { activity.setMarkdownClockContent({ (ui.mainClock.currentTime + 1L) * 1_000_000L }) { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                ReasoningStepRow("phase-owner", reported, allowLiveTiming = timing, onHandoffReady = { handoffReady = it })
            } } }
            for (sample in listOf(true, false, true, false)) {
                mainThread { timing = sample }
                ui.mainClock.advanceTimeBy(32)
                ui.onNodeWithText("正在思考…").assertExists()
                assertFalse("Timing permission must not release an active thought", handoffReady)
                ui.onNodeWithText("已思考").assertDoesNotExist()
                ui.onNodeWithTag("reasoning-step-state:phase", useUnmergedTree = true).assert(
                    SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "正在思考"))
            }
            mainThread { reported = reported.copy(activeSinceNanos = null, elapsedMillis = 100L) }
            for (sample in listOf(false, true, false, true)) {
                mainThread { timing = sample }
                ui.mainClock.advanceTimeBy(32)
                ui.onNodeWithText("已思考").assertExists()
                ui.onNodeWithText("正在思考…").assertDoesNotExist()
                ui.onNodeWithTag("reasoning-step-state:phase", useUnmergedTree = true).assert(
                    SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "已思考"))
            }
        } finally { ui.mainClock.autoAdvance = true }
    }

    fun testTerminalThoughtDoesNotUseAStaleTimingAnchor() {
        prepare()
        mainThread { activity.setMarkdownClockContent({ (ui.mainClock.currentTime + 1L) * 1_000_000L }) { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
            ReasoningStepRow("terminal-owner", ReportedReasoning("terminal", "first summary", 100L, System.nanoTime()),
                allowLiveTiming = true, generationComplete = true)
        } } }
        ui.onNodeWithText("已思考").assertExists()
        ui.onNodeWithText("正在思考…").assertDoesNotExist()
        ui.onNodeWithTag("reasoning-step-state:terminal", useUnmergedTree = true).assert(
            SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "已思考"))
        ui.onNodeWithTag("workflow-waiting:reasoning:terminal", useUnmergedTree = true).assertDoesNotExist()
    }

    fun testLegacyAutomaticCollapseNeverReactivatesCompletedThought() = verifyCompletedThoughtExit(mixed = false)
    fun testMixedAutomaticCollapseNeverReactivatesCompletedThought() = verifyCompletedThoughtExit(mixed = true)

    private fun verifyCompletedThoughtExit(mixed: Boolean) {
        prepare()
        var reported by mutableStateOf(ReportedReasoning("exit", "first summary", 0L, System.nanoTime(), blockOffset = 1))
        var running by mutableStateOf(true)
        var timing by mutableStateOf(true)
        ui.mainClock.autoAdvance = false
        try {
            mainThread { activity.setMarkdownClockContent({ (ui.mainClock.currentTime + 1L) * 1_000_000L }) { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                val source = message(listOf(tool("exit-tool")) +
                    if (running) emptyList() else listOf(MessageBlock.Text("answer", "answer")), listOf(reported))
                    .copy(status = if (running) RunStatus.RUNNING else RunStatus.COMPLETED)
                val turn = mapped(source).copy(isStreaming = timing && running)
                AssistantTurn(if (mixed) turn else turn.copy(content = emptyList()), ChatScreenActions())
            } } }
            ui.mainClock.advanceTimeBy(600)
            assertDisclosure("work-process-header", expanded = true)
            mainThread { reported = reported.copy(activeSinceNanos = null, elapsedMillis = 100L) }
            ui.mainClock.advanceTimeBy(400)
            for (sample in listOf(false, true)) {
                mainThread { timing = sample }
                ui.mainClock.advanceTimeByFrame()
                ui.onNodeWithText("已思考").assertExists()
                ui.onNodeWithText("正在思考…").assertDoesNotExist()
            }
            val openHeight = ui.onNodeWithTag("work-process-surface").fetchSemanticsNode().boundsInRoot.height
            mainThread { running = false }
            var intermediate = false
            var closed = false
            repeat(180) {
                if (!closed) {
                    ui.mainClock.advanceTimeByFrame()
                    ui.onNodeWithText("正在思考…").assertDoesNotExist()
                    val states = ui.onAllNodesWithTag("reasoning-step-state:exit", useUnmergedTree = true).fetchSemanticsNodes()
                    states.forEach { assertEquals("已思考", it.config[SemanticsProperties.StateDescription]) }
                    val height = ui.onNodeWithTag("work-process-surface").fetchSemanticsNode().boundsInRoot.height
                    val header = ui.onNodeWithTag("work-process-header").fetchSemanticsNode().boundsInRoot.height
                    if (height > header + 2f && height < openHeight - 2f) intermediate = true
                    closed = ui.onAllNodesWithTag("work-reasoning:exit").fetchSemanticsNodes().isEmpty()
                }
            }
            assertTrue("Observed the real automatic exit's intermediate height", intermediate)
            assertTrue("Automatic exit disposes the completed thought", closed)
            assertDisclosure("work-process-header", expanded = false)
            val header = ui.onNodeWithTag("work-process-header")
            val surface = ui.onNodeWithTag("work-process-surface")
            val answer = ui.onNodeWithText("answer", useUnmergedTree = true)
            // A hidden thought is not enough: manual opening is blocked until the
            // workflow has handed off to the answer.
            awaitDrawnWorkflowState("Completed workflow closes and releases the answer") {
                kotlin.math.abs(surface.fetchSemanticsNode().boundsInRoot.height -
                    header.fetchSemanticsNode().boundsInRoot.height) <= 1f &&
                    ui.onAllNodesWithTag("work-reasoning:exit", useUnmergedTree = true).fetchSemanticsNodes().isEmpty() &&
                    answer.isDisplayed()
            }
            header.performClick()
            val stateTag = "reasoning-step-state:exit"
            awaitDrawnWorkflowState("Reopened workflow displays the completed thought") {
                ui.onNodeWithText("正在思考…").assertDoesNotExist()
                val states = ui.onAllNodesWithTag(stateTag, useUnmergedTree = true).fetchSemanticsNodes()
                states.forEach { assertEquals("已思考", it.config[SemanticsProperties.StateDescription]) }
                ui.onNodeWithTag(stateTag, useUnmergedTree = true).isDisplayed()
            }
            assertDisclosure("work-process-header", expanded = true)
            ui.onNodeWithText("已思考").assertExists()
            answer.assertIsDisplayed()
        } finally { ui.mainClock.autoAdvance = true }
    }

    fun testANewThoughtCanRunAfterThePreviousThoughtCompleted() {
        prepare()
        var appended by mutableStateOf(false)
        mainThread { activity.setMarkdownClockContent({ (ui.mainClock.currentTime + 1L) * 1_000_000L }) { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
            androidx.compose.foundation.layout.Column {
                ReasoningStepRow("successive", ReportedReasoning("old", "first summary", 100L),
                    allowLiveTiming = true, generationComplete = false)
                if (appended) ReasoningStepRow("successive", ReportedReasoning("new", "second summary", 0L, System.nanoTime()),
                    allowLiveTiming = true, generationComplete = false)
            }
        } } }
        ui.onNodeWithTag("reasoning-step-state:old", useUnmergedTree = true).assert(
            SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "已思考"))
        ui.onNodeWithTag("reasoning-step-state:new", useUnmergedTree = true).assertDoesNotExist()
        mainThread { appended = true }
        ui.onNodeWithTag("reasoning-step-state:old", useUnmergedTree = true).assert(
            SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "已思考"))
        ui.onNodeWithTag("reasoning-step-state:new", useUnmergedTree = true).assert(
            SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "正在思考"))
        ui.onNodeWithText("已思考").assertExists()
        ui.onNodeWithText("正在思考…").assertExists()
    }

    fun testLiveReasoningHeaderCollapseRetainsInk() = verifyClosingReasoningInk(live = true, bodyClick = false)
    fun testLiveReasoningBodyCollapseRetainsInk() = verifyClosingReasoningInk(live = true, bodyClick = true)
    fun testCompletedReasoningHeaderCollapseRetainsInk() = verifyClosingReasoningInk(live = false, bodyClick = false)
    fun testCompletedReasoningBodyCollapseRetainsInk() = verifyClosingReasoningInk(live = false, bodyClick = true)

    private fun verifyClosingReasoningInk(live: Boolean, bodyClick: Boolean) {
        val text = "CLOSING INK RETAINED\n\n" + "Already painted reasoning stays visible.\n\n".repeat(3)
        runBlocking {
            projectMarkdown(listOf(text))
            projectMarkdown(listOf(text), parser = streamingMarkdownParser)
        }
        var advances = 0
        mainThread { activity.setMarkdownClockContent({ (ui.mainClock.currentTime + 1L) * 1_000_000L }) {
            AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                ReportedReasoningCard("closing-ink", listOf(ReportedReasoning("closing", text, 100L,
                    if (live) 1L else null)), generationComplete = !live,
                    modifier = Modifier.width(320.dp), onVisibleAdvance = { advances++ })
            }
        } }
        val header = "reported-reasoning-header:closing-ink"
        val body = "reported-reasoning-content:closing-ink"
        if (!live) ui.onNodeWithTag(header).performClick()
        ui.waitUntil(5_000) { ui.onAllNodesWithTag(body).fetchSemanticsNodes().size == 1 }
        ui.waitForIdle()
        ui.mainClock.autoAdvance = false
        try {
            val before = ui.onNodeWithTag(body).captureToImage().toPixelMap()
            val sampleHeight = minOf(before.height, (32f * activity.resources.displayMetrics.density).toInt())
            fun ink(pixels: androidx.compose.ui.graphics.PixelMap): Int {
                var count = 0
                for (y in 0 until minOf(sampleHeight, pixels.height)) for (x in 0 until pixels.width) {
                    val color = pixels[x, y]
                    if (color.alpha > .1f && color.red + color.green + color.blue < 1.8f) count++
                }
                return count
            }
            val painted = ink(before)
            assertTrue("Fixture must contain actual first-line ink", painted > 0)
            val openHeight = ui.onNodeWithTag(body).fetchSemanticsNode().boundsInRoot.height
            val beforeAdvances = advances
            if (bodyClick) {
                ui.onNodeWithTag(body).performClick()
                ui.mainClock.advanceTimeBy(300)
                ui.onNodeWithText("思考全文").assertExists()
                assertDisclosure(header, expanded = true)
                awaitNodeWindowFocus(ui.onNodeWithTag("tool-output-text", useUnmergedTree = true))
                // System back is asynchronous. Pump the paused clock through the actual dismissal.
                instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
                ui.waitUntil(5000) {
                    ui.mainClock.advanceTimeByFrame()
                    ui.onAllNodesWithText("思考全文").fetchSemanticsNodes().isEmpty()
                }
                awaitNodeWindowFocus(ui.onNodeWithTag("reported-reasoning-header:closing-ink"))
            }
            ui.onNodeWithTag(header).performClick()
            // Sample inside the 220ms transition, after layout has consumed the toggle.
            ui.mainClock.advanceTimeBy(80)
            ui.waitForIdle()
            awaitNativeWindowDraw(activity.window.decorView)
            val exiting = ui.onNodeWithTag(body).captureToImage().toPixelMap()
            assertTrue("Closing must keep already painted first-line pixels", ink(exiting) >= painted / 2)
            val closingHeight = ui.onNodeWithTag(body).fetchSemanticsNode().boundsInRoot.height
            assertTrue("Closing must have a real intermediate height: open=$openHeight closing=$closingHeight live=$live", closingHeight > 0f && closingHeight < openHeight)
            ui.mainClock.advanceTimeBy(300)
            ui.onNodeWithTag(body).assertDoesNotExist()
            assertDisclosure(header, expanded = false)
            assertEquals("Closing must stop visible-advance feedback", beforeAdvances, advances)
            assertEquals("Collapse must not send a request", 0, fixture.opens.get())
            ui.onNodeWithTag(header).performClick()
            ui.mainClock.advanceTimeBy(300)
            ui.onNodeWithTag(body).assertIsDisplayed()
            assertTrue("Reopening preserves the original text", ink(ui.onNodeWithTag(body).captureToImage().toPixelMap()) > 0)
            assertEquals("Reopening must not replay feedback", beforeAdvances, advances)
        } finally { ui.mainClock.autoAdvance = true }
    }

}
