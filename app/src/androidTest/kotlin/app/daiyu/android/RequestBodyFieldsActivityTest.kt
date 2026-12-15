package app.daiyu.android

import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import app.daiyu.android.model.DaiyuPromptCacheRetention
import app.daiyu.android.model.ProviderProtocol
import app.daiyu.android.ui.screens.settings.ModelSettingsDraftUi
import app.daiyu.android.ui.screens.settings.ModelSettingsScreen
import top.yukonga.miuix.kmp.theme.MiuixTheme

class RequestBodyFieldsActivityTest : WiredActivityTestCase() {
    override val engineeringUi: Boolean get() = false
    private var draft by mutableStateOf(ModelSettingsDraftUi())
    private var saved: ModelSettingsDraftUi? = null
    private var saveCount = 0
    private fun showComponent() {
        mainThread {
            draft = ModelSettingsDraftUi(protocol = ProviderProtocol.MESSAGES)
            activity.setContent {
                MiuixTheme {
                    ModelSettingsScreen(draft, onDraftChange = { draft = it },
                        onSave = { saved = it; saveCount++ }, onFetchCatalog = { error("no fetch") },
                        onBack = {}, engineeringUi = false, showCatalog = false)
                }
            }
        }
        awaitModelEditor()
    }
    private fun openCacheChoices() {
        reveal("provider-cache-retention").assertIsEnabled().performClick()
        awaitUniqueTag("provider-cache-retention-menu")
    }
    fun testDismissImeUsesTheCurrentPickerDialogWindow() {
        val before = fixture.settings.load()
        setDraft("Picker IME unsent draft")
        val database = fixture.database.exportBackup()
        dismissIme()
        node("chat-model").performClick()
        awaitUniqueTag("chat-model-search")
        val field = node("chat-model-search")
        awaitNodeWindowFocus(field)
        field.performClick().performTextReplacement("IME fixture")
        val dialogRoot = focusedWindowRoot()
        mainThread {
            assertNotSame(activity.window.decorView, dialogRoot)
            var windowContext = dialogRoot.context
            while (windowContext is android.content.ContextWrapper && windowContext !is android.app.Activity) {
                windowContext = windowContext.baseContext
            }
            assertSame(activity, windowContext)
            assertFalse(activity.window.decorView.hasWindowFocus())
            assertTrue(dialogRoot.hasWindowFocus())
            val focus = checkNotNull(dialogRoot.findFocus())
            val imm = dialogRoot.context.getSystemService(android.content.Context.INPUT_METHOD_SERVICE)
                as android.view.inputmethod.InputMethodManager
            imm.showSoftInput(focus, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
        }
        ui.waitUntil(5_000) {
            var visible = false
            instrumentation.runOnMainSync {
                visible = androidx.core.view.ViewCompat.getRootWindowInsets(dialogRoot)
                    ?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime()) == true
            }
            visible
        }
        dismissIme()
        repeat(2) {
            mainThread {
                assertTrue(dialogRoot.isAttachedToWindow)
                val insets = checkNotNull(androidx.core.view.ViewCompat.getRootWindowInsets(dialogRoot))
                assertFalse(insets.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime()))
            }
            dismissIme()
        }
        field.assertExists().assertEditableText("IME fixture")
        assertSame(dialogRoot, focusedWindowRoot())
        androidx.test.espresso.Espresso.pressBack()
        awaitHostWindowFocus(activity)
        assertDraft("Picker IME unsent draft")
        assertEquals(before, fixture.settings.load())
        assertEquals(database, fixture.database.exportBackup())
        assertEquals(0, fixture.opens.get())
    }
    fun testCacheChoicePersistsThroughProviderSaveAndReopen() {
        val before = fixture.settings.load()
        setDraft("Cache setting unsent draft")
        openProviderManagement()
        openProviderTemplate("provider-add-anthropic")
        reveal("provider-name", "添加提供商").performTextReplacement("Cache fixture")
        reveal("settings-field:Base URL", "添加提供商").performTextReplacement("https://fixture.invalid/v1")
        reveal("settings-field:API Key", "添加提供商").performTextReplacement("synthetic-key")
        reveal("provider-cache-retention", "添加提供商").assertIsDisplayed()
        node("provider-cache-retention").assertTextContains("缓存保留时长")
        node("provider-cache-retention").performClick()
        node("provider-cache-retention:1h").assertExists()
        node("provider-cache-retention:5m").performClick()
        instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
        assertEquals(before, fixture.settings.load())
        newProviderSave().assertIsEnabled().performClick()
        awaitUniqueTag("page:Cache fixture")
        selectProviderTab("配置", "Cache fixture")
        providerSave("Cache fixture").assertIsNotEnabled()
        val slot = fixture.controller.providers.snapshot().providers.single { it.name == "Cache fixture" }.slotId
        fun retention() = fixture.controller.providers.editing(fixture.controller.providers.editor(slot)).settings.requestOptions.promptCacheRetention
        assertEquals(app.daiyu.android.model.DaiyuPromptCacheRetention.FIVE_MINUTES, retention())
        reveal("provider-cache-retention", "Cache fixture").assertIsDisplayed()
        node("provider-cache-retention").assertTextContains("缓存保留时长")
        node("provider-cache-retention").performClick()
        node("provider-cache-retention:5m").assertExists()
        node("provider-cache-retention:none").performClick()
        assertEquals(app.daiyu.android.model.DaiyuPromptCacheRetention.FIVE_MINUTES, retention())
        instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
        providerSave("Cache fixture").assertIsEnabled().performClick()
        awaitControl("cache retention saved") { retention() == app.daiyu.android.model.DaiyuPromptCacheRetention.NONE }
        assertEquals(before, fixture.settings.load())
        backToChat(activity)
        assertDraft("Cache setting unsent draft")
        assertEquals(0, fixture.opens.get())
    }
    fun testPausedCacheChoiceCannotChangeTheDraftOrSaveAfterReopening() {
        val before = fixture.settings.load()
        val database = fixture.database.exportBackup()
        showComponent()
        val initial = draft
        openCacheChoices()
        node("provider-cache-retention:1h").assertIsSelected()
        val apply = node("provider-cache-retention:5m").fetchSemanticsNode()
            .config[app.daiyu.android.ui.screens.settings.RetainedProviderChoice]
        realPauseResume(activity, atPause = { apply(); assertEquals(initial, draft) })
        mainThread { apply() }
        assertEquals(initial, draft)
        assertNull(saved); assertEquals(0, saveCount)
        node("provider-cache-retention-menu").assertDoesNotExist()
        openCacheChoices()
        node("provider-cache-retention:1h").assertIsSelected()
        mainThread { apply() }
        assertEquals(initial, draft)
        assertNull(saved); assertEquals(0, saveCount)
        node("provider-cache-retention:5m").performClick().assertIsSelected()
        assertEquals(initial.copy(promptCacheRetention = DaiyuPromptCacheRetention.FIVE_MINUTES), draft)
        assertEquals("", draft.customBody)
        assertNull(saved); assertEquals(0, saveCount)
        androidx.test.espresso.Espresso.pressBack()
        ui.waitUntil(5_000) {
            ui.onAllNodesWithTag("provider-cache-retention-menu").fetchSemanticsNodes().isEmpty()
        }
        assertEquals(before, fixture.settings.load())
        reveal("model-save", lazyKey = "model_save").assertIsEnabled().performClick()
        assertEquals(draft, saved); assertEquals(1, saveCount)
        assertEquals(before, fixture.settings.load())
        assertEquals(database, fixture.database.exportBackup())
        assertEquals(0, fixture.opens.get())
    }
}
