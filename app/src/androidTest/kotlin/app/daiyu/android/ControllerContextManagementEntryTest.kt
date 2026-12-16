package app.daiyu.android

import android.app.Application
import android.content.Context
import android.os.Looper
import android.test.InstrumentationTestCase
import app.daiyu.android.context.*
import app.daiyu.android.domain.*
import app.daiyu.android.storage.*
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** 检查 Controller 锁、Preparation、执行器和 SQLite 的协作。
 * 注入后端用于控制取消和退出时序。 */
@Suppress("DEPRECATION")
class ControllerContextManagementEntryTest : InstrumentationTestCase() {
    private class FixtureApplication(base: Context) : Application() {
        val balances = fixtureProviderBalances()
        private val directory = File(base.cacheDir, "context-entry-${UUID.randomUUID()}").apply { mkdirs() }
        init { attachBaseContext(base) }
        override fun getApplicationContext(): Context = this
        override fun getFilesDir() = directory
    }
    private data class Fixture(val app: FixtureApplication, val db: ConversationDatabase,
        val controller: ChatController, val calls: AtomicInteger, val conversation: Conversation)
    private val fixtures = mutableListOf<Fixture>()
    private val releases = mutableListOf<CountDownLatch>()
    private fun fresh(factory: (Context, ContextService) -> ContextManagementBackend =
        { context, service -> ContextManagementWorker.production(context, service) }): Fixture {
        val app = FixtureApplication(testContext(instrumentation.targetContext, "context-entry-${UUID.randomUUID()}-"))
        val db = ConversationDatabase(app)
        val calls = AtomicInteger()
        val controller = ChatController(app, db, ModelSettingsStore(app), app.getSharedPreferences("conversation-ui", 0),
            { calls.incrementAndGet(); error("context entry must not resolve chat credentials or send") },
            contextManagementFactory = factory, providerBalanceHost = { app.balances })
        awaitControl("controller ready before seed") { controller.ready }
        assertNull(controller.problem)
        val conversation = db.create("default")
        val user = Message(MessageId("original-user"), conversation.id, RunId("original-run"), "user",
            listOf(MessageBlock.Text("body", "literal local history")), RunStatus.COMPLETED)
        val assistant = user.copy(id = MessageId("original-assistant"), role = "assistant", status = RunStatus.RUNNING)
        db.send(user, assistant); db.save(assistant.copy(status = RunStatus.COMPLETED))
        db.draft(conversation.id, "do not send this draft")
        return Fixture(app, db, controller, calls, conversation).also {
            fixtures.add(it)
            awaitControl("controller ready") { controller.ready }
            assertNull(controller.problem)
        }
    }
    private fun open(f: Fixture, generation: Long = 7): ContextManagementControllerAdapter {
        var adapter: ContextManagementControllerAdapter? = null
        controlMain { adapter = f.controller.openContextManagement(ContextManagementOwner(f.conversation.id, generation)) }
        return checkNotNull(adapter)
    }
    private fun field(controller: ChatController, name: String): Any? =
        ChatController::class.java.getDeclaredField(name).apply { isAccessible = true }.get(controller)
    private fun preparation(f: Fixture) = synchronized(f.controller) { field(f.controller, "preparation") }
    private fun idleCompression(f: Fixture) = synchronized(f.controller) {
        (field(f.controller, "idleCompressions") as Map<*, *>)[f.conversation.id]
    }
    private fun await(latch: CountDownLatch) = assertTrue("worker timed out", latch.await(10, TimeUnit.SECONDS))
    private fun release() = CountDownLatch(1).also { releases.add(it) }
    override fun tearDown() {
        try {
            releases.forEach { it.countDown() }
            fixtures.forEach { f ->
                controlMain { f.controller.stop() }
                f.controller.close()
                f.app.balances.close()
                f.app.deleteDatabase("conversations.db")
                f.app.filesDir.deleteRecursively()
            }
        } finally { super.tearDown() }
    }

    fun testOpenIsMemoryOnlyThenProductionReadUsesExistingOwnerAndLeavesDraftAndMessagesIntact() {
        val creations = AtomicInteger()
        val f = fresh { context, service ->
            check(Looper.myLooper() != Looper.getMainLooper()) { "Management backend created on UI" }
            creations.incrementAndGet()
            ContextManagementWorker.production(context, service)
        }
        val before = f.db.exportBackup()
        // Recovery already opens the shared service on its worker; opening this visit must
        // neither construct its backend nor change archive storage.
        val blobRoot = File(f.app.filesDir, "neutral-context-blobs")
        assertTrue(blobRoot.isDirectory)
        val archiveFiles = blobRoot.walkTopDown().filter { it.isFile }.associate {
            it.relativeTo(blobRoot).path to it.readBytes().toList()
        }
        assertEquals(0, creations.get())
        val adapter = open(f)
        assertEquals(archiveFiles, blobRoot.walkTopDown().filter { it.isFile }.associate {
            it.relativeTo(blobRoot).path to it.readBytes().toList()
        })
        assertEquals(0, creations.get())
        assertNull(preparation(f)) // Opening registers a visit, not a reservation.
        controlMain { adapter.refresh() }
        awaitControl("production snapshot") { adapter.state.value.operation == null && adapter.state.value.snapshot != null }
        assertEquals(1, creations.get())
        assertEquals(f.conversation.id, adapter.state.value.snapshot!!.conversationId)
        assertEquals(2, adapter.state.value.snapshot!!.originals.size)
        assertEquals(before, f.db.exportBackup())
        assertEquals("do not send this draft", f.db.conversations().single().draft)
        assertEquals(0, f.calls.get())
        controlMain { f.controller.invalidateContextManagement(adapter) }
    }

    fun testInterruptedSaveKeepsFenceAndExplainsRecoveryWithoutReadingOrSubmitting() {
        val f = fresh { _, _ -> error("recovery must not construct a compression backend") }
        val before = f.db.exportBackup()
        val failed = f.db.messages(f.conversation.id).last().second.copy(status = RunStatus.INTERRUPTED,
            error = "内存不足，运行已停止")
        val selection = ContextManagementSelection(null, app.daiyu.android.model.ProviderProtocol.RESPONSES)
        val adapter = open(f)
        controlMain {
            f.controller.fixtureGatePresentation(failed)
            try {
                repeat(2) {
                    assertFalse(adapter.submitCompression(selection))
                    assertTrue(adapter.state.value.notice.orEmpty().contains("重启代鱼"))
                    assertFalse(adapter.state.value.compressionAccepted)
                    assertNull(idleCompression(f))
                    assertNull(preparation(f))
                    assertSame(failed, f.controller.activeFor(f.conversation.id))
                }
            } finally {
                f.controller.fixtureGatePresentation(null)
                f.controller.invalidateContextManagement(adapter)
            }
        }
        assertEquals(0, f.calls.get())
        assertEquals(before, f.db.exportBackup())
    }

    fun testOneConfirmationReservesBeforeReadingAndReportsWorkerFailureWithoutRetry() {
        val entered = CountDownLatch(1)
        val unblock = release()
        val reads = AtomicInteger()
        val reason = "测试：压缩配置已失效"
        val f = fresh { context, service ->
            object : ContextManagementBackend by ContextManagementWorker.production(context, service) {
                override fun snapshotForCompression(lease: ContextManagementLease): ContextManagementSnapshot {
                    check(Looper.myLooper() != Looper.getMainLooper())
                    reads.incrementAndGet()
                    entered.countDown()
                    check(unblock.await(10, TimeUnit.SECONDS))
                    lease.checkCurrent()
                    error(reason)
                }
            }
        }
        val before = f.db.exportBackup()
        val receiptRevision = f.controller.contextUsageRevision
        val adapter = open(f)
        val selection = ContextManagementSelection(null, app.daiyu.android.model.ProviderProtocol.RESPONSES)
        controlMain {
            assertNull(adapter.state.value.snapshot)
            assertNull(idleCompression(f))
            assertTrue(adapter.submitCompression(selection))
            assertTrue(adapter.state.value.compressionAccepted)
            assertFalse(adapter.submitCompression(selection))
        }
        await(entered)
        controlMain {
            assertNotNull(idleCompression(f))
            assertNull(preparation(f))
            assertFalse(f.controller.parallelTextAvailable(f.conversation.id))
            assertTrue(f.controller.parallelTextAvailable(null))
            assertTrue(f.controller.conversationDeletionBlocked(f.conversation.id))
            assertNull(adapter.state.value.snapshot)
            f.controller.invalidateContextManagement(adapter)
            assertFalse(adapter.submitCompression(selection))
        }
        unblock.countDown()
        awaitControl("admitted compression reports its failed snapshot and exits") {
            idleCompression(f) == null && f.controller.problem == "主代理：$reason"
        }
        assertEquals(receiptRevision, f.controller.contextUsageRevision)
        assertEquals(1, reads.get())
        assertEquals(0, f.calls.get())
        assertEquals(before, f.db.exportBackup())
    }

    fun testManualProgressStaysMountedUntilTheActualSummaryFinishes() {
        val entered = CountDownLatch(1)
        val unblock = release()
        val submittedId = AtomicReference<String>()
        val compressions = AtomicInteger()
        val notices = java.util.concurrent.CopyOnWriteArrayList<ChatController.VoiceCompressionNotice>()
        lateinit var f: Fixture
        f = fresh { context, service ->
            object : ContextManagementBackend by ContextManagementWorker.production(context, service) {
                override fun selectCompression(lease: ContextManagementLease, expected: ContextManagementSnapshot,
                    selection: ContextManagementSelection): ContextManagementSnapshot = expected
                override fun compress(lease: ContextManagementLease, expected: ContextManagementSnapshot): ContextCompressionReceipt {
                    compressions.incrementAndGet()
                    val submitted = f.controller.compressionActivities.single()
                    assertEquals(submittedId.get(), submitted.id)
                    assertEquals(submitted.id, lease.compressionActivityId)
                    assertTrue(submitted.running)
                    assertFalse(submitted.waiting)
                    val activity = submitted.copy(model = app.daiyu.android.timeline.SummaryModelIdentity(
                        "fixture", "summary", "RESPONSES"), messages = expected.originals.size)
                    service.onCompression(activity)
                    lease.compressionStarted()
                    assertEquals(listOf(activity), f.controller.compressionActivities)
                    entered.countDown()
                    check(unblock.await(10, TimeUnit.SECONDS))
                    service.onCompression(activity.copy(running = false, succeeded = true))
                    return ContextCompressionReceipt(activity.id, expected.historyRevision)
                }
            }
        }
        val before = f.db.exportBackup()
        val receiptRevision = f.controller.contextUsageRevision
        val adapter = open(f)
        val selection = ContextManagementSelection(null, app.daiyu.android.model.ProviderProtocol.RESPONSES)
        val registration = f.controller.observeMainCompression { notices += it }
        try {
            controlMain {
                synchronized(f.controller) {
                    assertTrue(adapter.submitCompression(selection))
                    submittedId.set(f.controller.compressionActivities.single().id)
                    assertFalse(adapter.submitCompression(selection))
                }
            }
            await(entered)
            awaitControl("actual summary is continuously active") { notices.isNotEmpty() }
            assertTrue(notices.all { it.running })
            assertEquals(receiptRevision, f.controller.contextUsageRevision)
            assertEquals(submittedId.get(), f.controller.compressionActivities.single().id)
            unblock.countDown()
            awaitControl("manual summary finishes and releases preparation") {
                idleCompression(f) == null && f.controller.compressionActivities.isEmpty() && notices.lastOrNull()?.running == false
            }
            val firstEnd = notices.indexOfFirst { !it.running }
            assertTrue(firstEnd > 0)
            assertTrue(notices.drop(firstEnd).none { it.running })
            assertEquals(receiptRevision + 1, f.controller.contextUsageRevision)
            assertEquals(1, compressions.get())
            assertEquals(0, f.calls.get())
            assertEquals(before, f.db.exportBackup())
        } finally { unblock.countDown(); registration.close() }
    }

    fun testManualSummariesOverlapAndReleaseOnlyTheirOwnConversation() = parallelSummaries(stopBoth = false)
    fun testGlobalStopCancelsBothManualSummariesAndWaitsForEachExit() = parallelSummaries(stopBoth = true)

    private fun parallelSummaries(stopBoth: Boolean) {
        val entered = List(2) { CountDownLatch(1) }
        val unblock = List(2) { release() }
        val cancelled = List(2) { CountDownLatch(1) }
        val finished = java.util.concurrent.CopyOnWriteArrayList<ConversationId>()
        lateinit var owners: List<ConversationId>
        val f = fresh { context, service ->
            object : ContextManagementBackend by ContextManagementWorker.production(context, service) {
                override fun selectCompression(lease: ContextManagementLease, expected: ContextManagementSnapshot,
                    selection: ContextManagementSelection) = expected
                override fun compress(lease: ContextManagementLease, expected: ContextManagementSnapshot): ContextCompressionReceipt {
                    val owner = lease.owner.conversationId
                    check(owner == expected.conversationId)
                    val index = owners.indexOf(owner)
                    lease.cancellation.register { cancelled[index].countDown() }.use {
                        entered[index].countDown()
                        check(unblock[index].await(20, TimeUnit.SECONDS))
                        lease.checkCurrent()
                        finished.add(owner)
                        return ContextCompressionReceipt(lease.compressionActivityId, expected.historyRevision)
                    }
                }
            }
        }
        val other = f.copy(conversation = f.db.create("default"))
        owners = listOf(f.conversation.id, other.conversation.id)
        val selection = ContextManagementSelection(null, app.daiyu.android.model.ProviderProtocol.RESPONSES)
        for ((index, fixture) in listOf(f, other).withIndex()) {
            val adapter = open(fixture, 7L + index)
            controlMain {
                assertTrue(adapter.submitCompression(selection))
                f.controller.invalidateContextManagement(adapter)
                assertNull(f.controller.openContextManagement(ContextManagementOwner(owners[index], 10)))
            }
            await(entered[index]) // B reaches compress while A is still blocked.
        }
        controlMain {
            assertEquals(owners.map { it.value }.toSet(), f.controller.compressionActivities.map { it.conversationId }.toSet())
            assertEquals(2, f.controller.compressionActivities.map { it.id }.distinct().size)
            if (stopBoth) f.controller.stop()
            for (owner in owners) {
                assertTrue(f.controller.isMainContextCompressing(owner))
                assertTrue(f.controller.conversationDeletionBlocked(owner))
                assertFalse(f.controller.parallelTextAvailable(owner))
            }
            assertTrue(f.controller.parallelTextAvailable(null))
        }
        if (stopBoth) cancelled.forEach { await(it) }
        unblock[1].countDown()
        awaitControl("second summary drained independently") { idleCompression(other) == null }
        controlMain {
            assertTrue(f.controller.parallelTextAvailable(owners[1]))
            assertFalse(f.controller.parallelTextAvailable(owners[0]))
            assertFalse(f.controller.conversationDeletionBlocked(owners[1]))
            assertTrue(f.controller.conversationDeletionBlocked(owners[0]))
            assertEquals(owners[0].value, f.controller.compressionActivities.single().conversationId)
        }
        unblock[0].countDown()
        awaitControl("both summaries drained") { idleCompression(f) == null && f.controller.compressionActivities.isEmpty() }
        assertEquals(if (stopBoth) emptyList() else owners.reversed(), finished.toList())
        assertEquals(0, f.calls.get())
    }

    fun testFifthManualSummaryWaitsForOneSlotThenStartsOnce() {
        val entered = List(5) { CountDownLatch(1) }
        val unblock = List(5) { release() }
        val starts = AtomicInteger()
        lateinit var owners: List<ConversationId>
        val f = fresh { context, service ->
            object : ContextManagementBackend by ContextManagementWorker.production(context, service) {
                override fun snapshotForCompression(lease: ContextManagementLease): ContextManagementSnapshot {
                    val index = owners.indexOf(lease.owner.conversationId)
                    starts.incrementAndGet()
                    entered[index].countDown()
                    check(unblock[index].await(20, TimeUnit.SECONDS))
                    throw java.util.concurrent.CancellationException("probe finished")
                }
            }
        }
        val fixtures = listOf(f) + List(4) { f.copy(conversation = f.db.create("default")) }
        owners = fixtures.map { it.conversation.id }
        val selection = ContextManagementSelection(null, app.daiyu.android.model.ProviderProtocol.RESPONSES)
        for ((index, fixture) in fixtures.withIndex()) {
            val adapter = open(fixture, 7L + index)
            controlMain {
                assertTrue(adapter.submitCompression(selection))
                f.controller.invalidateContextManagement(adapter)
            }
            if (index < 4) await(entered[index])
        }
        assertEquals(4, starts.get())
        val waiting = f.controller.compressionActivities.single { it.waiting }
        assertEquals(owners.last().value, waiting.conversationId)
        assertFalse(f.controller.parallelTextAvailable(owners.last()))
        unblock.first().countDown()
        await(entered.last())
        assertFalse(f.controller.compressionActivities.single { it.id == waiting.id }.waiting)
        unblock.forEach { it.countDown() }
        awaitControl("all queued work drained") { f.controller.compressionActivities.isEmpty() }
        assertEquals(5, starts.get())
    }

    fun testSameIdNewVisitRejectsOldInvalidationAndOldCommands() {
        val creations = AtomicInteger()
        val f = fresh { c, s -> creations.incrementAndGet(); ContextManagementWorker.production(c, s) }
        val old = open(f)
        controlMain { f.controller.invalidateContextManagement(old) }
        val next = open(f, 8)
        assertNotSame(old, next)
        controlMain {
            f.controller.invalidateContextManagement(old) // Must not close next.
            old.refresh(); old.requestCompression(); old.confirmCompression()
            assertNull(f.controller.openContextManagement(ContextManagementOwner(f.conversation.id, 9)))
            next.refresh()
        }
        awaitControl("new visit snapshot") { next.state.value.snapshot != null && next.state.value.operation == null }
        assertEquals(1, creations.get())
        assertNull(old.state.value.snapshot)
        assertEquals(8L, next.state.value.owner.generation)
    }

    fun testQueuedAdmissionRetainsOriginalTokenUntilWorkerExitAndSkipsBackendAfterInvalidation() {
        val creations = AtomicInteger()
        val f = fresh { c, s -> creations.incrementAndGet(); ContextManagementWorker.production(c, s) }
        val adapter = open(f)
        val queued = CountDownLatch(1); val unblock = release()
        (field(f.controller, "contextVisitExecutor") as Executor).execute { queued.countDown(); await(unblock) }
        await(queued)
        var token: Any? = null
        controlMain {
            adapter.refresh()
            token = preparation(f)
            assertNotNull(token)
            assertFalse(f.controller.sendText(f.conversation, 7, 0, "do not send this draft") {})
            f.controller.invalidateContextManagement(adapter)
            assertSame(token, preparation(f))
            assertNull(f.controller.openContextManagement(ContextManagementOwner(f.conversation.id, 8)))
        }
        unblock.countDown()
        awaitControl("queued worker drained") { preparation(f) == null }
        assertEquals(0, creations.get())
        assertNull(adapter.state.value.snapshot)
        assertEquals(2, f.db.messages(f.conversation.id).size)
        assertEquals(0, f.calls.get())
        open(f, 8)
    }

    fun testOpenAndRefreshRepeatDataBusyGateWithoutInitializingBackendOrRetrying() {
        val creations = AtomicInteger()
        val f = fresh { c, s -> creations.incrementAndGet(); ContextManagementWorker.production(c, s) }
        val entered = CountDownLatch(1); val unblock = release()
        controlMain {
            f.controller.dataTask(work = { entered.countDown(); await(unblock); "fixture local work" })
            assertTrue(f.controller.dataBusy)
            assertNull(f.controller.openContextManagement(ContextManagementOwner(f.conversation.id, 7)))
        }
        await(entered)
        assertEquals(0, creations.get())
        unblock.countDown()
        awaitControl("data work drained") { !f.controller.dataBusy }
        val adapter = open(f)
        val secondEntered = CountDownLatch(1); val secondUnblock = release()
        controlMain {
            f.controller.dataTask(work = { secondEntered.countDown(); await(secondUnblock); "fixture local work" })
            assertTrue(f.controller.dataBusy)
            adapter.refresh()
            assertNull(preparation(f))
            assertNull(adapter.state.value.operation)
            assertNull(adapter.state.value.snapshot)
            assertNotNull(adapter.state.value.notice)
            assertEquals(0, creations.get())
        }
        await(secondEntered)
        secondUnblock.countDown()
        awaitControl("second data work drained") { !f.controller.dataBusy }
        assertEquals(0, creations.get()) // No hidden retry when idle returns.
        controlMain {
            assertNull(preparation(f))
            assertNull(adapter.state.value.operation)
            assertNull(adapter.state.value.snapshot)
        }
        assertEquals(0, f.calls.get())
        controlMain { adapter.refresh() }
        awaitControl("explicit local refresh") { adapter.state.value.snapshot != null && adapter.state.value.operation == null }
        assertEquals(1, creations.get())
    }

    fun testMissingPersistedOwnerStaysFailedOnExactVisitAndDoesNotCreateConversation() {
        val f = fresh()
        val missing = ContextManagementOwner(ConversationId("missing-persisted-owner"), 44)
        lateinit var adapter: ContextManagementControllerAdapter
        controlMain { adapter = checkNotNull(f.controller.openContextManagement(missing)); adapter.refresh() }
        awaitControl("missing owner failure") { adapter.state.value.operation == null && adapter.state.value.requiresRefresh }
        assertEquals(missing, adapter.state.value.owner)
        assertNull(adapter.state.value.snapshot)
        assertNotNull(adapter.state.value.notice)
        assertEquals(listOf(f.conversation.id), f.db.conversations().map { it.id })
        assertEquals(0, f.calls.get())
    }

    fun testOneShotSelectionUsesParentPreparationAndNeedsSeparateConfirmation() {
        val entered = CountDownLatch(1); val unblock = release()
        val selections = AtomicInteger(); val compressions = AtomicInteger()
        val selectedBinding = SummaryModelBinding("selected-summary", "selected-model")
        val saved = CompressionSettings(automatic = false, contextWindowTokens = 10000,
            reserveTokens = 1000, keepTurns = 1)
        val f = fresh { context, service ->
            val production = ContextManagementWorker.production(context, service)
            object : ContextManagementBackend by production {
                override fun snapshot(lease: ContextManagementLease) = production.snapshot(lease)
                    .copy(configuration = saved, savedConfiguration = saved)
                override fun selectCompression(lease: ContextManagementLease, expected: ContextManagementSnapshot,
                    selection: ContextManagementSelection): ContextManagementSnapshot {
                    assertTrue(Looper.myLooper() != Looper.getMainLooper())
                    selections.incrementAndGet()
                    assertEquals(selectedBinding, selection.binding)
                    entered.countDown(); await(unblock)
                    lease.checkCurrent()
                    return expected.copy(configuration = saved.copy(summaryModel = selectedBinding),
                        summaryTarget = SummaryProfileDescriptor(selectedBinding, "selected-revision",
                            "https://selected.invalid/v1/responses", "selected-api-model"))
                }
                override fun compress(lease: ContextManagementLease, expected: ContextManagementSnapshot): ContextCompressionReceipt {
                    compressions.incrementAndGet()
                    error("selection alone must never compress")
                }
            }
        }
        val before = f.db.exportBackup()
        val adapter = open(f)
        controlMain { adapter.refresh() }
        awaitControl("selection baseline") { adapter.state.value.snapshot != null && adapter.state.value.operation == null }
        controlMain {
            assertTrue(adapter.selectCompression(ContextManagementSelection(selectedBinding,
                app.daiyu.android.model.ProviderProtocol.RESPONSES)))
        }
        await(entered)
        controlMain {
            assertNotNull(preparation(f))
            assertEquals(ContextManagementOperation.SELECT, adapter.state.value.operation)
            assertFalse(adapter.state.value.confirmingCompression)
            assertFalse(f.controller.sendText(f.conversation, 7, 0, "do not send this draft") {})
        }
        unblock.countDown()
        awaitControl("selected target awaiting new consent") {
            preparation(f) == null && adapter.state.value.confirmingCompression
        }
        assertEquals(saved, adapter.state.value.snapshot!!.savedConfiguration)
        assertEquals(selectedBinding, adapter.state.value.snapshot!!.configuration!!.summaryModel)
        assertEquals(1, selections.get())
        assertEquals(0, compressions.get())
        assertEquals(0, f.calls.get())
        assertEquals(before, f.db.exportBackup())
        controlMain {
            f.controller.invalidateContextManagement(adapter)
            adapter.confirmCompression()
        }
        assertEquals(0, compressions.get())
    }

    private class Probe(private val delegate: ContextManagementBackend, private val entered: CountDownLatch,
        private val unblock: CountDownLatch, private val cancelled: CountDownLatch) : ContextManagementBackend by delegate {
        val lease = AtomicReference<ContextManagementLease>()
        val compressions = AtomicInteger()
        override fun snapshot(lease: ContextManagementLease): ContextManagementSnapshot {
            val binding = SummaryModelBinding("fixture-summary", "fixture-model")
            return delegate.snapshot(lease).copy(configuration = CompressionSettings(automatic = false,
                contextWindowTokens = 10000, reserveTokens = 1000, keepTurns = 1, summaryModel = binding),
                summaryTarget = SummaryProfileDescriptor(binding, "fixture-revision",
                    "https://summary.invalid/v1/responses", "fixture-api-model"))
        }
        override fun compress(lease: ContextManagementLease, expected: ContextManagementSnapshot): ContextCompressionReceipt {
            check(Looper.myLooper() != Looper.getMainLooper())
            this.lease.set(lease); compressions.incrementAndGet()
            lease.cancellation.register { cancelled.countDown() }.use {
                entered.countDown()
                check(unblock.await(10, TimeUnit.SECONDS))
                lease.checkCurrent()
                lease.cancellation.check()
            }
            error("a cancelled probe must not publish")
        }
    }

    private fun cancellationScenario(closeController: Boolean) {
        val entered = CountDownLatch(1); val cancelled = CountDownLatch(1); val unblock = release()
        val probe = AtomicReference<Probe>()
        val f = fresh { c, s ->
            assertTrue(Looper.myLooper() != Looper.getMainLooper())
            Probe(ContextManagementWorker.production(c, s), entered, unblock, cancelled).also { probe.set(it) }
        }
        val before = f.db.exportBackup()
        val adapter = open(f)
        controlMain { adapter.refresh() }
        awaitControl("read before manual consent") { adapter.state.value.snapshot != null && adapter.state.value.operation == null }
        controlMain {
            adapter.confirmCompression() // No prior explicit consent: no task.
            adapter.requestCompression()
            assertTrue(adapter.state.value.confirmingCompression)
            assertEquals(0, probe.get().compressions.get())
            assertNull(f.controller.active)
            adapter.dismissCompression()
            // Hold the controller monitor so the worker cannot clear the submitted activity first.
            synchronized(f.controller) {
                assertTrue(adapter.submitCompression(null))
                val activity = f.controller.compressionActivities.single()
                assertTrue(activity.running)
                assertFalse("idle manual compression must never wait for a model call", activity.waiting)
            }
        }
        await(entered)
        controlMain {
            val token = checkNotNull(idleCompression(f))
            val cancellation = token.javaClass.getDeclaredField("cancellation").apply { isAccessible = true }.get(token)
            assertSame(cancellation, probe.get().lease.get().cancellation)
            if (closeController) f.controller.close() else f.controller.stop()
            assertSame(token, idleCompression(f))
            assertTrue(probe.get().lease.get().cancellation.isCancelled)
            assertNull(f.controller.openContextManagement(ContextManagementOwner(f.conversation.id, 8)))
            adapter.refresh(); adapter.confirmCompression()
        }
        await(cancelled)
        // Even close has not closed SQLite while the admitted worker still owns Preparation.
        assertEquals(before, f.db.exportBackup())
        unblock.countDown()
        awaitControl("manual worker drained") { idleCompression(f) == null }
        assertEquals(1, probe.get().compressions.get())
        assertNull(adapter.state.value.snapshot)
        assertEquals(0, f.calls.get())
        if (!closeController) open(f, 8)
    }
    fun testStopCancelsSamePreparationWithoutEarlyReleaseOrRetry() = cancellationScenario(false)
    fun testCloseWaitsForAdmittedWorkerBeforeStorageDrain() = cancellationScenario(true)
}
