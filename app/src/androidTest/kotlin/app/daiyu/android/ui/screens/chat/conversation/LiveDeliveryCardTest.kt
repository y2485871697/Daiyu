package app.daiyu.android.ui.screens.chat.conversation

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import app.daiyu.android.RunControlFixture
import app.daiyu.android.WiredActivityTestCase
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.delivery.*
import app.daiyu.android.domain.*
import app.daiyu.android.ui.app.AgentAppTheme
import java.io.File
import java.util.UUID

class LiveDeliveryCardTest : WiredActivityTestCase() {
    override val requiresWindowDraw: Boolean = true
    internal override fun createFixture() = RunControlFixture(instrumentation.targetContext,
        filesRoot = File(instrumentation.targetContext.filesDir, "delivery-test-${UUID.randomUUID()}"))

    private fun delivery(id: String, result: String?) =
        MessageBlock.Tool(ToolInvocation(ToolCallId(id), DELIVERY_TOOL, "{}"), result)

    private fun reply(owner: ConversationId, blocks: List<MessageBlock>, status: RunStatus = RunStatus.RUNNING) =
        ChatTurnMapper.map(listOf(Message(MessageId("reply"), owner, RunId("run"), "assistant", blocks, status)),
            confirmedToolError = { _, tool -> tool.result?.let { false } }).single() as ChatTurnUi.Assistant

    fun testOnlyAValidSuccessSplitsAndDoesNotReleasePendingText() {
        val raw = DeliveryFiles.encodeReceipt(listOf(DeliveryFile(DeliveryRequest("file.txt", ""), 1, "0".repeat(64))))
        val owner = ConversationId("chat")
        val step = reply(owner, listOf(delivery("a", raw))).workflowContent().delivery!!
        for (bad in listOf(step.copy(state = WorkStepState.FAILED), step.copy(state = WorkStepState.PENDING),
            step.copy(toolName = "unknown"), step.copy(deliveryReceipt = "{}"), step.copy(owner = null))) {
            assertTrue(bad.deliveredFiles.isEmpty())
        }
        val content = reply(owner, listOf(delivery("a", raw), MessageBlock.Text("p", "待确认"))).workflowContent()
        assertFalse(content.work!!.running)
        assertTrue(content.body.isEmpty())
        assertEquals(1, content.pending.size)
        assertEquals(1, content.admitAnswerTail(true).body.size)
        val scope = WorkflowVisualScope(false)
        scope.restoreWorkflowSnapshot("reply", content)
        assertFalse(scope.claimDelivery(step.renderKey))
        assertTrue(scope.claimDelivery("another-call"))
    }

    fun testReceiptMotionThenMoreWorkSecondDeliveryAndCompletion() {
        val owner = fixture.database.create(fixture.database.selectedAssistantId()).id
        val root = File(fixture.application.filesDir, "workspace/live").apply { mkdirs() }
        assertTrue(fixture.controller.saveWorkspaceOnWorker(owner, null, "private", root.path))
        fun register(name: String, text: String): String {
            File(root, name).writeText(text)
            return DeliveryFiles(activity.filesDir, root).register(listOf(DeliveryRequest(name, ""))) { false }
        }
        val one = delivery("first", register("设计说明.txt", "文件内容已核验"))
        val two = delivery("second", register("核对结果.txt", "检查完成"))
        val work = MessageBlock.Tool(ToolInvocation(ToolCallId("check"), "device_status", "{}"), "{}")
        val initial = work.copy(invocation = ToolInvocation(ToolCallId("prepare"), "device_time", "{}"))
        val first = reply(owner, listOf(initial, one))
        val tag = "delivery:${first.listKey}"
        var turn by mutableStateOf(reply(owner, listOf(initial, delivery("first", null))))
        var mount by mutableStateOf(0)
        mainThread { activity.setContent {
            AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                CompositionLocalProvider(LocalDeliveryCard provides { key, step ->
                    DeliveryCard(key, step, owner.value, activity.deliveryActions, true, true)
                }) {
                    androidx.compose.runtime.key(mount) {
                        Box(Modifier.fillMaxSize().padding(vertical = 32.dp).testTag("delivery-host")) {
                            ChatMessageList(listOf(turn), ChatScreenActions(), scrollRequest = ChatScrollRequest(1L))
                        }
                    }
                }
            }
        } }
        fun count(name: String) = ui.onAllNodesWithTag(name, useUnmergedTree = true).fetchSemanticsNodes().size
        fun save(name: String) {
            val image = captureScreenNode(ui.onNodeWithTag("delivery-host"), advanceAnimationClock = false)
            val dir = File(activity.getExternalFilesDir(null), "visual-diagnostics/live-delivery").apply { mkdirs() }
            File(dir, "$name.png").outputStream().use { image.asAndroidBitmap().compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        }
        ui.waitUntil(8_000) { count("work-process-header") == 1 }
        assertEquals(0, count(tag))
        ui.mainClock.autoAdvance = false
        try {
            mainThread { turn = first }
            ui.mainClock.advanceTimeBy(80)
            ui.waitForIdle()
            val progress = ui.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().config[ReplyEntranceProgress]
            assertTrue("entry progress ${progress()}", progress() > 0f && progress() < 1f)
            save("01-entrance")
            ui.mainClock.advanceTimeBy(600)
            ui.waitForIdle()
            assertEquals(1f, progress(), .001f)
        } finally { ui.mainClock.autoAdvance = true }
        ui.waitUntil(8_000) { count("tool-step-header:first") == 0 &&
            ui.onAllNodes(hasText("保存到手机") and isEnabled()).fetchSemanticsNodes().size == 1 }
        ui.onNodeWithTag(tag).assertIsDisplayed()
        save("02-receipt")
        mainThread { turn = reply(owner, listOf(initial, one, work)) }
        ui.waitUntil(8_000) { count("work-process-header") == 2 && count("tool-step-header:check") == 1 }
        val card = ui.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot
        val headers = ui.onAllNodesWithTag("work-process-header").fetchSemanticsNodes().sortedBy { it.boundsInRoot.top }
        assertTrue(headers.first().boundsInRoot.bottom <= card.top && card.bottom <= headers.last().boundsInRoot.top)
        save("03-continued")
        mainThread { turn = reply(owner, listOf(initial, one, work, two)) }
        ui.waitUntil(8_000) { count("tool-step-header:check") == 0 &&
            ui.onAllNodesWithText("保存到手机").fetchSemanticsNodes().size == 2 }
        save("04-second")
        mainThread { turn = reply(owner, listOf(initial, one, work, two, MessageBlock.Text("end", "文件均已交付。")), RunStatus.COMPLETED) }
        ui.waitUntil(8_000) { ui.onAllNodesWithText("文件均已交付。").fetchSemanticsNodes().isNotEmpty() }
        ui.onAllNodesWithText("保存到手机").assertCountEquals(2)
        save("05-complete")
        mainThread { mount++ }
        ui.waitUntil(8_000) { count(tag) == 1 }
        ui.onAllNodesWithText("保存到手机").assertCountEquals(2)
        ui.onNodeWithTag(tag, useUnmergedTree = true).assert(SemanticsMatcher.keyNotDefined(ReplyEntranceProgress))
        ui.waitUntil(8_000) { ui.onAllNodes(hasText("设计说明.txt") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("设计说明.txt").performClick()
        ui.waitUntil(8_000) { ui.onAllNodesWithText("文件内容已核验").fetchSemanticsNodes().isNotEmpty() }
    }
}
