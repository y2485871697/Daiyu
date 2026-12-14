package app.daiyu.android

import androidx.compose.ui.test.*
import app.daiyu.android.context.*
import app.daiyu.android.domain.*
import app.daiyu.android.model.ProviderProtocol
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Hold actual summary I/O, not a synthetic progress flag. No network or user storage. */
class CrossConversationCompressionTest : WiredActivityTestCase() {
    override val requiresWindowDraw = true
    private val binding = SummaryModelBinding("offline", "summary")
    private val settings = CompressionSettings(automatic = true, contextWindowTokens = 128000,
        summaryModel = binding, tokenTail = true)
    private val summary = RunControlFixture.Session("short summary", true, 120)
    private val streaming = RunControlFixture.Session("first reply", true, 120)
    private val streamOpened = AtomicBoolean()
    private val pressure = AtomicBoolean()
    private var streamOwner: ConversationId? = null
    private var summaryOwner: ConversationId? = null

    private fun bound(usage: BoundSummaryUsagePort) = BoundSummaryModel(binding,
        SummaryModelTransport { _, _ -> usage.claim(); summary }, 128000, 110000, { SummaryRequestDeadline(120000) })

    internal override fun createFixture() = RunControlFixture(instrumentation.targetContext,
        contextManagementFactory = { _, service ->
            ContextManagementWorker(service, { settings }, ProductionCompressionPolicyResolver,
                object : ContextManagementSummaryProfiles {
                    override fun describe(binding: SummaryModelBinding) = SummaryProfileDescriptor(binding,
                        "fixture", "https://offline.invalid/v1/responses", "summary")
                    override fun describeSelection(selection: ContextManagementSelection) = describe(binding)
                    override fun freeze(expected: SummaryProfileDescriptor, usagePort: BoundSummaryUsagePort) = bound(usagePort)
                })
        }, contextPreparationFactory = { _, service ->
            ContextPreparationCoordinator(service, { settings }, ProductionCompressionPolicyResolver,
                object : SummaryModelResolver {
                    override fun resolve(binding: SummaryModelBinding) = error("missing usage admission")
                    override fun resolve(binding: SummaryModelBinding, usage: BoundSummaryUsagePort?,
                        protocol: ProviderProtocol?) = bound(checkNotNull(usage))
                }, liveSettingsSnapshot = { settings })
        }, modelFactory = { CatalogFixturePort { history ->
            val id = history.last().conversationId
            if (id == streamOwner && streamOpened.compareAndSet(false, true)) streaming
            else object : ModelSession {
                override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                    sink(ModelEvent.TextFinal("body", "done"))
                    if (id == summaryOwner && pressure.compareAndSet(true, false)) sink(ModelEvent.Usage(110000, 5))
                }
                override fun cancel() = Unit
            }
        } })

    private fun start(conversation: Conversation, text: String) {
        val ticket = ChatController.TextSendTicket()
        val result = AtomicReference<ChatController.TextSendResult>()
        fixture.database.draft(conversation.id, text)
        awaitControl("idle for admission") { !fixture.controller.dataBusy }
        mainThread {
            assertTrue(fixture.controller.sendText(conversation, 1, 1, text, ticket) {
                fixture.controller.acknowledgeTextSend(ticket)
                result.set(it)
            })
        }
        awaitControl("submission receipt") { result.get() != null }
        assertTrue("admission: ${fixture.controller.problem}", result.get() is ChatController.TextSendResult.Accepted)
    }

    private fun selectDraft(target: Conversation, text: String) {
        fixture.database.draft(target.id, text)
        awaitControl("selectable") { !fixture.controller.dataBusy && fixture.controller.textSendState() == null }
        mainThread { activity.select(target) }
        ui.waitForIdle()
        assertDraft(text)
    }

    fun testManualCompressionAllowsOtherAppend() = exercise(automatic = false, append = true)
    fun testAutomaticCompressionAllowsOtherAppend() = exercise(automatic = true, append = true)
    fun testManualCompressionAllowsOtherSend() = exercise(automatic = false, append = false)
    fun testAutomaticCompressionAllowsOtherSend() = exercise(automatic = true, append = false)

    private fun exercise(automatic: Boolean, append: Boolean) {
        val db = fixture.database
        val controller = fixture.controller
        val a = db.create("default").also { summaryOwner = it.id }
        val b = db.create("default")
        val c = db.create("default").also { streamOwner = it.id }
        repeat(6) { index ->
            val user = Message(MessageId("u-$index"), a.id, RunId("seed-$index"), "user",
                listOf(MessageBlock.Text("body", "history $index ".repeat(200))), RunStatus.COMPLETED)
            val reply = user.copy(id = MessageId("a-$index"), role = "assistant", status = RunStatus.RUNNING)
            db.send(user, reply)
            db.save(reply.copy(status = RunStatus.COMPLETED))
        }
        try {
            if (append) {
                start(c, "keep running")
                assertTrue(streaming.entered.await(15, TimeUnit.SECONDS))
            }
            if (automatic) {
                pressure.set(true)
                start(a, "cross threshold")
            } else {
                awaitControl("manual entry") { !controller.dataBusy }
                mainThread {
                    val visit = checkNotNull(controller.openContextManagement(ContextManagementOwner(a.id, 7)))
                    assertTrue(visit.submitCompression(ContextManagementSelection(binding, ProviderProtocol.RESPONSES)))
                    controller.invalidateContextManagement(visit)
                }
            }
            assertTrue("summary transport not entered: ${controller.problem}", summary.entered.await(20, TimeUnit.SECONDS))
            assertTrue(controller.isMainContextCompressing(a.id))
            assertFalse(controller.isMainContextCompressing(b.id))
            assertFalse(controller.isMainContextCompressing(c.id))
            assertFalse(controller.sendText(a, 1, 2, "blocked") { fail("owner must stay blocked") })
            if (automatic) assertFalse(controller.canSupplement(checkNotNull(controller.activeFor(a.id))))

            if (append) {
                val running = checkNotNull(controller.activeFor(c.id))
                selectDraft(c, "append to C")
                node("chat-send").assertIsEnabled().assertContentDescriptionEquals("追加消息").performClick()
                awaitControl("C queued while A compresses") {
                    controller.queuedSupplements(c.id).size == 1 && controller.supplementDraft.pending == null
                }
                val appended = controller.queuedSupplements(c.id).single().message
                assertEquals(running.runId, appended.runId)
                streaming.release.countDown()
                // The visible stream must receive a real draw receipt; polling the main
                // looper alone leaves the Compose test dispatcher and display clock idle.
                ui.waitUntil(20_000) {
                    ui.mainClock.advanceTimeByFrame()
                    ui.waitForIdle()
                    controller.queuedSupplements(c.id).isEmpty() && controller.activeFor(c.id) == null
                }
                assertEquals(1, db.messages(c.id).count { it.second.id == appended.id })
            } else {
                selectDraft(b, "send to B")
                val available = controller.parallelTextAvailable(b.id)
                node("chat-send").assertIsEnabled().assertContentDescriptionEquals("发送").performClick()
                ui.waitForIdle()
                awaitControl("B receipt") { controller.textSendState() == null }
                assertEquals("B send during compression: automatic=$automatic parallel=$available problem=${controller.problem}",
                    1, db.messages(b.id).count { it.second.role == Message.USER_ROLE })
            }
            assertTrue(controller.isMainContextCompressing(a.id))
            assertEquals(1L, summary.release.count)
        } finally {
            streaming.release.countDown()
            summary.release.countDown()
            awaitControl("summary drained") { !controller.isMainContextCompressing(a.id) && controller.activeFor(a.id) == null }
        }
    }
}
