package app.daiyu.android

import android.view.KeyEvent
import androidx.activity.compose.setContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.ui.app.AgentAppTheme
import app.daiyu.android.ui.components.MiuixScaffoldPage
import app.daiyu.android.ui.screens.settings.rememberLinuxRootfsPanel
import java.io.File
import java.util.UUID

class WorkspaceEntryActionsActivityTest : WiredActivityTestCase() {
    private fun assertDeleteConfirmation(title: String) {
        awaitUniqueTag("dialog-confirm")
        ui.onNodeWithText(title).assertIsDisplayed()
        ui.onNodeWithText("将删除", substring = true).assertDoesNotExist()
        ui.onNodeWithContentDescription("关闭").assertDoesNotExist()
        node("dialog-cancel").assertIsDisplayed().assertIsEnabled().assertTextContains(instrumentation.targetContext.getString(R.string.action_cancel))
        node("dialog-confirm").assertIsDisplayed().assertIsEnabled().assertTextContains(instrumentation.targetContext.getString(R.string.action_delete))
    }

    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
    @Suppress("UNCHECKED_CAST")
    private fun retainedLongClickCallback(target: SemanticsNodeInteraction): () -> Unit {
        val callback = target.fetchSemanticsNode().layoutInfo.getModifierInfo().asSequence()
            .map { it.modifier }
            .filterIsInstance<androidx.compose.ui.platform.InspectableValue>()
            .filter { it.nameFallback == "combinedClickable" }
            .flatMap { it.inspectableElements }
            .single { it.name == "onLongClick" }.value
        return callback as () -> Unit
    }


    fun testRootfsProtectsSystemDirectoryAndUsesHorizontalActionRowsForUserDirectory() {
        val fixtureRoot = File(activity.filesDir, "workspace-actions-${UUID.randomUUID()}").apply { mkdir() }
        val rootfs = File(fixtureRoot, "rootfs").apply { mkdir() }
        File(rootfs, "etc").mkdir()
        val project = File(rootfs, "project").apply { mkdir() }
        File(project, "keep").writeText("keep")
        try {
            mainThread { activity.setContent { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                val panel = rememberLinuxRootfsPanel(rootfs)
                MiuixScaffoldPage("Rootfs文件测试", onBack = {}, actions = { panel.actions() }, content = panel.content)
            } } }
            awaitUniqueTag("linux-rootfs-entry:etc")
            reveal("linux-rootfs-entry:etc", "Rootfs文件测试").performTouchInput { longClick() }
            node("workspace-entry-action-sheet").assertDoesNotExist()
            ui.onNodeWithText("Rootfs 系统目录和符号链接不允许重命名或删除").assertIsDisplayed()
            assertTrue(File(rootfs, "etc").isDirectory)
            val retainedRow = retainedLongClickCallback(reveal("linux-rootfs-entry:project", "Rootfs文件测试"))
            realPauseResume(activity)
            awaitUniqueTag("linux-rootfs-entry:project")
            mainThread { retainedRow() }
            node("workspace-entry-action-sheet").assertDoesNotExist()
            ui.waitUntil(5_000) {
                ui.mainClock.advanceTimeByFrame()
                ui.onAllNodes(hasTestTag("linux-rootfs-entry:project") and isEnabled()).fetchSemanticsNodes().size == 1
            }
            reveal("linux-rootfs-entry:project", "Rootfs文件测试").performTouchInput { longClick() }
            awaitUniqueTag("workspace-entry-action:rename")
            val icon = ui.onNodeWithTag("workspace-entry-icon:rename", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
            val label = ui.onNodeWithTag("workspace-entry-label:rename", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
            val arrow = ui.onNodeWithTag("workspace-entry-chevron:rename", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
            assertTrue(icon.right <= label.left)
            assertTrue(label.right <= arrow.left)
            assertTrue(kotlin.math.abs(icon.center.y - arrow.center.y) < 2f)
            node("workspace-entry-action:cancel").assertDoesNotExist()
            node("preview-dialog-scrim").performTouchInput { click(Offset(center.x, 4f)) }
            node("workspace-entry-action-sheet").assertDoesNotExist()
            assertEquals("keep", File(project, "keep").readText())
            reveal("linux-rootfs-entry:project", "Rootfs文件测试").performTouchInput { longClick() }
            node("workspace-entry-action:rename").performClick()
            awaitUniqueTag("prompt-input")
            ui.onNodeWithContentDescription("关闭").assertDoesNotExist()
            node("prompt-input").performTextClearance()
            ui.onNodeWithText("文件夹名称").assertExists()
            node("prompt-input").performTextReplacement("renamed")
            node("dialog-confirm").performClick()
            awaitUniqueTag("linux-rootfs-entry:renamed")
            ui.onNodeWithText("条目已重命名").assertDoesNotExist()
            assertEquals("keep", File(rootfs, "renamed/keep").readText())
            reveal("linux-rootfs-entry:renamed", "Rootfs文件测试").performTouchInput { longClick() }
            node("workspace-entry-action:delete").performClick()
            assertDeleteConfirmation("删除这个文件夹？")
            node("dialog-cancel").performClick()
            assertTrue(File(rootfs, "renamed").isDirectory)
            reveal("linux-rootfs-entry:renamed", "Rootfs文件测试").performTouchInput { longClick() }
            node("workspace-entry-action:delete").performClick()
            assertDeleteConfirmation("删除这个文件夹？")
            node("dialog-confirm").performClick()
            ui.waitUntil(5_000) {
                !File(rootfs, "renamed").exists() &&
                    ui.onAllNodesWithTag("linux-rootfs-entry:renamed").fetchSemanticsNodes().isEmpty()
            }
            ui.onNodeWithText("条目已删除").assertDoesNotExist()
            assertTrue(File(rootfs, "etc").isDirectory)
        } finally { mainThread { activity.setContent {} }; fixtureRoot.deleteRecursively() }
    }

    fun testRootfsScrollsBeyondHundredEntriesAndParentStillShowsThem() {
        val fixtureRoot = File(activity.filesDir, "workspace-lazy-${UUID.randomUUID()}").apply { mkdir() }
        val rootfs = File(fixtureRoot, "rootfs").apply { mkdir() }
        val sub = File(rootfs, "sub").apply { mkdir() }
        repeat(110) { File(rootfs, "entry-${it.toString().padStart(3, '0')}").createNewFile() }
        try {
            mainThread { activity.setContent { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                val listState = androidx.compose.foundation.lazy.rememberLazyListState()
                val panel = rememberLinuxRootfsPanel(rootfs, onDirectoryChanged = { listState.requestScrollToItem(0) })
                MiuixScaffoldPage("Rootfs长目录测试", onBack = {}, listState = listState, content = panel.content)
            } } }
            awaitUniqueTag("linux-rootfs-entry:sub")
            ui.onNodeWithText("仅显示前 100 项", substring = true).assertDoesNotExist()
            node("linux-rootfs-entry:entry-109").assertDoesNotExist()
            val list = node("page:Rootfs长目录测试")
            for (index in listOf(99, 100, 109)) {
                val tag = "linux-rootfs-entry:entry-${index.toString().padStart(3, '0')}"
                list.performScrollToKey(tag)
                node(tag).assertIsDisplayed()
            }
            list.performScrollToKey("linux-rootfs-entry:sub")
            node("linux-rootfs-entry:sub").performClick()
            awaitUniqueTag("linux-file-empty-state")
            node("linux-rootfs-parent").performClick()
            awaitUniqueTag("linux-rootfs-entry:sub")
            list.performScrollToKey("linux-rootfs-entry:entry-109")
            node("linux-rootfs-entry:entry-109").assertIsDisplayed()
            assertTrue(sub.isDirectory)
        } finally { mainThread { activity.setContent {} }; fixtureRoot.deleteRecursively() }
    }

    fun testRealConversationPickerRenamesAndDeletesWithoutSavingBindings() {
        awaitControl("workspace readers idle") { !fixture.controller.dataBusy }
        val root = File(fixture.application.filesDir, "workspace").apply { mkdir() }
        val name = "actions-${UUID.randomUUID()}"
        val file = File(root, "$name.txt").apply { writeText("keep") }
        val renamed = File(root, "$name-renamed.txt")
        val folder = File(root, name).apply { mkdir() }
        File(folder, "child").writeText("remove")
        val before = fixture.database.workspaceBinding(null)
        try {
            awaitHostWindowFocus(activity)
            node("chat-workspace-gesture-area").performTouchInput { swipe(center, center + Offset(0f, -100f)) }
            awaitUniqueTag("workspace-add")
            node("workspace-add").performClick()
            awaitUniqueTag("workspace-file:$name.txt")
            node("workspace-file:$name.txt").performTouchInput { longClick() }
            node("workspace-entry-action:cancel").assertDoesNotExist()
            awaitNodeWindowFocus(node("workspace-entry-action:rename"))
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            node("workspace-entry-action-sheet").assertDoesNotExist()
            node("conversation-workspace-sheet").assertExists()
            node("workspace-save").assertIsEnabled()
            assertEquals(before, fixture.database.workspaceBinding(null))
            assertEquals("keep", file.readText())
            node("workspace-file:$name.txt").performTouchInput { longClick() }
            node("workspace-entry-action:rename").performClick()
            awaitUniqueTag("prompt-input")
            ui.onNodeWithContentDescription("关闭").assertDoesNotExist()
            node("prompt-input").performTextClearance()
            ui.onNodeWithText("文件夹名称").assertExists()
            node("prompt-input").performTextReplacement(renamed.name)
            node("dialog-confirm").performClick()
            awaitUniqueTag("workspace-file:${renamed.name}")
            assertFalse(file.exists())
            assertEquals("keep", renamed.readText())
            node("workspace-save").assertIsEnabled()
            assertEquals(before, fixture.database.workspaceBinding(null))
            node("workspace-folder:$name").performTouchInput { longClick() }
            node("workspace-entry-action:delete").performClick()
            assertDeleteConfirmation("删除这个文件夹？")
            node("dialog-cancel").performClick()
            assertEquals("remove", File(folder, "child").readText())
            assertEquals(before, fixture.database.workspaceBinding(null))
            node("workspace-folder:$name").performTouchInput { longClick() }
            node("workspace-entry-action:delete").performClick()
            assertDeleteConfirmation("删除这个文件夹？")
            node("dialog-confirm").performClick()
            ui.waitUntil(5_000) { !folder.exists() }
            ui.waitUntil(5_000) {
                ui.onAllNodes(hasTestTag("workspace-save") and isEnabled()).fetchSemanticsNodes().size == 1
            }
            node("workspace-save").assertIsEnabled()
            assertEquals(before, fixture.database.workspaceBinding(null))
            node("workspace-file:${renamed.name}").performTouchInput { longClick() }
            val retained = retainedClickCallback(node("workspace-entry-action:delete"))
            realPauseResume(activity)
            mainThread { retained() }
            assertTrue(renamed.isFile)
            node("dialog-confirm").assertDoesNotExist()
            node("workspace-cancel").performClick()
            assertEquals(before, fixture.database.workspaceBinding(null))
        } finally { file.delete(); renamed.delete(); folder.deleteRecursively() }
    }
}
