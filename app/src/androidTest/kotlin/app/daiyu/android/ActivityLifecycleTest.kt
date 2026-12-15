package app.daiyu.android

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.test.mock.MockContentResolver
import androidx.activity.compose.setContent
import androidx.compose.ui.test.*
import app.daiyu.android.domain.pet.PetCommandResult
import app.daiyu.android.domain.pet.PetFood
import app.daiyu.android.domain.pet.PetModelSelection
import app.daiyu.android.domain.pet.PetRequestStatus
import app.daiyu.android.pet.PetApplicationHost
import app.daiyu.android.pet.PetModelResolver
import app.daiyu.android.storage.IndependentModelSettings
import app.daiyu.android.storage.ProviderRepository
import app.daiyu.android.ui.screens.settings.PetSettingsScreen
import app.daiyu.android.ui.screens.settings.SettingsModelSource
import top.yukonga.miuix.kmp.theme.MiuixTheme
import app.daiyu.android.storage.ConversationDatabase
import app.daiyu.android.balance.*
import app.daiyu.android.storage.ModelSettingsStore
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/** Real callbacks retained from the rendered host exercise the same stale-authority regressions. */
@Suppress("DEPRECATION")
class ActivityLifecycleTest : ComposeActivityTestCase() {
    private class Documents(private val document: File) : ContentProvider() {
        val opens = AtomicInteger()
        override fun onCreate() = true
        override fun getType(uri: Uri) = "application/json"
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            opens.incrementAndGet(); return ParcelFileDescriptor.open(document, ParcelFileDescriptor.parseMode(mode))
        }
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = error("unused")
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = error("unused")
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = error("unused")
    }
    private class FixtureApplication(base: Context, private val resolver: MockContentResolver) : Application() {
        init { attachBaseContext(base) }
        override fun getContentResolver() = resolver
    }
    private class SelectionPreferences(private val raw: SharedPreferences) : SharedPreferences by raw {
        var failNextCommit = false
        override fun edit(): SharedPreferences.Editor {
            val editor = raw.edit()
            return object : SharedPreferences.Editor by editor {
                override fun commit(): Boolean {
                    if (failNextCommit) { failNextCommit = false; return false }
                    return editor.commit()
                }
            }
        }
    }
    private lateinit var application: ChatApplication
    private lateinit var fixture: FixtureApplication
    private lateinit var balances: ProviderBalanceRuntimeHost
    private lateinit var controller: ChatController
    private lateinit var preferences: SelectionPreferences
    private lateinit var provider: Documents
    private lateinit var directory: File
    private lateinit var aliasPrefix: String
    private lateinit var original: ChatController
    private var activity: MainActivity? = null
    private val modelCalls = AtomicInteger()
    private val uri = Uri.parse("content://activity-lifecycle/import.json")
    override fun setUp() {
        super.setUp()
        val id = UUID.randomUUID().toString(); aliasPrefix = "app.daiyu.android.test.lifecycle.$id"
        directory = File(instrumentation.targetContext.cacheDir, "activity-lifecycle-$id").apply { check(mkdir()) }
        val isolated = testContext(instrumentation.targetContext, "activity-lifecycle-$id-")
        val context = object : ContextWrapper(isolated) { override fun getFilesDir() = directory }
        provider = Documents(File(directory, "import.json")).apply {
            attachInfo(instrumentation.targetContext, android.content.pm.ProviderInfo().apply { authority = "activity-lifecycle"; exported = false })
        }
        val resolver = MockContentResolver(instrumentation.targetContext).apply { addProvider("activity-lifecycle", provider) }
        fixture = FixtureApplication(context, resolver)
        preferences = SelectionPreferences(fixture.getSharedPreferences("conversation-ui", 0))
        balances = ProviderBalanceRuntimeHost(
            draftQuery = BalanceQuery { error("Unexpected lifecycle balance request") },
            factory = { BalanceRuntime(ProviderBalanceStore(object : BalancePersistence {
                private var bytes: ByteArray? = null
                override fun read() = bytes?.clone()
                override fun write(record: ByteArray?) { bytes = record?.clone() }
            }), BalanceQuery { error("Unexpected lifecycle balance request") }) })
        controller = ChatController(fixture, ConversationDatabase(fixture), ModelSettingsStore(fixture, aliasPrefix), preferences,
            { modelCalls.incrementAndGet(); error("no model request permitted") }, providerBalanceHost = { balances })
        awaitControl("ready") { controller.ready }; assertNull(controller.problem)
        val historical = controller.database.create(); controller.database.rename(historical.id, "historical fixture")
        File(directory, "import.json").writeText(controller.database.exportBackup()); controller.database.delete(historical.id)
        application = instrumentation.targetContext.applicationContext as ChatApplication
        mainThread { original = application.controller; application.controller = controller }
    }
    private var fixtureCleaned = false
    override fun cleanupAfterLegacy() { cleanupFixture() }
    override fun tearDown() {
        try { cleanupFixture() } finally { super.tearDown() }
    }
    private fun cleanupFixture() {
        if (fixtureCleaned) return
        fixtureCleaned = true
        try {
            mainThread { activity?.finish() }
            awaitControl("lifecycle Activity destroyed") { activity?.isDestroyed != false }
        } finally {
            try {
                if (::application.isInitialized && ::original.isInitialized)
                    mainThread { application.controller = original }
            } finally {
                try { if (::controller.isInitialized) controller.close() }
                finally {
                    if (::balances.isInitialized) balances.close()
                    if (::fixture.isInitialized) {
                        fixture.deleteDatabase("conversations.db")
                        fixture.getSharedPreferences("conversation-ui", 0).edit().clear().commit()
                        fixture.getSharedPreferences("model-settings", 0).edit().clear().commit()
                    }
                    if (::aliasPrefix.isInitialized) {
                        val keys = java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
                        java.util.Collections.list(keys.aliases()).filter { it == aliasPrefix || it.startsWith("$aliasPrefix.") }
                            .forEach { keys.deleteEntry(it) }
                    }
                    if (::directory.isInitialized) directory.deleteRecursively()
                }
            }
        }
    }
    private fun start(open: Boolean = false): MainActivity {
        val intent = Intent(instrumentation.targetContext, MainActivity::class.java)
        if (open) intent.setAction(Intent.ACTION_VIEW).setDataAndType(uri, "application/json").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        return startMain(intent).also { activity = it }
    }
    private fun confirmation() {
        node("prompt-choice:0").assertDoesNotExist(); node("prompt-choice:1").assertDoesNotExist()
        node("dialog-confirm").assertTextEquals("导入").assertIsDisplayed().assertIsEnabled()
        assertEquals(0, provider.opens.get()); assertEquals(0L, controller.dataRevision)
    }
    private fun assertNoImport(before: String) {
        instrumentation.waitForIdleSync(); awaitControl("idle") { !controller.dataBusy }
        assertEquals(0, provider.opens.get()); assertEquals(0L, controller.dataRevision)
        assertEquals(before, controller.database.exportBackup()); assertEquals(0, modelCalls.get())
    }
    fun testProductionPetMountLeaseSurvivesActivityRecreationAndRealSettingsRoute() {
        val current = start()
        val singleton = application.pets
        lateinit var previousLayer: android.widget.FrameLayout
        mainThread {
            previousLayer = checkNotNull(current.window.decorView.findViewWithTag<android.widget.FrameLayout>("application-pet-layer"))
            assertEquals(2, previousLayer.childCount) // Compose content + borrowed pet layer.
            assertFalse(singleton.closed)
        }
        openSettings()
        reveal("settings-row:鲸鱼女仆", "设置").performClick()
        awaitUniqueTag("pet-settings-view")
        node("pet-settings-view").assertIsDisplayed()
        node("pet-work-reactions").assertDoesNotExist()
        ui.onNodeWithTag("pet-options-chevron", useUnmergedTree = true).performTouchInput { click() }
        listOf("pet-enabled", "pet-work-reactions", "pet-global-visible", "pet-custom-model", "pet-model-configure")
            .forEach { node(it).assertIsDisplayed() }
        node("pet-overlay-permission").assertDoesNotExist()
        ui.waitUntil(timeoutMillis = 5_000) {
            try { node("pet-model-configure").assertIsEnabled(); true } catch (_: AssertionError) { false }
        }
        node("pet-model-configure").performClick()
        awaitUniqueTag("settings-model-picker")
        node("settings-model-picker").assertIsDisplayed()
        node("independent-model-pet").assertDoesNotExist()
        node("settings-field:API 密钥").assertDoesNotExist()
        instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
        awaitUniqueTag("pet-settings-view")
        backToPage(current, "page:设置") // Pet settings BackHandler returns to the actual SettingsHome.
        reveal("settings-row:辅助视觉模型", "设置").performClick()
        awaitUniqueTag("independent-model-vision")
        node("independent-model-vision").assertIsDisplayed()
        activity = recreateActivity(current)
        mainThread {
            val replacement = checkNotNull(activity)
            val newLayer = checkNotNull(replacement.window.decorView.findViewWithTag<android.widget.FrameLayout>("application-pet-layer"))
            assertSame(singleton, application.pets)
            assertNotSame(previousLayer, newLayer)
            assertEquals(1, previousLayer.childCount) // Pet lease detached; runtime not closed.
            assertEquals(2, newLayer.childCount)
            assertFalse(singleton.closed)
        }
        assertEquals(0, modelCalls.get())
    }

    fun testPetSettingsDisclosureAndPowerSwitchStayIndependent() {
        val current = start()
        val petDirectory = File(directory, "pet-disclosure").apply { check(mkdir()) }
        val petContext = object : ContextWrapper(testContext(fixture, "pet-disclosure-")) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = petDirectory
        }
        val backs = AtomicInteger()
        var pets: PetApplicationHost? = null
        try {
            mainThread {
                pets = PetApplicationHost(petContext, resolver = PetModelResolver { null }, onOpenSettings = {})
                val isolated = checkNotNull(pets)
                assertTrue(isolated.updateSettings(isolated.host.snapshot().pet.state.settings.copy(
                    enabled = false, globalVisible = false)) is PetCommandResult.Applied)
                val models = IndependentModelSettings(petContext)
                val source = SettingsModelSource(petContext, ProviderRepository(petContext))
                current.setContent {
                    MiuixTheme {
                        PetSettingsScreen(host = isolated.host, models = models, source = source,
                            assistants = emptyList(), pets = isolated, onBack = { backs.incrementAndGet() },
                            onOverlayAllowedChange = isolated::setOverlayAllowed,
                            onOpenOverlayPermission = { error("Unexpected overlay permission request") })
                    }
                }
            }
            val isolated = checkNotNull(pets)
            awaitUniqueTag("pet-settings-view")
            val optionTags = listOf("pet-work-reactions", "pet-global-visible", "pet-custom-model", "pet-model-configure")
            val before = isolated.host.snapshot().pet.state.settings
            node("pet-enabled").assertIsOff()
            optionTags.forEach { node(it).assertDoesNotExist() }
            ui.onNodeWithTag("pet-options-chevron", useUnmergedTree = true).performTouchInput { click() }
            optionTags.forEach { node(it).assertIsDisplayed() }
            assertEquals(before, isolated.host.snapshot().pet.state.settings)
            ui.onNodeWithText("更多设置").assertDoesNotExist()
            node("prompt-choice:1").assertDoesNotExist()
            node("settings-model-picker").assertDoesNotExist()
            node("pet-enabled").performTouchInput { click() }
            node("pet-enabled").assertIsOn()
            optionTags.forEach { node(it).assertIsDisplayed() }
            assertEquals(before.copy(enabled = true), isolated.host.snapshot().pet.state.settings)
            ui.onNodeWithTag("pet-options-chevron", useUnmergedTree = true).performTouchInput { click() }
            optionTags.forEach { node(it).assertDoesNotExist() }
            node("pet-enabled").assertIsOn()
            node("pet-enabled").performTouchInput { click() }
            node("pet-enabled").assertIsOff()
            optionTags.forEach { node(it).assertDoesNotExist() }
            node("pet-options-toggle").performTouchInput { click(androidx.compose.ui.geometry.Offset(12f, centerY)) }
            optionTags.forEach { node(it).assertIsDisplayed() }
            assertEquals(before, isolated.host.snapshot().pet.state.settings)
            assertEquals(0, backs.get())
            assertEquals(0, modelCalls.get())
        } finally {
            try { mainThread { current.setContent {} } }
            finally {
                try { mainThread { pets?.close() } }
                finally {
                    try {
                        listOf("daiyu_pet_v1", "independent-model-bindings", "independent-pet-model",
                            "independent-vision-model", "model-settings", "settings-model-selection").forEach { name ->
                            check(petContext.getSharedPreferences(name, 0).edit().clear().commit())
                        }
                    } finally { petDirectory.deleteRecursively() }
                }
            }
        }
    }

    fun testPetRuntimeFailureDoesNotAppearOnSettingsPage() {
        val current = start()
        val petDirectory = File(directory, "pet-runtime-failure").apply { check(mkdir()) }
        val petContext = object : ContextWrapper(testContext(fixture, "pet-runtime-failure-")) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = petDirectory
        }
        var pets: PetApplicationHost? = null
        try {
            mainThread {
                pets = PetApplicationHost(petContext, resolver = PetModelResolver { null }, onOpenSettings = {})
                val isolated = checkNotNull(pets)
                val original = isolated.host.snapshot().pet.state.settings
                assertTrue(isolated.updateSettings(original.copy(enabled = true, globalVisible = false,
                    model = PetModelSelection("missing-assistant", "missing-provider", "missing-model")))
                    is PetCommandResult.Applied)
                assertNull(isolated.host.snapshot().pet.error)
                assertFalse(isolated.host.feed(PetFood.BOWL) is PetCommandResult.Rejected)
            }
            val isolated = checkNotNull(pets)
            awaitControl("pet model failure") { isolated.host.snapshot().pet.error != null }
            val failed = isolated.host.snapshot().pet
            val failure = checkNotNull(failed.error)
            assertEquals("桌宠反应失败：桌宠独立模型请求失败", failure)
            assertEquals("missing-model", failed.state.usage.last().modelId)
            assertEquals(PetRequestStatus.FAILED, failed.state.usage.last().status)
            mainThread {
                val models = IndependentModelSettings(petContext)
                val source = SettingsModelSource(petContext, ProviderRepository(petContext))
                current.setContent {
                    MiuixTheme {
                        PetSettingsScreen(host = isolated.host, models = models, source = source,
                            assistants = emptyList(), pets = isolated,
                            onOverlayAllowedChange = isolated::setOverlayAllowed,
                            onOpenOverlayPermission = { error("Unexpected overlay permission request") })
                    }
                }
            }
            awaitUniqueTag("pet-settings-view")
            node("pet-settings-view").assertIsDisplayed()
            ui.onNodeWithText(failure).assertDoesNotExist()
            ui.onNodeWithTag("pet-options-chevron", useUnmergedTree = true).performTouchInput { click() }
            ui.onNodeWithText(failure).assertDoesNotExist()
            listOf("pet-enabled", "pet-work-reactions", "pet-global-visible", "pet-custom-model", "pet-model-configure")
                .forEach { node(it).assertIsDisplayed() }
            val stillFailed = isolated.host.snapshot().pet
            assertEquals(failure, stillFailed.error)
            assertEquals("missing-model", stillFailed.state.usage.last().modelId)
            assertEquals(PetRequestStatus.FAILED, stillFailed.state.usage.last().status)
            assertEquals(0, modelCalls.get())
        } finally {
            try { mainThread { current.setContent {} } }
            finally {
                try { mainThread { pets?.close() } }
                finally {
                    try {
                        listOf("daiyu_pet_v1", "independent-model-bindings", "independent-pet-model",
                            "independent-vision-model", "model-settings", "settings-model-selection").forEach { name ->
                            check(petContext.getSharedPreferences(name, 0).edit().clear().commit())
                        }
                    } finally { petDirectory.deleteRecursively() }
                }
            }
        }
    }

    fun testFailedSelectionPreferenceCommitKeepsInputAndDraftOwner() {
        val current = start(); val a = controller.database.create(); val b = controller.database.create()
        controller.database.draft(b.id, "B protected draft")
        mainThread { current.select(a) }; setDraft("A draft"); setSelection(1, 3)
        mainThread {
            preferences.failNextCommit = true
            try { current.select(b); fail("selection commit must reject") } catch (_: IllegalStateException) {}
        }
        assertDraft("A draft"); assertSelection(1, 3); assertEquals(a.id.value, preferences.getString("selected", null))
        setDraft("A amended draft"); setSelection(2, 4)
        assertEquals("A amended draft", controller.database.conversations().single { it.id == a.id }.draft)
        assertEquals("B protected draft", controller.database.conversations().single { it.id == b.id }.draft)
        mainThread { current.select(b) }; assertDraft("B protected draft")
        mainThread { current.select(a) }; assertDraft("A amended draft"); assertSelection(2, 4)
        mainThread {
            preferences.failNextCommit = true
            try { current.select(null); fail("new-chat selection commit must reject") } catch (_: IllegalStateException) {}
        }
        setDraft("A still owned"); assertEquals("", controller.database.draft())
        assertEquals("A still owned", controller.database.conversations().single { it.id == a.id }.draft)
        assertEquals(0, modelCalls.get())
    }
    fun testFocusedRootBelongsToHostWhenImportDialogOwnsFocus() {
        verifyFocusedImportDialogHost()
    }
    private fun verifyFocusedImportDialogHost() {
        val current = start(open = true)
        confirmation()
        val focused = focusedWindowRoot()
        mainThread {
            assertNotSame(current.window.decorView, focused)
            assertTrue(focused.isAttachedToWindow && focused.hasWindowFocus())
            val params = focused.layoutParams as android.view.WindowManager.LayoutParams
            val focusedHost = generateSequence(focused.context) {
                (it as? android.content.ContextWrapper)?.baseContext
            }.filterIsInstance<android.app.Activity>().firstOrNull()
            assertSame(current, focusedHost)
            val hostToken = current.window.attributes.token
            assertNotNull(hostToken)
            params.token?.let { assertEquals(hostToken, it) }
        }
        assertEquals(0, provider.opens.get())
        assertEquals(0, modelCalls.get())
    }
    fun testQueuedImportConfirmationRejectsFinishBeforeListenerDelivery() {
        val current = start(open = true); val before = controller.database.exportBackup(); confirmation()
        val positive = retainedClick(checkNotNull(activity), "dialog-confirm")
        // Deliver the real host callback after finish, without invoking a detached Compose node.
        mainThread { current.finish(); assertTrue(current.isFinishing); positive() }
        assertNoImport(before)
    }
    fun testDestroyedImportDialogButtonCannotImportAfterFrameworkRecreation() {
        val current = start(open = true); val before = controller.database.exportBackup(); confirmation()
        val positive = retainedClick(checkNotNull(activity), "dialog-confirm")
        activity = recreateActivity(current)
        node("dialog-confirm").assertDoesNotExist(); mainThread { positive() }; assertNoImport(before)
    }
    fun testCancelledImportConfirmationCannotAuthorizeRetainedPositiveCallback() {
        start(open = true); val before = controller.database.exportBackup(); confirmation()
        val positive = retainedClick(checkNotNull(activity), "dialog-confirm")
        node("dialog-cancel").performClick(); node("dialog-confirm").assertDoesNotExist()
        mainThread { positive() }; assertNoImport(before)
    }
    fun testBusyReplacementRevokesRetainedImportConfirmationBeforeAndAfterCompletion() {
        start(open = true); val before = controller.database.exportBackup(); confirmation()
        val positive = retainedClick(checkNotNull(activity), "dialog-confirm")
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        try {
            mainThread { controller.dataTask(work = {
                entered.countDown(); check(release.await(10, java.util.concurrent.TimeUnit.SECONDS)); "完成"
            }) }
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            node("dialog-confirm").assertDoesNotExist(); mainThread { positive() }
            assertEquals(0, provider.opens.get()); assertEquals(before, controller.database.exportBackup())
            release.countDown(); awaitControl("busy finished") { !controller.dataBusy }
            mainThread { positive() }; assertNoImport(before)
        } finally { release.countDown() }
    }
    fun testDestroyedModelSettingsSaveCannotWriteAfterFrameworkRecreation() {
        val current = start(); openModels()
        editModel("Base URL", "https://fixture.invalid")
        editModel("API Key", "synthetic-lifecycle-key"); providerSave().assertIsEnabled()
        val save = retainedClick(checkNotNull(activity), "model-save")
        val before = HashMap(fixture.getSharedPreferences("model-settings", 0).all)
        activity = recreateActivity(current)
        node("model-save").assertDoesNotExist(); mainThread { save() }
        assertEquals(before, fixture.getSharedPreferences("model-settings", 0).all); assertEquals(0, modelCalls.get())
    }
}
