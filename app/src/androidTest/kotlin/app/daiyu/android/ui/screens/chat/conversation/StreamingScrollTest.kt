package app.daiyu.android.ui.screens.chat.conversation

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import app.daiyu.android.MarkdownBlock
import app.daiyu.android.MarkdownParser
import app.daiyu.android.WiredActivityTestCase
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.domain.ReportedReasoning
import app.daiyu.android.domain.RunStatus
import app.daiyu.android.ui.app.AgentAppTheme
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking

/** Rendering work during real pointer drag and fling; not a hardware frame-rate benchmark. */
class StreamingScrollTest : WiredActivityTestCase() {
    override val requiresWindowDraw get() = name in setOf(
        "testReadingHistoryPacesActualBodyAndReturningDoesNotReplayIt",
        "testCompletedBodyReturnsAtItsSpentInkFrontierWithoutSilentRetyping",
    )
    fun testBodyRevealKeepsDraggingAndFlingingWithoutWalkingTheDocument() = verifyScroll(false)
    fun testThoughtRevealKeepsDraggingAndFlingingWithoutWalkingTheDocument() = verifyScroll(true)

    fun testNetworkBodyAppendsKeepScrollingWithoutReparsingOnDragFrames() = verifyNetworkScroll(false)
    fun testNetworkThoughtAppendsKeepScrollingWithoutReparsingOnDragFrames() = verifyNetworkScroll(true)

    fun testReadingHistoryPacesActualBodyAndReturningDoesNotReplayIt() {
        val ticks = AtomicInteger()
        val paintProbe = MarkdownPaintSlotsProbe()
        val history = (0..25).map { ChatTurnUi.Assistant("previous-$it", status = RunStatus.COMPLETED,
            finalText = "previous paragraph $it") }
        var body by mutableStateOf("")
        var navigation by mutableStateOf(ChatScrollRequest(1))
        val tail = ChatTurnUi.Assistant("live", status = RunStatus.RUNNING, isStreaming = true)
        val control = ReplyPresentationControl(tail.listKey, true)
        val playback = ReplyPlayback(control, false)
        val viewportReady = java.util.concurrent.atomic.AtomicBoolean(false)
        mainThread { activity.setContent {
            AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                Box(Modifier.size(320.dp, 360.dp)) {
                    ChatMessageList(history + tail.copy(finalText = body), ChatScreenActions(onVisibleTextAdvance = { key ->
                        if (key == tail.listKey) ticks.incrementAndGet()
                    }), scrollRequest = navigation, turnExtras = { turn ->
                        if (turn.listKey == tail.listKey) paintProbe.Capture("history-body")
                        // Empty assistant content has zero height. Represent the pre-output
                        // waiting surface without seeding any text or triggering a body tick.
                        if (turn.listKey == tail.listKey && turn.finalText.isEmpty()) Box(Modifier.size(24.dp))
                    }, onViewportReady = viewportReady::set, replyPlayback = playback)
                }
            }
        } }
        val list = ui.onNodeWithTag("chat-messages")
        val liveRow = ui.onNodeWithTag("chat-turn:live", useUnmergedTree = true)
        ui.waitUntil(5_000) { viewportReady.get() && liveRow.isDisplayed() }
        list.performTouchInput { swipeDown() }
        mainThread { navigation = ChatScrollRequest(2, listKey = history.first().listKey, followBottom = false) }
        ui.waitUntil(5_000) { ui.onNodeWithText("previous paragraph 0", useUnmergedTree = true).isDisplayed() && !liveRow.isDisplayed() }
        assertEquals("Scrolling before output is silent", 0, ticks.get())
        mainThread { navigation = ChatScrollRequest(3) }
        ui.waitUntil(5_000) { liveRow.isDisplayed() }
        val prefix = "detached reply"
        ui.runOnUiThread { body = prefix }
        try {
            ui.waitUntil(5_000) { ui.onNodeWithText(prefix, useUnmergedTree = true).isDisplayed() }
        } catch (failure: Throwable) {
            ui.runOnUiThread { failure.addSuppressed(AssertionError(paintProbe.sample("history-body"))) }
            throw failure
        }
        captureScreenNode(liveRow)
        ui.waitUntil(5_000) { ticks.get() > 0 }
        mainThread { navigation = ChatScrollRequest(4, listKey = history.first().listKey, followBottom = false) }
        ui.waitUntil(5_000) { !liveRow.isDisplayed() }
        val beforeDetached = ticks.get()
        val text = "detached reply ".repeat(8).trimEnd()
        ui.runOnUiThread { body = text }
        ui.waitUntil(10_000) { ticks.get() >= beforeDetached + 3 }
        // Wait for the last offscreen glyph, not just the first three feedback pulses.
        val parser = MarkdownParserIdentity(defaultMarkdownParser)
        ui.waitUntil(10_000) {
            ui.runOnUiThread {
                control.lane("body:${tail.listKey}", parser, 0L) { emptyList() }
                    .inks["final"]?.position?.let { it >= text.length } == true
            }
        }
        ui.waitForIdle()
        val completed = ticks.get()
        mainThread { navigation = ChatScrollRequest(5, listKey = tail.listKey, followBottom = false) }
        ui.waitUntil(5_000) { liveRow.isDisplayed() && ui.onNodeWithText(text, useUnmergedTree = true).isDisplayed() }
        ui.waitForIdle()
        assertEquals("Returning must not vibrate for the offscreen prefix", completed, ticks.get())
        ui.runOnUiThread { body += " fresh" }
        ui.waitUntil(5_000) { ticks.get() > completed }
    }

    fun testCompletedBodyReturnsAtItsSpentInkFrontierWithoutSilentRetyping() {
        val ticks = AtomicInteger()
        val history = (0..25).map { ChatTurnUi.Assistant("previous-$it", status = RunStatus.COMPLETED,
            finalText = "previous paragraph $it") }
        val initial = ChatTurnUi.Assistant("terminal-tail", status = RunStatus.RUNNING, isStreaming = true)
        var tail by mutableStateOf(initial)
        var navigation by mutableStateOf(ChatScrollRequest(1))
        val control = ReplyPresentationControl(initial.listKey, true)
        control.updateFeedback(initial)
        val playback = ReplyPlayback(control, false)
        val ready = java.util.concurrent.atomic.AtomicBoolean(false)
        mainThread { activity.setContent {
            AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                Box(Modifier.size(320.dp, 360.dp)) {
                    ChatMessageList(history + tail, ChatScreenActions(
                        onVisibleTextAdvance = { ticks.incrementAndGet() },
                        onTerminalTextAdvance = { ticks.incrementAndGet() },
                    ), scrollRequest = navigation, replyPlayback = playback, onViewportReady = ready::set,
                        turnExtras = { turn -> if (turn.id == initial.id && turn.finalText.isEmpty()) Box(Modifier.size(24.dp)) })
                }
            }
        } }
        val row = ui.onNodeWithTag("chat-turn:terminal-tail", useUnmergedTree = true)
        ui.waitUntil(5_000) { ready.get() && row.isDisplayed() }
        val prefix = "painted prefix"
        mainThread { tail = initial.copy(finalText = prefix) }
        ui.waitUntil(5_000) { ticks.get() > 0 && ui.onNodeWithText(prefix, useUnmergedTree = true).isDisplayed() }
        mainThread { navigation = ChatScrollRequest(2, listKey = history.first().listKey, followBottom = false) }
        ui.waitUntil(5_000) { !row.isDisplayed() && ui.onNodeWithText("previous paragraph 0", useUnmergedTree = true).isDisplayed() }
        val before = ticks.get()
        val text = prefix + " terminal words".repeat(50) + " terminal end"
        mainThread {
            tail = initial.copy(status = RunStatus.COMPLETED, isStreaming = false, finalText = text)
            control.updateFeedback(tail)
        }
        ui.waitUntil(10_000) { ticks.get() >= before + 3 }
        fun pending(): Boolean {
            var result = true
            mainThread { result = control.pending(tail) }
            return result
        }
        ui.waitUntil(10_000) { !pending() }
        val completed = ticks.get()
        ui.mainClock.autoAdvance = false
        try {
            mainThread { navigation = ChatScrollRequest(3, listKey = tail.listKey, followBottom = false) }
            for (frame in 0 until 60) {
                ui.mainClock.advanceTimeByFrame()
                ui.waitForIdle()
                if (row.isDisplayed()) break
            }
            row.assertIsDisplayed()
            repeat(6) { ui.mainClock.advanceTimeByFrame(); ui.waitForIdle() }
            ui.onNode(hasText(text) and hasAnyAncestor(hasTestTag("chat-turn:terminal-tail")),
                useUnmergedTree = true).assertExists()
            assertFalse("A remount must not restart an already consumed admission clock", pending())
            val settled = ticks.get()
            assertEquals("No feedback may replay the spent prefix", completed, settled)
            repeat(20) { ui.mainClock.advanceTimeByFrame(); ui.waitForIdle() }
            ui.onNode(hasText(text) and hasAnyAncestor(hasTestTag("chat-turn:terminal-tail")),
                useUnmergedTree = true).assertExists()
            assertFalse(pending())
            assertEquals(settled, ticks.get())
        } finally { ui.mainClock.autoAdvance = true }
        assertEquals(0, fixture.opens.get())
    }

    private fun readingAnchorY(): Float = ui.onNode(
        hasText("paragraph 15", substring = true) and
            SemanticsMatcher.keyIsDefined(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult),
        useUnmergedTree = true).fetchSemanticsNode().positionInRoot.y

    private fun verifyNetworkScroll(thought: Boolean) {
        val baseline = (0..17).joinToString("\n\n") { "Stable **paragraph $it** with selectable text." } + "\n\nTAIL network"
        var text by mutableStateOf(baseline)
        val parses = AtomicInteger()
        val offMain = java.util.concurrent.atomic.AtomicBoolean(true)
        val parsedSource = java.util.concurrent.atomic.AtomicReference("")
        val advances = AtomicInteger()
        val parser: (String) -> List<MarkdownBlock> = { source ->
            if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) offMain.set(false)
            val blocks = MarkdownParser.parse(source)
            parses.incrementAndGet()
            parsedSource.set(source)
            blocks
        }
        mainThread { activity.setContent {
            AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                CompositionLocalProvider(LocalMarkdownParser provides parser) {
                    Box(Modifier.size(320.dp, 360.dp)) {
                        val tail = ChatTurnUi.Assistant("network-tail", status = RunStatus.RUNNING, isStreaming = true,
                            finalText = if (thought) "" else text,
                            reportedReasoning = if (thought) listOf(ReportedReasoning("thought", text, 0L, 1L)) else emptyList())
                        val playback = androidx.compose.runtime.remember(tail.listKey) {
                            ReplyPlayback(ReplyPresentationControl(tail.listKey, true), false)
                        }
                        ChatMessageList(listOf(tail), ChatScreenActions(onVisibleTextAdvance = { advances.incrementAndGet() }),
                            scrollRequest = ChatScrollRequest(1), replyPlayback = playback)
                    }
                }
            }
        } }
        ui.waitUntil(5_000) {
            ui.onAllNodes(hasText("TAIL network"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        ui.waitForIdle()
        val list = ui.onNodeWithTag("chat-messages")
        list.performTouchInput { down(Offset(width * .5f, height * .25f)) }
        ui.mainClock.autoAdvance = false
        try {
            val beforeScroll = readingAnchorY()
            val beforeAdvances = advances.get()
            repeat(6) { index ->
                val next = baseline + " incoming".repeat(30 * (index + 1))
                ui.runOnUiThread { text = next }
                ui.mainClock.advanceTimeBy(64)
                ui.waitUntil(5_000) { parsedSource.get() == next }
                ui.mainClock.advanceTimeBy(64)
                ui.waitForIdle()
                val parsed = parses.get()
                list.performTouchInput {
                    moveTo(Offset(width * .5f, height * (.35f + index * .08f)), delayMillis = 16)
                }
                repeat(3) { ui.mainClock.advanceTimeByFrame(); ui.waitForIdle() }
                assertEquals("Pointer/reveal frames cannot start another parse", parsed, parses.get())
            }
            list.performTouchInput { up() }
            ui.mainClock.advanceTimeBy(32)
            ui.waitForIdle()
            assertTrue("Continuous incoming text must yield to the drag", readingAnchorY() > beforeScroll + 1f)
            val afterDrag = readingAnchorY()
            repeat(8) { ui.mainClock.advanceTimeByFrame(); ui.waitForIdle() }
            assertTrue("Network appends cannot pull a fling back to the tail", readingAnchorY() >= afterDrag - 1f)
            assertTrue("New text continues revealing throughout network/drag updates", advances.get() > beforeAdvances)
            assertTrue("Cold network snapshots must actually be parsed", parses.get() >= 7)
            assertTrue("Network parsing must remain off the main thread", offMain.get())
        } finally { ui.mainClock.autoAdvance = true }
        assertEquals(0, fixture.opens.get())
    }

    private fun verifyScroll(thought: Boolean) {
        val prefix = (0..17).joinToString("\n\n") { "Stable **paragraph $it** with selectable text." } +
            "\n\nH1 | H2\n--- | ---\ncell-one | cell-two\n\n"
        val baseline = prefix + "TAIL baseline"
        val appendedMarker = " Delta"
        val appended = baseline + appendedMarker + " word".repeat(6000)
        val walks = AtomicInteger()
        val parses = AtomicInteger()
        val advances = AtomicInteger()
        val recordLateWalks = java.util.concurrent.atomic.AtomicBoolean()
        val lateWalks = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val parser: (String) -> List<MarkdownBlock> = { source ->
            parses.incrementAndGet()
            val parsed = MarkdownParser.parse(source)
            object : List<MarkdownBlock> by parsed {
                override fun iterator(): Iterator<MarkdownBlock> {
                    walks.incrementAndGet()
                    if (recordLateWalks.get() && lateWalks.size < 3) {
                        lateWalks.add(Throwable().stackTrace.drop(1).take(12).joinToString(" <- ") {
                            "${it.className}.${it.methodName}:${it.lineNumber}"
                        })
                    }
                    return parsed.iterator()
                }
            }
        }
        runBlocking {
            projectMarkdown(listOf(baseline), parser)
            projectMarkdown(listOf(appended), parser)
        }
        var text by mutableStateOf(baseline)
        fun tail(): ChatTurnUi.Assistant {
            val reasoning = ReportedReasoning("thought", text, 0L, 1L)
            return ChatTurnUi.Assistant("tail", status = RunStatus.RUNNING, isStreaming = true,
                finalText = if (thought) "" else text,
                reportedReasoning = if (thought) listOf(reasoning) else emptyList())
        }
        mainThread { activity.setContent {
            AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                CompositionLocalProvider(LocalMarkdownParser provides parser) {
                    Box(Modifier.size(320.dp, 360.dp)) {
                        val reply = tail()
                        val playback = androidx.compose.runtime.remember(reply.listKey) {
                            ReplyPlayback(ReplyPresentationControl(reply.listKey, true), false)
                        }
                        ChatMessageList(listOf(reply), ChatScreenActions(onVisibleTextAdvance = { advances.incrementAndGet() }),
                            scrollRequest = ChatScrollRequest(1), replyPlayback = playback)
                    }
                }
            }
        } }
        ui.waitUntil(5_000) {
            ui.onAllNodes(hasText("TAIL baseline"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        ui.waitForIdle()
        val list = ui.onNodeWithTag("chat-messages")
        list.performTouchInput { down(Offset(width * .5f, height * .35f)) }
        ui.mainClock.autoAdvance = false
        try {
            ui.runOnUiThread { text = appended }
            // The async worker may install the appended tree later than a fixed virtual delay.
            // Count rewalks only after the new tree is visible, while most of its text still has to reveal.
            ui.waitUntil(10_000) {
                ui.mainClock.advanceTimeByFrame()
                ui.waitForIdle()
                ui.onAllNodes(hasText("TAIL baseline$appendedMarker", substring = true), useUnmergedTree = true)
                    .fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
            }
            val beforeWalks = walks.get()
            val beforeParses = parses.get()
            val beforeAdvances = advances.get()
            val beforeScroll = readingAnchorY()
            recordLateWalks.set(true)
            repeat(6) { frame ->
                list.performTouchInput { moveTo(Offset(width * .5f, height * (.40f + frame * .07f)), delayMillis = 16) }
                ui.mainClock.advanceTimeByFrame()
                ui.waitForIdle()
            }
            list.performTouchInput { up() }
            ui.mainClock.advanceTimeBy(32)
            ui.waitForIdle()
            assertTrue("A live reply must yield to the drag", readingAnchorY() > beforeScroll + 1f)
            val afterDrag = readingAnchorY()
            repeat(12) { ui.mainClock.advanceTimeByFrame(); ui.waitForIdle() }
            assertTrue("Output must not pull the fling back to the bottom", readingAnchorY() >= afterDrag - 1f)
            assertTrue("Text must continue revealing while the reader scrolls", advances.get() > beforeAdvances)
            assertEquals("Dragging and reveal frames cannot rewalk the Markdown document: ${lateWalks.joinToString("; ")}",
                beforeWalks, walks.get())
            assertEquals("Dragging and reveal frames cannot reparse Markdown", beforeParses, parses.get())
        } finally {
            recordLateWalks.set(false)
            ui.mainClock.autoAdvance = true
        }
        assertEquals(0, fixture.opens.get())
    }
}
