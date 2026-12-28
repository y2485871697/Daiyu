package app.daiyu.android.ui.screens.chat.conversation

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import app.daiyu.android.WiredActivityTestCase
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.domain.*
import app.daiyu.android.ui.app.AgentAppTheme
import java.io.File

/** Follow a real mapped publication, not a standalone workflow card. No tool is executed. */
class WorkflowAnchorTest : WiredActivityTestCase() {
    override val requiresWindowDraw: Boolean = true

    fun testFirstToolAfterProse() = replay("")
    fun testLastDeltaTogetherWithFirstTool() = replay("，再对照两次读取结果。")

    private fun replay(delta: String) {
        val intro = "我会先检查记录，再核对每一步的结果。"
        val history = List(16) { ChatTurnUi.User("q$it", "请核对第${it + 1}条记录。") }
        fun reply(work: Boolean, dispatched: Boolean = false): ChatTurnUi.Assistant {
            val blocks = buildList<MessageBlock> {
                add(MessageBlock.Text("intro", if (work) intro + delta else intro))
                if (work) add(MessageBlock.Tool(ToolInvocation(ToolCallId("read"), "read_text_file", "{}"), null))
            }
            val message = Message(MessageId("a"), ConversationId("c"), RunId("r"), "assistant", blocks, RunStatus.RUNNING)
            return (ChatTurnMapper.map(listOf(message), toolReceipt = { _, _ ->
                if (dispatched) ToolReceiptUi(WorkStepState.PENDING, ToolActivityUi.RUNNING) else null
            }).single() as ChatTurnUi.Assistant).copy(isStreaming = !work)
        }
        val initial = reply(false)
        val next = reply(true)
        val running = reply(true, dispatched = true)
        var screen by mutableStateOf(ChatScreenState("工作流程位置", turns = history + initial,
            composer = ComposerUi(modelLabel = "代鱼", phase = ComposerPhase.RUNNING), scrollRequest = ChatScrollRequest(1)))
        mainThread {
            activity.setMarkdownClockContent({ (ui.mainClock.currentTime + 1L) * 1_000_000L }) {
                AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                    Box(Modifier.fillMaxSize().testTag("anchor-host")) { DaiyuChatScreen(screen, ChatScreenActions()) }
                }
            }
        }
        val host = ui.onNodeWithTag("anchor-host")
        awaitNodeWindowFocus(host)
        dismissIme()
        awaitImeFrame(host, visible = false)
        val text = ui.onAllNodesWithText(intro, substring = true, useUnmergedTree = true)
        val card = ui.onAllNodesWithTag("work-process-surface", useUnmergedTree = true)
        val identity = ui.onNodeWithTag("reply-identity:${initial.listKey}", useUnmergedTree = true)
        ui.waitUntil(10_000) { text.fetchSemanticsNodes().size == 1 }
        val dir = File(activity.getExternalFilesDir(null), "visual-diagnostics/anchor-${delta.length}")
        check(dir.mkdirs() || dir.isDirectory)
        fun snapshot(name: String) {
            val bitmap = captureScreenNode(host, advanceAnimationClock = false).asAndroidBitmap()
            File(dir, "$name.png").outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        }
        ui.mainClock.autoAdvance = false
        try {
            fun frame() {
                ui.mainClock.advanceTimeByFrame()
                ui.waitForIdle()
                awaitNativeWindowDraw(activity.window.decorView)
            }
            repeat(32) { frame() }
            snapshot("before")
            val samples = mutableListOf("frame,identityY,bodyY,cardHeight")
            fun sample(index: Int) {
                val header = identity.fetchSemanticsNode().layoutInfo.coordinates.positionInRoot().y
                val body = text.fetchSemanticsNodes().singleOrNull()?.layoutInfo?.coordinates?.positionInRoot()?.y
                val height = card.fetchSemanticsNodes().singleOrNull()?.layoutInfo?.coordinates?.size?.height ?: 0
                samples += "$index,$header,$body,$height"
            }
            sample(0)
            ui.runOnUiThread { screen = screen.copy(turns = history + next, contentRevision = 1L) }
            repeat(80) { i ->
                if (i == 10) ui.runOnUiThread { screen = screen.copy(turns = history + running, contentRevision = 2L) }
                frame()
                sample(i + 1)
                if (i == 1) snapshot("handoff")
            }
            snapshot("after")
            File(dir, "frames.csv").writeText(samples.joinToString("\n"))
            val positions = samples.drop(1).map { it.split(',') }
            val origin = positions.first()[2].toFloat()
            assertTrue("The tool must remain hidden before dispatch", positions.take(11).all { it[3] == "0" })
            assertTrue("Missing workflow height", positions.last()[3].toInt() > 0)
            assertTrue("The body must stay mounted and never move down: $samples", positions.all {
                val y = it[2].toFloatOrNull()
                y != null && y <= origin + 1f && (it[3] != "0" || y >= origin - 1f)
            })
            card.assertCountEquals(1)
            text.assertCountEquals(1)
            ui.onNodeWithText(intro + delta, useUnmergedTree = true).assertIsDisplayed()
        } finally { ui.mainClock.autoAdvance = true }
    }
}
