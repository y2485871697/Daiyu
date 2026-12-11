package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.MarkdownSourceWindow
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class IndexedHistoryRenderCostTest {
    private fun cost(turn: ChatTurnUi) = indexedHistoryRenderBytes(listOf(turn), emptyList(), emptyMap(), emptyList())

    @Test fun shortWorkflowDoesNotReserveSpaceForTheDiscardedSourceRow() {
        val step = WorkStepUi("tool", "工具", "已完成")
        val body = MessageContentUi.Text("answer", "结果")
        val workflow = ChatTurnUi.Assistant("assistant", finalText = body.text, finalContent = listOf(body),
            workProcess = WorkProcessUi(listOf(WorkSegmentUi(steps = listOf(step))), "已完成"),
            content = listOf(MessageContentUi.Tool(step), body))
        val budget = 32L * 1024 * 1024
        val existing = linkedMapOf(135 to 8_000L, 136 to 2_000L, 137 to 30_000L, 138 to 2_000L)
        val bytes = cost(workflow)
        assertTrue(bytes < 16_384)
        assertNotNull(historyCacheEvictions(existing, existing.values.sum(), 139, bytes,
            existing.keys + 139, setOf(140), budget / 2, budget))
    }

    @Test fun sharedTextIsCountedOnceButRetainedDetailsAndMarkdownSourcesAreCharged() {
        val text = "x".repeat(120_000)
        val body = MessageContentUi.Text("answer", text, MarkdownSourceWindow(text, 0, text.length))
        val basic = ChatTurnUi.Assistant("assistant", finalText = text, finalContent = listOf(body), content = listOf(body))
        assertTrue(cost(basic) in 240_000L..245_000L)
        val extra = "y".repeat(90_000)
        val step = WorkStepUi("tool", "工具", "已完成", sections = listOf(ToolDetailSectionUi("输出", extra)))
        assertTrue(cost(basic.copy(content = listOf(body, MessageContentUi.Tool(step)))) >= cost(basic) + 180_000)
    }
}
