package app.daiyu.android

import android.app.Application
import android.content.Context
import android.test.InstrumentationTestCase
import app.daiyu.android.context.ContextService
import app.daiyu.android.domain.*
import app.daiyu.android.storage.*
import app.daiyu.android.title.*
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Real sendPrepared/SQLite/Runner, synthetic transports only. No provider requests. */
@Suppress("DEPRECATION")
class ControllerTitleProductionTest : InstrumentationTestCase() {
    private class FixtureApplication(base: Context) : Application() {
        val balances = fixtureProviderBalances()
        init { attachBaseContext(base) }
        private val files = File(base.cacheDir, "controller-title-${UUID.randomUUID()}").apply { mkdirs() }
        override fun getFilesDir(): File = files
        override fun getApplicationContext(): Context = this
    }
    private class Fixture(val app: FixtureApplication, val db: ConversationDatabase, val controller: ChatController,
        val titleStore: TitleModelSettingsStore, val entered: CountDownLatch, val release: CountDownLatch,
        val cancelled: AtomicInteger, val calls: AtomicInteger,
        val mainEntered: CountDownLatch, val releaseMain: CountDownLatch)
    private val fixtures = mutableListOf<Fixture>()
    private fun main(work: () -> Unit) {
        val failure = AtomicReference<Throwable>()
        instrumentation.runOnMainSync { try { work() } catch (t: Throwable) { failure.set(t) } }
        failure.get()?.let { throw it }
    }
    private fun await(latch: CountDownLatch) = assertTrue("timeout", latch.await(10, TimeUnit.SECONDS))
    private fun state(f: Fixture, condition: () -> Boolean) {
        val done = CountDownLatch(1)
        val listener: () -> Unit = { if (condition()) done.countDown() }
        main { f.controller.observe(listener); listener() }
        try { await(done) } finally { main { f.controller.unobserve(listener) } }
    }
    private fun fresh(parentStatus: RunStatus = RunStatus.COMPLETED, customTitle: Boolean = true,
        mainVision: Boolean? = null, holdMain: Boolean = false): Fixture {
        val id = UUID.randomUUID().toString()
        val app = FixtureApplication(testContext(instrumentation.targetContext, "controller-title-$id-"))
        val db = ConversationDatabase(app)
        val settings = ModelSettingsStore(app, "synthetic-title-main-$id")
        settings.save(ModelSettings("https://main.invalid", "synthetic-main", "synthetic-key", false))
        if (mainVision != null) {
            settings.modelCatalogSnapshot()
            settings.modelCatalog.updateRegisteredModel(settings.load().model) { current ->
                val record = checkNotNull(current)
                record.copy(settings = record.settings.copy(visionOverride = mainVision))
            }
        }
        var stored: ModelSettings? = null
        val titleStore = TitleModelSettingsStore(app.getSharedPreferences("title-fixture", 0),
            { checkNotNull(stored) }, { p, _, _ -> stored = p }, "title-fixture-$id")
        if (customTitle) titleStore.save(TitleModelProfile(TitleModelBinding("synthetic-title", "fixed"),
            ModelSettings("https://title.invalid", "synthetic-title", "synthetic-key", false)))
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val cancelled = AtomicInteger(); val calls = AtomicInteger()
        val mainEntered = CountDownLatch(1); val releaseMain = CountDownLatch(if (holdMain) 1 else 0)
        val controller = ChatController(app, db, settings, app.getSharedPreferences("conversation-ui", 0),
            model = { CatalogFixturePort { object : ModelSession {
                override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                    mainEntered.countDown(); await(releaseMain)
                    if (parentStatus == RunStatus.FAILED) error("synthetic parent failure")
                    sink(ModelEvent.TextFinal("a", "已保存回答"))
                }
                override fun cancel() { }
            } } }, titleModelFactory = { frozen ->
                assertEquals(if (customTitle) "synthetic-title" else "synthetic-main", frozen.model)
                CatalogFixturePort { object : ModelSession {
                    override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                        calls.incrementAndGet(); entered.countDown(); await(release)
                        sink(ModelEvent.Usage(7, null, 1))
                        sink(ModelEvent.TextFinal("t", "生产标题"))
                    }
                    override fun cancel() { cancelled.incrementAndGet() }
                } }
            }, titleSettingsOverride = titleStore, providerBalanceHost = { app.balances })
        return Fixture(app, db, controller, titleStore, entered, release, cancelled, calls, mainEntered, releaseMain).also {
            fixtures.add(it); state(it) { controller.ready }; assertNull(controller.problem)
        }
    }
    private fun send(f: Fixture, conversation: Conversation? = null): Conversation {
        if (conversation == null) f.db.draft("首问") else f.db.draft(conversation.id, "后问")
        val done = CountDownLatch(1)
        val result = AtomicReference<ChatController.TextSendResult>()
        val ticket = ChatController.TextSendTicket()
        main { assertTrue(f.controller.sendText(conversation, 1, 1, if (conversation == null) "首问" else "后问", ticket) {
            result.set(it); f.controller.acknowledgeTextSend(ticket); done.countDown()
        }) }
        await(done)
        return (result.get() as ChatController.TextSendResult.Accepted).conversation
    }
    override fun tearDown() {
        try { fixtures.forEach {
            it.releaseMain.countDown(); it.release.countDown(); it.controller.close(); it.app.balances.close(); it.db.close()
            it.app.deleteDatabase("conversations.db"); it.app.filesDir.deleteRecursively()
        } } finally { super.tearDown() }
    }

    fun testUnconfiguredTitleUsesTheAcceptedChatModelAfterPersist() {
        val f = fresh(customTitle = false)
        send(f); await(f.entered)
        f.release.countDown(); state(f) { f.controller.titleRevision == 1L }
        assertEquals("生产标题", f.db.conversations().single().title)
        assertEquals(1, f.calls.get())
        assertNull(f.controller.consumeTitleNotice())
    }

    fun testHeldTitleRunsOnlyOnceAndSurvivesNormalChatCleanup() {
        val f = fresh(); val saved = send(f); await(f.entered)
        state(f) { f.controller.active == null }
        assertEquals(RunStatus.COMPLETED, f.db.messages(saved.id).last().second.status)
        // A separate title worker neither occupies the chat lane nor gets revoked by cleanupRun.
        send(f, f.db.conversations().single()); state(f) { f.controller.active == null }
        assertEquals(1, f.calls.get()); assertEquals(0, f.cancelled.get())
        f.release.countDown(); state(f) { f.controller.titleRevision == 1L }
        assertEquals("生产标题", f.db.conversations().single().title)
        assertEquals(1L, ContextService(f.app, f.db).usage(saved.id.value).requests)
        assertNull(f.controller.consumeTitleNotice())
    }

    fun testBrokenTitleConfigurationStillAcceptsChatAndRetainsFailureNotice() {
        val f = fresh()
        check(f.app.getSharedPreferences("title-fixture", 0).edit()
            .putString(TitleModelSettingsStore.KEY, "{}").commit())
        val saved = send(f)
        state(f) { f.controller.active == null }
        assertEquals(RunStatus.COMPLETED, f.db.messages(saved.id).last().second.status)
        assertEquals("新会话", f.db.conversations().single().title)
        assertEquals(0, f.calls.get())
        assertEquals(0L, f.controller.titleRevision)
        assertTrue(checkNotNull(f.controller.consumeTitleNotice()).contains("标题"))
        send(f, f.db.conversations().single())
        state(f) { f.controller.active == null }
        assertEquals(4, f.db.messages(saved.id).size)
        assertEquals(0, f.calls.get())
    }

    fun testTextWithoutImagesIgnoresInvalidAuxiliaryVisionForEitherMainCapability() {
        for (native in listOf(true, false)) {
            val f = fresh(customTitle = false, mainVision = native)
            f.controller.independentModels.save(IndependentModelSettings.Slot.VISION,
                ModelSettings("https://aux.invalid", "vision", "synthetic-key", false), null, true, null)
            val saved = send(f)
            await(f.entered); f.release.countDown()
            state(f) { f.controller.active == null && f.controller.titleRevision == 1L }
            assertEquals(RunStatus.COMPLETED, f.db.messages(saved.id).last().second.status)
            assertEquals("生产标题", f.db.conversations().single().title)
            assertNull(f.controller.problem)
            assertNull(f.controller.consumeTitleNotice())
        }
    }

    fun testSameValueRenameWhileTitleHeldWinsButActualUsageIsRecorded() {
        val f = fresh(); val saved = send(f); await(f.entered)
        state(f) { f.controller.active == null }
        f.db.rename(saved.id, "新会话")
        f.release.countDown(); state(f) { f.controller.titleNotice != null }
        assertEquals("新会话", f.db.conversations().single().title)
        assertEquals(1L, ContextService(f.app, f.db).usage(saved.id.value).requests)
        assertEquals(0L, f.controller.titleRevision); assertEquals(1, f.calls.get())
    }

    fun testCloseDoesNotJoinUiAndKeepsStorageUntilHeldTitleWorkerActuallyExits() {
        val f = fresh(); send(f); await(f.entered); state(f) { f.controller.active == null }
        val sql = f.db.writableDatabase
        main { f.controller.close() } // cancel is deliberately not a fake drain acknowledgment
        assertTrue(f.cancelled.get() > 0)
        assertTrue("storage must remain alive for late usage persistence", sql.isOpen)
        f.release.countDown(); f.controller.close() // instrumentation worker may wait for drain
        assertFalse(sql.isOpen)
    }

    fun testDisableHeldProductionRequestCancelsWithoutChangingAcceptedChat() {
        val f = fresh(); val saved = send(f); await(f.entered)
        f.titleStore.disable(); assertTrue(f.cancelled.get() > 0)
        state(f) { f.controller.active == null }
        assertEquals(RunStatus.COMPLETED, f.db.messages(saved.id).last().second.status)
        f.release.countDown(); state(f) { f.controller.titleNotice != null }
        assertEquals("新会话", f.db.conversations().single().title)
        assertEquals(1L, ContextService(f.app, f.db).usage(saved.id.value).requests)
    }

    fun testPersistedEmptyConversationFirstTurnNamesOnceWithoutCreatingAnotherConversation() {
        val f = fresh(); val empty = f.db.create("default")
        assertEquals(0, f.calls.get())
        val accepted = send(f, empty); await(f.entered)
        state(f) { f.controller.active == null }
        assertEquals(empty.id, accepted.id)
        assertEquals(empty.id, f.db.conversations().single().id)
        send(f, f.db.conversations().single()); state(f) { f.controller.active == null }
        assertEquals(1, f.calls.get())
        f.release.countDown(); state(f) { f.controller.titleRevision == 1L }
        assertEquals("生产标题", f.db.conversations().single().title)
    }

    fun testRenamedEmptyConversationNeverStartsTitle() {
        val f = fresh(); val empty = f.db.create("default")
        f.db.rename(empty.id, "自定标题")
        send(f, empty); state(f) { f.controller.active == null }
        assertEquals(0, f.calls.get())
        assertEquals("自定标题", f.db.conversations().single().title)
    }

    fun testTitleSavesWhileFirstReplyIsStillRunning() {
        val f = fresh(holdMain = true); val saved = send(f)
        await(f.mainEntered); await(f.entered)
        assertEquals(listOf(RunStatus.COMPLETED, RunStatus.RUNNING), f.db.messages(saved.id).map { it.second.status })
        f.release.countDown(); state(f) { f.controller.titleRevision == 1L }
        assertEquals("生产标题", f.db.conversations().single().title)
        assertEquals(RunStatus.RUNNING, f.db.messages(saved.id).last().second.status)
        assertEquals(1L, ContextService(f.app, f.db).usage(saved.id.value).requests)
        f.releaseMain.countDown(); state(f) { f.controller.active == null }
        assertEquals(1, f.calls.get())
    }

    fun testFailedFirstReplyDoesNotCancelOrBlockTitle() {
        val f = fresh(RunStatus.FAILED, holdMain = true); val saved = send(f)
        await(f.mainEntered); await(f.entered)
        f.releaseMain.countDown(); state(f) { f.controller.active == null }
        assertEquals(RunStatus.FAILED, f.db.messages(saved.id).last().second.status)
        f.release.countDown(); state(f) { f.controller.titleRevision == 1L }
        assertEquals("生产标题", f.db.conversations().single().title)
        assertEquals(1, f.calls.get())
    }
}
