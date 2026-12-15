package app.daiyu.android.ui.screens.chat.conversation

import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.semantics.SemanticsProperties
import java.util.concurrent.atomic.AtomicInteger
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import app.daiyu.android.WiredActivityTestCase
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.domain.*
import app.daiyu.android.timeline.*
import app.daiyu.android.ui.app.AgentAppTheme

class ReconnectBoundaryPlacementTest : WiredActivityTestCase() {
    protected override val requiresWindowDraw: Boolean
        get() = name == "testStoppingReconnectKeepsAcceptedBodyPaintAndDoesNotReleaseTheUndisplayedSuffix"
    private val anchor = TimelineAnchor("c", "r", "a", 0)
    private fun message(text: String) = Message(MessageId("a"), ConversationId("c"), RunId("r"),
        Message.ASSISTANT_ROLE, listOf(MessageBlock.Text("body", text)), RunStatus.COMPLETED)
    private fun event(offset: Long, id: String = "one") = ChatTimelineEntry.Reconnect(id, anchor,
        1L, "running", 10L, "network", 0, "model", ReconnectPosition(offset))

    fun testPageHandoffReusesOnlyUnchangedRowsWithTheSameRemainingCuts() {
        val cache = ReconnectProjection()
        val cuts = listOf(event(2))
        val original = ChatTurnMapper.map(listOf(message("abcdef")), reconnects = cuts).single() as ChatTurnUi.Assistant
        val tail = ChatTurnUi.Assistant("other", finalText = "old")
        fun project(row: ChatTurnUi.Assistant, lines: List<ChatTimelineEntry.Reconnect> = cuts) =
            cache.project(listOf(row, tail.copy(finalText = "new")), lines).getValue(row.listKey)
        val first = cache.project(listOf(original, tail), cuts).getValue(original.listKey)
        assertEquals(setOf("one"), first.placedIds)
        assertSame(first, project(original, listOf(event(2))))
        val changed = original.copy(timestamp = "updated")
        val next = project(changed)
        assertNotSame(first, next)
        assertEquals("updated", next.parts.last().turn.timestamp)
        val moved = project(changed, listOf(event(4)))
        assertNotSame(next, moved)
        assertEquals(reconnectParts(changed, listOf(event(4))), moved)
        // An earlier display slice of the same owner must take precedence.
        val preceding = changed.copy(listKey = "preceding")
        val claimed = cache.project(listOf(preceding, changed), listOf(event(4)))
        assertEquals(setOf("one"), claimed.getValue(preceding.listKey).placedIds)
        assertTrue(claimed.getValue(changed.listKey).parts.isEmpty())
        assertEquals(moved, project(changed, listOf(event(4))))
        assertTrue(project(changed, listOf(event(99))).placedIds.isEmpty())
    }

    fun testStoppingReconnectKeepsAcceptedBodyPaintAndDoesNotReleaseTheUndisplayedSuffix() {
        val prefix = "Accepted body remains painted."
        val source = prefix + " Undisplayed suffix must stay hidden."
        var row by mutableStateOf(message(prefix).copy(status = RunStatus.RUNNING))
        val entry = event(prefix.length.toLong())
        var copied: String? = null
        var stopping by mutableStateOf(false)
        lateinit var control: ReplyPresentationControl
        val advances = AtomicInteger()
        mainThread { activity.setContent { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
            val timeline = withStoppedRuns(listOf(row), listOf(entry))
            val lines = timeline.filterIsInstance<ChatTimelineEntry.Reconnect>()
            val turns = ChatTurnMapper.map(listOf(row), reconnects = lines).map {
                (it as ChatTurnUi.Assistant).copy(stopRequested = stopping)
            }
            val turn = turns.single()
            control = remember { ReplyPresentationControl(turn.listKey, true) }
            SideEffect { if (turn.reasoningStopped) control.stopAtVisible() }
            ChatMessageList(turns, ChatScreenActions(onCopy = { copied = it },
                onVisibleTextAdvance = { advances.incrementAndGet() }), timeline = timeline,
                replyPlayback = ReplyPlayback(control, false))
        } } }
        ui.waitUntil(5_000) { ui.onAllNodesWithText(prefix).fetchSemanticsNodes().size == 1 }
        ui.onNodeWithText(prefix).assertIsDisplayed()
        fun assertPrefixPainted() {
            val image = captureScreenNode(ui.onNodeWithText(prefix), advanceAnimationClock = false)
            val pixels = image.toPixelMap()
            val background = pixels[0, 0]
            var ink = 0
            for (y in 0 until image.height) for (x in 0 until image.width) {
                val pixel = pixels[x, y]
                if (kotlin.math.abs(pixel.red - background.red) + kotlin.math.abs(pixel.green - background.green) +
                    kotlin.math.abs(pixel.blue - background.blue) > .1f) ink++
            }
            assertTrue("The accepted prefix must have native painted ink", ink >= prefix.length)
        }
        assertPrefixPainted()
        ui.mainClock.autoAdvance = false
        try {
            mainThread {
                control.stopAtVisible()
                stopping = true
            }
            repeat(24) { ui.mainClock.advanceTimeByFrame(); ui.waitForIdle() }
            ui.onNodeWithText(prefix).assertIsDisplayed()
            ui.onNodeWithTag("message-regenerate:${anchor.listKey}").assertDoesNotExist()
            ui.onNodeWithContentDescription("复制回答").assertDoesNotExist()
            ui.onAllNodesWithText("已停止").assertCountEquals(0)
            assertPrefixPainted()
            mainThread {
                stopping = false
                row = row.copy(blocks = listOf(MessageBlock.Text("body", source)), status = RunStatus.STOPPED)
            }
            repeat(24) { ui.mainClock.advanceTimeByFrame(); ui.waitForIdle() }
            ui.onNodeWithText(prefix).assertIsDisplayed()
            ui.onAllNodesWithText("Undisplayed suffix", substring = true).assertCountEquals(0)
            ui.onAllNodesWithTag("timeline:one").assertCountEquals(0)
            ui.onAllNodesWithText("已停止").assertCountEquals(1)
            assertPrefixPainted()
            ui.onNodeWithContentDescription("复制回答").performClick()
            assertEquals(anchor.listKey, copied)
            val stoppedAdvances = advances.get()
            repeat(24) { ui.mainClock.advanceTimeByFrame(); ui.waitForIdle() }
            ui.onNodeWithText(prefix).assertIsDisplayed()
            assertEquals(stoppedAdvances, advances.get())
            assertTrue(control.stopped)
            assertEquals("running", entry.status)
        } finally { ui.mainClock.autoAdvance = true }
    }

    fun testLeadingBodyAcrossReconnectRemainsAboveTheOnlyToolWorkflow() {
        val tool = MessageBlock.Tool(ToolInvocation(ToolCallId("next"), "search", "{}"), "done")
        val row = message("beforeafter").copy(blocks = listOf(MessageBlock.Text("intro", "beforeafter"),
            tool, MessageBlock.Text("answer", "answer")))
        val entry = event(6).copy(status = "succeeded")
        mainThread { activity.setContent { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
            ChatMessageList(ChatTurnMapper.map(listOf(row), reconnects = listOf(entry)), ChatScreenActions(), timeline = listOf(entry))
        } } }
        ui.waitUntil(5_000) { ui.onAllNodesWithText("after").fetchSemanticsNodes().size == 1 &&
            ui.onAllNodesWithText("answer").fetchSemanticsNodes().size == 1 }
        val before = ui.onNodeWithText("before").fetchSemanticsNode().boundsInRoot
        val divider = ui.onNodeWithTag("timeline:one").fetchSemanticsNode().boundsInRoot
        val after = ui.onNodeWithText("after").fetchSemanticsNode().boundsInRoot
        val work = ui.onNodeWithTag("work-process-surface", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertTrue(before.bottom <= divider.top)
        assertTrue(divider.bottom <= after.top)
        assertTrue(after.bottom <= work.top)
        ui.onAllNodesWithTag("work-process-surface", useUnmergedTree = true).assertCountEquals(1)
        ui.onAllNodesWithTag("timeline:one").assertCountEquals(1)
        ui.onAllNodesWithText("助手").assertCountEquals(1)
        ui.onAllNodesWithContentDescription("复制回答").assertCountEquals(1)
    }

    fun testAppendingAndSameIdStatusChangesKeepOneDividerBetweenPrefixAndSuffixWithOneAvatarAndOwnerActions() {
        var text by mutableStateOf("beforeafter")
        var entry by mutableStateOf(event(6))
        var copied: String? = null
        mainThread { activity.setContent { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
            ChatMessageList(ChatTurnMapper.map(listOf(message(text)), reconnects = listOf(entry)),
                ChatScreenActions(onCopy = { copied = it }), timeline = listOf(entry))
        } } }
        fun assertBetween(suffix: String) {
            ui.waitUntil(timeoutMillis = 5_000) {
                ui.onAllNodesWithText("before").fetchSemanticsNodes().size == 1 &&
                    ui.onAllNodesWithText(suffix).fetchSemanticsNodes().size == 1
            }
            val before = ui.onNodeWithText("before").fetchSemanticsNode().boundsInRoot
            val line = ui.onNodeWithTag("timeline:one").fetchSemanticsNode().boundsInRoot
            val after = ui.onNodeWithText(suffix).fetchSemanticsNode().boundsInRoot
            assertTrue(line.top >= before.bottom)
            assertTrue(line.bottom <= after.top)
            ui.onAllNodesWithTag("timeline:one").assertCountEquals(1)
            ui.onAllNodesWithText("助手").assertCountEquals(1)
            ui.onAllNodesWithContentDescription("复制回答").assertCountEquals(1)
        }
        assertBetween("after")
        for (state in listOf("stopped", "running", "succeeded")) {
            mainThread { entry = entry.copy(status = state) }
            assertBetween("after")
        }
        mainThread { text = "beforeafter appended" }
        assertBetween("after appended")
        ui.onNodeWithContentDescription("复制回答").performClick()
        assertEquals(anchor.listKey, copied)
    }

    fun testUnplacedOutOfRangeAndLegacyEventsAreStillRenderedOnce() {
        val lines = listOf(event(999), event(0, "legacy").copy(position = null))
        mainThread { activity.setContent { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
            ChatMessageList(ChatTurnMapper.map(listOf(message("short")), reconnects = lines),
                ChatScreenActions(), timeline = lines)
        } } }
        awaitUniqueTag("timeline:one")
        awaitUniqueTag("timeline:legacy")
        ui.onNodeWithTag("timeline:one").assertIsDisplayed()
        ui.onNodeWithTag("timeline:legacy").assertIsDisplayed()
    }

    fun testFinalAnswerAndEmptyTailAfterOldWorkflowNeverAddAnEmptyCard() {
        val tool = MessageBlock.Tool(ToolInvocation(ToolCallId("old"), "search", "{}"), "done")
        var row by mutableStateOf(message("unused").copy(blocks = listOf(tool, MessageBlock.Text("body", "beforeafter"))))
        val entry = event(7).copy(status = "succeeded")
        var copied: String? = null
        mainThread { activity.setContent { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
            ChatMessageList(ChatTurnMapper.map(listOf(row), reconnects = listOf(entry)),
                ChatScreenActions(onCopy = { copied = it }), timeline = listOf(entry))
        } } }
        ui.waitUntil(timeoutMillis = 5_000) {
            ui.onAllNodesWithText("before").fetchSemanticsNodes().size == 1 &&
                ui.onAllNodesWithText("after").fetchSemanticsNodes().size == 1
        }
        ui.onAllNodesWithTag("work-process-surface", useUnmergedTree = true).assertCountEquals(1)
        val work = ui.onNodeWithTag("work-process-surface", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val before = ui.onNodeWithText("before").fetchSemanticsNode().boundsInRoot
        val line = ui.onNodeWithTag("timeline:one").fetchSemanticsNode().boundsInRoot
        val after = ui.onNodeWithText("after").fetchSemanticsNode().boundsInRoot
        assertTrue(work.bottom <= before.top)
        assertTrue(before.bottom <= line.top)
        assertTrue(line.bottom <= after.top)
        mainThread { row = row.copy(blocks = listOf(tool, MessageBlock.Text("body", "before"))) }
        ui.waitForIdle()
        ui.onAllNodesWithTag("work-process-surface", useUnmergedTree = true).assertCountEquals(1)
        ui.onAllNodesWithTag("timeline:one").assertCountEquals(1)
        ui.onAllNodesWithText("助手").assertCountEquals(1)
        ui.onAllNodesWithContentDescription("复制回答").assertCountEquals(1)
        ui.onNodeWithContentDescription("复制回答").performClick()
        assertEquals(anchor.listKey, copied)
    }

    fun testLiveReconnectDoesNotReplayAcceptedReasoning() {
        val prefix = "Accepted thought before reconnect."
        val startedAt = System.nanoTime()
        val old = MessageContentUi.Reasoning(ReportedReasoning("old", prefix,
            elapsedMillis = 0L, activeSinceNanos = startedAt))
        val fresh = MessageContentUi.Reasoning(ReportedReasoning("fresh", "New thought after reconnect.",
            elapsedMillis = 0L, activeSinceNanos = startedAt))
        var entries by mutableStateOf(emptyList<ChatTimelineEntry.Reconnect>())
        var content by mutableStateOf<List<MessageContentUi>>(listOf(old))
        val advances = AtomicInteger()
        val collapsed = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "已折叠")
        mainThread { activity.setContent { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
            val turn = ChatTurnUi.Assistant("a", status = RunStatus.RUNNING, isStreaming = true, content = content,
                reconnectSource = ReconnectSourceUi(anchor, 0, content))
            val scope = remember { WorkflowVisualScope(baseline = false) }
            CompositionLocalProvider(LocalWorkflowVisualScope provides scope) {
                ReconnectedAssistantTurn(turn, reconnectParts(turn, entries), ChatScreenActions(),
                    onVisibleAdvance = { advances.incrementAndGet() })
            }
        } } }
        ui.onNodeWithTag("work-reasoning:old", useUnmergedTree = true).assertExists()
        mainThread { entries = listOf(event(prefix.length.toLong())) }
        ui.onNodeWithTag("timeline:one").assertIsDisplayed()
        ui.onNodeWithTag("work-process-header").assert(collapsed)
        ui.onNodeWithText(prefix).assertDoesNotExist()
        val before = advances.get()
        ui.onNodeWithTag("work-process-header").performClick()
        ui.onNodeWithContentDescription("展开模型已报告的思考 / 摘要").performClick()
        ui.waitUntil(5_000) { ui.onAllNodesWithText(prefix).fetchSemanticsNodes().size == 1 }
        ui.onNodeWithText(prefix).assertIsDisplayed()
        assertEquals("Manually reading accepted reasoning must be silent", before, advances.get())
        mainThread { entries = entries.map { it.copy(status = "succeeded") }; content = listOf(old, fresh) }
        ui.onNodeWithTag("reasoning-step-state:fresh", useUnmergedTree = true)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "正在思考"))
    }

    fun testThoughtContinuationUsesTwoIndependentWorkflowCardsAroundTheDivider() {
        val row = message("").copy(blocks = emptyList(), reportedReasoning = listOf(
            ReportedReasoning("thought", "oldnew", blockOffset = 0)))
        val entry = event(3).copy(status = "succeeded")
        mainThread { activity.setContent { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
            ChatMessageList(ChatTurnMapper.map(listOf(row), reconnects = listOf(entry)),
                ChatScreenActions(), timeline = listOf(entry))
        } } }
        ui.waitUntil(timeoutMillis = 5_000) {
            ui.onAllNodesWithTag("work-process-surface", useUnmergedTree = true).fetchSemanticsNodes().size == 2
        }
        val cards = ui.onAllNodesWithTag("work-process-surface", useUnmergedTree = true)
            .fetchSemanticsNodes().sortedBy { it.boundsInRoot.top }
        val line = ui.onNodeWithTag("timeline:one").fetchSemanticsNode().boundsInRoot
        assertTrue(cards.first().boundsInRoot.bottom <= line.top)
        assertTrue(line.bottom <= cards.last().boundsInRoot.top)
        ui.onAllNodesWithTag("timeline:one").assertCountEquals(1)
        ui.onAllNodesWithText("助手").assertCountEquals(1)
    }

}
