package app.daiyu.android

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import app.daiyu.android.appearance.IconAppearanceCoordinator
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.data.model.AppearanceThemeMode
import app.daiyu.android.domain.appearance.IconNotificationPort
import app.daiyu.android.ui.app.AgentAppTheme
import app.daiyu.android.ui.screens.chat.conversation.*
import app.daiyu.android.ui.screens.settings.AppearanceSettingsScreen
import app.daiyu.android.ui.screens.settings.IconAppearanceEditor
import java.io.File

/** Capture real window pixels from the production composables, using an empty local fixture. */
class TerminalVisualTest : WiredActivityTestCase(object : MotionDurationScale {
    override val scaleFactor = 1f
}) {
    override val requiresWindowDraw = true

    private fun frame(name: String, advance: Boolean = true) {
        val bitmap = captureScreenNode(node("terminal-screen"), advance).asAndroidBitmap()
        val dir = File(checkNotNull(activity.getExternalFilesDir(null)), "visual-diagnostics/terminal")
        check(dir.isDirectory || dir.mkdirs())
        File(dir, "$name.png").outputStream().use {
            check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
        }
    }

    fun testRenderedChatTransitionAndAppearance() {
        val page = "外观与主题"
        val coordinator = IconAppearanceCoordinator(activity, IconNotificationPort {})
        for (night in listOf(false, true)) {
            val theme = AppearanceSettings(themeMode = if (night) AppearanceThemeMode.DARK else AppearanceThemeMode.LIGHT)
            val id = if (night) "dark" else "light"
            mainThread {
                activity.setContent {
                    AgentAppTheme(theme, true) {
                        Box(Modifier.fillMaxSize().testTag("terminal-screen")) {
                            DaiyuChatScreen(ChatScreenState("新会话"), ChatScreenActions())
                        }
                    }
                }
            }
            awaitUniqueTag("chat-welcome")
            val greeting = ui.onNodeWithText("你好，我是代鱼").assertIsDisplayed().assertHasClickAction()
            frame("$id-chat")
            ui.mainClock.autoAdvance = false
            try {
                greeting.performClick()
                ui.mainClock.advanceTimeBy(160)
                frame("$id-motion", false)
                ui.mainClock.advanceTimeBy(560)
                greeting.assertDoesNotExist()
            } finally { ui.mainClock.autoAdvance = true }
            frame("$id-next")
            mainThread {
                activity.setContent {
                    AgentAppTheme(theme, true) {
                        Box(Modifier.fillMaxSize().testTag("terminal-screen")) {
                            AppearanceSettingsScreen(theme, onChange = {}, onBack = {},
                                iconContent = { expanded -> IconAppearanceEditor(coordinator, expanded) })
                        }
                    }
                }
            }
            reveal("settings-row:图标", page).performClick()
            awaitUniqueTag("icon-appearance-editor")
            reveal("icon-appearance-confirm", page).assertIsDisplayed()
            frame("$id-editor")
            reveal("icon-swatch:light:2", page).performClick()
            reveal("icon-swatch:dark:1", page).performClick()
            reveal("icon-appearance-confirm", page).assertIsEnabled()
            frame("$id-selected")
            reveal("icon-preview:light", page).assertIsDisplayed()
            frame("$id-preview")
        }
    }
}
