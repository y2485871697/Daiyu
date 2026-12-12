package app.daiyu.android.ui.screens.chat.conversation

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.daiyu.android.WiredActivityTestCase
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.ui.app.AgentAppTheme
import org.json.JSONObject

class BrowserToolFrameTest : WiredActivityTestCase() {
    private fun show(action: String, text: String, width: Dp = 240.dp) {
        val details = ToolCategoryDetails.project("browser", JSONObject().put("action", action).toString(),
            JSONObject().put("text", text).toString())
        mainThread { activity.setContent {
            AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                Box(Modifier.width(width)) { ToolCategoryContent("browser", details) }
            }
        } }
    }

    private fun frame(title: String) = ui.onNodeWithTag("browser-tool-frame:$title", useUnmergedTree = true)
    private fun preview(title: String) = ui.onNodeWithTag("browser-tool-preview:$title", useUnmergedTree = true)

    fun testShortNavigationAndBodyHaveInsetFramesWithoutClickActions() {
        show("navigate", "Navigated to https://example.invalid/\n  Title: 页面标题")
        val page = frame("页面信息").assertIsDisplayed().assertHasNoClickAction().fetchSemanticsNode().boundsInRoot
        val text = preview("页面信息").assertTextEquals("页面标题\n页面地址：https://example.invalid/")
            .fetchSemanticsNode().boundsInRoot
        assertTrue(page.left < text.left && page.right > text.right && page.top < text.top && page.bottom > text.bottom)
        ui.onNodeWithText("查看页面信息", useUnmergedTree = true).assertDoesNotExist()

        show("get_text", "网页正文很短\n[body offset=0 returned=6 total=20 next_offset=6; UTF-16 chars]")
        frame("网页正文").assertIsDisplayed().assertHasNoClickAction().performTouchInput { click() }
        preview("网页正文").assertTextEquals("网页正文很短")
        ui.onNodeWithText("仍有后续内容", useUnmergedTree = true).assertIsDisplayed().assertHasNoClickAction()
        ui.onNodeWithTag("tool-output-dialog").assertDoesNotExist()
    }

    fun testNarrowBrowserBodyOpensFromFrameWhenWrappingTruncatesIt() {
        val text = "这段网页正文在窄屏上会自动换行。".repeat(8)
        assertFalse(toolOutputPreview(text).truncated)
        show("get_readable", text, width = 140.dp)
        ui.onNodeWithText("查看本次正文", useUnmergedTree = true).assertDoesNotExist()
        frame("网页正文").assertIsDisplayed().assertHasClickAction().performTouchInput { click() }
        ui.onNodeWithTag("tool-output-text", useUnmergedTree = true).assertTextEquals(text)
    }

    fun testNavigationPreviewOpensWhenTheReceiptContainsMoreLinesThanFit() {
        val text = "Navigated to https://example.invalid/\n  Title: 页面标题\n回执备注一\n回执备注二"
        show("navigate", text)
        frame("页面信息").assertIsDisplayed().assertHasClickAction().performClick()
        ui.onNodeWithTag("tool-output-text", useUnmergedTree = true)
            .assertTextEquals("页面标题\n页面地址：https://example.invalid/\n回执备注一\n回执备注二")
    }
}
