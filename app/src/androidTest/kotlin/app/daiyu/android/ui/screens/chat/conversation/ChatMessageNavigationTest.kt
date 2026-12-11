package app.daiyu.android.ui.screens.chat.conversation

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import app.daiyu.android.WiredActivityTestCase
import app.daiyu.android.data.model.AppearanceMessageNavigationSide
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.ui.app.AgentAppTheme

class ChatMessageNavigationTest : WiredActivityTestCase() {
    fun testNavigationAppearsOnSwipeStepsByMessageAndReturnsToEnds() {
        val appearance = mutableStateOf(AppearanceSettings())
        val turns = List(30) { ChatTurnUi.User("navigation-$it", "消息 $it") }
        mainThread { activity.setContent {
            AgentAppTheme(appearance.value, applyInterfaceScale = false) {
                Box(Modifier.size(300.dp, 320.dp)) {
                    ChatMessageList(turns, ChatScreenActions(), scrollRequest = ChatScrollRequest(1))
                }
            }
        } }
        val list = ui.onNodeWithTag("chat-messages")
        val controls = ui.onNodeWithTag("chat-message-navigation", useUnmergedTree = true)
        fun action(tag: String) = ui.onNodeWithTag("chat-message-navigation:$tag")
        fun position(): ChatListReadingPosition {
            val read = list.fetchSemanticsNode().config[ChatListMeasurePosition]
            return ui.runOnIdle { read() }
        }
        ui.waitUntil(5_000) { list.fetchSemanticsNode().config.contains(ChatListMeasurePosition) }
        controls.assertDoesNotExist()
        list.performTouchInput { swipeDown() }
        action("previous").assertIsDisplayed()
        assertTrue(controls.fetchSemanticsNode().boundsInRoot.center.x > list.fetchSemanticsNode().boundsInRoot.center.x)
        val from = position().index
        assertTrue(from in 1 until turns.lastIndex)
        action("previous").performClick()
        assertEquals(from - 1, position().index)
        action("next").performClick()
        assertEquals(from, position().index)
        action("top").performClick()
        assertEquals(0, position().index)
        action("bottom").performClick()
        assertTrue(position().tailVisible)
        mainThread { appearance.value = appearance.value.copy(messageNavigationSide = AppearanceMessageNavigationSide.LEFT) }
        assertTrue(controls.fetchSemanticsNode().boundsInRoot.center.x < list.fetchSemanticsNode().boundsInRoot.center.x)
        mainThread { appearance.value = appearance.value.copy(messageNavigationEnabled = false) }
        list.performTouchInput { swipeDown() }
        controls.assertDoesNotExist()
    }
}
