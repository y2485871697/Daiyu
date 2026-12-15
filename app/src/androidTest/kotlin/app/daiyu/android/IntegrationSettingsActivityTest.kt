package app.daiyu.android

import android.content.ContextWrapper
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.*
import androidx.lifecycle.lifecycleScope
import app.daiyu.android.model.ProviderHeaders
import app.daiyu.android.model.ProviderRequestOptions
import app.daiyu.android.model.catalog.CatalogCommitResult
import app.daiyu.android.model.catalog.CatalogModelParameters
import app.daiyu.android.skills.SkillBundle
import app.daiyu.android.skills.SkillStore
import app.daiyu.android.skills.SkillToolRegistry
import app.daiyu.android.ui.screens.chat.conversation.ChatModelPickerState
import app.daiyu.android.ui.screens.chat.conversation.LocalCatalogChatModelPickerSession
import kotlinx.coroutines.Job
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@Suppress("DEPRECATION")
class IntegrationSettingsActivityTest : ComposeActivityTestCase() {
    override val engineeringUi: Boolean
        get() = name !in setOf(
            "testCustomRequestHeaderSaveReopenRejectsOwnedHeaderAndHidesUnsupportedTiers",
            "testUnavailableRequestPolicyRequiresExplicitReplacementWithoutLosingOriginalOnFailure",
        )
    private lateinit var fixture: RunControlFixture
    private lateinit var original: ChatController
    private lateinit var directory: File
    private lateinit var activity: MainActivity
    override fun runBare() {
        val finished = CountDownLatch(1)
        val testThread = Thread.currentThread()
        Thread({
            if (!finished.await(60, TimeUnit.SECONDS)) {
                val threads = listOf(testThread, android.os.Looper.getMainLooper().thread)
                val trace = threads.joinToString("\n") { thread ->
                    "${thread.name} (${thread.state}):\n" + thread.stackTrace.joinToString("\n") { "  at $it" }
                }
                android.util.Log.e("DaiyuTestStall", "$name\n$trace")
                instrumentation.sendStatus(2, android.os.Bundle().apply {
                    putString("stream", "\nStall diagnostics: $name\n$trace\n")
                })
            }
        }, "integration-settings-stall-diagnostics").apply { isDaemon = true; start() }
        try { super.runBare() } finally { finished.countDown() }
    }
    override fun setUp() {
        super.setUp()
        val base = instrumentation.targetContext
        directory = File(base.cacheDir, "integration-settings-${UUID.randomUUID()}").apply { check(mkdirs()) }
        fixture = RunControlFixture(object : ContextWrapper(base) { override fun getFilesDir() = directory })
        awaitControl("ready") { fixture.controller.ready }
        mainThread { val app = base.applicationContext as ChatApplication; original = app.controller; app.controller = fixture.controller }
        activity = startMain()
    }
    override fun tearDown() {
        try {
            mainThread { activity.finish(); (instrumentation.targetContext.applicationContext as ChatApplication).controller = original }
            fixture.application.getSharedPreferences("runtime-skills-v1-settings", 0).edit().clear().commit()
            fixture.close(); directory.deleteRecursively()
        } finally { super.tearDown() }
    }
    private class CatalogConnection(url: java.net.URL, val entered: CountDownLatch, val release: CountDownLatch,
        val body: String, val status: Int) : java.net.HttpURLConnection(url) {
        @Volatile var disconnected = false
        override fun connect() {}
        override fun disconnect() { disconnected = true }
        override fun usingProxy() = false
        override fun getResponseCode(): Int {
            check(android.os.Looper.myLooper() != android.os.Looper.getMainLooper())
            entered.countDown(); check(release.await(10, TimeUnit.SECONDS)); return status
        }
        override fun getInputStream() = body.byteInputStream()
    }
    private val catalogRequests = AtomicInteger()
    private fun catalogue(body: String = """{"data":[{"id":"first"},{"id":"second"}]}""", status: Int = 200, held: Boolean = false):
        Triple<CountDownLatch, CountDownLatch, AtomicReference<CatalogConnection>> {
        fixture.settings.modelCatalogSnapshot()
        val entered = CountDownLatch(1); val release = CountDownLatch(if (held) 1 else 0)
        val connection = AtomicReference<CatalogConnection>()
        fixture.controller.modelCatalog = app.daiyu.android.model.catalog.ModelCatalogService(
            { error("draft must not load saved credentials") }, app.daiyu.android.model.catalog.RemoteModelFetcher { url ->
                catalogRequests.incrementAndGet()
                CatalogConnection(url, entered, release, body, status).also { connection.set(it) }
            })
        return Triple(entered, release, connection)
    }
    private fun fetchReady(): SemanticsNodeInteraction {
        ui.waitForIdle()
        mainThread {
            WindowCompat.getInsetsController(activity.window, activity.window.decorView)
                .hide(WindowInsetsCompat.Type.ime())
        }
        ui.waitForIdle()
        selectProviderTab("模型")
        reveal("model-catalog-fetch")
        ui.waitUntil(timeoutMillis = 5_000) {
            ui.onAllNodesWithTag("model-catalog-fetch").fetchSemanticsNodes().singleOrNull()?.config?.let {
                it.getOrNull(SemanticsProperties.Disabled) == null
            } == true
        }
        return node("model-catalog-fetch").assertIsEnabled()
    }
    private fun fetch() {
        fetchReady().performSemanticsAction(SemanticsActions.OnClick) { assertTrue(it()) }
    }
    private fun awaitCatalogEntered(entered: CountDownLatch) {
        ui.waitUntil(timeoutMillis = 5_000) { entered.count == 0L }
        assertEquals("catalog request entered", 0L, entered.count)
    }
    private fun finished(connection: AtomicReference<CatalogConnection>) {
        ui.waitUntil(timeoutMillis = 5_000) { connection.get()?.disconnected == true }
        assertTrue("catalog finished", connection.get()?.disconnected == true)
        ui.waitForIdle()
    }
    // Explicit setup/migration only. Opening or refreshing the chat picker must never register
    // a provider or fetch a remote list. Match the active policy so only the model ID changes.
    private fun seedChatPickerCatalog() {
        val saved = fixture.settings.load()
        val snapshot = fixture.settings.modelCatalogSnapshot()
        assertEquals(CatalogCommitResult.COMMITTED, fixture.settings.modelCatalog.compareAndAppend(
            snapshot.providerIdentity, snapshot.revision,
            listOf("first", "second").map { CatalogModelParameters.fromCurrent(saved.copy(model = it)) },
        ) { false })
    }
    fun testChatPickerSwitchesExactLocalProviderWithoutNetworkOrChangingOtherAccount() {
        seedChatPickerCatalog()
        val providers = fixture.controller.providers
        val saved = fixture.settings.load()
        val registered = providers.registerConfigured(providers.snapshot().revision, "Other fixture", saved,
            protocolChangeAuthorized = false, admit = {})
        val other = registered.providers.single { it.name == "Other fixture" }
        providers.withEditor(providers.editor(other.slotId)) { store ->
            val snapshot = store.modelCatalogSnapshot()
            assertEquals(CatalogCommitResult.COMMITTED, store.modelCatalog.compareAndAppend(
                snapshot.providerIdentity, snapshot.revision,
                listOf(CatalogModelParameters.fromCurrent(saved.copy(model = "second")))) { false })
        }
        providers.setEnabled(registered.revision, other.slotId, true)
        val before = providers.snapshot()
        val frozen = providers.freezeActive()
        val database = fixture.database.exportBackup()
        val bindings = modelBindings()
        val calls = guardChatPickerNetwork()
        node("chat-model").performClick(); awaitChatPickerLoaded()
        node("chat-model-list").scrollToDescendant(hasTestTag("chat-model-provider:${other.slotId}"))
        node("chat-model-provider:${other.slotId}").assertTextContains("Other fixture").performClick()
        node("chat-model-list").scrollToDescendant(hasTestTag("chat-model-option:${other.slotId}:second"))
        node("chat-model-option:${other.slotId}:second").assertIsNotSelected().performClick()
        awaitControl("provider catalog selected") {
            fixture.database.modelBinding(null) == expectedChatBinding("second", other.slotId) && !fixture.controller.dataBusy
        }
        assertEquals(before, providers.snapshot())
        assertEquals(saved, fixture.settings.load())
        assertEquals(frozen, providers.freezeActive())
        assertChatBinding("second", other.slotId)
        assertEquals(bindings + ("" to expectedChatBinding("second", other.slotId)), modelBindings())
        assertEquals(database, fixture.database.exportBackup())
        awaitChatPickerReady()
        node("chat-model-picker").assertIsDisplayed()
        node("chat-model-option:second").assertIsSelected()
        closeChatPicker()
        node("chat-model").performClick(); awaitChatPickerReady()
        node("chat-model-option:second").assertIsSelected()
        assertChatPickerOffline(calls)
        assertEquals(0, fixture.opens.get())
    }

    private fun modelBindings(): Map<String, app.daiyu.android.storage.ConversationModelBinding?> =
        fixture.database.readableDatabase.rawQuery(
            "SELECT owner_id,provider_slot,local_model_id FROM conversation_model_selections ORDER BY owner_id", null,
        ).use { cursor -> buildMap {
            while (cursor.moveToNext()) put(cursor.getString(0), if (cursor.isNull(1)) null else
                app.daiyu.android.storage.ConversationModelBinding(cursor.getString(1), cursor.getString(2)))
        } }
    private fun expectedChatBinding(model: String, provider: String = app.daiyu.android.storage.ProviderRegistry.PRIMARY):
        app.daiyu.android.storage.ConversationModelBinding {
        val repo = fixture.controller.providers
        val record = checkNotNull(repo.catalogSnapshot(repo.editor(provider)).models.singleOrNull { it.id == model })
        return app.daiyu.android.storage.ConversationModelBinding(provider, record.settings.localIdentity)
    }
    private fun assertChatBinding(model: String, provider: String = app.daiyu.android.storage.ProviderRegistry.PRIMARY) {
        assertEquals(expectedChatBinding(model, provider), fixture.database.modelBinding(null))
        val (editor, editing) = fixture.controller.conversationModelEditing(null)
        assertEquals(provider, editor.slotId)
        val expected = fixture.controller.providers.withEditor(editor) { store ->
            val record = store.localModelCatalogSnapshot()!!.models.single { it.id == model }
            record.settings.applyTo(store.load(), record.id)
        }
        assertEquals(expected, editing.settings)
    }

    private class PickerNetworkCalls {
        val savedCredentials = AtomicInteger()
        val connections = AtomicInteger()
    }
    private fun guardChatPickerNetwork(): PickerNetworkCalls {
        val calls = PickerNetworkCalls()
        fixture.controller.modelCatalog = app.daiyu.android.model.catalog.ModelCatalogService(
            { calls.savedCredentials.incrementAndGet(); error("local picker must not load remote credentials") },
            app.daiyu.android.model.catalog.RemoteModelFetcher {
                calls.connections.incrementAndGet(); error("local picker must not open a remote connection")
            })
        return calls
    }
    private fun assertChatPickerOffline(calls: PickerNetworkCalls) {
        assertEquals(0, calls.savedCredentials.get())
        assertEquals(0, calls.connections.get())
    }
    private fun awaitChatPickerLoaded() {
        awaitUniqueTag("chat-model-picker")
        awaitUniqueTag("chat-model-list")
        ui.waitUntil(5_000) {
            var settled = false
            mainThread {
                val state = invokeHost(activity, "getChatModelPicker") as? ChatModelPickerState
                settled = state != null && !state.loading && !state.switching
            }
            settled && ui.onAllNodesWithTag("chat-model-picker").fetchSemanticsNodes().singleOrNull()?.config?.let {
                it.getOrNull(SemanticsProperties.StateDescription) == "模型目录读取完成"
            } == true
        }
    }
    private fun closeChatPicker() {
        val picker = node("chat-model-picker")
        awaitDialogEnter(picker)
        awaitNodeWindowFocus(picker)
        node("preview-dialog-scrim").performSemanticsAction(SemanticsActions.OnClick) { assertTrue(it()) }
        ui.waitUntil(5_000) { ui.onAllNodesWithTag("chat-model-picker").fetchSemanticsNodes().isEmpty() }
        awaitNodeWindowFocus(node("chat-model"))
        dismissIme()
    }
    private fun reopenChatPicker() {
        closeChatPicker()
        node("chat-model").performClick()
        awaitChatPickerLoaded()
    }
    private fun awaitChatPickerReady() {
        awaitChatPickerLoaded()
        node("chat-model-list").scrollToDescendant(hasTestTag("chat-model-option:second"))
        node("chat-model-option:second").assertIsEnabled()
    }
    // Retain the exact visit's capability, not an ID that could be resolved against a new visit.
    private fun retainedChatPickerSelection(): () -> Unit {
        val owner = checkNotNull(MainActivity::class.java.getDeclaredField("chatModelOwner")
            .apply { isAccessible = true }.get(activity))
        val session = MainActivity::class.java.getDeclaredField("chatModelSession")
            .apply { isAccessible = true }.get(activity) as LocalCatalogChatModelPickerSession
        val ticket = checkNotNull(session.selectionFor("second"))
        val select = MainActivity::class.java.declaredMethods.single {
            it.name == "selectChatModel" && it.parameterCount == 4
        }.apply { isAccessible = true }
        return { select.invoke(activity, ticket, owner, session, session.state.providerId); Unit }
    }
    fun testUnboundChatModelPickerOmitsLocalDirectoryPromptAndKeepsSelection() {
        seedChatPickerCatalog()
        app.daiyu.android.storage.ConversationModelSelections.write(fixture.database.writableDatabase, null, null)
        assertNull(fixture.database.modelBinding(null))
        val calls = guardChatPickerNetwork()
        val before = fixture.settings.load()
        setDraft("没有选定模型时保留草稿")
        val database = fixture.database.exportBackup()
        val modelButton = node("chat-model")
        awaitNodeWindowFocus(modelButton)
        modelButton.assertIsDisplayed().assertIsEnabled().performClick()
        awaitChatPickerLoaded()
        ui.onNodeWithText("请选择本地目录中的模型").assertDoesNotExist()
        val provider = app.daiyu.android.storage.ProviderRegistry.PRIMARY
        node("chat-model-provider:$provider").assertIsDisplayed().performClick()
        val option = "chat-model-option:$provider:second"
        node("chat-model-list").scrollToDescendant(hasTestTag(option))
        node(option).assertIsDisplayed().assertIsEnabled().performClick()
        awaitControl("unbound chat model selected") { !fixture.controller.dataBusy }
        awaitChatPickerReady()
        node("chat-model-picker").assertIsDisplayed()
        node("chat-model-option:second").assertIsSelected()
        closeChatPicker()
        assertChatBinding("second")
        assertEquals(before, fixture.settings.load())
        assertEquals(database, fixture.database.exportBackup())
        assertDraft("没有选定模型时保留草稿")
        assertChatPickerOffline(calls)
        assertEquals(0, fixture.opens.get())
    }

    fun testChatModelButtonOpensPickerAndSelectionPreservesConfigurationAndDraft() {
        seedChatPickerCatalog()
        val calls = guardChatPickerNetwork()
        val before = fixture.settings.load()
        val bindings = modelBindings()
        setDraft("切换模型时保留草稿")
        assertDraft("切换模型时保留草稿")
        val database = fixture.database.exportBackup()
        val catalog = fixture.settings.localModelCatalogSnapshot()
        node("chat-model").performClick()
        awaitChatPickerReady()
        node("page:主模型服务商").assertDoesNotExist()
        assertChatPickerOffline(calls)
        reopenChatPicker()
        awaitChatPickerReady()
        assertEquals(catalog, fixture.settings.localModelCatalogSnapshot())
        assertEquals(before, fixture.settings.load())
        assertEquals(database, fixture.database.exportBackup())
        assertChatPickerOffline(calls)
        node("chat-model-search").performTextReplacement("second")
        node("chat-model-search").assertEditableText("second")
        dismissIme()
        awaitChatPickerReady()
        node("chat-model-option:first").assertDoesNotExist()
        node("chat-model-option:second").assertIsDisplayed().assertIsEnabled().performClick()
        awaitControl("chat model selected") { !fixture.controller.dataBusy }
        awaitChatPickerLoaded()
        node("chat-model-picker").assertIsDisplayed()
        node("chat-model-option:second").assertIsSelected()
        closeChatPicker()
        node("chat-model-picker").assertDoesNotExist()
        assertEquals(before, fixture.settings.load())
        assertChatBinding("second")
        assertEquals(bindings + ("" to expectedChatBinding("second")), modelBindings())
        assertEquals(database, fixture.database.exportBackup())
        assertDraft("切换模型时保留草稿")
        assertChatPickerOffline(calls)
        assertEquals(0, fixture.opens.get())
    }
    fun testRetainedChatModelReloadKeepsPresentationWhileRevalidating() {
        seedChatPickerCatalog()
        val calls = guardChatPickerNetwork()
        val before = fixture.settings.load()
        setDraft("复读模型时保留草稿")
        node("chat-model").performClick(); awaitChatPickerReady()
        node("chat-model-search").performTextReplacement("second"); dismissIme()
        val sessionField = MainActivity::class.java.getDeclaredField("chatModelSession").apply { isAccessible = true }
        val ownerField = MainActivity::class.java.getDeclaredField("chatModelOwner").apply { isAccessible = true }
        var previousSession: Any? = null
        lateinit var stale: () -> Unit
        mainThread { previousSession = sessionField.get(activity); stale = retainedChatPickerSelection() }
        // Reproduce the committed binding and pending state passed by the save-success callback.
        val committedBinding = expectedChatBinding("second")
        app.daiyu.android.storage.ConversationModelSelections.write(
            fixture.database.writableDatabase, null, committedBinding)
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        val holder = Thread {
            try { fixture.settings.modelCatalog.configurationChange {
                entered.countDown(); check(release.await(10, TimeUnit.SECONDS))
            } } catch (problem: Throwable) { failure.set(problem) }
        }.apply { start() }
        try {
            awaitCatalogEntered(entered)
            mainThread {
                val picker = invokeHost(activity, "getChatModelPicker") as ChatModelPickerState
                invokeHost(activity, "setChatModelPicker", picker.copy(switching = true))
                MainActivity::class.java.getDeclaredMethod("reloadChatModels", Any::class.java, Boolean::class.javaPrimitiveType)
                    .apply { isAccessible = true }.invoke(activity, ownerField.get(activity), true)
                val pending = invokeHost(activity, "getChatModelPicker") as ChatModelPickerState
                assertFalse(pending.loading); assertTrue(pending.switching); assertFalse(pending.enabled)
                assertSame(previousSession, sessionField.get(activity))
                stale()
            }
            node("chat-model-picker").assertIsDisplayed()
            node("chat-model-search").assertEditableText("second")
            node("chat-model-option:second").assertIsNotEnabled()
            ui.onNodeWithText("正在读取模型目录…").assertDoesNotExist()
            ui.onNodeWithText("当前任务结束后可切换模型").assertDoesNotExist()
            assertEquals(committedBinding, fixture.database.modelBinding(null))
            release.countDown(); holder.join(5_000)
            assertFalse("local catalog lease released", holder.isAlive)
            failure.get()?.let { throw it }
            ui.waitUntil(5_000) {
                var ready = false
                mainThread {
                    val state = invokeHost(activity, "getChatModelPicker") as ChatModelPickerState
                    ready = sessionField.get(activity) !== previousSession && !state.switching && !state.loading && state.enabled
                }
                ready
            }
            awaitChatPickerReady()
            node("chat-model-option:second").assertIsSelected()
            node("chat-model-search").assertEditableText("second")
            closeChatPicker()
            assertEquals(before, fixture.settings.load())
            assertChatBinding("second")
            assertDraft("复读模型时保留草稿")
            assertChatPickerOffline(calls)
            assertEquals(0, fixture.opens.get())
        } finally { release.countDown(); holder.join(10_000) }
    }

    fun testOldPickerSelectionCannotBorrowReopenedPickerOwner() {
        seedChatPickerCatalog()
        val calls = guardChatPickerNetwork()
        val before = fixture.settings.load()
        val bindings = modelBindings()
        setDraft("旧选择不得借用新页面")
        assertDraft("旧选择不得借用新页面")
        dismissIme()
        ui.mainClock.advanceTimeByFrame()
        ui.waitForIdle()
        val database = fixture.database.exportBackup()
        node("chat-model").performClick(); awaitChatPickerReady()
        lateinit var stale: () -> Unit
        mainThread { stale = retainedChatPickerSelection() }
        closeChatPicker()
        mainThread { stale() }
        node("chat-model-picker").assertDoesNotExist()
        assertEquals(before, fixture.settings.load())
        assertEquals(bindings, modelBindings())
        node("chat-model").performClick(); awaitChatPickerReady()
        mainThread { stale() }
        assertFalse(fixture.controller.dataBusy)
        assertEquals(before, fixture.settings.load())
        assertEquals(bindings, modelBindings())
        node("chat-model-picker").assertExists()
        node("chat-model-option:second").performClick()
        awaitControl("new picker selection") { !fixture.controller.dataBusy }
        awaitChatPickerLoaded()
        node("chat-model-picker").assertIsDisplayed()
        node("chat-model-option:second").assertIsSelected()
        closeChatPicker()
        assertEquals(before, fixture.settings.load())
        assertChatBinding("second")
        assertEquals(bindings + ("" to expectedChatBinding("second")), modelBindings())
        assertEquals(database, fixture.database.exportBackup())
        assertDraft("旧选择不得借用新页面")
        assertChatPickerOffline(calls)
        assertEquals(0, fixture.opens.get())
    }
    fun testPausedChatModelPickerRevokesOldSelectionAndCannotBorrowResumedOwner() {
        seedChatPickerCatalog()
        val calls = guardChatPickerNetwork()
        val before = fixture.settings.load()
        val modelButton = node("chat-model")
        awaitNodeWindowFocus(modelButton)
        ui.waitUntil(5_000) {
            ui.onAllNodesWithTag("chat-model").fetchSemanticsNodes().singleOrNull()?.config?.let {
                it.getOrNull(SemanticsProperties.Disabled) == null
            } == true
        }
        modelButton.assertIsDisplayed().assertIsEnabled().performClick()
        awaitChatPickerReady()
        val database = fixture.database.exportBackup()
        val bindings = modelBindings()
        val sessionField = MainActivity::class.java.getDeclaredField("chatModelSession")
            .apply { isAccessible = true }
        var previousSession: Any? = null
        lateinit var stale: () -> Unit
        mainThread {
            previousSession = sessionField.get(activity)
            stale = retainedChatPickerSelection()
        }
        realPauseResume(activity, atPause = {
            stale()
            assertEquals(before, fixture.settings.load())
            assertEquals(bindings, modelBindings())
            assertFalse(fixture.controller.dataBusy)
        })
        ui.waitUntil(5_000) {
            var replaced = false
            mainThread { replaced = sessionField.get(activity)?.let { it !== previousSession } == true }
            replaced
        }
        awaitChatPickerReady()
        node("chat-model-picker").assertExists()
        mainThread { stale() }
        assertEquals(before, fixture.settings.load())
        assertEquals(bindings, modelBindings())
        assertFalse(fixture.controller.dataBusy)
        assertEquals(database, fixture.database.exportBackup())
        node("chat-model-picker").assertExists()
        node("chat-model-option:second").assertIsEnabled().performClick()
        awaitControl("resumed picker selection") { !fixture.controller.dataBusy }
        awaitChatPickerLoaded()
        node("chat-model-picker").assertIsDisplayed()
        node("chat-model-option:second").assertIsSelected()
        closeChatPicker()
        assertEquals(before, fixture.settings.load())
        assertChatBinding("second")
        assertEquals(bindings + ("" to expectedChatBinding("second")), modelBindings())
        assertEquals(database, fixture.database.exportBackup())
        assertChatPickerOffline(calls)
        assertEquals(0, fixture.opens.get())
    }
    fun testDismissedChatModelPickerCannotReviveFromPendingCatalog() {
        seedChatPickerCatalog()
        val calls = guardChatPickerNetwork()
        val before = fixture.settings.load()
        val bindings = modelBindings()
        setDraft("本地目录读取取消后保留草稿")
        val database = fixture.database.exportBackup()
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val completed = CountDownLatch(1); val failure = AtomicReference<Throwable?>()
        // Block the real local read with the same catalog lease used by Controller tests.
        val holder = Thread {
            try { fixture.settings.modelCatalog.configurationChange {
                entered.countDown(); check(release.await(10, TimeUnit.SECONDS))
            } } catch (problem: Throwable) { failure.set(problem) }
        }.apply { start() }
        try {
            awaitCatalogEntered(entered)
            mainThread {
                val parent = activity.lifecycleScope.coroutineContext[Job]!!
                val previousJobs = parent.children.toSet()
                invokeHost(activity, "openChatModels", false)
                val pending = parent.children.filter { it !in previousJobs }.toList()
                assertTrue("opening picker started background work", pending.isNotEmpty())
                val remaining = AtomicInteger(pending.size)
                pending.forEach { job ->
                    job.invokeOnCompletion {
                        if (remaining.decrementAndGet() == 0) completed.countDown()
                    }
                }
            }
            awaitUniqueTag("chat-model-picker")
            ui.waitUntil(5_000) {
                ui.onAllNodesWithTag("chat-model-picker").fetchSemanticsNodes().singleOrNull()?.config
                    ?.getOrNull(SemanticsProperties.StateDescription) == "正在读取模型目录"
            }
            ui.onNodeWithText("正在读取模型目录…").assertDoesNotExist()
            node("chat-model-empty").assertDoesNotExist()
            closeChatPicker()
            release.countDown()
            holder.join(5_000)
            assertFalse("local catalog lease released", holder.isAlive)
            failure.get()?.let { throw it }
            assertTrue("dismissed local read completed", completed.await(5, TimeUnit.SECONDS))
            ui.waitForIdle()
            node("chat-model-picker").assertDoesNotExist()
            assertEquals(before, fixture.settings.load())
            assertEquals(bindings, modelBindings())
            node("chat-model").performClick(); awaitChatPickerReady()
            node("chat-model-option:second").assertExists()
            closeChatPicker()
            assertEquals(before, fixture.settings.load())
            assertEquals(bindings, modelBindings())
            assertEquals(database, fixture.database.exportBackup())
            assertDraft("本地目录读取取消后保留草稿")
            assertChatPickerOffline(calls)
            assertEquals(0, fixture.opens.get())
        } finally { release.countDown(); holder.join(10_000) }
    }
    fun testChatModelPickerRejectsChangedSettingsAndRunningTask() {
        seedChatPickerCatalog()
        val calls = guardChatPickerNetwork()
        val before = fixture.settings.load()
        val bindings = modelBindings()
        setDraft("拒绝过期选择时保留草稿")
        val database = fixture.database.exportBackup()
        node("chat-model").performClick(); awaitChatPickerReady()
        val changed = before.copy(model = "external-change")
        fixture.settings.save(changed)
        node("chat-model-option:second").performClick()
        awaitControl("chat model rejected") { !fixture.controller.dataBusy }
        val rejected = "切换未保存，请关闭后重新打开选择模型"
        ui.waitUntil(5_000) { ui.onAllNodesWithText(rejected).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(changed, fixture.settings.load())
        assertEquals(bindings, modelBindings())
        ui.onNodeWithText(rejected).assertExists()
        node("chat-model-option:second").assertIsNotEnabled()
        reopenChatPicker(); awaitChatPickerReady()
        ui.onNodeWithText(rejected).assertDoesNotExist()
        node("chat-model-list").scrollToDescendant(hasTestTag("chat-model-option:external-change"))
        node("chat-model-option:external-change").assertIsEnabled()
        closeChatPicker()
        assertEquals(changed, fixture.settings.load())
        assertEquals(bindings, modelBindings())
        assertEquals(database, fixture.database.exportBackup())
        assertDraft("拒绝过期选择时保留草稿")
        assertChatPickerOffline(calls)
        assertEquals(0, fixture.opens.get())
        val session = fixture.session(holdSeconds = 120)
        setDraft("运行时不切模型"); node("chat-send").performClick()
        awaitTextSendResult(activity)
        assertTrue(session.entered.await(5, TimeUnit.SECONDS))
        val owner = checkNotNull(fixture.controller.active)
        val runningDatabase = fixture.database.exportBackup()
        val runningBindings = modelBindings()
        val runningOpens = fixture.opens.get()
        try {
            node("chat-model").performClick()
            awaitChatPickerLoaded()
            node("chat-model-picker").assertExists()
            node("chat-model-list").scrollToDescendant(hasTestTag("chat-model-option:second"))
            node("chat-model-option:second").assertIsEnabled().performClick()
            assertFalse(fixture.controller.dataBusy)
            node("chat-model-picker").assertExists()
            assertEquals(changed, fixture.settings.load())
            assertEquals(owner, fixture.controller.active)
            assertEquals(runningBindings, modelBindings())
            assertEquals(runningDatabase, fixture.database.exportBackup())
            assertEquals(runningOpens, fixture.opens.get())
            val sessionField = MainActivity::class.java.getDeclaredField("chatModelSession")
                .apply { isAccessible = true }
            var previousSession: Any? = null
            mainThread { previousSession = sessionField.get(activity) }
            reopenChatPicker()
            ui.waitUntil(5_000) {
                var replaced = false
                mainThread { replaced = sessionField.get(activity)?.let { it !== previousSession } == true }
                replaced
            }
            node("chat-model-list").scrollToDescendant(hasTestTag("chat-model-option:second"))
            node("chat-model-option:second").assertIsEnabled().performClick()
            assertFalse(fixture.controller.dataBusy)
            node("chat-model-picker").assertExists()
            assertEquals(changed, fixture.settings.load())
            assertEquals(owner, fixture.controller.active)
            assertEquals(runningBindings, modelBindings())
            assertEquals(runningDatabase, fixture.database.exportBackup())
            assertEquals(runningOpens, fixture.opens.get())
            node("chat-model-refresh").assertDoesNotExist()
            assertEquals(changed, fixture.settings.load())
            assertEquals(owner, fixture.controller.active)
            assertEquals(runningDatabase, fixture.database.exportBackup())
            assertEquals(runningOpens, fixture.opens.get())
            assertChatPickerOffline(calls)
            closeChatPicker()
        } finally { fixture.controller.stop(owner) }
    }
    fun testCatalogImportsCheckedModelsWithoutChangingCurrentDraftOrCredentials() {
        val initial = fixture.settings.load()
        fixture.settings.save(initial.copy(endpoint = "https://catalog.invalid/v1/responses"))
        val before = fixture.settings.load()
        val requestCountBefore = catalogRequests.get()
        val (_, _, connection) = catalogue()
        openModels()
        fetch(); finished(connection)
        assertEquals(requestCountBefore + 1, catalogRequests.get())
        awaitUniqueTag("provider-model-list")
        val models = node("provider-model-list")
        awaitNodeWindowFocus(models)
        awaitDialogEnter(models)
        models.scrollToDescendant(hasTestTag("provider-model-option:second"))
        node("provider-model-option:second").assertIsDisplayed().assertIsEnabled().performClick()
        node("dialog-confirm").assertIsEnabled().performClick()
        ui.waitUntil(5_000) { ui.onAllNodesWithTag("provider-model-selection").fetchSemanticsNodes().isEmpty() }
        assertEquals(before, fixture.settings.load())
        assertEquals("https://catalog.invalid/v1/models", connection.get().url.toString())
        assertEquals("Bearer ${before.apiKey}", connection.get().getRequestProperty("Authorization"))
        assertEquals(requestCountBefore + 1, catalogRequests.get())
        val imported = fixture.settings.modelCatalogSnapshot().models
        assertTrue(imported.any { it.id == "second" }); assertFalse(imported.any { it.id == "first" })
        selectProviderTab("配置")
        node("settings-field:模型名").assertDoesNotExist()
        editModel("API Key", "new-key"); saveModel()
        awaitControl("model save") { !fixture.controller.dataBusy && fixture.settings.load().apiKey == "new-key" }
        assertEquals(before.model, fixture.settings.load().model); assertEquals("new-key", fixture.settings.load().apiKey)
    }
    fun testCatalogChangedAndRestoredDraftRevokesLateResponseAndCanRetry() {
        val (entered, release, connection) = catalogue(held = true)
        val before = fixture.settings.load(); val old = before.apiKey
        openModels()
        reveal("settings-secret-visibility:API Key").performClick()
        modelField("API Key").assertEditableText(old)
        fetch()
        try {
            awaitCatalogEntered(entered)
            selectProviderTab("配置")
            reveal("settings-secret-visibility:API Key").performClick()
            editModel("API Key", "changed"); modelField("API Key").assertEditableText("changed")
            editModel("API Key", old); modelField("API Key").assertEditableText(old)
        } finally { release.countDown() }
        finished(connection); fetchReady(); node("provider-model-selection").assertDoesNotExist()
        val (retryEntered, _, retryConnection) = catalogue()
        fetch(); awaitCatalogEntered(retryEntered); finished(retryConnection)
        awaitUniqueTag("provider-model-list")
        val models = node("provider-model-list")
        awaitNodeWindowFocus(models)
        awaitDialogEnter(models)
        models.scrollToDescendant(hasTestTag("provider-model-option:second"))
        node("provider-model-option:second").assertIsDisplayed().assertIsEnabled()
        node("dialog-cancel").assertIsEnabled().performClick(); backToChat(activity)
        node("provider-model-selection").assertDoesNotExist()
        assertEquals(old, fixture.settings.load().apiKey); assertEquals(before, fixture.settings.load())
    }
    fun testCatalogSaveFailureAndDismissRevokePendingResponse() {
        for (save in listOf(true, false)) {
            val before = fixture.settings.load()
            val requestCountBefore = catalogRequests.get()
            val (entered, release, connection) = catalogue(held = true)
            openModels()
            fetch()
            try {
                awaitCatalogEntered(entered)
                assertEquals(requestCountBefore + 1, catalogRequests.get())
                if (save) {
                    selectProviderTab("配置")
                    editModel("API Key", "")
                    providerSave().assertIsEnabled().performClick()
                } else backToChat(activity)
            } finally { release.countDown() }
            finished(connection)
            if (save) awaitControl("invalid model save") { !fixture.controller.dataBusy }
            assertEquals(requestCountBefore + 1, catalogRequests.get())
            node("provider-model-selection").assertDoesNotExist()
            assertEquals(before, fixture.settings.load())
            if (save) {
                providerSaveError()
                discardProviderChanges(activity)
                backToChat(activity)
            }
        }
    }
    fun testCatalogEmptyAndFailurePreserveSettingsAndHideResponseDetails() {
        val before = fixture.settings.load()
        for ((body, status) in listOf("""{"data":[]}""" to 200, "SECRET_RESPONSE_SENTINEL" to 401, "SECRET_RESPONSE_SENTINEL" to 200)) {
            val (_, _, connection) = catalogue(body, status); openModels(); fetch(); finished(connection)
            reveal("model-catalog-fetch").assertIsEnabled()
            val expected = if (status == 200 && body.contains("data")) "模型目录为空" else "获取失败，请重试"
            ui.waitUntil(5_000) { ui.onAllNodesWithText(expected).fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithText(expected).assertExists()
            ui.onAllNodes(hasText("SECRET_RESPONSE_SENTINEL", substring = true)).assertCountEquals(0)
            node("provider-model-selection").assertDoesNotExist()
            backToChat(activity); assertEquals(before, fixture.settings.load())
        }
    }
    private fun openRequestHeaders() = openProviderAdvanced("model-custom-headers")
    private fun headerName() = node("model-header-name:0").scrollToVisible()
    private fun headerValue() = node("model-header-value:0").scrollToVisible()
    private fun addRequestHeader(name: String, value: String) {
        openRequestHeaders()
        node("model-header-add").scrollToVisible().assertIsEnabled().performClick()
        headerName().performTextReplacement(name)
        headerValue().performTextReplacement(value)
    }
    private fun assertRequestHeader(name: String, value: String) {
        openRequestHeaders()
        headerName().assertEditableText(name)
        headerValue().assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password))
        node("settings-secret-visibility:值").scrollToVisible().performClick()
        headerValue().assertEditableText(value)
        node("settings-secret-visibility:值").scrollToVisible().performClick()
        headerValue().assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password))
    }
    private fun assertRejectedHeader() {
        providerApply().assertIsNotEnabled()
        ui.onNodeWithText("请求头名称或值无效；认证与传输请求头由系统管理。").scrollToVisible().assertIsDisplayed()
    }
    fun testCustomRequestHeaderSaveReopenRejectsOwnedHeaderAndHidesUnsupportedTiers() {
        val before = fixture.settings.load()
        val expected = ProviderHeaders.parse("""{"x-regression":"fixture-header"}""")
        openModels()
        addRequestHeader("x-regression", "fixture-header")
        closeProviderAdvanced(apply = true)
        saveModel()
        awaitControl("saved custom request header") { fixture.settings.load().customHeaders == expected }
        val saved = fixture.settings.load()
        assertEquals(before.requestOptions, saved.requestOptions)
        awaitModelEditor()
        backToChat(activity)

        openModels()
        assertRequestHeader("x-regression", "fixture-header")
        headerName().performTextReplacement("Authorization")
        assertRejectedHeader()
        assertEquals(saved, fixture.settings.load())
        headerName().performTextReplacement("x-regression")
        headerValue().performTextReplacement("corrected-header")
        closeProviderAdvanced(apply = true)
        saveModel()
        val corrected = ProviderHeaders.parse("""{"x-regression":"corrected-header"}""")
        awaitControl("saved corrected request header") { fixture.settings.load().customHeaders == corrected }
        assertEquals(saved.requestOptions, fixture.settings.load().requestOptions)
        ui.onAllNodesWithText("超快速").assertCountEquals(0)
        ui.onAllNodesWithText("Codex 档位").assertCountEquals(0)
        backToChat(activity)
        activity = recreateActivity(activity)
        openModels()
        assertRequestHeader("x-regression", "corrected-header")
        closeProviderAdvanced(apply = false)
        assertEquals(corrected, fixture.settings.load().customHeaders)
        backToChat(activity)
        assertEquals(0, fixture.opens.get())
    }
    private fun openSkills() {
        openSettings(); reveal("settings-row:Skills", "设置").performClick()
        node("page:技能").assertIsDisplayed()
    }
    private fun skillSwitch(tag: String, on: Boolean): SemanticsNodeInteraction {
        reveal(tag, "技能")
        ui.waitUntil(timeoutMillis = 5_000) {
            ui.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().singleOrNull()?.config?.let { config ->
                config.getOrNull(SemanticsProperties.Disabled) == null &&
                    config.getOrNull(SemanticsProperties.ToggleableState) == (if (on) ToggleableState.On else ToggleableState.Off)
            } == true
        }
        return ui.onNodeWithTag(tag, useUnmergedTree = true).assertIsDisplayed().assertIsEnabled().also { if (on) it.assertIsOn() else it.assertIsOff() }
    }
    fun testSkillsEntryPersistsIndividualAndGlobalSwitchesAndClosesWithActivity() {
        val name = "integration-demo"
        SkillStore(fixture.application).install(listOf(SkillBundle(mapOf("SKILL.md" to "---\nname: $name\ndescription: UI fixture\n---\nFixture instructions".toByteArray()))))
        val id = "user:$name"
        openSkills()
        skillSwitch("skills-global", on = true)
        reveal("skill-row:$id", "技能").assertIsDisplayed()
        skillSwitch("skill-switch:$id", on = true).performClick()
        skillSwitch("skill-switch:$id", on = false)
        assertFalse(SkillStore(fixture.application).list().single().enabled)
        reveal("skills-global", "技能")
        skillSwitch("skills-global", on = true).performClick()
        skillSwitch("skills-global", on = false)
        assertFalse(SkillToolRegistry(fixture.application).enabled)
        activity = recreateActivity(activity)
        node("page:技能").assertDoesNotExist(); node("skills-global").assertDoesNotExist()
        node("chat-draft").assertExists()
        openSkills()
        skillSwitch("skills-global", on = false)
        reveal("skill-row:$id", "技能").assertIsDisplayed()
        skillSwitch("skill-switch:$id", on = false)
        assertTrue(SkillToolRegistry(fixture.application).snapshot().skills.isEmpty())
    }
    fun testDamagedSkillListStillAllowsGlobalOffAndDefaultNextCaptureDoesNotReadIt() {
        val blocked = File(fixture.application.filesDir, "agent-builtin-skills-v1/installed")
        check(blocked.parentFile!!.mkdirs()); blocked.writeText("not a directory"); openSkills()
        skillSwitch("skills-global", on = true)
        ui.onNodeWithText("技能列表暂不可用", substring = true).assertExists()
        node("skills-global").performClick()
        skillSwitch("skills-global", on = false)
        val reopened = SkillToolRegistry(fixture.application); assertFalse(reopened.enabled)
        val owner = app.daiyu.android.domain.tools.TaskAuthorization("disabled-skill-test", "next")
        val scope = reopened.captureForRun(app.daiyu.android.domain.tools.SessionCapabilities(owner.sessionId, setOf(app.daiyu.android.skills.SkillRunSession.READ)), owner)
        try { assertTrue(scope.availableTools.isEmpty()) } finally { scope.close() }
        assertTrue(blocked.isFile)
        assertEquals("not a directory", blocked.readText())
    }
    fun testUnavailableRequestPolicyRequiresExplicitReplacementWithoutLosingOriginalOnFailure() {
        val prefs = fixture.application.getSharedPreferences("model-settings", 0)
        check(prefs.edit().putString("request-options", "not-json").commit())
        val before = HashMap(prefs.all)
        openModels()
        val authorization = "settings-switch:授权替换策略"
        reveal(authorization, lazyKey = "model_connection").assertIsOff()
        editModel("API Key", "replacement-key")
        saveModel()
        providerSaveError().assertTextContains("未保存，请检查输入和必要确认。")
        assertEquals(before, prefs.all)

        reveal(authorization, lazyKey = "model_connection").performClick().assertIsOn()
        addRequestHeader("Authorization", "fixture-header")
        assertRejectedHeader()
        assertEquals(before, prefs.all)

        headerName().performTextReplacement("x-regression")
        closeProviderAdvanced(apply = true)
        saveModel()
        val expectedHeaders = ProviderHeaders.parse("""{"x-regression":"fixture-header"}""")
        awaitControl("authorized replacement committed") {
            fixture.settings.load().let { it.apiKey == "replacement-key" && it.customHeaders == expectedHeaders }
        }
        assertEquals(ProviderRequestOptions(), fixture.settings.load().requestOptions)
        assertFalse(fixture.settings.loadForEditing().requestOptionsUnavailable)
        awaitModelEditor()
        backToChat(activity)
        openModels()
        reveal("settings-field:API Key", lazyKey = "model_connection")
        node(authorization).assertDoesNotExist()
        assertModelSecret("replacement-key")
        assertRequestHeader("x-regression", "fixture-header")
        closeProviderAdvanced(apply = false)
        backToChat(activity)
        assertEquals(0, fixture.opens.get())
    }
}
