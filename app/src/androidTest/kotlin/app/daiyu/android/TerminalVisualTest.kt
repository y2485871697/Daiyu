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

    private fun frame(name: String, advance: Boolean = true, tag: String = "terminal-screen") {
        val bitmap = captureScreenNode(node(tag), advance).asAndroidBitmap()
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
                node("chat-welcome-icon").assertIsDisplayed().assertHasClickAction().performTouchInput { click() }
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
            node("icon-custom").scrollToVisible().performClick()
            awaitUniqueTag("icon-detail-sheet")
            frame("$id-detail", tag = "preview-dialog-viewport")
            node("pick-ink").scrollToVisible().performClick()
            awaitUniqueTag("icon-color-dialog")
            frame("$id-picker", tag = "icon-color-dialog")
            node("color-preset:2").scrollToVisible().performClick()
            node("color-apply").performClick()
            awaitVisualIdle()
            frame("$id-adjusted", tag = "preview-dialog-viewport")
            node("detail-cancel").performClick()
            awaitVisualIdle()
            node("icon-appearance-confirm").assertIsNotEnabled()
            node("icon-swatch:pair:2").scrollToVisible().performClick()
            node("icon-swatch:style:1").scrollToVisible().performClick()
            node("icon-appearance-confirm").assertIsEnabled()
            node("icon-preview:light").scrollToVisible().assertIsDisplayed()
            frame("$id-selected")
            node("icon-chat").scrollToVisible().performClick()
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
                ui.onNodeWithText("核对系统图标", substring = true).assertDoesNotExist()
                node("icon-custom").scrollToVisible().performClick()
                awaitUniqueTag("icon-detail-sheet")
                node("detail-reset").scrollToVisible().assertIsDisplayed()
                node("icon-system").assertDoesNotExist()
                ui.onNodeWithText("系统图标", substring = true).assertDoesNotExist()
                frame("$id-saved-detail", tag = "preview-dialog-viewport")
                node("detail-cancel").performClick()
                awaitVisualIdle()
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

    fun testStudioEntryToolbarAndSwipeUseTheAppearanceStack() {
        val coordinator = IconAppearanceCoordinator(activity, IconNotificationPort {})
        mainThread {
            activity.setContent {
                AgentAppTheme(AppearanceSettings(), true) {
                    app.daiyu.android.ui.navigation.PageBackGestureHost("appearance", true, true, false,
                        dispatchBack = { activity.onBackPressedDispatcher.onBackPressed() }, backTargetKey = "settings") {
                        AppearanceSettingsScreen(AppearanceSettings(), onChange = {}, onBack = {},
                            iconContent = { expanded, close -> IconAppearanceEditor(coordinator, expanded, close) })
                    }
                }
            }
        }
        val row = reveal("settings-row:图标", "外观与主题")
        frame("nav-0-appearance", tag = "page-back-host")
        val top = row.fetchSemanticsNode().boundsInRoot.top
        fun moving(tag: String) {
            ui.waitUntil(5000) {
                ui.mainClock.advanceTimeByFrame()
                ui.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
            }
        }
        ui.mainClock.autoAdvance = false
        try {
            row.performClick()
            moving("page-enter-previous")
            ui.mainClock.advanceTimeBy(96)
            frame("nav-1-enter", false, "page-back-host")
            val start = node("page-back-surface").fetchSemanticsNode().boundsInRoot.left
            ui.mainClock.advanceTimeBy(80)
            assertTrue(start > node("page-back-surface").fetchSemanticsNode().boundsInRoot.left)
            ui.mainClock.advanceTimeBy(700)
            frame("nav-2-editor", false, "page-back-host")
            node("icon-back").performClick()
            moving("page-back-departure")
            ui.mainClock.advanceTimeBy(80)
            frame("nav-3-return", false, "page-back-host")
            val first = node("page-back-departure").fetchSemanticsNode().boundsInRoot.left
            ui.mainClock.advanceTimeBy(80)
            assertTrue(node("page-back-departure").fetchSemanticsNode().boundsInRoot.left > first)
            ui.mainClock.advanceTimeBy(700)
            node("icon-appearance-editor").assertDoesNotExist()
            assertEquals(top, row.fetchSemanticsNode().boundsInRoot.top, 1f)
            row.performClick()
            moving("page-enter-previous")
            ui.mainClock.advanceTimeBy(800)
            node("page-back-host").performTouchInput {
                down(androidx.compose.ui.geometry.Offset(width * .08f, height * .34f))
                moveTo(androidx.compose.ui.geometry.Offset(width * .6f, height * .34f), 180)
            }
            ui.mainClock.advanceTimeByFrame()
            node("page-back-target").assertExists()
            frame("nav-4-swipe", false, "page-back-host")
            node("page-back-host").performTouchInput {
                moveTo(androidx.compose.ui.geometry.Offset(width * .93f, height * .34f), 110); up()
            }
            ui.mainClock.advanceTimeBy(1500)
            node("icon-appearance-editor").assertDoesNotExist()
            row.assertIsDisplayed()
            frame("nav-5-restored", false, "page-back-host")
        } finally { ui.mainClock.autoAdvance = true }
    }
}
