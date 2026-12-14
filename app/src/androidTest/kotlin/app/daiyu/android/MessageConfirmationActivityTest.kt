package app.daiyu.android

import android.view.KeyEvent
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.data.model.AppearanceThemeMode
import app.daiyu.android.domain.*
import app.daiyu.android.ui.app.AgentAppTheme
import app.daiyu.android.ui.app.resolveAppearanceActions
import app.daiyu.android.ui.components.DaiyuConfirmDialog
import java.util.UUID

import kotlin.math.ceil
import kotlin.math.floor
import top.yukonga.miuix.kmp.theme.MiuixTheme

class MessageConfirmationActivityTest : WiredActivityTestCase() {
    override val requiresWindowDraw = true

    private fun seed(): Pair<Conversation, List<Message>> {
        val conversation = fixture.database.create("default")
        val suffix = UUID.randomUUID().toString()
        val messages = (0..1).flatMap { index ->
            val user = Message(MessageId("user-$index-$suffix"), conversation.id, RunId("run-$index-$suffix"),
                Message.USER_ROLE, listOf(MessageBlock.Text("body", "question $index")), RunStatus.COMPLETED)
            val answer = user.copy(id = MessageId("answer-$index-$suffix"), role = Message.ASSISTANT_ROLE,
                blocks = listOf(MessageBlock.Text("body", "answer $index")), status = RunStatus.RUNNING)
            fixture.database.send(user, answer)
            val completed = answer.copy(status = RunStatus.COMPLETED)
            fixture.database.save(completed)
            listOf(user, completed)
        }
        mainThread { activity.select(conversation) }
        val snapshot = MainActivity::class.java.getDeclaredField("messageActionSnapshot").apply { isAccessible = true }
        awaitControl("message snapshot ready") {
            !fixture.controller.dataBusy && snapshot.get(activity) != null
        }
        return conversation to messages
    }

    private fun openDelete(messages: List<Message>) {
        mainThread { retainedControls(activity).onDeleteTurn(messages[2].id.value) }
        val surface = "delete-confirm-dialog"
        awaitUniqueTag(surface)
        awaitNodeWindowFocus(node(surface))
        ui.onNodeWithText("删除这条消息及后面的内容？").assertIsDisplayed()
        assertActions("删除", instrumentation.targetContext.getString(R.string.action_cancel))
    }

    private fun assertActions(confirmText: String = "确定", cancelText: String = "取消") {
        ui.onAllNodesWithText(cancelText).assertCountEquals(1)
        ui.onAllNodesWithText(confirmText).assertCountEquals(1)
        ui.onAllNodesWithContentDescription("关闭").assertCountEquals(0)
        ui.onAllNodesWithTag("prompt-choice:0").assertCountEquals(0)
        ui.onAllNodesWithTag("prompt-choice:1").assertCountEquals(0)
        node("dialog-cancel").assertIsDisplayed().assertHeightIsAtLeast(44.dp)
        node("dialog-confirm").assertIsDisplayed().assertHeightIsAtLeast(44.dp)
        val cancel = node("dialog-cancel").fetchSemanticsNode().boundsInRoot
        val confirm = node("dialog-confirm").fetchSemanticsNode().boundsInRoot
        assertEquals(cancel.width, confirm.width, 1f)
        assertEquals(cancel.top, confirm.top, 1f)
        assertTrue(cancel.right < confirm.left)
    }

    private fun awaitClosed() {
        ui.waitUntil(5_000) {
            ui.mainClock.advanceTimeByFrame()
            ui.onAllNodesWithTag("dialog-confirm").fetchSemanticsNodes().isEmpty()
        }
    }

    fun testDeleteConfirmationCancelBackAndOutsideLeaveHistoryUnchanged() {
        val (_, messages) = seed()
        assertDismissalsLeaveHistoryUnchanged { openDelete(messages) }
    }

    fun testRegenerateCancelBackAndOutsideLeaveHistoryUnchanged() {
        val (_, messages) = seed()
        assertDismissalsLeaveHistoryUnchanged {
            mainThread { retainedControls(activity).onRegenerate(messages[1].id.value) }
            assertRegeneratePrompt()
        }
    }

    private fun assertRegeneratePrompt() {
        awaitUniqueTag("regenerate-confirm-dialog")
        awaitNodeWindowFocus(node("regenerate-confirm-dialog"))
        node("regenerate-confirm-icon").assertIsDisplayed()
        val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        node("regenerate-confirm-title").assertTextEquals("重新生成将删除后续所有消息")
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        assertEquals(1, layouts.single().lineCount)
        assertFalse(layouts.single().hasVisualOverflow)
        assertActions("确认", instrumentation.targetContext.getString(R.string.action_cancel))
    }

    private fun assertDismissalsLeaveHistoryUnchanged(open: () -> Unit) {
        val before = fixture.database.exportBackup()
        for (action in listOf("cancel", "back", "outside")) {
            open()
            when (action) {
                "cancel" -> node("dialog-cancel").performTouchInput { click() }
                "back" -> instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                "outside" -> node("preview-dialog-viewport").performTouchInput { click(Offset(2f, 2f)) }
            }
            awaitClosed()
            assertEquals(before, fixture.database.exportBackup())
            assertEquals(0, fixture.opens.get())
        }
    }

    fun testDeleteConfirmKeepsEarlierMessagesAndCommitsOnce() {
        val (conversation, messages) = seed()
        openDelete(messages)
        val oldConfirm = node("dialog-confirm").fetchSemanticsNode().config[SemanticsActions.OnClick].action
        node("dialog-confirm").performTouchInput { click() }
        mainThread { oldConfirm?.invoke() }
        awaitClosed()
        awaitControl("delete completed") {
            !fixture.controller.dataBusy && fixture.database.messages(conversation.id).size == 2
        }
        assertEquals(messages.take(2), fixture.database.messages(conversation.id).map { it.second })
        assertEquals(0, fixture.opens.get())
    }

    fun testRegenerateButtonMakesOneRequestAndTruncatesLaterMessagesOnlyAfterConfirmation() {
        val (conversation, messages) = seed()
        fixture.session("direct replacement", held = false)
        val answer = messages[1]
        val key = app.daiyu.android.timeline.TimelineAnchor(conversation.id.value,
            answer.runId.value, answer.id.value, 0).listKey
        val button = "message-regenerate:$key"
        ui.onNodeWithTag("chat-messages").performScrollToIndex(1)
        awaitUniqueTag(button)
        node(button).assertIsEnabled().performClick()
        assertRegeneratePrompt()
        // Rebuild the real action binding while the original confirmation is still displayed.
        mainThread { repeat(2) { retainedControls(activity) } }
        assertEquals(messages, fixture.database.messages(conversation.id).map { it.second })
        assertEquals(0, fixture.opens.get())
        val oldConfirm = node("dialog-confirm").fetchSemanticsNode().config[SemanticsActions.OnClick].action
        node("dialog-confirm").performClick()
        mainThread { oldConfirm?.invoke() }
        awaitClosed()
        awaitControl("regeneration completed") {
            !fixture.controller.dataBusy && fixture.controller.active == null && fixture.opens.get() == 1
        }
        val stored = fixture.database.messages(conversation.id).map { it.second }
        assertEquals(2, stored.size)
        assertEquals(messages.first(), stored.first())
        assertFalse(stored.first().runId == stored.last().runId)
        assertTrue(stored.last().blocks.filterIsInstance<MessageBlock.Text>().any { it.text == "direct replacement" })
        assertEquals(1, fixture.opens.get())
    }

    fun testRegenerateOnlyConfirmUsesPrimaryColorInBothThemes() {
        for (dark in listOf(false, true)) {
            val mode = if (dark) AppearanceThemeMode.DARK else AppearanceThemeMode.LIGHT
            mainThread { activity.setContent {
                AgentAppTheme(AppearanceSettings(themeMode = mode), applyInterfaceScale = false) {
                    DaiyuConfirmDialog("重新生成将删除后续所有消息", "", "确认", destructive = false,
                        onConfirm = {}, onDismiss = {}, preview = true, regenerationAppearance = true)
                }
            } }
            assertRegeneratePrompt()
            val primary = resolveAppearanceActions(dark).primary
            val red = Color(if (dark) 0xFFCB6B70 else 0xFFBB5358)
            fun matchingPixels(tag: String, expected: Color): Int {
                val pixels = captureScreenNode(node(tag)).toPixelMap()
                var count = 0
                for (y in 0 until pixels.height) for (x in 0 until pixels.width) {
                    if (near(pixels[x, y], expected)) count++
                }
                return count
            }
            assertTrue(matchingPixels("regenerate-confirm-icon", red) > 8)
            assertTrue(matchingPixels("dialog-confirm", primary) > 100)
            assertEquals(0, matchingPixels("dialog-cancel", primary))
        }
    }

    fun testThemePrimaryAndSecondaryMatchThePreviewInBothThemes() {
        for (dark in listOf(false, true)) {
            val appearance = AppearanceSettings(
                themeMode = if (dark) AppearanceThemeMode.DARK else AppearanceThemeMode.LIGHT,

            )
            mainThread { activity.setContent {
                AgentAppTheme(appearance, applyInterfaceScale = false) {
                    Box(Modifier.fillMaxSize().background(MiuixTheme.colorScheme.background)) {
                        DaiyuConfirmDialog("确认操作", "", "确定", destructive = false,
                            onConfirm = {}, onDismiss = {}, preview = true,
                            showCloseButton = false, secondaryCancel = true)
                    }
                }
            } }
            awaitUniqueTag("chat-selection-sheet")
            awaitNodeWindowFocus(node("chat-selection-sheet"))
            assertActions()
            assertButtonColors(dark)
        }
        assertEquals(0, fixture.opens.get())
    }

    private fun near(actual: Color, expected: Color) =
        kotlin.math.abs(actual.red - expected.red) < .025f &&
            kotlin.math.abs(actual.green - expected.green) < .025f &&
            kotlin.math.abs(actual.blue - expected.blue) < .025f

    private fun assertButtonColors(dark: Boolean) {
        val actions = resolveAppearanceActions(dark)
        val sheet = node("chat-selection-sheet")
        val pixels = captureScreenNode(sheet).toPixelMap()
        val sheetBounds = sheet.fetchSemanticsNode().boundsInRoot
        val cancelBounds = node("dialog-cancel").fetchSemanticsNode().boundsInRoot
        val confirmBounds = node("dialog-confirm").fetchSemanticsNode().boundsInRoot
        val originX = floor(sheetBounds.left)
        val originY = floor(sheetBounds.top)
        val leftX = ((sheetBounds.left + cancelBounds.left) * .5f - originX).toInt()
        val rightX = ((confirmBounds.right + sheetBounds.right) * .5f - originX).toInt()
        assertTrue(leftX >= 0 && rightX < pixels.width && leftX < rightX)
        for ((tag, background, foreground) in listOf(
            Triple("dialog-confirm", actions.primary, actions.onPrimary),
            Triple("dialog-cancel", actions.secondaryContainer, actions.onSecondary))) {
            val bounds = node(tag).fetchSemanticsNode().boundsInRoot
            val left = floor(bounds.left - originX).toInt()
            val top = floor(bounds.top - originY).toInt()
            val right = ceil(bounds.right - originX).toInt()
            val bottom = ceil(bounds.bottom - originY).toInt()
            assertTrue(left > leftX && right <= rightX)
            assertTrue(top >= 0 && bottom <= pixels.height && top < bottom)
            var fill = 0
            var text = 0
            for (y in top until bottom) for (x in left until right) {
                val underlay = lerp(pixels[leftX, y], pixels[rightX, y],
                    (x - leftX).toFloat() / (rightX - leftX))
                if (near(pixels[x, y], background.compositeOver(underlay))) fill++
                if (near(pixels[x, y], foreground)) text++
            }
            val area = (right - left) * (bottom - top)
            assertTrue("$tag uses its theme background; dark=$dark fill=$fill area=$area", fill > area * .35f)
            assertTrue("$tag uses its paired theme foreground; dark=$dark text=$text", text > 8)
        }
    }
}
