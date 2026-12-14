package app.daiyu.android

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import android.content.ContextWrapper
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.platform.LocalFocusManager
import app.daiyu.android.mcp.McpSettingsStore
import app.daiyu.android.ui.screens.settings.ScreenConnectionPanel
import app.daiyu.android.ui.screens.settings.rememberScreenConnection
import java.io.File
import java.util.UUID
import javax.crypto.KeyGenerator
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import app.daiyu.android.tasksurface.TaskSurfacePersistence
import app.daiyu.android.tasksurface.TaskSurfacePreference
import app.daiyu.android.tasksurface.TaskSurfaceSettings
import app.daiyu.android.tasksurface.TaskSurfaceStore
import app.daiyu.android.ui.app.AgentAppTheme
import app.daiyu.android.ui.screens.settings.TaskSurfaceSettingsPanel

/** 向设置页注入持久化失败，检查保存失败后的界面处理。 */
class TaskSurfaceSettingsActivityTest : WiredActivityTestCase() {
    fun testSaveFailureIsVisibleAndSuccessfulRetryPersistsOnlyTheSelectedBasePreference() {
        var record: String? = "task-surface-v1\nASK\n"
        var failWrite = true
        val entered = AtomicReference<CountDownLatch>()
        val release = AtomicReference<CountDownLatch>()
        val store = TaskSurfaceStore(object : TaskSurfacePersistence {
            override fun read() = record
            override fun write(value: String) {
                entered.get().countDown()
                check(release.get().await(10, TimeUnit.SECONDS)) { "test write gate was not released" }
                check(!failWrite); record = value
            }
        })
        fun saveWithObservedBusyState() {
            val gate = CountDownLatch(1)
            entered.set(CountDownLatch(1)); release.set(gate)
            try {
                reveal("settings-radio:后台执行", "虚拟屏").assertIsEnabled().performClick()
                awaitControl("preference persistence entered") { entered.get().count == 0L }
                node("settings-radio:后台执行").assertIsNotEnabled()
            } finally { gate.countDown() }
            ui.waitUntil(5_000) {
                ui.onAllNodes(hasTestTag("settings-radio:后台执行") and isEnabled()).fetchSemanticsNodes().size == 1
            }
        }
        val before = fixture.database.exportBackup()
        val modelSettings = fixture.settings.loadForEditing().settings
        mainThread {
            activity.setContent {
                AgentAppTheme(app.daiyu.android.data.model.AppearanceSettings(), applyInterfaceScale = true) {
                    TaskSurfaceSettingsPanel(onBack = {}, store = store)
                }
            }
        }
        ui.waitUntil(timeoutMillis = 5_000) {
            ui.onAllNodesWithTag("settings-radio:后台执行").fetchSemanticsNodes().singleOrNull()
                ?.config?.getOrNull(SemanticsProperties.Disabled) == null &&
                ui.onAllNodesWithTag("settings-radio:后台执行").fetchSemanticsNodes().isNotEmpty()
        }
        saveWithObservedBusyState()
        awaitControl("failed preference write fenced") { store.load() === TaskSurfaceSettings.Unavailable }
        ui.waitUntil(5_000) {
            ui.onAllNodes(hasTestTag("settings-radio:后台执行") and isEnabled())
                .fetchSemanticsNodes(atLeastOneRootRequired = false).size == 1
        }
        node("settings-radio:后台执行").assertIsNotSelected()
        node("task-surface-save").assertDoesNotExist()
        assertEquals("task-surface-v1\nASK\n", record)
        assertSame(TaskSurfaceSettings.Unavailable, store.load())
        mainThread { failWrite = false }
        saveWithObservedBusyState()
        val success = "任务位置偏好已保存；当前运行的决定保持不变。"
        awaitControl("successful preference retry read back") {
            store.load() == TaskSurfaceSettings.Available(TaskSurfacePreference.BACKGROUND)
        }
        ui.waitUntil(5_000) {
            ui.onAllNodes(hasTestTag("settings-radio:后台执行") and isEnabled())
                .fetchSemanticsNodes(atLeastOneRootRequired = false).size == 1
        }
        node("settings-radio:后台执行").assertIsSelected()
        ui.onNodeWithText(success).assertDoesNotExist()
        assertEquals(TaskSurfaceSettings.Available(TaskSurfacePreference.BACKGROUND), store.load())
        assertEquals(before, fixture.database.exportBackup())
        assertEquals(modelSettings, fixture.settings.loadForEditing().settings)
        assertEquals(0, fixture.opens.get()); assertNull(fixture.controller.active)
    }

    fun testVirtualScreenSecretVisibilityAndAutoSaveOnBlurSwitchAndLeavingPage() {
        if (android.os.Build.VERSION.SDK_INT < 33) return
        val root = File(instrumentation.targetContext.cacheDir, "screen-test-${UUID.randomUUID()}").apply { mkdirs() }
        val context = object : ContextWrapper(instrumentation.targetContext) { override fun getNoBackupFilesDir() = root }
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val store = McpSettingsStore(context) { key }
        val visible = mutableStateOf(true)
        lateinit var focus: FocusManager
        val toggle = "settings-switch:启用虚拟屏"
        val field = "virtual-screen-token"
        fun waitForToken(value: String, on: Boolean) {
            ui.waitUntil(10_000) {
                store.currentSnapshot()?.servers?.singleOrNull()?.let { it.enabled == on && it.bearer == value } == true
            }
            val server = store.snapshot().servers.single()
            assertEquals(on, server.enabled)
            assertTrue(server.bearer == value)
            ui.waitForIdle()
        }
        try {
            mainThread { activity.setContent {
                AgentAppTheme(app.daiyu.android.data.model.AppearanceSettings(), applyInterfaceScale = false) {
                    if (visible.value) {
                        focus = LocalFocusManager.current
                        ScreenConnectionPanel(rememberScreenConnection(store))
                    }
                }
            } }
            ui.waitUntil(10_000) { ui.onAllNodes(hasTestTag(field) and isEnabled()).fetchSemanticsNodes().size == 1 }
            node("settings-row:打开虚拟屏APP").assertExists()
            node("settings-row:安装虚拟屏APP").assertExists()
            node("settings-row:清除连接配置").assertDoesNotExist()
            ui.onNodeWithText("保存连接配置").assertDoesNotExist()
            ui.onNodeWithText("http://127.0.0.1:8732/mcp").assertDoesNotExist()
            node(toggle).performClick()
            waitForToken("", true)
            val first = UUID.randomUUID().toString()
            node(field).performClick().performTextReplacement("Bearer $first")
            val eye = "settings-secret-visibility:访问令牌"
            node(field).assertIsFocused().assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password))
            node(eye).performClick()
            ui.waitForIdle()
            node(field).assertIsFocused().assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Password))
            assertTrue(store.snapshot().servers.single().bearer.isEmpty())
            mainThread { focus.clearFocus(force = true) }
            waitForToken(first, true)
            node(field).assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password))
            val revision = store.snapshot().revision
            node(field).performClick()
            mainThread { focus.clearFocus(force = true) }
            ui.waitForIdle()
            assertEquals(revision, store.snapshot().revision)
            val second = UUID.randomUUID().toString()
            node(field).performClick().performTextReplacement(second)
            node(toggle).performClick()
            waitForToken(second, false)
            node("settings-row:清除连接配置").assertDoesNotExist()
            mainThread { visible.value = false }
            ui.waitForIdle()
            mainThread { visible.value = true }
            ui.waitUntil(10_000) { ui.onAllNodes(hasTestTag(field) and isEnabled()).fetchSemanticsNodes().size == 1 }
            node(field).assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password))
            node(eye).performClick()
            ui.waitForIdle()
            assertTrue(node(field).fetchSemanticsNode().config[SemanticsProperties.EditableText].text == second)
            node(eye).performClick()
            val last = UUID.randomUUID().toString()
            node(field).performClick().performTextReplacement(last)
            mainThread { visible.value = false }
            waitForToken(last, false)
            assertTrue(root.listFiles().orEmpty().none { it.readBytes().toString(Charsets.ISO_8859_1).contains(last) })
        } finally {
            mainThread { visible.value = false }
            ui.waitForIdle()
            root.deleteRecursively()
        }
    }
}
