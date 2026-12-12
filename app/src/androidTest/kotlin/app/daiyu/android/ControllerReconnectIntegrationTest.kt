package app.daiyu.android

import android.app.Application
import android.content.Context
import android.test.InstrumentationTestCase
import app.daiyu.android.domain.*
import app.daiyu.android.domain.runtime.RunnerOptions
import app.daiyu.android.delegation.ReasoningEffort
import app.daiyu.android.model.MessagesModel
import app.daiyu.android.model.ProviderProtocol
import app.daiyu.android.model.ResponsesModel
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.URL
import java.security.cert.Certificate
import javax.net.ssl.HttpsURLConnection
import java.util.concurrent.CopyOnWriteArrayList
import app.daiyu.android.model.reconnect.*
import app.daiyu.android.storage.*
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** 用合成传输检查准备流程、SQLite 和 Runner 的重连协作。 */
@Suppress("DEPRECATION")
class ControllerReconnectIntegrationTest : InstrumentationTestCase() {
    private class App(base: Context) : Application() {
        val balances = fixtureProviderBalances()
        private val root = File(base.cacheDir, "reconnect-${UUID.randomUUID()}").apply { mkdirs() }
        init { attachBaseContext(base) }
        override fun getApplicationContext(): Context = this
        override fun getFilesDir() = root
    }
    private data class Fixture(val app: App, val db: ConversationDatabase,
        val controller: ChatController, val settings: ModelSettingsStore, val alias: String)
    private val fixtures = mutableListOf<Fixture>()

    private fun fresh(protocol: ProviderProtocol = ProviderProtocol.RESPONSES,
        endpoint: String = "https://example.invalid", factory: (ModelSettings) -> ModelPort): Fixture {
        val id = UUID.randomUUID().toString()
        val app = App(testContext(instrumentation.targetContext, "reconnect-$id-"))
        val db = ConversationDatabase(app)
        val alias = "app.daiyu.android.test.reconnect.$id"
        val settings = ModelSettingsStore(app, alias)
        settings.save(ModelSettings(endpoint, "fixture", "synthetic-key", false, protocol = protocol),
            protocolChangeAuthorized = true)
        val controller = ChatController(app, db, settings, app.getSharedPreferences("conversation-ui", 0), factory, providerBalanceHost = { app.balances })
        val fixture = Fixture(app, db, controller, settings, alias)
        fixtures.add(fixture)
        awaitControl("controller ready") { controller.ready }
        assertNull(controller.problem)
        return fixture
    }
    private fun await(latch: CountDownLatch) = assertTrue("timed out", latch.await(10, TimeUnit.SECONDS))
    private fun send(f: Fixture, text: String = "pending"): ChatController.TextSendResult {
        f.db.draft(text)
        val result = AtomicReference<ChatController.TextSendResult>()
        val done = CountDownLatch(1)
        controlMain { assertTrue(f.controller.sendText(null, 1, 2, text) { result.set(it); done.countDown() }) }
        await(done)
        return result.get()
    }
    private fun runner(f: Fixture): ChatRunner = field(checkNotNull(f.controller.fixtureRun()), "runner") as ChatRunner
    private fun field(owner: Any, name: String): Any? = owner.javaClass.getDeclaredField(name)
        .apply { isAccessible = true }.get(owner)
    private fun set(owner: Any, name: String, value: Any?) = owner.javaClass.getDeclaredField(name)
        .apply { isAccessible = true }.set(owner, value)
    private fun diagnostic(protocol: ProviderProtocol) = ReconnectCapabilities.forProtocol(protocol).userMessage

    private class FailingSession : ModelSession {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val reads = AtomicInteger()
        override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
            reads.incrementAndGet()
            sink(ModelEvent.TextDelta("body", "retained partial"))
            entered.countDown()
            check(release.await(30, TimeUnit.SECONDS))
            throw ModelRequestException(ModelFailure.NETWORK)
        }
        override fun cancel() { release.countDown() }
    }

    override fun tearDown() {
        try { fixtures.forEach { f ->
            f.controller.stop(); f.controller.close(); f.app.balances.close(); f.db.close()
            f.app.deleteDatabase("conversations.db"); f.app.filesDir.deleteRecursively()
            // Only synthetic test-owned aliases are removed; never use a production prefix.
            val keys = java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            java.util.Collections.list(keys.aliases()).filter { it.startsWith("${f.alias}.") }
                .forEach { keys.deleteEntry(it) }
        } } finally { super.tearDown() }
    }

    fun testEveryPresetAndOrdinaryProtocolKeepsZeroRetriesAndPartialHistory() {
        for (protocol in listOf(ProviderProtocol.RESPONSES, ProviderProtocol.MESSAGES)) {
            for (preset in ReconnectDurationPreset.entries) {
                val session = FailingSession()
                val opens = AtomicInteger()
                val f = fresh(protocol) { CatalogFixturePort { opens.incrementAndGet(); session } }
                f.controller.reconnectSettings.save(ReconnectSettings(preset))
                try {
                    assertTrue(send(f) is ChatController.TextSendResult.Accepted)
                    await(session.entered)
                    controlMain {
                        val options = field(runner(f), "options") as RunnerOptions
                        assertEquals(0, options.reconnect.maxAttempts)
                        assertEquals(preset != ReconnectDurationPreset.NONE, options.reconnect.budgetFactory != null)
                    }
                } finally { session.release.countDown() }
                awaitControl("run cleaned up") { f.controller.active == null }
                assertEquals(1, opens.get())
                assertEquals(1, session.reads.get())
                assertNull(f.controller.problem)
                val rows = f.db.messages(f.db.conversations().single().id).map { it.second }
                val answer = rows.single { it.role == "assistant" }
                assertEquals(RunStatus.FAILED, answer.status)
                assertEquals(ModelRequestException(ModelFailure.NETWORK).detailedMessage, answer.error)
                assertTrue(answer.blocks.filterIsInstance<MessageBlock.Text>().any { "retained partial" in it.text })
            }
        }
    }

    fun testPreferenceAndProviderAreFrozenBeforeModelAssemblyAndNotRereadOnFailure() {
        for (initial in listOf(ReconnectDurationPreset.NONE, ReconnectDurationPreset.WINDOW_5M)) {
            val entered = CountDownLatch(1)
            val assemble = CountDownLatch(1)
            val opened = CountDownLatch(1)
            val openSession = CountDownLatch(1)
            val session = FailingSession()
            val f = fresh(ProviderProtocol.MESSAGES) { config ->
                assertEquals(ProviderProtocol.MESSAGES, config.protocol)
                entered.countDown(); check(assemble.await(10, TimeUnit.SECONDS))
                CatalogFixturePort {
                    opened.countDown(); check(openSession.await(10, TimeUnit.SECONDS))
                    session
                }
            }
            f.controller.reconnectSettings.save(ReconnectSettings(initial))
            f.db.draft("pending")
            val accepted = AtomicReference<ChatController.TextSendResult>()
            val done = CountDownLatch(1)
            controlMain { assertTrue(f.controller.sendText(null, 1, 2, "pending") {
                accepted.set(it); done.countDown()
            }) }
            try {
                await(entered)
                f.controller.reconnectSettings.save(ReconnectSettings(
                    if (initial == ReconnectDurationPreset.NONE) ReconnectDurationPreset.CONTINUOUS else ReconnectDurationPreset.NONE))
                assemble.countDown(); await(done)
                assertTrue(accepted.get() is ChatController.TextSendResult.Accepted)
                await(opened)
                // Change the provider only after durable acceptance; preparation rejects stale providers.
                f.settings.save(ModelSettings("https://example.invalid", "new-provider", "synthetic-rebound-key", false),
                    protocolChangeAuthorized = true)
                openSession.countDown(); await(session.entered)
                // A late damaged global record cannot change or abort this already-frozen run.
                f.app.getSharedPreferences("daiyu-model-reconnect", 0).edit()
                    .putInt("reconnect-v1", 7).commit()
                controlMain {
                    val options = field(runner(f), "options") as RunnerOptions
                    assertEquals(0, options.reconnect.maxAttempts)
                    assertEquals(initial != ReconnectDurationPreset.NONE, options.reconnect.budgetFactory != null)
                }
            } finally { assemble.countDown(); openSession.countDown(); session.release.countDown() }
            awaitControl("frozen run completes") { f.controller.active == null }
            assertNull(f.controller.problem)
        }
    }

    /** 所有 URL 都通过离线 HTTPS 连接替身处理。 */
    private class LocalHttps(url: URL, events: String) : HttpsURLConnection(url) {
        val sent = ByteArrayOutputStream()
        private val incoming = events.byteInputStream()
        override fun connect() {}
        override fun disconnect() {}
        override fun usingProxy() = false
        override fun getCipherSuite() = "fixture"
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate> = emptyArray()
        override fun getOutputStream() = sent
        override fun getInputStream() = incoming
        override fun getResponseCode() = 200
        override fun getContentType() = "text/event-stream"
    }
    private fun wire(type: String, sequence: Int, body: JSONObject = JSONObject()) =
        "data: ${body.put("type", type).put("sequence_number", sequence)}\n\n"
    private fun partialWire() = wire("response.created", 0,
        JSONObject().put("response", JSONObject().put("id", "resp_controller").put("status", "in_progress"))) +
        wire("response.output_text.delta", 1,
            JSONObject().put("item_id", "m").put("content_index", 0).put("delta", "a"))
    private fun finalWire() = wire("response.output_text.delta", 2,
        JSONObject().put("item_id", "m").put("content_index", 0).put("delta", "b")) +
        wire("response.completed", 3, JSONObject().put("response", JSONObject()
            .put("id", "resp_controller").put("status", "completed")
            .put("output", JSONArray().put(JSONObject().put("id", "m").put("type", "message")
                .put("role", "assistant").put("content", JSONArray().put(JSONObject()
                    .put("type", "output_text").put("text", "ab")))))
            .put("usage", JSONObject().put("input_tokens", 10).put("output_tokens", 2))))

    fun testStructuredGatewayStreamErrorReconnectsButTheSameProseAloneDoesNot() {
        for ((type, enabled, expectRetry) in listOf(
            Triple("gateway_error", true, true),
            Triple("invalid_request_error", true, false),
            Triple("gateway_error", false, false),
        )) {
            val connections = CopyOnWriteArrayList<LocalHttps>()
            val failure = wire("error", 0, JSONObject().put("error", JSONObject()
                .put("type", type).put("message", "gateway error: upstream failed or timed out before response")))
            val f = fresh(endpoint = "https://gateway.invalid/v1/responses") { config ->
                ResponsesModel(config) { url ->
                    check(connections.size < 2) { "unexpected third transport" }
                    LocalHttps(url, if (connections.isEmpty()) failure else partialWire() + finalWire())
                        .also(connections::add)
                }
            }
            f.controller.reconnectSettings.save(ReconnectSettings(
                if (enabled) ReconnectDurationPreset.WINDOW_30S else ReconnectDurationPreset.NONE))
            assertTrue(send(f) is ChatController.TextSendResult.Accepted)
            val id = f.db.conversations().single().id
            awaitControl("gateway fixture reaches its terminal state") {
                f.controller.active == null && f.db.messages(id).last().second.status != RunStatus.RUNNING
            }
            val answer = f.db.messages(id).last().second
            assertEquals(if (expectRetry) RunStatus.COMPLETED else RunStatus.FAILED, answer.status)
            assertEquals(List(if (expectRetry) 2 else 1) { "POST" }, connections.map { it.requestMethod })
            if (expectRetry) {
                assertEquals("ab", answer.blocks.filterIsInstance<MessageBlock.Text>().single().text)
                awaitControl("one gateway reconnect success is persisted") {
                    app.daiyu.android.timeline.ChatTimelineStore.read(f.db.readableDatabase, id.value)
                        .filterIsInstance<app.daiyu.android.timeline.ChatTimelineEntry.Reconnect>()
                        .singleOrNull()?.let { it.status == "succeeded" && it.reason.contains("gateway_error") } == true
                }
            }
        }
    }

    fun testOfficialOptInUsesOriginalFactoryAndReasoningFrozenRequestForPostAndGet() {
        val entered = CountDownLatch(1)
        val assemble = CountDownLatch(1)
        val opened = CountDownLatch(1)
        val openTransport = CountDownLatch(1)
        val configs = CopyOnWriteArrayList<ModelSettings>()
        val connections = CopyOnWriteArrayList<LocalHttps>()
        val f = fresh(endpoint = "https://api.openai.com/v1/responses") { config ->
            configs.add(config)
            entered.countDown(); check(assemble.await(10, TimeUnit.SECONDS))
            // Return the real model UNCONFIGURED. The Controller must configure THIS factory
            // product after freezing the actual reasoning-adjusted requestProvider.
            ResponsesModel(config) { url ->
                check(connections.size < 2) { "unexpected third transport; never use the network" }
                if (connections.isEmpty()) {
                    opened.countDown(); check(openTransport.await(10, TimeUnit.SECONDS))
                }
                LocalHttps(url, if (connections.isEmpty()) partialWire() else finalWire()).also(connections::add)
            }
        }
        f.controller.reasoningPreference.set(null, ReasoningEffort.LOW)
        f.controller.reconnectSettings.save(ReconnectSettings(ReconnectDurationPreset.WINDOW_30S, true))
        f.db.draft("pending")
        val accepted = AtomicReference<ChatController.TextSendResult>()
        val done = CountDownLatch(1)
        controlMain { assertTrue(f.controller.sendText(null, 1, 2, "pending") {
            accepted.set(it); done.countDown()
        }) }
        try {
            await(entered)
            assertEquals("low", JSONObject(configs.single().requestOptions.customBody)
                .getJSONObject("reasoning").getString("effort"))
            f.controller.reconnectSettings.save(ReconnectSettings())
            f.controller.reasoningPreference.set(null, ReasoningEffort.HIGH)
            assemble.countDown(); await(done)
            assertTrue(accepted.get() is ChatController.TextSendResult.Accepted)
            await(opened)
            f.settings.save(f.settings.load().copy(endpoint = "https://later.invalid", model = "later-model"))
        } finally { assemble.countDown(); openTransport.countDown() }
        awaitControl("real background response completes") { f.controller.active == null }
        assertNull(f.controller.problem)
        assertEquals(1, configs.size)
        assertEquals(listOf("POST", "GET"), connections.map { it.requestMethod })
        val post = JSONObject(connections[0].sent.toString("UTF-8"))
        assertTrue(post.getBoolean("background")); assertTrue(post.getBoolean("stream")); assertFalse(post.getBoolean("store"))
        assertEquals("low", post.getJSONObject("reasoning").getString("effort"))
        assertEquals("fixture", post.getString("model"))
        assertEquals("https://api.openai.com/v1/responses", connections[0].url.toString())
        assertEquals("https://api.openai.com/v1/responses/resp_controller?stream=true&starting_after=1",
            connections[1].url.toString())
        assertEquals(0, connections[1].sent.size())
        val answer = f.db.messages(f.db.conversations().single().id).last().second
        assertEquals(RunStatus.COMPLETED, answer.status)
        assertEquals("ab", answer.blocks.filterIsInstance<MessageBlock.Text>().single().text)
        val raw = f.db.readableDatabase.rawQuery("SELECT payload FROM runtime_checkpoints WHERE message_id=?",
            arrayOf(answer.id.value)).use { it.moveToFirst(); it.getString(0) }
        val checkpoint = RunCheckpointCodec.decode(raw)
        assertEquals(3L, checkpoint.transport!!.sequence)
        assertEquals(1, checkpoint.usageRequests.size)
        assertEquals(app.daiyu.android.domain.runtime.RequestOperation.RESUME, checkpoint.request!!.operation)
    }

    fun testCustomEndpointMessagesAndDefaultOffNeverResumeOrReplaceInjectedFactory() {
        val cases = listOf(
            Triple(ProviderProtocol.RESPONSES, "https://gateway.invalid/v1/responses", true),
            Triple(ProviderProtocol.MESSAGES, "https://api.anthropic.com/v1/messages", true),
            Triple(ProviderProtocol.RESPONSES, "https://api.openai.com/v1/responses", false))
        for ((protocol, endpoint, optIn) in cases) {
            val factories = AtomicInteger()
            val connections = CopyOnWriteArrayList<LocalHttps>()
            val f = fresh(protocol, endpoint) { config ->
                factories.incrementAndGet()
                val connect: (URL) -> HttpsURLConnection = { url ->
                    check(connections.isEmpty()) { "ordinary session must not retry or GET" }
                    LocalHttps(url, if (protocol == ProviderProtocol.RESPONSES) partialWire() else "")
                        .also(connections::add)
                }
                if (protocol == ProviderProtocol.MESSAGES) MessagesModel(config, connect)
                else ResponsesModel(config, connect)
            }
            if (optIn) f.controller.reconnectSettings.save(ReconnectSettings(ReconnectDurationPreset.WINDOW_30S, true))
            else assertFalse(f.controller.reconnectSettings.snapshot().responsesBackgroundEnabled) // Untouched default.
            assertTrue(send(f) is ChatController.TextSendResult.Accepted)
            awaitControl("ordinary real transport fails once") { f.controller.active == null }
            assertEquals(1, factories.get())
            assertEquals(1, connections.size)
            assertEquals("POST", connections.single().requestMethod)
            val post = JSONObject(connections.single().sent.toString("UTF-8"))
            assertFalse(post.optBoolean("background", false))
            assertEquals(RunStatus.FAILED, f.db.messages(f.db.conversations().single().id).last().second.status)
            val raw = f.db.readableDatabase.rawQuery("SELECT payload FROM runtime_checkpoints", null)
                .use { it.moveToFirst(); it.getString(0) }
            assertNull(RunCheckpointCodec.decode(raw).transport)
        }
    }

    fun testCorruptPreferenceRejectsBeforeFactoryAcceptanceOrModelOpenAndKeepsDraft() {
        val factories = AtomicInteger()
        val f = fresh { factories.incrementAndGet(); error("must not build a model") }
        f.app.getSharedPreferences("daiyu-model-reconnect", 0).edit().putInt("reconnect-v1", 7).commit()
        assertTrue(send(f) is ChatController.TextSendResult.Rejected)
        assertEquals(0, factories.get())
        assertTrue(f.db.conversations().isEmpty())
        assertEquals("pending", f.db.draft())
        assertTrue(f.controller.problem!!.contains("重连配置无效或保存未确认"))
    }

    fun testRealRunnerPauseResumeUpdatesOneDividerAndKeepsItsActualErrorThroughPersistence() {
        val entered = List(3) { CountDownLatch(1) }
        val released = List(3) { CountDownLatch(1) }
        val currentRead = AtomicInteger(-1)
        val opens = AtomicInteger()
        val succeed = java.util.concurrent.atomic.AtomicBoolean(false)
        val session = object : RequestRetryModelSession {
            override val canResume = true
            override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                throw ModelRequestException(ModelFailure.SERVER, ModelRequestDiagnostic(503))
            }
            override fun resume(sink: (ModelEvent) -> Unit) {
                val index = currentRead.incrementAndGet()
                check(index in entered.indices) { "unexpected resume" }
                entered[index].countDown()
                check(released[index].await(30, TimeUnit.SECONDS))
                if (!succeed.get()) throw ModelRequestException(ModelFailure.NETWORK, transportInterrupted = true)
                sink(ModelEvent.TextFinal("answer", "recovered"))
            }
            override fun disconnectTransport() { currentRead.get().takeIf { it in released.indices }?.let { released[it].countDown() } }
            override fun cancel() { released.forEach { it.countDown() } }
        }
        val f = fresh { CatalogFixturePort { opens.incrementAndGet(); session } }
        f.controller.reconnectSettings.save(ReconnectSettings(ReconnectDurationPreset.WINDOW_30S))
        try {
            assertTrue(send(f) is ChatController.TextSendResult.Accepted)
            await(entered[0])
            val owner = checkNotNull(f.controller.active)
            fun line() = f.controller.timelineHistory(owner.conversationId)
                .filterIsInstance<app.daiyu.android.timeline.ChatTimelineEntry.Reconnect>().single()
            val initial = line()
            assertEquals("running", initial.status)
            assertNotNull(initial.position)
            assertEquals("SERVER · HTTP 503\n\n模型服务端发生错误，请检查服务状态。", initial.reason)
            repeat(2) { index ->
                controlMain { assertTrue(f.controller.pause(owner)) }
                val paused = line()
                assertEquals("stopped", paused.status)
                assertEquals(initial.id, paused.id); assertEquals(initial.reason, paused.reason)
                assertEquals(initial.anchor, paused.anchor); assertEquals(initial.created, paused.created)
                assertEquals(initial.position, paused.position)
                Thread.sleep(60)
                assertEquals("Paused wall time must not count", paused.elapsedMs, line().elapsedMs)
                controlMain { assertTrue(f.controller.resume(owner)) }
                await(entered[index + 1])
                val resumed = line()
                assertEquals("running", resumed.status)
                assertEquals(initial.id, resumed.id); assertEquals(initial.reason, resumed.reason)
                assertEquals(initial.anchor, resumed.anchor); assertEquals(initial.created, resumed.created)
                assertEquals(initial.position, resumed.position)
            }
            succeed.set(true); released.last().countDown()
            awaitControl("resumed run completed") { f.controller.active == null }
            awaitControl("one successful timeline row is persisted") {
                app.daiyu.android.timeline.ChatTimelineStore.read(f.db.readableDatabase, owner.conversationId.value)
                    .filterIsInstance<app.daiyu.android.timeline.ChatTimelineEntry.Reconnect>()
                    .singleOrNull()?.status == "succeeded"
            }
            val live = line()
            val saved = app.daiyu.android.timeline.ChatTimelineStore.read(f.db.readableDatabase, owner.conversationId.value)
                .filterIsInstance<app.daiyu.android.timeline.ChatTimelineEntry.Reconnect>().single()
            assertEquals(live, saved)
            assertEquals(initial.id, saved.id); assertEquals(initial.reason, saved.reason)
            assertEquals(initial.position, saved.position)
            assertNull(f.controller.problem)
            assertEquals(1, opens.get())
        } finally { released.forEach { it.countDown() } }
    }

    fun testQueuedDiagnosticRechecksEveryOriginalIdentityAndLifetimeGateOnHandler() {
        val held = FailingSession()
        val opens = AtomicInteger()
        val f = fresh { CatalogFixturePort {
            // The first open is the real Runner. Subsequent calls are deliberate local probes
            // of its installed outer observer, with no provider IO, authorization or tool work.
            if (opens.incrementAndGet() == 1) held else throw ModelRequestException(ModelFailure.TIMEOUT)
        } }
        try {
            assertTrue(send(f) is ChatController.TextSendResult.Accepted)
            await(held.entered)
            lateinit var original: Message
            lateinit var resources: Any
            lateinit var owned: ChatRunner
            lateinit var observed: ModelPort
            controlMain {
                resources = checkNotNull(f.controller.fixtureRun())
                original = field(resources, "initial") as Message
                owned = runner(f)
                observed = field(owned, "model") as ModelPort
            }
            val callbackField = observed.javaClass.declaredFields.single {
                Function1::class.java.isAssignableFrom(it.type)
            }.apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val originalNotice = callbackField.get(observed) as (String) -> Unit
            val diagnosticProbe = FrozenReconnectAdapter.freeze(
                ReconnectSettings(ReconnectDurationPreset.WINDOW_30S), ProviderProtocol.UNKNOWN
            ).observeFailures(CatalogFixturePort { throw ModelRequestException(ModelFailure.TIMEOUT) }, originalNotice)
            val faults: List<() -> Unit> = listOf(
                { set(resources, "initial", original.copy(id = MessageId("replacement-message"))) },
                { set(resources, "initial", original.copy(runId = RunId("replacement-run"))) },
                { set(resources, "initial", original.copy(conversationId = ConversationId("replacement-conversation"))) },
                { f.controller.fixtureMainRuns().remove(original.conversationId) },
                { set(resources, "fenced", true) },
                { set(f.controller, "closed", true) },
            )
            for (fault in faults) {
                controlMain {
                    try { diagnosticProbe.open(emptyList()); fail("probe must fail") }
                    catch (_: ModelRequestException) { }
                    // Observer posted, but cannot execute until this main-thread task exits.
                    fault()
                }
                try {
                    instrumentation.waitForIdleSync()
                    assertNull("stale diagnostic must not reach another owner", f.controller.problem)
                } finally { controlMain {
                    f.controller.fixtureMainRuns()[original.conversationId] = resources
                    set(resources, "initial", original)
                    set(resources, "fenced", false); set(f.controller, "closed", false)
                } }
            }
            controlMain {
                try { diagnosticProbe.open(emptyList()); fail("probe must fail") }
                catch (_: ModelRequestException) { }
            }
            instrumentation.waitForIdleSync()
            assertEquals(ReconnectCapability.UNKNOWN_TRANSPORT.userMessage, f.controller.problem)
            assertEquals(1, opens.get())
        } finally { held.release.countDown() }
        awaitControl("original run completes") { f.controller.active == null }
    }
}
