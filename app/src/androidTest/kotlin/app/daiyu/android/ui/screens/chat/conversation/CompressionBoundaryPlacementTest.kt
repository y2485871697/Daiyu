package app.daiyu.android.ui.screens.chat.conversation

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import app.daiyu.android.WiredActivityTestCase
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.timeline.*
import app.daiyu.android.ui.app.AgentAppTheme

class CompressionBoundaryPlacementTest : WiredActivityTestCase() {
    fun testWaitingLabelChangesWithoutReplacingTheProgressRow() {
        val anchor = TimelineAnchor("c", "r", "before", 0)
        val boundary = TimelineAnchor("c", "r", "after", 0)
        val waiting = CompressionActivity("compression", "c", 0, null, waiting = true, anchor = anchor)
        var notice by mutableStateOf(waiting)
        val turns = listOf(ChatTurnUi.User("before", "previous request", listKey = anchor.listKey),
            ChatTurnUi.User("after", "next request", listKey = boundary.listKey))
        mainThread { activity.setContent { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
            ChatMessageList(turns, ChatScreenActions(), compressionActivities = listOf(notice))
        } } }
        val progress = ui.onNodeWithTag("chat-context-compressing", useUnmergedTree = true)
        ui.onNodeWithText("主代理 • 等待压缩").assertIsDisplayed()
        val original = progress.fetchSemanticsNode()
        val originalBounds = original.boundsInRoot
        mainThread { notice = waiting.copy(waiting = false, messages = 4, anchor = boundary)
            .withRetainedProgressPlacement(notice) }
        ui.onNodeWithText("主代理 • 正在压缩上下文").assertIsDisplayed()
        ui.onNodeWithText("主代理 • 等待压缩").assertDoesNotExist()
        ui.onAllNodesWithTag("chat-context-compressing", useUnmergedTree = true).assertCountEquals(1)
        val current = progress.fetchSemanticsNode()
        assertEquals("The notice must not unmount during the label change", original.id, current.id)
        assertEquals(originalBounds, current.boundsInRoot)
    }

    fun testTailProgressKeepsCompactCenteredGapsAboveTheComposer() {
        val anchor = TimelineAnchor("c", "r", "before", 0)
        val turns = List(8) { ChatTurnUi.User("history-$it", "previous request $it") } +
            ChatTurnUi.Assistant("before", listKey = anchor.listKey, status = app.daiyu.android.domain.RunStatus.COMPLETED)
        for (placement in listOf(anchor, null)) {
            val waiting = CompressionActivity("compression", "c", 0, null, waiting = true, anchor = placement)
            var notice by mutableStateOf(waiting)
            mainThread { activity.setContent { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                ChatConversationLayers(Modifier.size(320.dp, 320.dp), messages = { inset ->
                    ChatMessageList(turns, ChatScreenActions(), scrollRequest = ChatScrollRequest(1),
                        composerBottomInset = inset, compressionActivities = listOf(notice),
                        turnExtras = { Box(Modifier.fillMaxWidth().height(42.dp).testTag("before-progress")) })
                }, composer = {
                    Box(Modifier.fillMaxWidth().padding(top = ChatComposerVisualTopInset)) {
                        Box(Modifier.fillMaxWidth().height(72.dp).testTag("visible-composer"))
                    }
                })
            } } }
            fun assertCompactAndCentered(status: String) {
                fun bounds(tag: String) = ui.onNodeWithTag(tag).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                val before = bounds("before-progress").bottom
                val after = bounds("visible-composer").top
                val label = ui.onNodeWithText("主代理 • $status").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                assertEquals("Progress should be centered for anchor=$placement", (before + after) / 2f, label.center.y, 2f)
                with(ui.density) {
                    for (gap in listOf(label.top - before, after - label.bottom)) {
                        assertTrue("Expected compact clearance for anchor=$placement, got ${gap.toDp()}",
                            gap >= 10.dp.toPx() && gap <= 21.dp.toPx())
                    }
                }
            }
            assertCompactAndCentered("等待压缩")
            mainThread { notice = notice.copy(waiting = false) }
            assertCompactAndCentered("正在压缩上下文")
        }
    }

    fun testProgressScrollsAwayInsideLongRunningReplyAndReturnsAtBottom() {
        val anchor = TimelineAnchor("c", "r", "live", 0)
        val tail = ChatTurnUi.Assistant("live", listKey = anchor.listKey,
            status = app.daiyu.android.domain.RunStatus.RUNNING)
        for (placement in listOf(null, TimelineAnchor("c", "r", "outside", 0), anchor)) {
            val notice = CompressionActivity("compression", "c", 4, null, anchor = placement)
            var request by mutableStateOf(ChatScrollRequest(1))
            mainThread { activity.setContent { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                Box(Modifier.size(320.dp, 320.dp)) {
                    ChatMessageList(listOf(tail), ChatScreenActions(), scrollRequest = request,
                        compressionActivities = listOf(notice), turnExtras = {
                            Box(Modifier.fillMaxWidth().height(1600.dp))
                            Box(Modifier.fillMaxWidth().height(24.dp).testTag("live-end"))
                        })
                }
            } } }
            val progress = ui.onNodeWithTag("chat-context-compressing", useUnmergedTree = true)
            val end = ui.onNodeWithTag("live-end", useUnmergedTree = true)
            val viewport = "chat-stream-viewport:${tail.listKey}"
            end.assertIsDisplayed()
            progress.assertIsDisplayed().assert(hasAnyAncestor(hasTestTag(viewport)))
            ui.onNodeWithTag(viewport, useUnmergedTree = true).performTouchInput { swipeDown(durationMillis = 550L) }
            end.assertIsNotDisplayed()
            progress.assertIsNotDisplayed()
            mainThread { request = ChatScrollRequest(2) }
            end.assertIsDisplayed()
            progress.assertIsDisplayed()
        }
    }

    fun testRunningAndAcceptedNoticeRemainBetweenTheSameRequestsWhileLaterMessagesAppend() {
        val anchor = TimelineAnchor("c", "r", "before", 0)
        val after = TimelineAnchor("c", "r", "after", 0)
        val live = CompressionActivity("compression", "c", 4, null, anchor = anchor)
        var entries by mutableStateOf<List<ChatTimelineEntry>>(emptyList())
        var turns by mutableStateOf<List<ChatTurnUi>>(listOf(
            ChatTurnUi.User("before", "previous request", listKey = anchor.listKey),
            ChatTurnUi.User("after", "next request", listKey = after.listKey)))
        mainThread { activity.setContent { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
            ChatMessageList(turns, ChatScreenActions(), timeline = entries, compressionActivities = listOf(live))
        } } }
        fun assertBetween(label: String) {
            val before = ui.onNodeWithText("previous request").fetchSemanticsNode().boundsInRoot
            val notice = ui.onNodeWithText(label).fetchSemanticsNode().boundsInRoot
            val next = ui.onNodeWithText("next request").fetchSemanticsNode().boundsInRoot
            assertTrue("notice must follow previous request", notice.top >= before.bottom)
            assertTrue("notice must precede next request", notice.bottom <= next.top)
        }
        assertBetween("主代理 • 正在压缩上下文")
        mainThread { entries = listOf(ChatTimelineEntry.Compression(live.id, anchor, 1, "summary", null, 4, null, null)) }
        ui.onNodeWithText("主代理 · 已压缩 4 条消息").assertIsDisplayed()
        ui.onNodeWithText("主代理 • 正在压缩上下文").assertDoesNotExist()
        assertBetween("主代理 · 已压缩 4 条消息")
        mainThread { turns = turns + ChatTurnUi.User("later", "later request") }
        assertBetween("主代理 · 已压缩 4 条消息")
    }
}
