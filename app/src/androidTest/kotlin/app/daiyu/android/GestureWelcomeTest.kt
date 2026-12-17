package app.daiyu.android

import androidx.activity.compose.setContent
import androidx.compose.runtime.*
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.ui.app.AgentAppTheme
import app.daiyu.android.ui.screens.chat.FirstGestureGuide
import app.daiyu.android.ui.screens.chat.GuideStep
import app.daiyu.android.ui.screens.chat.conversation.*

class GestureWelcomeTest : WiredActivityTestCase(object : MotionDurationScale {
    override val scaleFactor = 1f
}) {
    fun testWelcomeTracksFirstSubmissionNotTypingOrLoading() {
        val empty = ChatScreenState("代鱼")
        var state by mutableStateOf(empty.copy(historyReady = false))
        mainThread {
            activity.setContent {
                AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                    DaiyuChatScreen(state, ChatScreenActions())
                }
            }
        }
        node("chat-welcome").assertDoesNotExist()
        mainThread { state = empty }
        ui.onNodeWithText("你好，我是代鱼").assertIsDisplayed().assertHasClickAction().performClick()
        ui.waitForIdle()
        ui.onNodeWithText("你好，我是代鱼").assertDoesNotExist()
        node("chat-welcome").assertIsDisplayed()
        val line = ui.onNode(hasAnyAncestor(hasTestTag("chat-welcome")) and hasClickAction() and
            SemanticsMatcher.keyIsDefined(SemanticsProperties.Text))
        val afterText = line.fetchSemanticsNode().config[SemanticsProperties.Text].single().text
        node("chat-welcome-icon").assertIsDisplayed().assertHasClickAction().performTouchInput { click() }
        ui.waitForIdle()
        line.assertIsDisplayed().assertHasClickAction()
        ui.onNodeWithText(afterText).assertDoesNotExist()
        ui.onNodeWithText("你好，我是代鱼").assertDoesNotExist()
        mainThread { state = empty.copy(composer = ComposerUi(text = "输入中")) }
        node("chat-welcome").assertIsDisplayed()
        ui.mainClock.autoAdvance = false
        try {
            ui.runOnUiThread { state = empty.copy(submissionPreview = ChatSubmissionPreview("pending", "第一条")) }
            ui.mainClock.advanceTimeBy(90)
            node("chat-welcome").assertExists()
            node("chat-welcome-icon").assertDoesNotExist()
            ui.onAllNodes(hasAnyAncestor(hasTestTag("chat-welcome")) and hasClickAction()).assertCountEquals(0)
            ui.mainClock.advanceTimeBy(420)
            node("chat-welcome").assertDoesNotExist()
        } finally { ui.mainClock.autoAdvance = true }
        mainThread { state = empty.copy(turns = listOf(ChatTurnUi.User("one", "第一条"))) }
        node("chat-welcome").assertDoesNotExist()
        mainThread { state = empty.copy(conversationKey = "next") }
        node("chat-welcome").assertIsDisplayed()
        assertFalse(empty.copy(indexedPrefixSize = 1).showChatWelcome())
        assertFalse(empty.copy(acceptedMediaPreviews = listOf(ChatSubmissionPreview("photo"))).showChatWelcome())
        assertFalse(empty.copy(localSendFailure = LocalSendFailure("id", "failed")).showChatWelcome())
    }

    fun testAllSevenStepsAndFinish() {
        var open by mutableStateOf(true)
        mainThread {
            activity.setContent {
                AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                    if (open) FirstGestureGuide { open = false }
                }
            }
        }
        assertEquals(7, GuideStep.entries.size)
        for (step in GuideStep.entries) {
            node("guide-title").assertTextEquals(step.title)
            node("guide-replay").performClick()
            ui.mainClock.advanceTimeBy(6600)
            when (step) {
                GuideStep.STOP -> {
                    ui.onNodeWithText("任务进行中").assertExists()
                    node("guide-target").performTouchInput { longClick() }
                }
                GuideStep.PICKER -> node("guide-target").performClick()
                GuideStep.WORKSPACE -> node("guide-target").performTouchInput { swipeUp() }
                else -> node("guide-target").performSemanticsAction(SemanticsActions.OnLongClick) { assertTrue(it()) }
            }
            when (step) {
                GuideStep.STOP -> {
                    ui.onNodeWithText("任务已停止").assertExists()
                    node("guide-replay").performClick()
                    ui.mainClock.advanceTimeBy(6600)
                    ui.onNodeWithText("任务进行中").assertExists()
                    node("guide-target").performClick()
                    ui.onNodeWithText("任务已暂停").assertExists()
                    node("guide-target").performClick()
                    ui.onNodeWithText("任务进行中").assertExists()
                    node("guide-target").performClick()
                    ui.onNodeWithText("任务已暂停").assertExists()
                    node("guide-target").performSemanticsAction(SemanticsActions.OnLongClick) { assertTrue(it()) }
                    ui.onNodeWithText("任务已停止").assertExists()
                }
                GuideStep.WORKSPACE, GuideStep.VOICE, GuideStep.AGENT, GuideStep.CALL -> node("guide-result").assertExists()
                else -> node("guide-target").assertExists()
            }
            node("guide-next").performClick()
        }
        node("first-guide").assertDoesNotExist()
        assertFalse(open)
    }
}
