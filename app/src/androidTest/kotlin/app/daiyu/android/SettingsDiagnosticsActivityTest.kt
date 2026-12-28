package app.daiyu.android

import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.text.AnnotatedString
import app.daiyu.android.ui.screens.settings.DiagnosticPickerSoftInputState
import androidx.compose.ui.semantics.SemanticsActions
import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.view.WindowManager.LayoutParams
import androidx.compose.ui.test.*
import app.daiyu.android.diagnostics.DiagnosticEvent
import app.daiyu.android.ui.navigation.LocalPageEntering
import app.daiyu.android.ui.screens.settings.SettingsDiagnosticsHost
import app.daiyu.android.ui.screens.settings.SettingsDiagnosticsUi
import app.daiyu.android.ui.screens.settings.rememberSettingsDiagnosticsSlot
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals

class SettingsDiagnosticsActivityTest : WiredActivityTestCase() {
    // A semantics click can reach the settings list under a focusable startup
    // dialog. The document monitor never takes that dialog's focus away.
    override val requiresWindowDraw = true
    override fun createFixture(): RunControlFixture = super.createFixture().also { fixture ->
        val startup = fixture.controller.startupContext
        val visitor = ChatOnboarding(startup.getSharedPreferences(ChatOnboarding.PREFERENCES, 0)) { true }
        check(!visitor.needsMode(false))
        visitor.guideShown()
        check(startup.getSharedPreferences("release-reminders", 0).edit()
            .putBoolean("auto_check_releases", false).commit())
    }

    fun testDiagnosticsHostDoesNotPublishOrStartUntilForwardIsIdle() {
        val entering = mutableStateOf(true)
        lateinit var output: MutableState<SettingsDiagnosticsUi>
        mainThread {
            activity.setContent {
                CompositionLocalProvider(LocalPageEntering provides entering.value) {
                    val slot = rememberSettingsDiagnosticsSlot()
                    output = slot
                    SettingsDiagnosticsHost(store = null, isCurrent = { true }, output = slot)
                }
            }
        }
        ui.runOnIdle {
            assertFalse(output.value.state.loaded)
            assertTrue(output.value.busy)
        }
        mainThread { entering.value = false }
        ui.runOnIdle {
            assertTrue(output.value.state.loaded)
            assertFalse(output.value.busy)
        }
        // Future forward changes in the same visit must not reset the diagnostics owner.
        mainThread { entering.value = true }
        ui.runOnIdle { assertTrue(output.value.state.loaded) }
    }

    private fun openDiagnostics() {
        node("first-mode").assertDoesNotExist()
        node("first-guide").assertDoesNotExist()
        awaitNodeWindowFocus(node("chat-draft").assertIsDisplayed())
        openSettings()
        node("settings-search").assertDoesNotExist()
        awaitControl("diagnostic load") { fixture.diagnostics.state.value.loaded }
    }
    private fun row(title: String): SemanticsNodeInteraction {
        node("settings-search").assertDoesNotExist()
        return reveal("settings-row:$title", "设置")
    }
    private fun enable() {
        row("记录诊断日志").assertIsEnabled().performClick()
        awaitControl("logging enabled") { fixture.diagnostics.state.value.enabled }
    }
    private fun awaitNotice(text: String) {
        ui.waitUntil(5_000) { ui.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty() }
    }
    private fun assertActionSummaries() {
        for ((title, summary) in listOf(
            "导出日志" to "导出页面性能与诊断事件JSON",
            "清除日志" to "清理所有日志",
        )) {
            row(title)
            val actionableRow = hasTestTag("settings-row:$title") and hasClickAction()
            ui.waitUntil(5_000) { ui.onAllNodes(actionableRow).fetchSemanticsNodes().isNotEmpty() }
            node("settings-row:$title").assertIsEnabled().assertHasClickAction()
            ui.onNode(hasText(summary) and hasAnyAncestor(hasTestTag("settings-row:$title")),
                useUnmergedTree = true).assertIsDisplayed()
        }
    }
    private fun assertDisabledSnapshotRetainsLog(before: ByteArray, after: ByteArray) {
        val expected = JSONObject(String(before, Charsets.UTF_8))
        val actual = JSONObject(String(after, Charsets.UTF_8))
        val earlierTrace = expected.getJSONArray("runtime_trace")
        val laterTrace = actual.getJSONArray("runtime_trace")
        expected.remove("runtime_trace"); actual.remove("runtime_trace")
        assertFalse(expected.getBoolean("enabled"))
        assertEquals(expected.toString(), actual.toString())
        val overlap = (minOf(earlierTrace.length(), laterTrace.length()) downTo 0).first { count ->
            (0 until count).all { index ->
                earlierTrace.getJSONObject(earlierTrace.length() - count + index).toString() ==
                    laterTrace.getJSONObject(index).toString()
            }
        }
        if (earlierTrace.length() > 0) assertTrue("Existing runtime evidence must survive cancellation/export", overlap > 0)
        val appended = laterTrace.length() - overlap
        assertEquals(minOf(256, earlierTrace.length() + appended), laterTrace.length())
        for (index in overlap until laterTrace.length()) {
            val row = laterTrace.getJSONObject(index)
            assertEquals("CHAT_PRESENTATION", row.getString("stage"))
            assertEquals("END", row.getString("code"))
            val detail = row.getJSONObject("presentation")
            assertTrue(detail.getString("phase") in app.daiyu.android.diagnostics.ChatPresentationPhase.entries.map { it.name })
            assertEquals(setOf("phase", "visit", "flags", "rows", "width", "height", "missing", "epoch", "parent"),
                detail.keys().asSequence().toSet())
            detail.keys().forEach { key -> if (key != "phase") assertTrue(detail.get(key) is Number) }
        }
    }
    fun testActionSummariesStayFixedAcrossLoggingToggleAndClearCancellation() {
        val databaseBefore = fixture.database.exportBackup()
        openDiagnostics()
        fun assertLoggingSummary() {
            val title = "记录诊断日志"
            ui.onNode(hasText("记录页面帧率、帧耗时与故障") and hasAnyAncestor(hasTestTag("settings-row:$title")),
                useUnmergedTree = true).assertIsDisplayed()
        }
        row("记录诊断日志").assertIsOff()
        assertLoggingSummary()
        assertActionSummaries()
        enable()
        row("记录诊断日志").assertIsOn()
        assertLoggingSummary()
        assertActionSummaries()
        captureDiagnostics("settings", "logging-enabled")
        row("记录诊断日志").performClick()
        awaitControl("logging disabled") { !fixture.diagnostics.state.value.enabled }
        row("记录诊断日志").assertIsOff()
        assertLoggingSummary()
        assertActionSummaries()
        val saved = fixture.diagnostics.exportSnapshot()
        val durableBefore = fixture.diagnosticsFile.readBytes()
        row("清除日志").performClick()
        node("dialog-confirm").assertExists()
        node("dialog-cancel").performClick()
        assertActionSummaries()
        assertFalse(fixture.diagnostics.state.value.enabled)
        assertArrayEquals(durableBefore, fixture.diagnosticsFile.readBytes())
        assertDisabledSnapshotRetainsLog(saved, fixture.diagnostics.exportSnapshot())
        assertEquals(databaseBefore, fixture.database.exportBackup())
        assertEquals(0, fixture.opens.get())
    }
    fun testRealProducerEnablePauseResumeAndClearPreserveDraftDatabaseAndOtherRecords() {
        setDraft("diagnostics unsent private-canary")
        val before = fixture.database.exportBackup()
        val settings = fixture.settings.load()
        openDiagnostics(); enable()
        val completed = CountDownLatch(1)
        mainThread { fixture.controller.saveModelSettings(settings, false, false) { assertTrue(it); completed.countDown() } }
        assertTrue(completed.await(10, TimeUnit.SECONDS))
        val saved = fixture.diagnostics.exportSnapshot()
        val events = JSONObject(String(saved, Charsets.UTF_8)).getJSONArray("events")
        assertTrue(events.length() >= 2)
        assertEquals("DATA_STARTED", events.getJSONObject(0).getString("event"))
        assertEquals("DATA_COMPLETED", events.getJSONObject(1).getString("event"))
        for (privateValue in listOf("private-canary", settings.apiKey, settings.endpoint, settings.model))
            assertFalse(String(saved, Charsets.UTF_8).contains(privateValue))
        val durableBefore = fixture.diagnosticsFile.readBytes()
        realPauseResume(activity)
        row("记录诊断日志").assertIsOn()
        val unrelated = java.io.File(fixture.diagnosticsFile.parentFile, "operation-journal.json").apply { writeText("UNKNOWN canary") }
        row("清除日志").performClick(); node("dialog-cancel").performClick()
        assertArrayEquals(durableBefore, fixture.diagnosticsFile.readBytes())
        assertEquals(JSONObject(String(saved, Charsets.UTF_8)).getJSONArray("events").toString(),
            JSONObject(String(fixture.diagnostics.exportSnapshot(), Charsets.UTF_8)).getJSONArray("events").toString())
        row("清除日志").performClick(); node("dialog-confirm").performClick()
        awaitNotice("诊断日志已清除")
        assertEquals(0, fixture.diagnostics.state.value.count)
        assertTrue(fixture.diagnostics.state.value.enabled)
        assertEquals("UNKNOWN canary", unrelated.readText())
        assertEquals(before, fixture.database.exportBackup()); assertEquals(settings, fixture.settings.load())
        assertEquals(0, fixture.opens.get())
        backToChat(activity); assertDraft("diagnostics unsent private-canary")
    }
    private fun startWindowEvidence() = mainThread {
        check(activity.window.decorView.hasWindowFocus()) { "export_window_not_focused" }
        check(DiagnosticPickerSoftInputState.policyProbe == null)
        DiagnosticPickerSoftInputState.policyProbe = { stage, flags, mode ->
            android.util.Log.i("DyPickerPolicy", "phase=$stage flags=$flags mode=$mode")
        }
    }

    private fun finishWindowEvidence(label: String) {
        mainThread {
            DiagnosticPickerSoftInputState.policyProbe = null
            val root = activity.window.decorView
            val flags = (if (root.hasWindowFocus()) 4 else 0) or (if (root.isAttachedToWindow) 8 else 0)
            android.util.Log.i("DyPickerPolicy", "phase=6 flags=$flags mode=${softInputMode()}")
        }
        // The original assertions run first; capturing must never delay their observation.
        captureDiagnostics("picker-return", label)
    }

    private fun captureDiagnostics(folder: String, label: String) {
        // This wired activity can own more than one Compose root. Capture the
        // same focused, synthetic test window as ImportPanelHapticsTest, only
        // AFTER checking the IME policy. Never capture a system picker.
        val root = activity.window.decorView
        awaitStableWindowFrame(root) {
            if (root.isShown && root.hasWindowFocus() && root.width > 0) root.width to root.height else null
        }
        val dir = java.io.File(checkNotNull(activity.getExternalFilesDir(null)), "visual-diagnostics/$folder")
        check(dir.isDirectory || dir.mkdirs())
        val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            mainThread { check(root.hasWindowFocus() && root.isShown) }
            java.io.File(dir, "$label.png").outputStream().use {
                check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally { bitmap.recycle() }
    }

    private fun softInputMode(): Int = activity.window.attributes.softInputMode

    private fun assertPickerReturnSuppressesIme(previousMode: Int) {
        val mode = softInputMode()
        assertEquals(LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN, mode and LayoutParams.SOFT_INPUT_MASK_STATE)
        assertEquals(previousMode and LayoutParams.SOFT_INPUT_MASK_STATE.inv(), mode and LayoutParams.SOFT_INPUT_MASK_STATE.inv())
    }

    fun testExportWritesOnlyStructuredSnapshotToAnExplicitDocumentTarget() {
        openDiagnostics(); enable()
        fixture.diagnostics.record(DiagnosticEvent.RUN_FAILED)
        row("记录诊断日志").performClick()
        awaitControl("logging disabled before export") { !fixture.diagnostics.state.value.enabled }
        assertActionSummaries()
        val provider = instrumentation.context.packageManager.getPackageInfo(instrumentation.context.packageName,
            PackageManager.GET_PROVIDERS).providers.orEmpty().single { it.name == DiagnosticExportTestProvider::class.java.name }
        val uri = Uri.Builder().scheme("content").authority(provider.authority).appendPath(UUID.randomUUID().toString()).build()
        val launches = AtomicInteger()
        val previousMode = ui.runOnIdle { softInputMode() }
        val monitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                if (intent.action != Intent.ACTION_CREATE_DOCUMENT) return null
                assertPickerReturnSuppressesIme(previousMode)
                assertEquals("application/json", intent.type)
                assertEquals("daiyu-diagnostics.json", intent.getStringExtra(Intent.EXTRA_TITLE))
                launches.incrementAndGet()
                return Instrumentation.ActivityResult(Activity.RESULT_OK, Intent().setData(uri))
            }
        }
        instrumentation.addMonitor(monitor)
        try {
            startWindowEvidence()
            row("导出日志").performClick(); awaitNotice("诊断日志已导出")
            ui.runOnIdle { assertEquals(previousMode, softInputMode()) }
            assertActionSummaries()
            assertFalse(fixture.diagnostics.state.value.enabled)
            assertEquals(1, launches.get())
            val actual = activity.contentResolver.openInputStream(uri)!!.use { it.readBytes() }
            assertDisabledSnapshotRetainsLog(actual, fixture.diagnostics.exportSnapshot())
            assertTrue(JSONObject(String(actual, Charsets.UTF_8)).getJSONArray("events").let { events ->
                (0 until events.length()).any { events.getJSONObject(it).getString("event") == "RUN_FAILED" }
            })
            assertEquals(0, fixture.opens.get())
        } finally {
            instrumentation.removeMonitor(monitor)
            activity.contentResolver.delete(uri, null, null)
            finishWindowEvidence("save")
        }
    }
    fun testDiagnosticWriteFailureDoesNotFailARealSettingsSaveOrTouchChat() {
        setDraft("diagnostic write failure draft")
        val databaseBefore = fixture.database.exportBackup()
        val expected = fixture.settings.load().copy(model = "diagnostic-save-still-works")
        openDiagnostics(); enable()
        val durableBefore = fixture.diagnosticsFile.readBytes()
        val pending = java.io.File(fixture.diagnosticsFile.parentFile, "${fixture.diagnosticsFile.name}.pending")
        assertTrue(pending.mkdir())
        try {
            val completed = CountDownLatch(1)
            val success = java.util.concurrent.atomic.AtomicBoolean()
            mainThread { fixture.controller.saveModelSettings(expected, false, false) { success.set(it); completed.countDown() } }
            assertTrue(completed.await(10, TimeUnit.SECONDS))
            assertTrue(success.get()); assertEquals(expected, fixture.settings.load())
            assertTrue(fixture.diagnostics.state.value.unavailable)
            assertArrayEquals(durableBefore, fixture.diagnosticsFile.readBytes())
            assertEquals(databaseBefore, fixture.database.exportBackup()); assertEquals(0, fixture.opens.get())
            backToChat(activity); assertDraft("diagnostic write failure draft")
        } finally {
            if (pending.exists()) assertTrue(pending.delete())
            fixture.diagnostics.clear()
        }
    }
    fun testExportCancellationAndPauseDismissClearWithoutChangingTheLog() {
        openDiagnostics(); enable(); fixture.diagnostics.record(DiagnosticEvent.RUN_COMPLETED)
        val before = fixture.diagnosticsFile.readBytes()
        val previousMode = ui.runOnIdle { softInputMode() }
        val monitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                if (intent.action != Intent.ACTION_CREATE_DOCUMENT) return null
                assertPickerReturnSuppressesIme(previousMode)
                return Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
            }
        }
        instrumentation.addMonitor(monitor)
        try {
            startWindowEvidence()
            row("导出日志").performClick()
            ui.runOnIdle { assertEquals(previousMode, softInputMode()) }
        }
        finally {
            instrumentation.removeMonitor(monitor)
            finishWindowEvidence("cancel")
        }
        assertArrayEquals(before, fixture.diagnosticsFile.readBytes())
        row("清除日志").performClick()
        realPauseResume(activity)
        node("dialog-confirm").assertDoesNotExist()
        assertArrayEquals(before, fixture.diagnosticsFile.readBytes())
        assertEquals(0, fixture.opens.get())
    }
}
