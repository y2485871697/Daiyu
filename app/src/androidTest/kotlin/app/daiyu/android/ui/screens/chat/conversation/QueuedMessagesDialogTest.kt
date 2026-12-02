package app.daiyu.android.ui.screens.chat.conversation

import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import app.daiyu.android.WiredActivityTestCase
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.ui.app.AgentAppTheme

class QueuedMessagesDialogTest : WiredActivityTestCase() {
    fun testHeaderOpensThemedQueueWithMediaAndReferencesAndCancelsOnlyChosenCard() {
        var rows by mutableStateOf(listOf(
            QueuedMessageUi("one", "追加一", listOf("图片 1 · 8 × 8", "视频 1 · 8 × 8 · 1 秒", "文件 · a.txt", "目录 · src")),
            QueuedMessageUi("two", "追加二")))
        val cancelled = mutableListOf<String>()
        var sends = 0
        mainThread { activity.setContent {
            AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                DaiyuChatScreen(ChatScreenState("Queue", composer = ComposerUi(phase = ComposerPhase.RUNNING,
                    supplementAvailable = true, queuedMessages = rows)), ChatScreenActions(
                    onSend = { sends++ }, onSupplement = { sends++; true },
                    onCancelQueuedSupplement = { id -> cancelled += id; rows = rows.filterNot { it.id == id } }))
            }
        } }
        ui.onNodeWithTag("queued-messages-open").assertIsDisplayed().performClick()
        ui.onNode(hasText("排队消息") and hasAnyAncestor(hasTestTag("assistant-sheet-heading"))).assertIsDisplayed()
        ui.onNodeWithText("追加一").assertIsDisplayed()
        for (label in listOf("图片 1 · 8 × 8", "视频 1 · 8 × 8 · 1 秒", "文件 · a.txt", "目录 · src"))
            ui.onNodeWithText(label).assertExists()
        ui.onNodeWithTag("queued-message-cancel:one").performClick()
        ui.onNodeWithTag("queued-message:one").assertDoesNotExist()
        ui.onNodeWithTag("queued-message:two").assertExists()
        assertEquals(listOf("one"), cancelled)
        ui.onNodeWithTag("queued-messages-done").performClick()
        ui.onNodeWithTag("queued-messages-list").assertDoesNotExist()
        ui.onNodeWithTag("queued-messages-open").performClick()
        ui.onNodeWithTag("queued-message:two").assertExists()
        assertEquals(0, sends)
        assertEquals(0, fixture.opens.get())
    }

    fun testMediaOnlyDraftDuringRunUsesAppendInsteadOfPauseAndUnknownReceiptCannotCancel() {
        var appends = 0; var controls = 0; var cancels = 0
        mainThread { activity.setContent {
            AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                DaiyuChatScreen(ChatScreenState("Queue", composer = ComposerUi(phase = ComposerPhase.RUNNING,
                    supplementAvailable = true, imageSendAvailable = true,
                    queuedMessages = listOf(QueuedMessageUi("unknown", "保留", status = "接入结果未确认", cancellable = false)))),
                    ChatScreenActions(onSupplement = { assertEquals("", it); appends++; true },
                        onPrimaryTap = { controls++ }, onCancelQueuedSupplement = { cancels++ }))
            }
        } }
        ui.onNodeWithTag("chat-send").assertIsEnabled().performClick()
        assertEquals(1, appends); assertEquals(0, controls)
        ui.onNodeWithTag("queued-messages-open").performClick()
        ui.onNodeWithTag("queued-message-cancel:unknown").assertIsNotEnabled()
        assertEquals(0, cancels); assertEquals(0, fixture.opens.get())
    }
}
