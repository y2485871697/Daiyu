package app.daiyu.android.ui.screens.chat.conversation

import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import app.daiyu.android.WiredActivityTestCase
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.diagnostics.ChatGeometryTrace
import app.daiyu.android.domain.RunStatus
import app.daiyu.android.ui.app.AgentAppTheme
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.abs
import kotlinx.coroutines.runBlocking

class ChatRevisitedAvatarScrollTest : WiredActivityTestCase() {
    override val requiresWindowDraw = true

    fun testFastSwipePastOffscreenAssistantAvatarAfterReturningToConversation() =
        assertSwipePassesReplyTop(crossAfterRelease = false)

    fun testFlingReachingReplyTopAfterReleaseContinuesIntoEarlierMessages() =
        assertSwipePassesReplyTop(crossAfterRelease = true)

    private fun assertSwipePassesReplyTop(crossAfterRelease: Boolean) {
        val tail = ChatTurnUi.Assistant("avatar-scroll-tail", status = RunStatus.RUNNING,
            finalText = "Reply in progress", isStreaming = true)
        val tailTag = "reply-identity:${tail.listKey}"
        val turns = List(12) { ChatTurnUi.User("history-$it", "Previous question $it") } + tail
        var visit by mutableStateOf(1L)
        data class Paint(val owner: Long, val bounded: Boolean, val originPx: Double)
        data class Handoff(val owner: Long, val beforePx: Int, val afterPx: Int, val remainderPx: Int,
            val relayed: Boolean, val pressed: Boolean)
        val paints = CopyOnWriteArrayList<Paint>()
        val handoffs = CopyOnWriteArrayList<Handoff>()
        val presented = CopyOnWriteArrayList<Long>()
        val trace = ChatGeometryTrace.observe { row ->
            when (row.optString("event")) {
                "tail_clip_draw" -> {
                    val origin = row.optDouble("viewport_top_px") - row.optDouble("inner_scroll_px")
                    if (origin.isFinite()) paints += Paint(row.optLong("owner"), row.optBoolean("bounded"), origin)
                }
                "chat_tail_edge_handoff" -> if (!row.isNull("row_origin_before_px") && !row.isNull("row_origin_after_px")) {
                    handoffs += Handoff(row.optLong("owner"), row.optInt("row_origin_before_px"),
                        row.optInt("row_origin_after_px"), row.optInt("remaining_y_px"),
                        row.optString("mode") == "relay", row.optBoolean("pointer_pressed"))
                }
            }
        }
        try {
            mainThread {
                activity.setContent {
                    AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                        val currentVisit = visit
                        val other = currentVisit == 2L
                        Box(Modifier.size(320.dp, 280.dp)) {
                            ChatPageHost(if (other) "other" else "avatar-conversation",
                                onSidebarSwitchListDraw = { if (currentVisit !in presented) presented += currentVisit }) { _, ready ->
                                ChatMessageList(if (other) listOf(ChatTurnUi.User("other", "Other conversation")) else turns,
                                    ChatScreenActions(), scrollRequest = ChatScrollRequest(currentVisit, allowPendingProjection = true),
                                    turnExtras = { Box(Modifier.fillMaxWidth().height(460.dp)) }, onPresentationReady = ready)
                            }
                        }
                    }
                }
            }
            ui.waitUntil(10_000) { 1L in presented }
            mainThread { visit = 2L }
            ui.waitUntil(10_000) { 2L in presented }
            ui.onNodeWithText("Other conversation").assertIsDisplayed()
            mainThread { visit = 3L }
            ui.waitUntil(10_000) { 3L in presented }
            val avatar = ui.onNodeWithTag(tailTag, useUnmergedTree = true)
            val list = ui.onNodeWithTag("chat-messages")
            avatar.assertIsNotDisplayed()
            assertTrue("The assistant identity must start above the actual list viewport",
                avatar.getUnclippedBoundsInRoot().bottom <= list.getUnclippedBoundsInRoot().top)
            val before = paints.size
            val beforeHandoff = handoffs.size
            val listHeightPx = list.fetchSemanticsNode().boundsInRoot.height
            // Auto-advancing to idle can run the entire fling between two Android draws.
            // Deliver the same gesture but allow a window traversal at each fling step.
            ui.mainClock.autoAdvance = false
            try {
                list.performTouchInput {
                    if (crossAfterRelease) {
                        // Short travel (less than the reply's inner range), high release velocity.
                        down(Offset(center.x, height * .35f))
                        repeat(4) { moveBy(Offset(0f, height * .045f), delayMillis = 8) }
                        up()
                    } else {
                        swipeWithVelocity(Offset(center.x, height * .06f), Offset(center.x, height * .94f),
                            endVelocity = listHeightPx * 7f, durationMillis = 100)
                    }
                }
                repeat(36) {
                    ui.mainClock.advanceTimeByFrame()
                    ui.waitForIdle()
                }
            } finally {
                ui.mainClock.autoAdvance = true
            }
            ui.waitForIdle()
            val crossing = handoffs.drop(beforeHandoff).firstOrNull { it.remainderPx > 0 }
                ?: throw AssertionError("The downward swipe did not cross the upper boundary of the inner reply")
            assertTrue("Expected a non-cancelling nested relay: $crossing", crossing.relayed)
            assertEquals("The anchor rebase must not consume or replay the pending delta", crossing.beforePx, crossing.afterPx)
            val frames = paints.drop(before).filter { it.owner == crossing.owner }
            val after = frames.filterNot { it.bounded }
            android.util.Log.i("DaiyuAvatarRelay", "release=$crossAfterRelease handoff=$crossing " +
                "before=${frames.size - after.size} after=${after.size} origins=${after.take(12).map { it.originPx }}")
            if (crossAfterRelease) {
                assertFalse("This regression must cross the boundary only after release", crossing.pressed)
                assertTrue("Expected the released fling to continue into history: $frames",
                    after.size > 1 && after.last().originPx - after.first().originPx > listHeightPx * .12f)
                return
            }
            val unwrap = frames.indexOfFirst { !it.bounded }
            assertTrue("Need painted frames before and after the inner scroll unwrap: $frames", unwrap > 0)
            val aroundHandoff = frames.drop((unwrap - 1).coerceAtLeast(0)).take(5)
            val worstStep = aroundHandoff.zipWithNext().maxOf { (a, b) -> abs(b.originPx - a.originPx) }
            // A fling may consume several input samples between draws. A near-screen jump is not scrolling continuity.
            assertTrue("Reply jumped $worstStep px while crossing the avatar after switching back: $aroundHandoff",
                worstStep < listHeightPx * .27)
        } finally {
            trace.close()
        }
    }

    // Start on the preceding turn, then reverse on the partially visible running reply.
    // A test starting on the reply both times only exercises its normal top-edge relay.
    fun testSwipeOnPartlyVisibleReplyKeepsEarlierMessageAndFirstLineTogether() {
        val turns = List(8) { ChatTurnUi.User("previous-$it", "Previous question $it") } +
            ChatTurnUi.Assistant("partial-reply", status = RunStatus.RUNNING, isStreaming = true)
        var bodyHeight by mutableStateOf(202.dp)
        mainThread {
            activity.setContent {
                AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                    Box(Modifier.size(320.dp, 420.dp).background(Color.White).testTag("partial-host")) {
                        ChatMessageList(turns, ChatScreenActions(),
                            scrollRequest = ChatScrollRequest(1, allowPendingProjection = true, bottomAlignRecentWindow = true),
                            composerBottomInset = 84.dp,
                            turnExtras = {
                                Box(Modifier.fillMaxWidth().height(bodyHeight).background(Color.Cyan).testTag("partial-body")) {
                                    Box(Modifier.fillMaxWidth().height(16.dp).background(Color.Magenta))
                                }
                            })
                    }
                }
            }
        }
        ui.waitForIdle()
        val host = ui.onNodeWithTag("partial-host")
        val list = ui.onNodeWithTag("chat-messages")
        fun tag(name: String) = ui.onNodeWithTag(name, useUnmergedTree = true)
        val bounds = list.fetchSemanticsNode().boundsInRoot
        val scale = bounds.height / 420f
        fun y(name: String) = tag(name).fetchSemanticsNode().layoutInfo.coordinates.positionInRoot().y - bounds.top
        data class Draw(val above: Float, val row: Float, val body: Float, val offset: Float, val stripe: Boolean)
        fun sample(step: String): Draw {
            val above = y("chat-turn:previous-7")
            val row = y("chat-turn:partial-reply")
            val body = y("partial-body")
            val inner = tag("chat-stream-viewport:partial-reply").fetchSemanticsNode()
                .config[SemanticsProperties.VerticalScrollAxisRange].value()
            // Sample where the first line belongs in the list, not where its shifted body claims it is.
            val pixels = host.captureToImage().toPixelMap()
            val pixel = pixels[pixels.width / 2, (row + 8f * scale).toInt()]
            val draw = Draw(above, row, body, inner, pixel.red > .9f && pixel.blue > .9f && pixel.green < .1f)
            android.util.Log.i("DaiyuReplyClip", "$step scale=$scale $draw")
            return draw
        }
        val start = sample("start")
        assertTrue("Missing initial marker: $start", start.stripe && start.row > 70f * scale)
        list.performTouchInput {
            down(Offset(center.x, start.row - 52f * scale))
            repeat(9) { moveBy(Offset(0f, 16f * scale), delayMillis = 24L) }
            moveBy(Offset.Zero, delayMillis = 200L)
            up()
        }
        ui.waitForIdle()
        val half = sample("half")
        assertTrue("Need a partially visible running row: $half", half.row > bounds.height * .5f &&
            half.row < bounds.height * .72f && half.stripe && abs(half.offset) < 1f)
        list.performTouchInput {
            down(Offset(center.x, half.row + 38f * scale))
            repeat(4) { moveBy(Offset(0f, -10f * scale), delayMillis = 20L) }
        }
        try {
            val first = sample("up")
            mainThread { bodyHeight = 420.dp }
            val grown = sample("grown")
            list.performTouchInput { repeat(4) { moveBy(Offset(0f, -10f * scale), delayMillis = 20L) } }
            val next = sample("continued")
            list.performTouchInput { repeat(3) { moveBy(Offset(0f, 10f * scale), delayMillis = 20L) } }
            val reverse = sample("reverse")
            assertTrue("Gesture was not delivered: $half -> $first / $grown / $next / $reverse",
                first.body < half.body - 10f * scale && next.body < grown.body - 20f * scale &&
                    reverse.body > next.body + 15f * scale)
            val gap = half.row - half.above
            for (draw in listOf(first, grown, next, reverse)) {
                assertEquals("Previous message must travel with the reply: $draw", gap, draw.row - draw.above, 1f)
                assertEquals("Reply must begin at its own row: $draw", draw.row, draw.body, 1f)
                assertEquals("No inner displacement while the start is visible: $draw", 0f, draw.offset, 1f)
                assertTrue("First line clipped off: $draw", draw.stripe)
            }
            assertEquals("New output moved the reading position", first.above, grown.above, 1f)
            assertEquals("Continued drag lost or repeated travel", 40f * scale, grown.above - next.above, 2f)
            assertEquals("Reverse drag lost or repeated travel", 30f * scale, reverse.above - next.above, 2f)
        } finally {
            list.performTouchInput { moveBy(Offset.Zero, delayMillis = 200L); up() }
        }
    }

    fun testTransferredDragDiscardsOnlyTheTravelAlreadyAppliedByTheInnerReply() {
        val pointer = ChatHandoffPointer()
        // Real-device totals: 823 px before unwrap, 128 px from three new samples.
        pointer.begin(2L, 0L)
        pointer.observe(822.9209f, 1L, true)
        pointer.arm(2L)
        pointer.observe(44f, 2L, true)
        pointer.observe(42.23145f, 3L, true)
        pointer.observe(42.16992f, 4L, true)
        assertEquals(128.40137f, 925.32227f - pointer.takeReplay(2L, 925.32227f), .001f)
        pointer.observe(128.8291f, 5L, true)
        assertEquals(0f, pointer.takeReplay(2L, 128.8291f), .001f)

        // A genuinely fast movement is not capped. A new press and an ended press are unarmed.
        pointer.begin(3L, 6L)
        pointer.arm(3L)
        pointer.observe(900f, 7L, true)
        assertEquals(0f, pointer.takeReplay(3L, 890f), .001f)
        pointer.arm(3L)
        pointer.begin(4L, 8L)
        assertEquals(0f, pointer.takeReplay(4L, 900f), .001f)
        pointer.arm(4L)
        pointer.end(4L)
        assertEquals(0f, pointer.takeReplay(4L, 900f), .001f)
    }

    fun testRestoredInterruptedToolTailKeepsHeightWhenActionsAppear() {
        val turn = ChatTurnUi.Assistant("interrupted-history", status = RunStatus.INTERRUPTED,
            isStreaming = false, content = listOf(
                MessageContentUi.Tool(WorkStepUi("last", "Finished tool", "", WorkStepState.OK))))
        val heights = CopyOnWriteArrayList<Int>()
        var release by mutableStateOf(false)
        mainThread {
            activity.setContent {
                AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                    CompositionLocalProvider(LocalWorkflowVisualScope provides WorkflowVisualScope(baseline = true)) {
                        Box(Modifier.fillMaxWidth().onSizeChanged { heights += it.height }) {
                            AssistantTurn(turn, ChatScreenActions(), showActions = release, actionSlotOwner = true)
                        }
                    }
                }
            }
        }
        ui.waitUntil(5_000) { heights.isNotEmpty() }
        val button = ui.onNodeWithTag("message-regenerate:${turn.actionKey}", useUnmergedTree = true)
        button.assertIsNotDisplayed()
        mainThread { release = true }
        ui.waitForIdle()
        button.assertIsDisplayed()
        assertTrue("Interrupted history changed height after footer release: $heights",
            heights.first() > 0 && heights.all { it == heights.first() })
    }

    fun testFinishedWorkflowMeasuresItsProseAndFooterOnTheFirstMount() {
        val firstText = "First archived workflow answer " + "alpha ".repeat(31)
        val finalText = "Final archived workflow answer " + "beta ".repeat(43)
        runBlocking {
            listOf(firstText, finalText).forEach { projectMarkdown(listOf(it)) }
        }
        fun tool(id: String) = MessageContentUi.Tool(WorkStepUi(id, "Finished tool", "", WorkStepState.OK))
        val turn = ChatTurnUi.Assistant("restored-workflow", status = RunStatus.COMPLETED,
            content = listOf(tool("one"), MessageContentUi.Text("body-one", firstText),
                tool("two"), MessageContentUi.Text("body-two", finalText)))
        val expected = setOf(firstText.length, finalText.length)
        val bodyAdmission = CopyOnWriteArrayList<Pair<Int, Boolean>>()
        data class Footer(val owner: Long, val visible: Boolean, val reserved: Boolean)
        val footerAdmission = CopyOnWriteArrayList<Footer>()
        val readyFinalBody = CopyOnWriteArrayList<Long>()
        var showFooter by mutableStateOf(false)
        val trace = ChatGeometryTrace.observe { row ->
            val count = row.optInt("body_chars")
            val owner = row.optLong("owner")
            if (row.optString("event") == "reply_body_state" && count in expected && row.optBoolean("content_ready")) {
                bodyAdmission += count to row.optBoolean("body_visible")
                if (count == finalText.length) readyFinalBody += owner
            }
            if (row.optString("event") == "reply_action_state" && owner in readyFinalBody) {
                footerAdmission += Footer(owner, row.optBoolean("actions_visible"), row.optBoolean("history_slot_reserved"))
            }
        }
        try {
            mainThread {
                activity.setContent {
                    AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                        CompositionLocalProvider(LocalWorkflowVisualScope provides WorkflowVisualScope(baseline = true)) {
                            Box(Modifier.size(320.dp, 500.dp)) {
                                AssistantTurn(turn, ChatScreenActions(), showActions = showFooter, actionSlotOwner = true)
                            }
                        }
                    }
                }
            }
            ui.waitUntil(5_000) { expected.all { count -> bodyAdmission.any { it.first == count } } && footerAdmission.isNotEmpty() }
            val initialFooter = footerAdmission.first()
            assertFalse("An unreleased footer must not be visible: $footerAdmission", initialFooter.visible)
            assertTrue("The history footer must already occupy its final layout slot: $footerAdmission", initialFooter.reserved)
            ui.onNodeWithTag("message-regenerate:${turn.actionKey}", useUnmergedTree = true).assertIsNotDisplayed()
            mainThread { showFooter = true }
            ui.waitUntil(5_000) { footerAdmission.any { it.owner == initialFooter.owner && it.visible } }
            expected.forEach { count ->
                assertTrue("Restored prose was initially omitted from layout: $bodyAdmission",
                    bodyAdmission.first { it.first == count }.second)
            }
        } finally {
            trace.close()
        }
    }
}
