package app.daiyu.android.ui.screens.chat.conversation

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.unit.dp
import app.daiyu.android.domain.RunStatus
import app.daiyu.android.WiredActivityTestCase
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.ui.app.AgentAppTheme
import java.util.concurrent.CopyOnWriteArrayList

class ToolCardPaintFeedbackTest : WiredActivityTestCase() {
    fun testCardDoesNotReportUntilDrawnAndReportsOnlyOnceAfterReopen() {
        val paint = mutableStateOf(false)
        val mounted = mutableStateOf(true)
        val scope = WorkflowVisualScope(baseline = false)
        val reported = CopyOnWriteArrayList<String>()
        mainThread { activity.setContent {
            AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                CompositionLocalProvider(LocalWorkflowVisualScope provides scope,
                    LocalToolCardPaintFeedback provides { id, header ->
                        if (header.isAttached) { reported += id; true } else false
                    }) {
                    Box(Modifier.drawWithContent { if (paint.value) drawContent() }) {
                        if (mounted.value) WorkStepRow(WorkStepUi("live", "工具", "详情"))
                        CompositionLocalProvider(LocalWorkflowVisualScope provides WorkflowVisualScope(baseline = true)) {
                            WorkStepRow(WorkStepUi("history", "旧工具", "旧详情"))
                        }
                    }
                }
            }
        } }
        ui.waitForIdle()
        mainThread { assertTrue(reported.isEmpty()); paint.value = true }
        ui.waitUntil(5_000) { reported.isNotEmpty() }
        mainThread { assertEquals(listOf("live"), reported); mounted.value = false }
        ui.waitForIdle()
        mainThread { mounted.value = true }
        ui.waitForIdle()
        mainThread { assertEquals(listOf("live"), reported) }
    }

    fun testStableActionWrapperForwardsPaintReceiptsToTheLatestHost() {
        val reported = mutableListOf<String>()
        val source = mutableStateOf(ChatScreenActions(onVisibleToolCard = { owner, callId ->
            reported += "old:$owner:$callId"
            false
        }))
        var captured: ChatScreenActions? = null
        mainThread { activity.setContent {
            val stable = rememberStableChatActions(source.value)
            SideEffect { captured = stable }
        } }
        ui.waitForIdle()
        lateinit var retained: ChatScreenActions
        mainThread {
            retained = requireNotNull(captured)
            assertFalse(retained.onVisibleToolCard("reply", "first"))
            source.value = ChatScreenActions(onVisibleToolCard = { owner, callId ->
                reported += "new:$owner:$callId"
                true
            })
        }
        ui.waitForIdle()
        mainThread {
            assertSame(retained, captured)
            assertTrue(retained.onVisibleToolCard("reply", "next"))
            assertEquals(listOf("old:reply:first", "new:reply:next"), reported)
        }
    }

    fun testRestoredChatOnlyAcknowledgesNewCardsAfterTheHostAcceptsTheirVisiblePaint() {
        val steps = mutableStateOf(listOf(WorkStepUi("history", "旧工具", "旧详情", WorkStepState.OK)))
        val mounted = mutableStateOf(true)
        val accepting = mutableStateOf(false)
        val attempted = CopyOnWriteArrayList<String>()
        val reported = CopyOnWriteArrayList<String>()
        mainThread { activity.setContent {
            AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                Box(Modifier.size(320.dp, 600.dp)) {
                    if (mounted.value) ChatMessageList(
                        turns = listOf(ChatTurnUi.Assistant("reply", status = RunStatus.RUNNING,
                            isStreaming = true, content = steps.value.map { MessageContentUi.Tool(it) })),
                        actions = ChatScreenActions(onVisibleToolCard = { _, id ->
                            attempted += id
                            if (accepting.value) { reported += id; true } else false
                        }),
                    )
                }
            }
        } }
        ui.waitForIdle()
        mainThread {
            assertTrue(attempted.isEmpty())
            steps.value = steps.value + WorkStepUi("new", "新工具", "新详情")
        }
        ui.waitUntil(5_000) { "new" in attempted }
        mainThread { assertTrue(reported.isEmpty()); accepting.value = true }
        ui.waitUntil(5_000) { reported.isNotEmpty() }
        mainThread { assertEquals(listOf("new"), reported); mounted.value = false }
        ui.waitForIdle()
        mainThread { mounted.value = true }
        ui.waitForIdle()
        mainThread {
            assertEquals(listOf("new"), reported)
            assertFalse("Historical cards must never reach the host", "history" in attempted)
            steps.value = steps.value + WorkStepUi("next", "下一个工具", "详情")
        }
        ui.waitUntil(5_000) { reported.size == 2 }
        mainThread { assertEquals(listOf("new", "next"), reported) }
    }
}
