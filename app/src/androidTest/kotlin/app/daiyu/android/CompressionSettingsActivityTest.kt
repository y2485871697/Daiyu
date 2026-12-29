package app.daiyu.android

import android.content.Context
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsActions
import app.daiyu.android.model.SummaryReasoningLevel
import androidx.compose.ui.test.*
import app.daiyu.android.model.ProviderProtocol
import app.daiyu.android.context.SummaryPriority
import app.daiyu.android.context.SummaryModelBinding
import app.daiyu.android.context.CompressionSettingsEditor
import app.daiyu.android.context.ProductionCompressionSettings
import app.daiyu.android.context.ProductionCompressionSettingsStore

class CompressionSettingsActivityTest : WiredActivityTestCase() {
    override val requiresWindowDraw get() = name == "testLongPressCompressionPriority"

    // A first-run dialog can own focus while semantics clicks still navigate behind it.
    override fun createFixture(): RunControlFixture = super.createFixture().also { fixture ->
        if (requiresWindowDraw) {
            val startup = fixture.controller.startupContext
            val visitor = ChatOnboarding(startup.getSharedPreferences(ChatOnboarding.PREFERENCES, 0)) { true }
            check(!visitor.needsMode(false))
            visitor.guideShown()
            check(startup.getSharedPreferences("release-reminders", 0).edit()
                .putBoolean("auto_check_releases", false).commit())
        }
    }

    private var oldV1: String? = null
    private var oldV2: String? = null
    private var oldV3: String? = null
    private var oldProtocol: String? = null
    private val preferences get() = instrumentation.targetContext.getSharedPreferences("context-compression", Context.MODE_PRIVATE)

    override fun setUp() {
        oldProtocol = preferences.getString("summary-request-protocol", null)
        oldV1 = preferences.getString("compression-settings-v1", null)
        oldV2 = preferences.getString("compression-settings-v2", null)
        oldV3 = preferences.getString("compression-settings-v3", null)
        ProductionCompressionSettingsStore(instrumentation.targetContext).save(ProductionCompressionSettings())
        super.setUp()
    }

    override fun tearDown() {
        try { super.tearDown() } finally {
            val edit = preferences.edit().remove("compression-settings-v1").remove("compression-settings-v2").remove("compression-settings-v3")
            edit.putString("summary-request-protocol", oldProtocol)
            oldV1?.let { edit.putString("compression-settings-v1", it) }
            oldV2?.let { edit.putString("compression-settings-v2", it) }
            oldV3?.let { edit.putString("compression-settings-v3", it) }
            check(edit.commit())
        }
    }

    private fun enter() {
        openSettings()
        reveal("settings-row:上下文压缩", "设置").performClick()
        node("page:上下文压缩").assertExists()
        ui.waitUntil(timeoutMillis = 5000) {
            ui.onAllNodes(hasTestTag("settings-switch:自动压缩") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun owner(): CompressionSettingsEditor {
        lateinit var result: CompressionSettingsEditor
        mainThread {
            result = MainActivity::class.java.getDeclaredField("compressionSettingsPageOwner")
                .apply { isAccessible = true }.get(activity) as CompressionSettingsEditor
        }
        return result
    }

    fun testSettingsEntryDoesNotSendOrCreateConversation() {
        val before = fixture.database.exportBackup()
        enter()
        assertEquals(before, fixture.database.exportBackup())
        assertNull(fixture.controller.active)
        assertEquals(0, fixture.opens.get())
    }

    fun testReturnRevokesOldPageAndReentryUsesNewOwner() {
        enter()
        val old = owner()
        backToPage(activity, "page:设置")
        node("page:设置").assertExists()
        assertNull(old.prepareLoad())
        reveal("settings-row:上下文压缩", "设置").performClick()
        assertNotSame(old, owner())
        assertEquals(0, fixture.opens.get())
    }

    fun testRecreationDoesNotReuseEditorOrStartSummary() {
        enter()
        val old = owner()
        activity = recreateActivity(activity)
        assertNull(old.prepareLoad())
        node("chat-draft").assertExists()
        assertEquals(0, fixture.opens.get())
    }

    fun testLongPressCompressionPriority() {
        val store = ProductionCompressionSettingsStore(instrumentation.targetContext)
        val rows = listOf("火山订阅", "备用").mapIndexed { index, label ->
            SummaryPriority(SummaryModelBinding("p$index", "model"), "p$index/model", label, "deepseek-v4.1-flash",
                if (index == 0) ProviderProtocol.RESPONSES else ProviderProtocol.CHAT_COMPLETIONS)
        }
        val settings = ProductionCompressionSettings(true, summaryModel = rows.first().binding,
            summaryProtocol = ProviderProtocol.RESPONSES, priorities = rows)
        store.save(settings)
        enter()
        fun open() {
            node("first-mode").assertDoesNotExist()
            node("first-guide").assertDoesNotExist()
            val row = reveal("priority-row:0", "上下文压缩")
            awaitNodeTouchReady(row)
            row.performTouchInput {
                longClick(androidx.compose.ui.geometry.Offset(width * .36f, height * .3f))
            }
            awaitUniqueTag("thinking-depth-slider")
            awaitDialogTouchReady(node("thinking-depth-slider"))
        }
        open()
        val sheet = node("thinking-depth-slider").fetchSemanticsNode().root
        node("subagent-thinking-value").assertTextEquals("关闭")
        node("thinking-depth-slider").performSemanticsAction(SemanticsActions.SetProgress) { assertTrue(it(4f)) }
        val expected = settings.copy(priorities = listOf(rows[0].copy(reasoning = SummaryReasoningLevel.HIGH), rows[1]))
        ui.waitUntil(5000) { store.snapshot() == expected }
        assertSame(sheet, node("thinking-depth-slider").fetchSemanticsNode().root)
        node("subagent-thinking-value").assertTextEquals("高")
        val viewport = ui.onNode(hasTestTag("preview-dialog-viewport") and hasAnyDescendant(hasTestTag("thinking-depth-slider")))
        val bitmap = captureScreenNode(viewport).asAndroidBitmap()
        val dir = java.io.File(activity.getExternalFilesDir(null), "visual-diagnostics/summary-effort").apply { mkdirs() }
        java.io.File(dir, "auto.png").outputStream().use { check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)) }
        // Both commits are delivered in one UI turn, before the first worker can post its read-back.
        node("thinking-depth-slider").performSemanticsAction(SemanticsActions.SetProgress) {
            assertTrue(it(2f))
            assertTrue(it(3f))
        }
        val latest = settings.copy(priorities = listOf(rows[0].copy(reasoning = SummaryReasoningLevel.MEDIUM), rows[1]))
        ui.waitUntil(5000) { store.snapshot() == latest }
        node("subagent-thinking-value").assertTextEquals("中")
        assertSame(sheet, node("thinking-depth-slider").fetchSemanticsNode().root)
        awaitNodeWindowFocus(node("thinking-depth-slider"))
        instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
        awaitHostWindowFocus(activity)
        ui.waitUntil(5000) {
            ui.onAllNodes(hasTestTag("priority-row:0") and isEnabled()).fetchSemanticsNodes().size == 1 }
        open()
        node("subagent-thinking-value").assertTextEquals("中")
        assertEquals(0, fixture.opens.get())
    }
}
