package app.daiyu.android.terminal

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import app.daiyu.android.WiredActivityTestCase
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.data.model.AppearanceThemeMode
import app.daiyu.android.ui.app.AgentAppTheme
import app.daiyu.android.ui.screens.terminal.TerminalScreenContent
import app.daiyu.android.ui.screens.terminal.TerminalTaskRow
import app.daiyu.android.ui.screens.terminal.TerminalTasksDialog
import java.util.concurrent.atomic.AtomicReference

class TerminalSheetLayoutTest : WiredActivityTestCase() {
    private val density = AtomicReference<Density>()
    private var tasksVisible by mutableStateOf(false)
    private var created = 0
    private var restarted = 0
    private var closed = 0
    private var selected = 0
    private var reads = 0
    private var stops = 0
    private var dismissed = 0
    private var busy by mutableStateOf(false)
    private var outputId by mutableStateOf<String?>(null)
    private var output by mutableStateOf("")

    private fun show(dark: Boolean = false, fontScale: Float = .9f, sessions: Int = 0, tasks: Int = 0) {
        tasksVisible = false
        created = 0; reads = 0; stops = 0; dismissed = 0
        restarted = 0; closed = 0; selected = 0
        busy = false; outputId = null; output = ""
        mainThread {
            activity.setContent {
                val platform = LocalDensity.current
                BoxWithConstraints {
                    val fixtureDensity = Density(platform.density * maxWidth.value / 370.6f, fontScale)
                    CompositionLocalProvider(LocalDensity provides fixtureDensity) {
                        AgentAppTheme(AppearanceSettings(themeMode = if (dark) AppearanceThemeMode.DARK else AppearanceThemeMode.LIGHT),
                            applyInterfaceScale = false) {
                            density.set(LocalDensity.current)
                            val entries = List(sessions) { index -> TerminalSessionEntry(
                                "session-$index", true, null, "Android 会话 $index · " + "很长的名称".repeat(8),
                                TerminalEnvironmentState(phase = "RUNNING", ownsResources = true, acceptsInput = true)) }
                            TerminalScreenContent(TerminalWorkspaceState(true, false, null, entries, TerminalLinuxState()),
                                onCreateSession = { created++ }, onSend = { _, _ -> error("Unexpected execution") },
                                onSelectEnvironment = {}, onSelectSession = { selected++ }, onRestart = { restarted++ }, onClose = { closed++ },
                                onStop = {}, onResize = { _, _, _ -> }, onSimple = {}, onBack = {}, onOpenEnvironment = {},
                                onOpenTasks = { tasksVisible = true })
                            if (tasksVisible) TerminalTasksDialog(busy, List(tasks) { index -> TerminalTaskRow(
                                "command-$index-" + "long-command-".repeat(12), "后台任务 · 状态摘要",
                                onRead = { reads++; outputId = "task-$index"; output = "日志 $index\n".repeat(100) },
                                onStop = if (index == 0) ({ stops++ }) else null, id = "task-$index") }, output, null,
                                onDismiss = { dismissed++; tasksVisible = false }, outputId = outputId)
                        }
                    }
                }
            }
        }
    }

    private fun pressBackAndWait() {
        awaitNodeWindowFocus(node("assistant-sheet"))
        instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
        awaitVisualIdle()
    }

    private fun tagged(tag: String) = ui.onNodeWithTag(tag, useUnmergedTree = true)
    private fun assertNoCloseIcon() {
        ui.onNodeWithContentDescription("关闭", useUnmergedTree = true).assertDoesNotExist()
    }

    private fun assertFooter() {
        assertNoCloseIcon()
        awaitDialogEnter(tagged("assistant-sheet"))
        val sheetNode = tagged("assistant-sheet").fetchSemanticsNode()
        val footerNode = tagged("assistant-sheet-footer").fetchSemanticsNode()
        val createNode = node("terminal-create-session").fetchSemanticsNode()
        val (sheet, footer, create) = ui.runOnIdle {
            Triple(sheetNode.boundsInRoot, footerNode.boundsInRoot, createNode.boundsInRoot)
        }
        assertTrue("Filled button must be at least 48dp", create.height >= 48f * density.get().density - 1f)
        assertTrue("Create must stay inside footer: create=$create footer=$footer sheet=$sheet",
            create.top >= footer.top && create.bottom <= footer.bottom)
        assertTrue(footer.bottom <= sheet.bottom)
        assertTrue(create.left >= sheet.left && create.right <= sheet.right)
        node("terminal-create-session").assertIsDisplayed()
    }

    fun testEmptySessionCreateHasFullButtonHeightAndUsesRealCallback() {
        for (dark in listOf(false, true)) for (fontScale in listOf(.9f, 1.3f)) {
            show(dark, fontScale)
            node("terminal-sessions").performClick()
            ui.onNodeWithText("暂无会话").assertIsDisplayed()
            assertFooter()
            node("terminal-create-session").assertIsEnabled().performClick()
            node("terminal-sessions-dialog").assertDoesNotExist()
            ui.runOnIdle { assertEquals(1, created); assertEquals(0, reads); assertEquals(0, stops) }
        }
    }

    fun testFullSessionListScrollsWithoutMovingOrEnablingCreate() {
        for (dark in listOf(false, true)) for (fontScale in listOf(.9f, 1.3f)) {
            show(dark, fontScale, sessions = 6)
            node("terminal-sessions").performClick()
            assertFooter()
            node("terminal-create-session").assertIsNotEnabled()
            val before = tagged("assistant-sheet-footer").fetchSemanticsNode().boundsInRoot
            node("terminal-session-list").performScrollToIndex(5)
            ui.mainClock.advanceTimeByFrame()
            ui.waitForIdle()
            node("terminal-close:session-5").assertIsDisplayed().assertIsEnabled()
            assertEquals(before, tagged("assistant-sheet-footer").fetchSemanticsNode().boundsInRoot)
            assertFooter()
            pressBackAndWait()
            node("terminal-sessions-dialog").assertDoesNotExist()
            ui.runOnIdle { assertEquals(0, created) }
        }
    }

    fun testSessionActionsKeepFullTouchAreaWithoutSelectingTheCard() {
        for (dark in listOf(false, true)) for (fontScale in listOf(.9f, 1.3f)) {
            show(dark, fontScale, sessions = 1)
            node("terminal-sessions").performClick()
            assertFooter()
            for (tag in listOf("terminal-restart:session-0", "terminal-close:session-0")) {
                val bounds = node(tag).fetchSemanticsNode().boundsInRoot
                assertTrue("Inline actions must retain a 48dp touch layout", bounds.height >= 48f * density.get().density - 1f)
            }
            node("terminal-restart:session-0").performTouchInput {
                click(androidx.compose.ui.geometry.Offset(center.x, 1f))
            }
            ui.runOnIdle { assertEquals(1, restarted); assertEquals(0, closed); assertEquals(0, selected) }
            node("terminal-sessions-dialog").assertIsDisplayed()
            node("terminal-close:session-0").performTouchInput {
                click(androidx.compose.ui.geometry.Offset(center.x, height - 1f))
            }
            ui.runOnIdle { assertEquals(1, restarted); assertEquals(1, closed); assertEquals(0, selected) }
            node("terminal-sessions-dialog").assertIsDisplayed()
            node("preview-dialog-scrim").performTouchInput { click(androidx.compose.ui.geometry.Offset(4f, 4f)) }
            node("terminal-sessions-dialog").assertDoesNotExist()
        }
    }

    fun testTaskSheetRetainsLogControlsBusyGatesAndDismissal() {
        for (dark in listOf(false, true)) for (fontScale in listOf(.9f, 1.3f)) {
            show(dark, fontScale, tasks = 20)
            node("terminal-tasks").performClick()
            assertNoCloseIcon()
            tagged("assistant-sheet-footer").assertDoesNotExist()
            node("terminal-task-read:0").assertHeightIsAtLeast(48.dp).performTouchInput {
                click(androidx.compose.ui.geometry.Offset(center.x, 1f))
            }
            node("terminal-task-output").assertIsDisplayed()
            node("terminal-task-stop:0").assertHeightIsAtLeast(48.dp).performTouchInput {
                click(androidx.compose.ui.geometry.Offset(center.x, height - 1f))
            }
            ui.runOnIdle { assertEquals(1, reads); assertEquals(1, stops); busy = true }
            node("terminal-task-stop:0").assertIsNotEnabled()
            node("terminal-task-read:0").assertIsEnabled().performClick()
            node("terminal-task-output").assertDoesNotExist()
            node("terminal-task-read:0").assertIsNotEnabled()
            ui.runOnIdle { busy = false }
            node("terminal-task-list").performScrollToIndex(19)
            ui.mainClock.advanceTimeByFrame()
            ui.waitForIdle()
            node("terminal-task-read:19").assertIsDisplayed()
            node("terminal-task-stop:19").assertDoesNotExist()
            assertNoCloseIcon()
            pressBackAndWait()
            node("terminal-tasks-dialog").assertDoesNotExist()
            ui.runOnIdle { assertEquals(1, dismissed); assertEquals(1, reads); assertEquals(1, stops) }
        }
    }

    fun testLoadingTaskSheetShowsProgressInsteadOfBlankOrEmpty() {
        show()
        ui.runOnIdle { busy = true }
        node("terminal-tasks").performClick()
        awaitDialogEnter(tagged("assistant-sheet"))
        ui.onNodeWithText("正在加载任务…").assertIsDisplayed()
        ui.onNodeWithText("暂无后台任务").assertDoesNotExist()
        val folder = java.io.File(activity.getExternalFilesDir(null), "visual-diagnostics/terminal-history").apply { mkdirs() }
        val image = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            java.io.File(folder, "loading.png").outputStream().use {
                check(image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally { image.recycle() }
        ui.runOnIdle { busy = false }
        awaitVisualIdle()
        ui.onNodeWithText("暂无后台任务").assertIsDisplayed()
        ui.onNodeWithText("正在加载任务…").assertDoesNotExist()
    }

    fun testEmptyTaskSheetClosesFromScrimAndBackWithoutStartingAnything() {
        show(tasks = 0)
        node("terminal-tasks").performClick()
        assertNoCloseIcon()
        ui.onNodeWithText("暂无后台任务").assertIsDisplayed()
        node("preview-dialog-scrim").performTouchInput { click(androidx.compose.ui.geometry.Offset(4f, 4f)) }
        node("terminal-tasks-dialog").assertDoesNotExist()
        node("terminal-tasks").performClick()
        assertNoCloseIcon()
        pressBackAndWait()
        node("terminal-tasks-dialog").assertDoesNotExist()
        ui.runOnIdle { assertEquals(2, dismissed); assertEquals(0, reads); assertEquals(0, stops); assertEquals(0, created) }
    }
}
