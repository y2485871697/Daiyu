package app.daiyu.android.ui.screens.chat.conversation

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import kotlinx.coroutines.runBlocking
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.sp
import app.daiyu.android.WiredActivityTestCase
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.domain.ReportedReasoning
import app.daiyu.android.domain.RunStatus
import app.daiyu.android.ui.app.AgentAppTheme

/** Production AssistantTurn rendering, offline component host only. */
class ReportedReasoningCardTest : WiredActivityTestCase() {
    override val requiresWindowDraw get() = name == "testFinishedReaderFormatsSummaryAndSkipsStandaloneKeepalive" ||
        name == "testThoughtReaderEdgeDuringAppendAndScroll" ||
        name == "testPreviewFadesOnlyThreeLinesInLiveAndFinishedCards" ||
        name == "testRealElapsedTimerUsesOneDecimalFreezesAndSurvivesRemount" ||
        name == "testThreeLineReaderTracksLiveAppendAndStaysOnFinishedThought" || name == "testLiveSummaryTenthsAutoCollapseAndBodyTap"

    private fun capture(name: String) {
        val directory = java.io.File(activity.getExternalFilesDir(null), "visual-diagnostics/reasoning").apply { mkdirs() }
        val screen = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            java.io.File(directory, "$name.png").outputStream().use {
                check(screen.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally { screen.recycle() }
    }

    private fun prepareSummaries(vararg sources: String) {
        runBlocking {
            projectMarkdown(sources.toList())
            projectMarkdown(sources.toList(), parser = streamingMarkdownParser)
        }
    }

    private fun awaitAnswer(text: String) {
        ui.waitUntil(5_000) {
            ui.onAllNodesWithText(text).fetchSemanticsNodes().size == 1
        }
    }

    fun testReasoningDisclosureDoesNotConsumeAnswerOrToolAndKeepsExpandedStateOnUpdate() {
        prepareSummaries("reported summary", "final reported summary")
        fun history(summary: String): ChatTurnUi.Assistant {
            val reasoning = ReportedReasoning("r", summary)
            return ChatTurnUi.Assistant("assistant", finalText = "answer remains", status = RunStatus.COMPLETED,
                reportedReasoning = listOf(reasoning),
                workProcess = WorkProcessUi(listOf(WorkSegmentUi(reasoning = reasoning, steps = listOf(
                    WorkStepUi("tool", "fixture tool", "tool result", WorkStepState.OK)))), "已完成"),
                listKey = "stable-history-segment")
        }
        var turn by mutableStateOf(history("reported summary"))
        mainThread { activity.setContent {
            AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) { AssistantTurn(turn, ChatScreenActions()) }
        } }
        awaitAnswer("answer remains")
        ui.onNodeWithText("answer remains").assertIsDisplayed()
        ui.onNodeWithTag("work-process-header").assertIsDisplayed()
        ui.onNodeWithText("reported summary").assertDoesNotExist()
        ui.onNodeWithTag("work-process-header").performClick()
        ui.onNodeWithContentDescription("展开模型已报告的思考 / 摘要").performClick()
        val summary = ui.onNodeWithText("reported summary").assertIsDisplayed()
        val layouts = mutableListOf<TextLayoutResult>()
        summary.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
        assertEquals(16.sp, layouts.single().layoutInput.style.fontSize)
        assertEquals(26.sp, layouts.single().layoutInput.style.lineHeight)
        ui.onNodeWithText("answer remains").assertIsDisplayed()
        ui.onNodeWithText("fixture tool").assertIsDisplayed()
        ui.onNodeWithContentDescription("收起模型已报告的思考 / 摘要").performClick()
        ui.onNodeWithText("reported summary").assertDoesNotExist()
        ui.onNodeWithText("answer remains").assertIsDisplayed()
        ui.onNodeWithText("fixture tool").assertIsDisplayed()
        ui.onNodeWithContentDescription("展开模型已报告的思考 / 摘要").performClick()
        mainThread { turn = history("final reported summary") }
        ui.waitForIdle()
        ui.onNodeWithText("final reported summary").assertIsDisplayed()
        ui.onNodeWithText("answer remains").assertIsDisplayed()
        ui.onNodeWithText("fixture tool").assertIsDisplayed()
    }

    fun testNoReasoningIsInventedForOrdinaryAnswer() {
        mainThread { activity.setContent {
            AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                AssistantTurn(ChatTurnUi.Assistant("ordinary", finalText = "ordinary answer"), ChatScreenActions())
            }
        } }
        awaitAnswer("ordinary answer")
        ui.onNodeWithText("ordinary answer").assertIsDisplayed()
        ui.onNodeWithContentDescription("展开模型已报告的思考 / 摘要").assertDoesNotExist()
    }
    fun testCompletedPlaceholdersDoNotCreateCardOrConsumeAnswerAndTool() {
        var reasoning by mutableStateOf(listOf(ReportedReasoning("r", "...")))
        mainThread { activity.setContent {
            AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                AssistantTurn(ChatTurnUi.Assistant("placeholder", finalText = "answer remains", status = RunStatus.COMPLETED,
                    reportedReasoning = reasoning,
                    workProcess = WorkProcessUi(listOf(WorkSegmentUi(steps = listOf(
                        WorkStepUi("tool", "fixture tool", "tool result", WorkStepState.OK)))), "已完成")), ChatScreenActions())
            }
        } }
        awaitAnswer("answer remains")
        ui.onNodeWithTag("reported-reasoning:placeholder").assertDoesNotExist()
        ui.onNodeWithText("...").assertDoesNotExist()
        listOf("...", " \n\t", "…", "……", "").forEach { text ->
            mainThread { reasoning = listOf(ReportedReasoning("r", text, 1_000L, 0L)) }
            ui.waitForIdle()
            ui.onAllNodesWithTag("reported-reasoning:placeholder").assertCountEquals(0)
            ui.onNodeWithText("已思考").assertDoesNotExist()
            ui.onNodeWithContentDescription("展开模型已报告的思考 / 摘要").assertDoesNotExist()
            ui.onNodeWithText("answer remains").assertIsDisplayed()
            ui.onNodeWithTag("work-process-header").assertIsDisplayed()
        }
    }

    fun testLivePlaceholderHasOnlyStatusAndLateSummaryBecomesExpandable() {
        prepareSummaries("real summary…")
        ui.mainClock.autoAdvance = false
        var reported by mutableStateOf(listOf(ReportedReasoning("r", "...", 1_200L, 0L)))
        var live by mutableStateOf(true)
        try {
            mainThread { activity.setContent {
                AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                    ReportedReasoningCard("pending", reported, live, nanoTime = { 0L })
                }
            } }
            ui.mainClock.advanceTimeBy(32)
            ui.onNodeWithText("正在思考…").assertExists()
            ui.onNodeWithText("...").assertDoesNotExist()
            ui.onNodeWithText("1.2s").assertExists()
            ui.onNodeWithContentDescription("收起模型已报告的思考 / 摘要").assertDoesNotExist()
            ui.onNodeWithContentDescription("展开模型已报告的思考 / 摘要").assertDoesNotExist()
            mainThread { reported = listOf(ReportedReasoning("r", "real summary…", 1_200L, 0L)) }
            ui.mainClock.advanceTimeBy(300)
            ui.onNodeWithText("real summary…").assertIsDisplayed()
            ui.onNodeWithContentDescription("收起模型已报告的思考 / 摘要").performClick()
            ui.mainClock.advanceTimeBy(300)
            mainThread { reported = listOf(ReportedReasoning("r", "real summary…", 1_500L)); live = false }
            ui.mainClock.advanceTimeBy(32)
            ui.onNodeWithText("已思考").assertExists()
            ui.onNodeWithText("1.5s").assertExists()
            ui.onNodeWithText("real summary…").assertDoesNotExist()
            mainThread { reported = listOf(ReportedReasoning("r", "...", 1_500L)) }
            ui.mainClock.advanceTimeBy(32)
            ui.onNodeWithTag("reported-reasoning:pending").assertDoesNotExist()
        } finally {
            ui.mainClock.autoAdvance = true
        }
    }

    fun testBackgroundCompletionRestoresCollapsedDetailWithoutReplayingExit() {
        val text = "background summary"
        prepareSummaries(text)
        val active = ReportedReasoning("r", text, 1_000L, 0L)
        val ended = active.copy(activeSinceNanos = null)
        val scope = WorkflowVisualScope(baseline = false)
        var reported by mutableStateOf(listOf(active))
        var detached by mutableStateOf(false)
        ui.mainClock.autoAdvance = false
        try {
            mainThread { activity.setContent {
                AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                    CompositionLocalProvider(LocalWorkflowVisualScope provides scope,
                        LocalReplyCursorDetached provides detached) {
                        ReportedReasoningCard("background", reported, generationComplete = false)
                    }
                }
            } }
            ui.mainClock.advanceTimeBy(64)
            val detail = ui.onNodeWithTag("reported-reasoning-content:background", useUnmergedTree = true)
            detail.assertExists()
            mainThread { detached = true }
            ui.mainClock.advanceTimeByFrame()
            mainThread {
                scope.handoff("background", reported).completeInBackground(ended, null, 0L)
                reported = listOf(ended)
                detached = false
            }
            // Resume before a normal disclosure animation could finish its exit.
            ui.mainClock.advanceTimeBy(32)
            detail.assertDoesNotExist()
            ui.onNodeWithContentDescription("展开模型已报告的思考 / 摘要").performClick()
            ui.mainClock.advanceTimeBy(300)
            detail.assertIsDisplayed()
        } finally { ui.mainClock.autoAdvance = true }
    }

    fun testMixedReasoningHidesPlaceholdersAndKeepsTotalElapsed() {
        prepareSummaries("checked…")
        mainThread { activity.setContent {
            AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                ReportedReasoningCard("mixed", listOf(
                    ReportedReasoning("first", "...", 400L),
                    ReportedReasoning("second", "checked…", 800L),
                    ReportedReasoning("third", " ", 300L)))
            }
        } }
        ui.waitUntil(5_000) { ui.onAllNodesWithText("已思考").fetchSemanticsNodes().size == 1 }
        ui.onNodeWithText("1.5s").assertExists()
        ui.onNodeWithContentDescription("展开模型已报告的思考 / 摘要").performClick()
        ui.onNodeWithText("checked…").assertIsDisplayed()
        ui.onNodeWithText("...").assertDoesNotExist()
    }

    fun testRealElapsedTimerUsesOneDecimalFreezesAndSurvivesRemount() {
        prepareSummaries("live summary", "final summary")
        ui.mainClock.autoAdvance = false
        var now = 0L
        val clock = { now }
        var reported by mutableStateOf(listOf(ReportedReasoning("r", "live summary", 0L, 0L)))
        var live by mutableStateOf(true)
        var mounted by mutableStateOf(true)
        try {
            mainThread { activity.setContent {
                AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                    if (mounted) ReportedReasoningCard("timer", reported, live, nanoTime = clock)
                }
            } }
            ui.mainClock.advanceTimeBy(32)
            ui.onNodeWithText("正在思考…").assertExists()
            ui.onNodeWithText("live summary").assertExists()
            ui.onNodeWithText("0.0s").assertExists()
            mainThread { now = 1_200_000_000L }
            ui.mainClock.advanceTimeBy(200)
            ui.onNodeWithText("1.2s").assertExists()
            ui.onNodeWithContentDescription("收起模型已报告的思考 / 摘要").performClick()
            ui.mainClock.advanceTimeBy(300)
            ui.onNodeWithText("live summary").assertDoesNotExist()
            mainThread { mounted = false; now = 2_000_000_000L }
            ui.mainClock.advanceTimeBy(32)
            mainThread { mounted = true }
            ui.mainClock.advanceTimeBy(200)
            ui.onNodeWithText("2.0s").assertExists()
            mainThread {
                reported = listOf(ReportedReasoning("r", "final summary", 2_300L))
                live = false
                now = 9_000_000_000L
            }
            ui.mainClock.advanceTimeBy(32)
            ui.onNodeWithText("2.3s").assertExists()
            // The timer freezes with the model's terminal receipt; the label still waits for native ink.
            val settled = ui.onAllNodesWithText("已思考")
            val deadline = ui.mainClock.currentTime + 1_500
            // advanceTimeUntil invokes its predicate on the UI thread, which must be free to draw.
            awaitNativeWindowDraw(activity.window.decorView)
            while (settled.fetchSemanticsNodes().size != 1 && ui.mainClock.currentTime < deadline) {
                ui.mainClock.advanceTimeByFrame()
                awaitNativeWindowDraw(activity.window.decorView)
            }
            ui.onNodeWithText("已思考").assertExists()
            ui.onNodeWithText("正在思考…").assertDoesNotExist()
            mainThread { now = 12_000_000_000L }
            ui.mainClock.advanceTimeBy(1_000)
            ui.onNodeWithText("2.3s").assertExists()
            ui.onNodeWithText("模型已报告").assertDoesNotExist()
            ui.onNodeWithText("仅包含供应商实际公开返回的内容；不代表隐藏内部推理。流中断时可能不完整。").assertDoesNotExist()
        } finally { ui.mainClock.autoAdvance = true }
    }

    fun testUnknownHistoricalTimeIsNotInventedAndCompletionResetsManualExpansion() {
        prepareSummaries("summary")
        ui.mainClock.autoAdvance = false
        var reported by mutableStateOf(listOf(ReportedReasoning("r", "summary", 1_000L, 0L)))
        var live by mutableStateOf(true)
        mainThread { activity.setContent {
            AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                ReportedReasoningCard("manual", reported, live, nanoTime = { 0L })
            }
        } }
        ui.mainClock.advanceTimeBy(32)
        ui.onNodeWithText("1.0s").assertExists()
        // Explicitly collapse, then expand: this is user intent, not the live default.
        ui.onNodeWithContentDescription("收起模型已报告的思考 / 摘要").performClick()
        ui.mainClock.advanceTimeBy(32)
        ui.onNodeWithContentDescription("展开模型已报告的思考 / 摘要").performClick()
        ui.mainClock.advanceTimeBy(32)
        mainThread { reported = listOf(ReportedReasoning("r", "summary")); live = false }
        ui.mainClock.autoAdvance = true
        ui.waitForIdle()
        ui.onNodeWithText("summary").assertDoesNotExist()
        ui.onNodeWithTag("reported-reasoning-duration:manual").assertDoesNotExist()
        ui.onNodeWithContentDescription("展开模型已报告的思考 / 摘要").performClick()
        ui.onNodeWithText("summary").assertIsDisplayed()
    }


    fun testDisclosureAnimatesBothDirectionsAndKeepsBodyUntilExitFinishes() {
        prepareSummaries("first line\nsecond line\nthird line")
        ui.mainClock.autoAdvance = false
        try {
            mainThread { activity.setContent {
                AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                    Column(Modifier.width(300.dp)) {
                        ReportedReasoningCard("motion", listOf(ReportedReasoning("r", "first line\nsecond line\nthird line")))
                        Text("answer below reasoning")
                    }
                }
            } }
            ui.mainClock.advanceTimeBy(32)
            val card = ui.onNodeWithTag("reported-reasoning:motion")
            val answer = ui.onNodeWithText("answer below reasoning")
            val collapsedHeight = card.getUnclippedBoundsInRoot().height
            val collapsedAnswerTop = answer.getUnclippedBoundsInRoot().top

            ui.onNodeWithContentDescription("展开模型已报告的思考 / 摘要").performClick()
            ui.mainClock.advanceTimeBy(80)
            val openingHeight = card.getUnclippedBoundsInRoot().height
            val openingAnswerTop = answer.getUnclippedBoundsInRoot().top
            ui.mainClock.advanceTimeBy(300)
            val expandedHeight = card.getUnclippedBoundsInRoot().height
            val expandedAnswerTop = answer.getUnclippedBoundsInRoot().top
            assertTrue(openingHeight > collapsedHeight + 1.dp)
            assertTrue(openingHeight < expandedHeight - 1.dp)
            assertTrue(openingAnswerTop > collapsedAnswerTop + 1.dp)
            assertTrue(openingAnswerTop < expandedAnswerTop - 1.dp)
            ui.onNodeWithText("first line\nsecond line\nthird line").assertIsDisplayed()

            ui.onNodeWithContentDescription("收起模型已报告的思考 / 摘要").performClick()
            ui.mainClock.advanceTimeBy(80)
            val closingHeight = card.getUnclippedBoundsInRoot().height
            val closingAnswerTop = answer.getUnclippedBoundsInRoot().top
            assertTrue(closingHeight > collapsedHeight + 1.dp)
            assertTrue(closingHeight < expandedHeight - 1.dp)
            assertTrue(closingAnswerTop > collapsedAnswerTop + 1.dp)
            assertTrue(closingAnswerTop < expandedAnswerTop - 1.dp)
            ui.onNodeWithText("first line\nsecond line\nthird line").assertExists()
            ui.mainClock.advanceTimeBy(300)
            assertTrue(kotlin.math.abs(card.getUnclippedBoundsInRoot().height.value - collapsedHeight.value) <= 1f)
            assertTrue(kotlin.math.abs(answer.getUnclippedBoundsInRoot().top.value - collapsedAnswerTop.value) <= 1f)
            ui.onNodeWithText("first line\nsecond line\nthird line").assertDoesNotExist()
            answer.assertIsDisplayed()
        } finally {
            ui.mainClock.autoAdvance = true
        }
    }

    fun testDisclosureReversesFromCurrentFrameAndKeepsLatestSummary() {
        prepareSummaries("first line\nsecond line\nthird line", "updated line\nsecond line\nthird line")
        ui.mainClock.autoAdvance = false
        var reported by mutableStateOf(listOf(ReportedReasoning("r", "first line\nsecond line\nthird line")))
        try {
            mainThread { activity.setContent {
                AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                    Column(Modifier.width(300.dp)) {
                        ReportedReasoningCard("reverse", reported)
                    }
                }
            } }
            ui.mainClock.advanceTimeBy(32)
            val card = ui.onNodeWithTag("reported-reasoning:reverse")
            val collapsedHeight = card.getUnclippedBoundsInRoot().height
            ui.onNodeWithContentDescription("展开模型已报告的思考 / 摘要").performClick()
            ui.mainClock.advanceTimeBy(80)
            val openingHeight = card.getUnclippedBoundsInRoot().height
            assertTrue(openingHeight > collapsedHeight + 1.dp)
            ui.onNodeWithContentDescription("收起模型已报告的思考 / 摘要").performClick()
            val closingFrames = mutableListOf(openingHeight)
            var reversedHeight = openingHeight
            var reversed = false
            repeat(12) {
                if (!reversed) {
                    ui.mainClock.advanceTimeByFrame()
                    val current = card.getUnclippedBoundsInRoot().height
                    closingFrames += current
                    reversed = current < reversedHeight - 1.dp && current > collapsedHeight + 1.dp
                    reversedHeight = current
                }
            }
            assertTrue("Closing must reverse before reaching the collapsed endpoint: $closingFrames", reversed)
            ui.onNodeWithContentDescription("展开模型已报告的思考 / 摘要").performClick()
            mainThread { reported = listOf(ReportedReasoning("r", "updated line\nsecond line\nthird line")) }
            val reopeningFrames = mutableListOf(reversedHeight)
            var reopeningHeight = reversedHeight
            var reopened = false
            repeat(12) {
                if (!reopened) {
                    ui.mainClock.advanceTimeByFrame()
                    val current = card.getUnclippedBoundsInRoot().height
                    reopeningFrames += current
                    reopened = current > reopeningHeight + 1.dp
                    reopeningHeight = current
                }
            }
            assertTrue("Opening must reverse continuously from its current frame: $reopeningFrames", reopened)
            ui.mainClock.advanceTimeBy(300)
            ui.onNodeWithText("updated line\nsecond line\nthird line").assertIsDisplayed()
            ui.onNodeWithText("first line\nsecond line\nthird line").assertDoesNotExist()
            val expandedHeight = card.getUnclippedBoundsInRoot().height
            assertTrue(expandedHeight > openingHeight + 1.dp)
            assertTrue(expandedHeight > reopeningHeight + 1.dp)
            ui.onNodeWithContentDescription("收起模型已报告的思考 / 摘要").performClick()
            ui.mainClock.advanceTimeBy(300)
            ui.onNodeWithText("updated line\nsecond line\nthird line").assertDoesNotExist()
            assertTrue(kotlin.math.abs(card.getUnclippedBoundsInRoot().height.value - collapsedHeight.value) <= 1f)
        } finally {
            ui.mainClock.autoAdvance = true
        }
    }


    fun testNewReplyIdentityAndFirstWorkflowEnterOnceWithoutChangingLayout() {
        prepareSummaries("text before workflow")
        val work = WorkProcessUi(listOf(WorkSegmentUi(steps = listOf(
            WorkStepUi("entrance-tool", "fixture tool", "done", WorkStepState.OK)))), "进行中", running = true)
        var turn by mutableStateOf(ChatTurnUi.Assistant("entrance", status = RunStatus.RUNNING, isStreaming = true))
        var mounted by mutableStateOf(true)
        var scope by mutableStateOf(WorkflowVisualScope(baseline = false))
        val identity = ui.onNodeWithTag("reply-identity:entrance", useUnmergedTree = true)
        val workflow = ui.onNodeWithTag("work-process-surface", useUnmergedTree = true)
        fun SemanticsNodeInteraction.progress(): Float? =
            fetchSemanticsNode().config.getOrNull(ReplyEntranceProgress)?.invoke()

        ui.mainClock.autoAdvance = false
        try {
            mainThread { activity.setContent {
                AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                    CompositionLocalProvider(LocalWorkflowVisualScope provides scope) {
                        if (mounted) AssistantTurn(turn, ChatScreenActions())
                    }
                }
            } }
            ui.mainClock.advanceTimeBy(32)
            identity.assertDoesNotExist()
            workflow.assertDoesNotExist()
            mainThread { turn = turn.copy(workProcess = work) }
            ui.mainClock.advanceTimeBy(32)
            val firstIdentity = checkNotNull(identity.progress())
            val firstWorkflow = checkNotNull(workflow.progress())
            assertTrue(firstIdentity < 1f && firstWorkflow < 1f)
            val identityBounds = identity.getUnclippedBoundsInRoot()
            val header = ui.onNodeWithTag("work-process-header", useUnmergedTree = true)
            val headerBounds = header.getUnclippedBoundsInRoot()
            ui.mainClock.advanceTimeBy(80)
            assertTrue(checkNotNull(identity.progress()) > firstIdentity)
            assertTrue(checkNotNull(workflow.progress()) > firstWorkflow)
            assertEquals(identityBounds, identity.getUnclippedBoundsInRoot())
            assertEquals(headerBounds, header.getUnclippedBoundsInRoot())
            ui.mainClock.advanceTimeBy(240)
            assertEquals(1f, checkNotNull(identity.progress()), 0f)
            assertEquals(1f, checkNotNull(workflow.progress()), 0f)

            mainThread { mounted = false }
            ui.mainClock.advanceTimeBy(32)
            identity.assertDoesNotExist()
            mainThread { mounted = true }
            ui.mainClock.advanceTimeBy(32)
            assertNull(identity.progress())
            assertNull(workflow.progress())

            mainThread {
                scope = WorkflowVisualScope(baseline = false).also { it.releaseLeading("entrance") }
                turn = turn.copy(leadingContent = listOf(MessageContentUi.Text("lead", "text before workflow")))
            }
            ui.mainClock.advanceTimeBy(32)
            assertTrue(checkNotNull(identity.progress()) < 1f)
            assertNull(workflow.progress())

            mainThread { scope = WorkflowVisualScope(baseline = true) }
            ui.mainClock.advanceTimeBy(32)
            assertNull(identity.progress())
            assertNull(workflow.progress())
        } finally {
            ui.mainClock.autoAdvance = true
        }
    }

    fun testReplyIdentityAndReasoningWaitForRealContentWithoutAnExtraPlaceholder() {
        prepareSummaries("actual summary")
        ui.mainClock.autoAdvance = false
        var turn by mutableStateOf(ChatTurnUi.Assistant("progress", status = RunStatus.RUNNING, isStreaming = true))
        try {
            mainThread { activity.setContent {
                AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                    AssistantTurn(turn, ChatScreenActions())
                }
            } }
            ui.mainClock.advanceTimeBy(32)
            ui.onNodeWithTag("reply-identity:progress").assertDoesNotExist()
            ui.onAllNodesWithText("正在思考…").assertCountEquals(0)
            for (placeholder in listOf("", "  ", "...", "…")) {
                mainThread { turn = turn.copy(reportedReasoning = listOf(ReportedReasoning("r", placeholder, 0L, 0L))) }
                ui.mainClock.advanceTimeBy(32)
                ui.onNodeWithTag("reply-identity:progress").assertDoesNotExist()
                ui.onNodeWithTag("reported-reasoning:progress").assertDoesNotExist()
            }
            mainThread { turn = turn.copy(reportedReasoning = listOf(ReportedReasoning("r", "actual summary", 0L, 0L))) }
            ui.mainClock.advanceTimeBy(300)
            ui.onNodeWithTag("reply-identity:progress").assertIsDisplayed()
            ui.onAllNodesWithText("正在思考…").assertCountEquals(1)
            ui.onNodeWithText("actual summary").assertIsDisplayed()
            mainThread { turn = turn.copy(reportedReasoning = listOf(ReportedReasoning("r", "actual summary", 1_200L))) }
            ui.mainClock.advanceTimeBy(300)
            ui.onNodeWithTag("reply-identity:progress").assertIsDisplayed()
            ui.onNodeWithText("已思考").assertIsDisplayed()
            ui.onAllNodesWithText("正在思考…").assertCountEquals(0)
        } finally {
            ui.mainClock.autoAdvance = true
        }
    }

    fun testTextAndErrorAppearWithIdentityOnlyAfterWaiting() {
        var turn by mutableStateOf(ChatTurnUi.Assistant("text-progress", status = RunStatus.RUNNING, isStreaming = true))
        mainThread { activity.setContent {
            AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                AssistantTurn(turn, ChatScreenActions())
            }
        } }
        ui.onNodeWithTag("reply-identity:text-progress").assertDoesNotExist()
        mainThread { turn = turn.copy(finalText = "real answer") }
        awaitAnswer("real answer")
        ui.onNodeWithTag("reply-identity:text-progress").assertIsDisplayed()
        ui.onNodeWithText("real answer").assertIsDisplayed()
        ui.onAllNodesWithText("正在思考…").assertCountEquals(0)
        mainThread { turn = ChatTurnUi.Assistant("text-progress", status = RunStatus.RUNNING, isStreaming = true) }
        ui.onNodeWithTag("reply-identity:text-progress").assertDoesNotExist()
        mainThread { turn = turn.copy(status = RunStatus.FAILED, error = "connection failed", isStreaming = false) }
        ui.onNodeWithTag("reply-identity:text-progress").assertIsDisplayed()
        ui.onNodeWithText("connection failed").assertDoesNotExist()
        ui.onNodeWithText("请求失败").assertIsDisplayed().performClick()
        ui.onNodeWithText("错误详情").assertIsDisplayed()
        ui.onNodeWithText("connection failed").assertIsDisplayed()
        ui.onNodeWithTag("timeline-close").performClick()
        ui.onNodeWithText("connection failed").assertDoesNotExist()
        ui.onNodeWithTag("reply-identity:text-progress").assertIsDisplayed()
    }

    fun testPlaceholderIsReadableProgressInsteadOfADisabledButton() {
        prepareSummaries("real summary")
        ui.mainClock.autoAdvance = false
        var reported by mutableStateOf(listOf(ReportedReasoning("r", "...", 1_200L, 0L)))
        try {
            mainThread { activity.setContent {
                AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                    ReportedReasoningCard("semantics", reported, allowLiveTiming = true, nanoTime = { 0L })
                }
            } }
            ui.mainClock.advanceTimeBy(32)
            val header = ui.onNodeWithTag("reported-reasoning-header:semantics", useUnmergedTree = true)
            val pending = header.fetchSemanticsNode().config
            assertFalse(pending.contains(SemanticsActions.OnClick))
            assertFalse(pending.contains(SemanticsProperties.Role))
            assertFalse(pending.contains(SemanticsProperties.Disabled))
            ui.onNodeWithText("正在思考…", useUnmergedTree = true).assertExists()
            ui.onNodeWithText("1.2s", useUnmergedTree = true).assertExists()
            mainThread { reported = listOf(ReportedReasoning("r", "real summary", 1_200L, 0L)) }
            ui.mainClock.advanceTimeBy(300)
            header.assertHasClickAction().assertIsEnabled()
            header.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "已展开"))
            header.performClick()
            ui.mainClock.advanceTimeBy(300)
            header.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "已折叠"))
            ui.onNodeWithText("real summary").assertDoesNotExist()
        } finally {
            ui.mainClock.autoAdvance = true
        }
    }

    fun testFinishedReaderFormatsSummaryAndSkipsStandaloneKeepalive() {
        val status = "仍在推理中，请稍候…"
        val title = "Inspecting legacy diagnostics"
        val raw = "**$title** `**literal**`"
        prepareSummaries(raw)
        val empty = ReportedReasoning("wait", status, 485L)
        mainThread { activity.setContent {
            AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                Column {
                    ReasoningStepRow("standalone", empty)
                    ReportedReasoningCard("reader-rich", listOf(empty, ReportedReasoning("real", raw, 457L)))
                    Text("后续工具已完成")
                }
            }
        } }
        ui.onNodeWithTag("work-reasoning:wait", useUnmergedTree = true).assertDoesNotExist()
        ui.onNodeWithContentDescription("展开模型已报告的思考 / 摘要").performClick()
        val preview = ui.onNodeWithTag("reported-reasoning-content:reader-rich", useUnmergedTree = true)
        preview.assertIsDisplayed()
        ui.onNodeWithText(status, useUnmergedTree = true).assertDoesNotExist()
        ui.onNodeWithText("后续工具已完成").assertIsDisplayed()
        ui.waitForIdle()
        capture("finished-card")
        preview.performClick()
        val body = ui.onNodeWithTag("tool-output-text", useUnmergedTree = true)
        ui.onNodeWithTag("tool-output-meta", useUnmergedTree = true).assertTextEquals("已思考")
        body.assertIsDisplayed().assertTextEquals("$title **literal**")
        val text = body.fetchSemanticsNode().config[SemanticsProperties.Text].single()
        assertTrue(text.spanStyles.any { it.start == 0 && it.end == title.length &&
            it.item.fontWeight == androidx.compose.ui.text.font.FontWeight.Bold })
        ui.waitForIdle()
        capture("finished-reader")
    }

    fun testPreviewFadesOnlyThreeLinesInLiveAndFinishedCards() {
        // No explicit line breaks: exercise actual soft wraps and the translated tail.
        val short = "核对订单实际支付金额，合并重复记录，再计算小计。"
        val three = "接下来将深入查看仓库与本地代码库，定位可复用模块并排除重复功能，准备实际执行融合。"
        val long = short + three + short
        prepareSummaries(short, three, long)
        mainThread { activity.setContent {
            AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                Column(Modifier.width(256.dp)) {
                    ReportedReasoningCard("live", listOf(ReportedReasoning("a", long, 0L, 0L)), embedded = true)
                    ReportedReasoningCard("done", listOf(ReportedReasoning("b", three, 2100L)), embedded = true)
                    ReportedReasoningCard("short", listOf(ReportedReasoning("c", short, 900L)), embedded = true)
                }
            }
        } }
        fun preview(id: String) = ui.onNodeWithTag("reported-reasoning-content:$id", useUnmergedTree = true)
        for (id in listOf("done", "short")) {
            ui.onNodeWithTag("reported-reasoning-header:$id", useUnmergedTree = true).performClick()
            preview(id).assertIsDisplayed()
        }
        ui.waitForIdle()
        capture("preview-fade")
        fun contrasts(id: String, lines: Int): List<Int> {
            val bitmap = preview(id).captureToImage().asAndroidBitmap()
            // Sample the middle of each text band, excluding the 8/10 dp outer padding.
            val scale = bitmap.height.toFloat() / (18 + lines * 26)
            return List(lines) { line ->
                val center = ((8 + 26 * line + 13) * scale).toInt()
                val half = (5 * scale).toInt()
                var low = 255
                var high = 0
                for (y in center - half..center + half) for (x in 0 until bitmap.width) {
                    val red = android.graphics.Color.red(bitmap.getPixel(x, y))
                    low = minOf(low, red)
                    high = maxOf(high, red)
                }
                high - low
            }
        }
        for (id in listOf("live", "done")) {
            val c = contrasts(id, 3)
            assertTrue("$id contrast: $c", c[0] > 25 && c[0] + 20 < c[1] && c[1] + 6 < c[2])
        }
        val c = contrasts("short", 2)
        assertTrue("short contrast: $c", c.min() > 100 && kotlin.math.abs(c[0] - c[1]) < 12)
    }

    fun testThoughtReaderEdgeDuringAppendAndScroll() {
        fun live(text: String) = ThoughtPage(listOf(ThoughtPart(text, markdown = false)), "正在思考…")
        val first = "Retrieving image for verification"
        val source = mutableStateOf(live(first))
        val reader = ReasoningReader().also { it.page = source }
        mainThread { activity.setContent {
            AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) { reader.Window() }
        } }
        val box = ui.onNodeWithTag("tool-output-content", useUnmergedTree = true)
        val text = ui.onNodeWithTag("tool-output-text", useUnmergedTree = true)
        val dp = activity.resources.displayMetrics.density
        val dir = java.io.File(activity.getExternalFilesDir(null), "visual-diagnostics/reasoning").apply { mkdirs() }
        val samples = mutableListOf<String>()
        fun sample(label: String) {
            val image = captureScreenNode(box).asAndroidBitmap()
            try {
                val gap = (9 * dp).toInt()
                var top = 0
                var bottom = 0
                var inside = 0
                for (y in 0 until image.height) for (x in gap until image.width - gap) {
                    if (android.graphics.Color.red(image.getPixel(x, y)) < 165) {
                        if (y < gap) top++ else if (y >= image.height - gap) bottom++ else inside++
                    }
                }
                assertTrue("no glyphs in $label", inside > 25)
                samples.add("$label ${image.width}x${image.height} top=$top bottom=$bottom inside=$inside")
                java.io.File(dir, "edge-$label.png").outputStream().use {
                    check(image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
                }
                assertEquals("$label: ink in top margin", 0, top)
                assertEquals("$label: ink in bottom margin", 0, bottom)
            } finally { image.recycle() }
        }
        text.assertTextEquals(first)
        sample("short")
        val long = first + (1..60).joinToString("") { "\n核对显示区域与文字底部位置，第${it}行。" }
        mainThread { source.value = live(long) }
        text.assertTextEquals(long)
        sample("tail")
        val scroller = ui.onNode(hasScrollAction() and (hasTestTag("tool-output-content") or
            hasAnyAncestor(hasTestTag("tool-output-content"))), useUnmergedTree = true)
        fun position() = scroller.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value()
        val tail = position()
        assertTrue("expected scrollable content at tail, got $tail", tail > 30f * dp)
        val touchHeight = box.fetchSemanticsNode().boundsInRoot.height
        box.performTouchInput { swipeDown(startY = touchHeight * .3f, endY = touchHeight * .65f, durationMillis = 480) }
        ui.waitForIdle()
        val held = position()
        assertTrue("reader did not move", held < tail - dp)
        sample("reading")
        val next = long + "\n新增内容不应抢回阅读位置。"
        mainThread { source.value = live(next) }
        text.assertTextEquals(next)
        sample("append")
        assertTrue("lost reader position", kotlin.math.abs(position() - held) <= 1f)
        capture("reading-append")
        mainThread { source.value = live(next).copy(state = "已思考") }
        ui.onNodeWithText("复制全文").assertIsDisplayed()
        sample("finished")
        java.io.File(dir, "edge.txt").writeText(samples.joinToString("\n"))
    }

    fun testThreeLineReaderTracksLiveAppendAndStaysOnFinishedThought() {
        val first = (1..52).joinToString("\n") { "第${it}行，核对这一步的实时输出。" }
        val final = first + "\n已经完成核对。"
        prepareSummaries(first, final)
        var thought by mutableStateOf(ReportedReasoning("reader", first, 0L, 0L))
        mainThread { activity.setContent {
            AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                ReportedReasoningCard("reader-host", listOf(thought))
            }
        } }
        val tag = "reported-reasoning-content:reader-host"
        ui.waitUntil(5000) { ui.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        val preview = ui.onNodeWithTag(tag, useUnmergedTree = true)
        assertTrue(preview.getUnclippedBoundsInRoot().height <= 100.dp)
        ui.waitForIdle()
        capture("preview")
        preview.performClick()
        val content = ui.onNodeWithTag("tool-output-content", useUnmergedTree = true)
        content.assertIsDisplayed()
        ui.waitForIdle()
        capture("reader")
        content.performTouchInput { swipeDown() }
        mainThread { thought = thought.copy(text = final) }
        val body = ui.onNodeWithTag("tool-output-text", useUnmergedTree = true)
        ui.waitUntil(5000) { body.fetchSemanticsNode().config[SemanticsProperties.Text].first().text.endsWith("已经完成核对。") }
        mainThread { thought = ReportedReasoning("reader", final, 5300L) }
        ui.waitUntil(5000) { ui.onAllNodesWithText("复制全文").fetchSemanticsNodes().isNotEmpty() }
        body.assertTextEquals(final)
        ui.onNodeWithText("思考全文").assertIsDisplayed()
    }

    fun testLiveSummaryTenthsAutoCollapseAndBodyTap() {
        prepareSummaries("live body")
        ui.mainClock.autoAdvance = false
        var now = 0L
        val clock = { now }
        var reported by mutableStateOf(listOf(ReportedReasoning("r", "live body", 0L, 0L)))
        var generationComplete by mutableStateOf(false)
        try {
            mainThread { activity.setContent {
                AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                    ReportedReasoningCard("lifecycle", reported, allowLiveTiming = true, generationComplete = generationComplete, nanoTime = clock)
                }
            } }
            ui.mainClock.advanceTimeBy(32)
            ui.onNodeWithText("正在思考…").assertExists()
            ui.onNodeWithText("live body").assertIsDisplayed()
            ui.onNodeWithText("0.0s").assertExists()
            for (tenth in 1..2) {
                mainThread { now = tenth * 100_000_000L }
                ui.mainClock.advanceTimeBy(128)
                ui.onNodeWithText("0.${tenth}s").assertExists()
            }
            ui.onNodeWithText("live body").performTouchInput { click() }
            ui.mainClock.advanceTimeBy(300)
            ui.onNodeWithText("思考全文").assertExists()
            ui.onNodeWithTag("tool-output-text", useUnmergedTree = true).assertTextEquals("live body")
            mainThread { reported = listOf(ReportedReasoning("r", "live body", 5_400L)); generationComplete = true }
            ui.mainClock.advanceTimeBy(300)
            ui.onNodeWithTag("tool-output-meta", useUnmergedTree = true).assertTextEquals("已思考")
            ui.onNodeWithText("5.4s").assertExists()
            ui.onNodeWithText("复制全文").assertExists()
            awaitNodeWindowFocus(ui.onNodeWithTag("tool-output-text", useUnmergedTree = true))
            // System back is asynchronous. Pump the paused clock through the actual dismissal.
            instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
            ui.waitUntil(5000) {
                ui.mainClock.advanceTimeByFrame()
                ui.onAllNodesWithText("思考全文").fetchSemanticsNodes().isEmpty()
            }
            awaitNodeWindowFocus(ui.onNodeWithTag("reported-reasoning-header:lifecycle"))
            ui.onNodeWithText("live body").assertDoesNotExist()
            mainThread { now = 99_000_000_000L }
            ui.mainClock.advanceTimeBy(300)
            ui.onNodeWithText("5.4s").assertExists()
            val card = ui.onNodeWithTag("reported-reasoning:lifecycle")
            val collapsedHeight = card.getUnclippedBoundsInRoot().height
            ui.onNodeWithTag("reported-reasoning-header:lifecycle").performClick()
            ui.mainClock.advanceTimeBy(300)
            ui.onNodeWithText("live body").assertIsDisplayed()
            val expandedHeight = card.getUnclippedBoundsInRoot().height
            ui.onNodeWithTag("reported-reasoning-header:lifecycle").performClick()
            ui.mainClock.advanceTimeBy(80)
            val closingHeight = card.getUnclippedBoundsInRoot().height
            assertTrue("Completed body taps must retain an intermediate exit extent", closingHeight > collapsedHeight + 1.dp)
            assertTrue(closingHeight < expandedHeight - 1.dp)
            ui.onNodeWithText("live body").assertExists()
            ui.mainClock.advanceTimeBy(300)
            ui.onNodeWithText("live body").assertDoesNotExist()
            assertTrue(kotlin.math.abs(card.getUnclippedBoundsInRoot().height.value - collapsedHeight.value) <= 1f)
        } finally {
            ui.mainClock.autoAdvance = true
        }
    }

    fun testCompletedOffscreenSummaryDoesNotRestoreLiveExpansionOverride() {
        prepareSummaries("saved body")
        var reported by mutableStateOf(listOf(ReportedReasoning("r", "saved body", 0L, 0L)))
        var generationComplete by mutableStateOf(false)
        var visible by mutableStateOf(true)
        ui.mainClock.autoAdvance = false
        try {
            mainThread { activity.setContent {
                val states = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
                AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                    if (visible) states.SaveableStateProvider("row") {
                        ReportedReasoningCard("restored-phase", reported, allowLiveTiming = true, generationComplete = generationComplete, nanoTime = { 0L })
                    }
                }
            } }
            ui.mainClock.advanceTimeBy(32)
            ui.onNodeWithTag("reported-reasoning-header:restored-phase").performClick()
            ui.mainClock.advanceTimeBy(32)
            ui.onNodeWithTag("reported-reasoning-header:restored-phase").performClick()
            ui.mainClock.advanceTimeBy(300)
            ui.onNodeWithText("saved body").assertIsDisplayed()
            mainThread { visible = false }
            ui.mainClock.advanceTimeBy(32)
            mainThread { reported = listOf(ReportedReasoning("r", "saved body", 300L)); visible = true; generationComplete = true }
            ui.mainClock.advanceTimeBy(300)
            ui.onNodeWithText("saved body").assertDoesNotExist()
            ui.onNodeWithTag("reported-reasoning-header:restored-phase").performClick()
            ui.mainClock.advanceTimeBy(300)
            ui.onNodeWithText("saved body").assertIsDisplayed()
            mainThread { visible = false }
            ui.mainClock.advanceTimeBy(32)
            mainThread { visible = true }
            ui.mainClock.advanceTimeBy(300)
            ui.onNodeWithText("saved body").assertIsDisplayed()
        } finally { ui.mainClock.autoAdvance = true }
    }

    fun testRunningThoughtClockAdvancesBetweenChunksWithoutStreamingTransportFlag() {
        prepareSummaries("thought stays unchanged")
        var reported by mutableStateOf(listOf(ReportedReasoning("r", "thought stays unchanged", 0L, System.nanoTime())))
        mainThread { activity.setContent {
            AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                AssistantTurn(ChatTurnUi.Assistant("between-chunks", status = RunStatus.RUNNING,
                    isStreaming = false, reportedReasoning = reported), ChatScreenActions())
            }
        } }
        ui.mainClock.autoAdvance = false
        try {
            ui.mainClock.advanceTimeBy(300)
            val duration = ui.onNodeWithTag("reported-reasoning-duration:between-chunks:reasoning:r", useUnmergedTree = true)
            val before = duration.fetchSemanticsNode().config[SemanticsProperties.Text].single().text
            Thread.sleep(250)
            ui.mainClock.advanceTimeBy(300)
            val after = duration.fetchSemanticsNode().config[SemanticsProperties.Text].single().text
            assertFalse("running thought timer must sample between transport chunks", before == after)
            mainThread { reported = listOf(ReportedReasoning("r", "thought stays unchanged", 2_500L)) }
            ui.mainClock.advanceTimeBy(300)
            duration.assertTextEquals("2.5s")
        } finally { ui.mainClock.autoAdvance = true }
    }

}
