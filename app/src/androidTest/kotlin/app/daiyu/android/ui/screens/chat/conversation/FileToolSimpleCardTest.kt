package app.daiyu.android.ui.screens.chat.conversation

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import app.daiyu.android.WiredActivityTestCase
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.ui.app.AgentAppTheme
import org.json.JSONObject

class FileToolSimpleCardTest : WiredActivityTestCase() {
    private fun show(arguments: String, result: String) {
        val details = ToolCategoryDetails.project("files", arguments, result,
            toolName = "read_text_file")
        mainThread { activity.setContent {
            AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                Box { ToolCategoryContent("files", details) }
            }
        } }
    }

    fun testReadFileCardHidesUriAndTechnicalReadScope() {
        val args = JSONObject().put("uri", "content://provider/document/primary%3ADownload%2Fnotes.txt")
            .put("offset_bytes", 0).toString()
        val result = JSONObject().put("ok", true).put("data", JSONObject()
            .put("name", "notes.txt").put("scope", "explicit_content_uri_grant")
            .put("mime_type", "text/plain").put("text", "Hello from the file")).toString()
        show(args, result)
        ui.onNodeWithText("notes.txt", useUnmergedTree = true).assertIsDisplayed()
        ui.onNodeWithText("Hello from the file", useUnmergedTree = true).assertIsDisplayed()
        ui.onNodeWithText("content://provider/document/primary%3ADownload%2Fnotes.txt", useUnmergedTree = true).assertDoesNotExist()
        ui.onNodeWithText("explicit_content_uri_grant", useUnmergedTree = true).assertDoesNotExist()
        ui.onNodeWithText("text/plain", useUnmergedTree = true).assertDoesNotExist()
    }

    fun testLongFileContentCanOpenWithoutExtraContinuationLabel() {
        val text = (1..8).joinToString("\n") { "file line $it" }
        val result = JSONObject().put("ok", true).put("data", JSONObject()
            .put("name", "notes.txt").put("text", text)).toString()
        show("{}", result)
        ui.onNodeWithTag("tool-document:", useUnmergedTree = true).assertHasClickAction().performClick()
        ui.onNodeWithTag("tool-output-text", useUnmergedTree = true).assertTextEquals(text)
        ui.onNodeWithText("仍有后续内容", useUnmergedTree = true).assertDoesNotExist()
    }
}
