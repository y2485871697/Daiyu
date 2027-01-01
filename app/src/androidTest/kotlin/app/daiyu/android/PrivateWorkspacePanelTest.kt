package app.daiyu.android

import androidx.activity.compose.setContent
import app.daiyu.android.delivery.NamedFile
import app.daiyu.android.ui.screens.chat.conversation.fileMenuOptions
import androidx.compose.ui.test.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.ui.unit.dp
import app.daiyu.android.ui.screens.chat.conversation.ToolCardPresentations
import app.daiyu.android.ui.screens.chat.conversation.WorkStepRow
import app.daiyu.android.ui.screens.chat.conversation.WorkStepState
import app.daiyu.android.ui.screens.chat.conversation.WorkStepUi
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.ui.app.AgentAppTheme
import app.daiyu.android.ui.components.MiuixScaffoldPage
import app.daiyu.android.ui.screens.settings.rememberPrivateWorkspacePanel
import app.daiyu.android.workspace.PrivateWorkspaceFiles
import app.daiyu.android.workspace.PrivateWorkspacePaths
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

class PrivateWorkspacePanelTest : WiredActivityTestCase() {
    private fun assertDeleteConfirmation(title: String) {
        awaitUniqueTag("dialog-confirm")
        ui.onNodeWithText(title).assertIsDisplayed()
        ui.onNodeWithText("将删除", substring = true).assertDoesNotExist()
        ui.onNodeWithContentDescription("关闭").assertDoesNotExist()
        node("dialog-cancel").assertIsDisplayed().assertIsEnabled().assertTextEquals(activity.getString(R.string.action_cancel))
        node("dialog-confirm").assertIsDisplayed().assertIsEnabled().assertTextEquals(activity.getString(R.string.action_delete))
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


    fun testDeliveryPermissionFailureShowsReadableReasonInExpandedCard() {
        val name = "deliver_files"
        val display = ToolCardPresentations.presentForChat(name, """{"files":[{"path":"report.html"}]}""",
            """{"ok":false,"error":"delivery_file_permission_denied"}""")
        val step = WorkStepUi("denied", display.title, display.summary, WorkStepState.FAILED,
            toolName = name, category = display.category, sections = display.sections,
            categoryDetails = display.details, operationGlyph = display.operationGlyph)
        mainThread { activity.setContent {
            AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                Box(Modifier.systemBarsPadding().testTag("delivery-result").padding(16.dp)) { WorkStepRow(step) }
            }
        } }
        ui.onNodeWithTag("tool-step-header:denied").performClick()
        ui.onNodeWithText("代鱼没有读取权限，请检查文件和所在目录的权限").assertIsDisplayed()
        ui.onNodeWithText("本次调用未完成").assertDoesNotExist()
        val image = captureScreenNode(ui.onNodeWithTag("delivery-result"))
        val directory = File(activity.getExternalFilesDir(null), "visual-diagnostics/delivery").apply { mkdirs() }
        File(directory, "permission.png").outputStream().use {
            assertTrue(image.asAndroidBitmap().compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
        }
    }

    fun testFileMenuUsesDeliveryTypesWithoutSaveOrLocate() {
        val common = listOf("open", "share", "copy")
        for ((filename, expected) in listOf(
            "网页.HTM" to listOf("browse") + common,
            "说明.md" to listOf("preview") + common,
            "表格.csv" to listOf("preview") + common,
            "照片.png" to listOf("preview") + common,
            "文档.PDF" to listOf("preview") + common,
            "文档.docx" to listOf("preview") + common,
            "压缩包.zip" to listOf("preview") + common,
            "数据.bin" to common, "安装包.APK" to listOf("share", "copy"),
        )) {
            val file = object : NamedFile { override val name = filename }
            val selected = mutableListOf<String>()
            val options = fileMenuOptions(file) { selected.add(it.name.lowercase()) }
            assertEquals(filename, expected, options.map { it.id })
            options.forEach { it.onSelect() }
            assertEquals(filename, expected, selected)
            val card = fileMenuOptions(file, onSave = {}, onLocate = {}) {}.map { it.id }
            assertTrue(card.containsAll(listOf("save", "locate")))
            assertEquals(expected, card.filterNot { it == "save" || it == "locate" })
        }
    }

    fun testLongPressPreviewsPrivateTextAndRejectsReplacedEntry() {
        val root = File(instrumentation.targetContext.cacheDir, "menu-${UUID.randomUUID()}").apply { mkdir() }
        val paths = PrivateWorkspacePaths(root)
        val workspace = paths.ensureRoot()
        val original = File(workspace, "note.md").apply { writeText("工作区预览内容") }
        val access = PrivateWorkspaceFiles(paths)
        val gate = AtomicBoolean(true)
        try {
            val entry = access.list().entries.single { it.name == original.name }
            mainThread { activity.setContent { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = true) {
                val panel = rememberPrivateWorkspacePanel(access, gate, compact = true)
                MiuixScaffoldPage("文件菜单测试", onBack = { gate.set(false) }, content = panel.content)
            } } }
            awaitUniqueTag("workspace-private-entry:note.md")
            reveal("workspace-private-entry:note.md", "文件菜单测试").performTouchInput { longClick() }
            awaitUniqueTag("workspace-entry-action:preview")
            for (id in listOf("rename", "export", "preview", "open", "share", "copy", "delete")) {
                node("workspace-entry-action:$id").assertExists()
            }
            ui.onNodeWithText("保存到手机").assertDoesNotExist()
            ui.onNodeWithText("在工作区中定位").assertDoesNotExist()
            node("workspace-entry-action:preview").performClick()
            ui.waitUntil(8_000) { ui.onAllNodesWithText("工作区预览内容").fetchSemanticsNodes().size == 1 }
            assertTrue(original.renameTo(File(workspace, "old.md")))
            original.writeText("新文件")
            val output = java.io.ByteArrayOutputStream()
            assertTrue(runCatching { access.copySelected(entry, output) { false } }.isFailure)
            assertEquals(0, output.size())
        } finally { gate.set(false); ui.waitForIdle(); root.deleteRecursively() }
    }

    fun testPrivateBrowseDeleteConfirmationAndRetainedPageRevocation() {
        assertPrivateBrowseDeleteConfirmationAndRetainedPageRevocation(compact = false)
    }
    fun testCompactPrivateBrowseLongPressWithoutMoreMenuAndRetainedPageRevocation() {
        assertPrivateBrowseDeleteConfirmationAndRetainedPageRevocation(compact = true)
    }
    private fun assertPrivateBrowseDeleteConfirmationAndRetainedPageRevocation(compact: Boolean) {
        val root = File(instrumentation.targetContext.cacheDir, "private-panel-${UUID.randomUUID()}").apply { mkdir() }
        val paths = PrivateWorkspacePaths(root)
        val workspace = paths.ensureRoot()
        val sub = File(workspace, "sub").apply { mkdir() }
        File(sub, "keep.txt").writeText("keep")
        val gate = AtomicBoolean(true)
        val access = PrivateWorkspaceFiles(paths)
        try {
            mainThread { activity.setContent { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = true) {
                val panel = rememberPrivateWorkspacePanel(access, gate, compact = compact)
                MiuixScaffoldPage("私有文件测试", onBack = { gate.set(false) }, actions = { panel.actions() }, content = panel.content)
            } } }
            ui.waitUntil(5_000) { ui.onAllNodesWithTag("workspace-private-entry:sub").fetchSemanticsNodes().size == 1 }
            reveal("workspace-private-entry:sub", "私有文件测试").performClick()
            ui.waitUntil(5_000) { ui.onAllNodesWithTag("workspace-private-entry:sub/keep.txt").fetchSemanticsNodes().size == 1 }
            node("workspace-private-actions:sub/keep.txt").assertDoesNotExist()
            reveal("workspace-private-entry:sub/keep.txt", "私有文件测试").performTouchInput { longClick() }
            node("workspace-entry-action:cancel").assertDoesNotExist()
            node("workspace-entry-action:delete").performClick()
            assertDeleteConfirmation("删除这个文件？")
            awaitUniqueTag("dialog-cancel")
            node("dialog-cancel").assertIsDisplayed().assertIsEnabled().performClick()
            ui.onNodeWithText("删除这个文件？").assertDoesNotExist()
            assertEquals("keep", File(sub, "keep.txt").readText())
            reveal("workspace-private-entry:sub/keep.txt", "私有文件测试").performTouchInput { longClick() }
            node("workspace-entry-action:delete").performClick()
            assertDeleteConfirmation("删除这个文件？")
            awaitUniqueTag("dialog-confirm")
            node("dialog-confirm").assertIsDisplayed().assertIsEnabled().performClick()
            ui.waitUntil(5_000) { !File(sub, "keep.txt").exists() }
            ui.waitUntil(5_000) { ui.onAllNodesWithText("此私有目录为空").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithText("条目已删除").assertDoesNotExist()
            reveal("workspace-private-parent", "私有文件测试").performClick()
            ui.waitUntil(5_000) { ui.onAllNodesWithTag("workspace-private-entry:sub").fetchSemanticsNodes().size == 1 }
            val retained = retainedLongClickCallback(reveal("workspace-private-entry:sub", "私有文件测试"))
            realPauseResume(activity, atPause = { retained() })
            mainThread { retained() }
            ui.onNodeWithText("删除这个文件？").assertDoesNotExist()
            node("workspace-entry-action-sheet").assertDoesNotExist()
            mainThread { gate.set(false); retained() }
            ui.onNodeWithText("删除这个文件？").assertDoesNotExist()
            node("workspace-entry-action-sheet").assertDoesNotExist()
            assertTrue(sub.isDirectory)
        } finally { gate.set(false); ui.waitForIdle(); root.deleteRecursively() }
    }

    fun testPrivateRenameUsesCreateHintAndCancelPreservesOriginalFile() {
        for (compact in listOf(false, true)) {
            val storage = File(instrumentation.targetContext.cacheDir, "rename-panel-${UUID.randomUUID()}").apply { mkdir() }
            val paths = PrivateWorkspacePaths(storage)
            val root = paths.ensureRoot()
            val original = File(root, "keep.txt").apply { writeText("keep") }
            val renamed = File(root, "改名 文件.txt")
            val gate = AtomicBoolean(true)
            val access = PrivateWorkspaceFiles(paths)
            try {
                mainThread { activity.setContent { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = true) {
                    val panel = rememberPrivateWorkspacePanel(access, gate, compact = compact)
                    MiuixScaffoldPage("私有文件改名测试", onBack = { gate.set(false) }, content = panel.content)
                } } }
                awaitUniqueTag("workspace-private-entry:keep.txt")
                reveal("workspace-private-entry:keep.txt", "私有文件改名测试").performTouchInput { longClick() }
                node("workspace-entry-action:rename").performClick()
                awaitUniqueTag("prompt-input")
                node("prompt-input").assertTextContains("keep.txt").performTextClearance()
                ui.onNodeWithText("文件夹名称").assertExists()
                ui.onNodeWithContentDescription("关闭").assertDoesNotExist()
                node("prompt-input").performTextReplacement(renamed.name)
                node("dialog-cancel").performClick()
                assertEquals("keep", original.readText())
                assertFalse(renamed.exists())
                reveal("workspace-private-entry:keep.txt", "私有文件改名测试").performTouchInput { longClick() }
                node("workspace-entry-action:rename").performClick()
                awaitUniqueTag("prompt-input")
                node("prompt-input").assertTextContains("keep.txt").performTextReplacement("../invalid")
                node("prompt-input").assertEditableText("../invalid")
                dismissIme()
                awaitDialogTouchReady(node("dialog-confirm"))
                node("dialog-confirm").performClick()
                ui.onNodeWithText("名称无效，请重新输入").assertIsDisplayed()
                node("prompt-input").assertEditableText("../invalid")
                assertEquals("keep", original.readText())
                node("prompt-input").performTextReplacement(renamed.name)
                node("prompt-input").assertEditableText(renamed.name)
                dismissIme()
                awaitDialogTouchReady(node("dialog-confirm"))
                node("dialog-confirm").performClick()
                awaitUniqueTag("workspace-private-entry:${renamed.name}")
                ui.onNodeWithText("条目已重命名").assertDoesNotExist()
                assertFalse(original.exists())
                assertEquals("keep", renamed.readText())
            } finally { gate.set(false); mainThread { activity.setContent {} }; ui.waitForIdle(); storage.deleteRecursively() }
        }
    }

    fun testCompactPrivateCreateCancelConfirmAndRetainedConfirmExpire() {
        val storage = File(instrumentation.targetContext.cacheDir, "create-panel-${UUID.randomUUID()}").apply { mkdir() }
        val paths = PrivateWorkspacePaths(storage)
        val root = paths.ensureRoot()
        val access = PrivateWorkspaceFiles(paths)
        val gate = AtomicBoolean(true)
        val ownerActive = AtomicBoolean(true)
        try {
            mainThread { activity.setContent { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = true) {
                val panel = rememberPrivateWorkspacePanel(access, gate, compact = true, ownerCurrent = ownerActive::get)
                MiuixScaffoldPage("创建目录测试", onBack = { gate.set(false) }, content = panel.content)
            } } }
            awaitUniqueTag("workspace-private-create-folder")
            node("workspace-private-create-folder").assertIsEnabled().performClick()
            awaitUniqueTag("prompt-input")
            node("prompt-input").performTextReplacement("cancelled")
            node("dialog-cancel").performClick()
            assertFalse(File(root, "cancelled").exists())
            node("workspace-private-create-folder").performClick()
            awaitUniqueTag("prompt-input")
            node("prompt-input").performTextReplacement("新建 文件夹")
            node("dialog-confirm").performClick()
            ui.waitUntil(5_000) { File(root, "新建 文件夹").isDirectory }
            awaitUniqueTag("workspace-private-entry:新建 文件夹")
            node("workspace-private-create-folder").performClick()
            awaitUniqueTag("prompt-input")
            node("prompt-input").performTextReplacement("stale")
            val retained = retainedClickCallback(node("dialog-confirm"))
            mainThread { ownerActive.set(false); retained() }
            assertTrue(gate.get())
            assertFalse(File(root, "stale").exists())
        } finally { gate.set(false); mainThread { activity.setContent {} }; ui.waitForIdle(); storage.deleteRecursively() }
    }

    fun testPrivateWorkspaceScrollsBeyondHundredEntries() {
        val storage = File(instrumentation.targetContext.cacheDir, "private-lazy-${UUID.randomUUID()}").apply { mkdir() }
        val paths = PrivateWorkspacePaths(storage)
        val root = paths.ensureRoot()
        repeat(110) { File(root, "entry-${it.toString().padStart(3, '0')}").createNewFile() }
        try {
            val access = PrivateWorkspaceFiles(paths)
            mainThread { activity.setContent { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = true) {
                val panel = rememberPrivateWorkspacePanel(access, compact = true)
                MiuixScaffoldPage("私有长目录测试", onBack = {}, content = panel.content)
            } } }
            awaitUniqueTag("workspace-private-entry:entry-000")
            ui.onNodeWithText("仅显示前 100 项", substring = true).assertDoesNotExist()
            node("workspace-private-entry:entry-109").assertDoesNotExist()
            reveal("workspace-private-entry:entry-109", "私有长目录测试", lazyKey = "workspace-private-entry:entry-109")
        } finally { mainThread { activity.setContent {} }; ui.waitForIdle(); storage.deleteRecursively() }
    }

    fun testRootfsPathPlusUsesSameDialogAndRefreshesWithoutImportOrDelete() {
        val storage = File(instrumentation.targetContext.filesDir, "rootfs-create-${UUID.randomUUID()}").apply { mkdir() }
        val gate = AtomicBoolean(true)
        val access = PrivateWorkspaceFiles(PrivateWorkspacePaths.existingRoot(instrumentation.targetContext.filesDir, storage),
            allowDirectoryCreation = true)
        try {
            mainThread { activity.setContent { AgentAppTheme(AppearanceSettings(), applyInterfaceScale = true) {
                val panel = app.daiyu.android.ui.screens.settings.rememberLinuxRootfsPanel(storage, parentVisit = gate,
                    createDirectory = { directory, name, cancelled -> access.createDirectory(directory, name, cancelled) })
                MiuixScaffoldPage("Rootfs创建测试", onBack = { gate.set(false) }, content = panel.content)
            } } }
            awaitUniqueTag("linux-rootfs-create-folder")
            node("linux-rootfs-create-folder").assertIsEnabled().performClick()
            awaitUniqueTag("prompt-input")
            node("prompt-input").performTextReplacement("new-rootfs-directory")
            node("dialog-confirm").performClick()
            ui.waitUntil(5_000) { File(storage, "new-rootfs-directory").isDirectory }
            awaitUniqueTag("linux-rootfs-entry:new-rootfs-directory")
            ui.onNodeWithText("文件夹已创建").assertDoesNotExist()
            node("workspace-private-import").assertDoesNotExist()
            assertTrue(gate.get())
        } finally { gate.set(false); mainThread { activity.setContent {} }; ui.waitForIdle(); storage.deleteRecursively() }
    }
}
