package app.daiyu.android.directmedia

import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import app.daiyu.android.MainActivity
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.data.model.AppearanceThemeMode
import app.daiyu.android.model.DirectMediaRoute
import app.daiyu.android.model.ProviderProtocol
import app.daiyu.android.ui.app.AgentAppTheme
import app.daiyu.android.ui.screens.chat.attachments.ComposerVideoAttachmentChip
import app.daiyu.android.ui.screens.chat.conversation.*
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class DirectMediaAppearanceTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    @Test fun testModelSwitchKeepsLabelsAndChangesOnlyTheMediaBackground() {
        var enabled by mutableStateOf(false)
        var dark by mutableStateOf(false)
        val refs = ComposerReferences(audioRef(byteArrayOf(1)) + "\n文件引用（未读取）：/storage/notes.txt").references
        val route = DirectMediaRoute.from(config(ProviderProtocol.RESPONSES).copy(catalogMediaInputs = null))
        ui.runOnUiThread { ui.activity.setContent {
            AgentAppTheme(AppearanceSettings(themeMode = if (dark) AppearanceThemeMode.DARK else AppearanceThemeMode.LIGHT), false) {
                CompositionLocalProvider(LocalDirectMediaRoute provides if (enabled) route else DirectMediaRoute.NONE) {
                    Column(Modifier.safeDrawingPadding().width(322.dp).testTag("media-scene")
                        .background(if (dark) Color(0xff19181e) else Color.White).padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        ComposerReferenceChips(refs, true) {}
                        ComposerVideoAttachmentChip(1, "视频 1 · 8 秒", canDirectVideo("video/mp4", 200L), true, {}) {
                            Box(Modifier.fillMaxSize().background(Color(0xff86859a)))
                        }
                        MessageReferenceChips(refs)
                    }
                }
            }
        } }
        for (night in listOf(false, true)) {
            ui.runOnUiThread { dark = night; enabled = false }
            ui.waitForIdle()
            fun pixels(tag: String = "media-scene") = ui.onNodeWithTag(tag, true).captureToImage()
                .asAndroidBitmap().copy(android.graphics.Bitmap.Config.ARGB_8888, false)
            val before = pixels()
            val ordinary = pixels("message-reference:1")
            val draft = pixels("chat-reference:0")
            val eligible = pixels("message-reference:0")
            ui.runOnUiThread { enabled = true }
            ui.waitForIdle()
            ui.onNodeWithTag("message-reference:0", true).assertIsDisplayed()
            ui.onNodeWithTag("chat-reference:0", true).assertIsDisplayed()
            ui.onAllNodesWithText("直传", substring = true).assertCountEquals(0)
            val after = pixels()
            assertEquals(before.width, after.width); assertEquals(before.height, after.height)
            assertFalse(before.sameAs(after))
            assertFalse(eligible.sameAs(pixels("message-reference:0")))
            assertTrue(ordinary.sameAs(pixels("message-reference:1")))
            assertFalse(draft.sameAs(pixels("chat-reference:0")))
            // Only the explicitly rendered fixture, never a screenshot of real chat history.
            val out = File(checkNotNull(ui.activity.getExternalFilesDir(null)), "visual-diagnostics/direct-media")
            check(out.mkdirs() || out.isDirectory)
            val theme = if (night) "dark" else "light"
            for ((name, bitmap) in listOf("ordinary" to before, "direct" to after)) {
                File(out, "$theme-$name.png").outputStream().use {
                    check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
                }
            }
        }
    }
}
