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
                                iconContent = { expanded, close -> IconAppearanceEditor(coordinator, expanded, close) })
                        }
                    }
                }
            }
            reveal("settings-row:图标", page).performClick()
            awaitUniqueTag("icon-appearance-editor")
            node("icon-appearance-confirm").assertIsDisplayed()
            frame("$id-editor")
            node("icon-swatch:pair:2").performScrollTo().performClick()
            node("icon-swatch:style:1").performScrollTo().performClick()
            node("icon-appearance-confirm").assertIsEnabled()
            node("icon-preview:light").performScrollTo().assertIsDisplayed()
            frame("$id-selected")
            node("icon-chat").performScrollTo().performClick()
            ui.onNodeWithText("你好，我是代鱼").assertIsDisplayed()
            frame("$id-preview")
            node("icon-back").performClick()
            val original = coordinator.store.load()
            val before = app.daiyu.android.appearance.iconSurfaceSnapshot(activity)
            try {
                node("icon-appearance-confirm").performClick()
                ui.waitForIdle()
                assertEquals(1, coordinator.store.load().style)
                assertEquals(2, coordinator.store.load().darkPalette)
                node("icon-custom").performScrollTo().performClick()
                awaitUniqueTag("surface:桌面入口")
                node("surface:多项分享").performScrollTo()
                frame("$id-system")
                val after = app.daiyu.android.appearance.iconSurfaceSnapshot(activity)
                for (i in 1..4) {
                    assertEquals(after[i].label, "图像一致", after[i].result)
                    assertFalse(after[i].label, checkNotNull(after[i].bitmap).sameAs(checkNotNull(before[i].bitmap)))
                }
            } finally {
                mainThread { check(coordinator.saveAndApply(original).complete) }
            }
        }
    }
}
