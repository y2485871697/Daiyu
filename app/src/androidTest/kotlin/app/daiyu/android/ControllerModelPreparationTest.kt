package app.daiyu.android

import android.app.Application
import android.content.Context
import android.os.Build
import android.test.InstrumentationTestCase
import app.daiyu.android.domain.*
import app.daiyu.android.model.catalog.CatalogLocalEditResult
import app.daiyu.android.model.catalog.selectionFor
import app.daiyu.android.storage.*
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@Suppress("DEPRECATION")
class ControllerModelPreparationTest : InstrumentationTestCase() {
    private val expectedPlatformActions = listOf(
        "platform_set_alarm", "platform_set_timer", "platform_set_volume", "platform_media_key"
    ) + if (Build.VERSION.SDK_INT < 29) listOf("platform_set_wifi") else emptyList()
    private val expectedBaseCatalog = listOf("get_battery_status", "wait_seconds", "ask_user", "read_compacted_history", "context_usage",
        "conversation_reference_read", "message_reference_read",
        "list_subagents", "inspect_child_tasks", "control_child_task", "get_child_task",
        "terminal_exec", "terminal_read", "terminal_workspace_read", "deliver_files", "read_image") + expectedPlatformActions +
        listOf("screen", "screen_action", "launch_app", "terminal_job_start", "terminal_job_read",
            "assistant_memory_read", "assistant_memory_search")
    private val expectedSideEffects = setOf(
        "ask_user", "terminal_exec", "screen_action", "launch_app", "terminal_job_start"
    ) + expectedPlatformActions
    private class FixtureApplication(base: Context) : Application() {
        val balances = fixtureProviderBalances()
        private val privateFiles=File(base.cacheDir,"controller-model-files-${UUID.randomUUID()}").apply {check(mkdirs() || isDirectory)}
        init { attachBaseContext(base) }
        override fun getApplicationContext(): Context = this
        override fun getFilesDir():File=privateFiles
    }
    private data class Fixture(val app: FixtureApplication, val db: ConversationDatabase,
        val settings: ModelSettingsStore, val alias: String, val controller: ChatController)
    private val fixtures = mutableListOf<Fixture>()
    private fun main(work: () -> Unit) {
        val failure = AtomicReference<Throwable?>()
        instrumentation.runOnMainSync { try { work() } catch (t: Throwable) { failure.set(t) } }
        failure.get()?.let { throw it }
    }
    private fun awaitState(f: Fixture, predicate: () -> Boolean) {
        val done = CountDownLatch(1)
        val listener: () -> Unit = { if (predicate()) done.countDown() }
        main { f.controller.observe(listener); listener() }
        try {
            assertTrue("controller state timeout", done.await(10, TimeUnit.SECONDS))
            instrumentation.waitForIdleSync()
        } finally { main { f.controller.unobserve(listener) } }
    }
    private fun fresh(interactiveEnabled: Boolean? = true,
        initialSettings: ModelSettings = ModelSettings("https://example.invalid", "fixture-model", "fixture-key", true),
        factory: (ModelSettings) -> ModelPort): Fixture {
        val id = UUID.randomUUID().toString()
        val app = FixtureApplication(testContext(instrumentation.targetContext, "controller-model-$id-"))
        val db = ConversationDatabase(app)
        val alias = "app.daiyu.android.test.model.$id"
        val settings = ModelSettingsStore(app, alias)
        settings.save(initialSettings)
        val preferences = app.getSharedPreferences("conversation-ui", 0)
        if (interactiveEnabled != null) check(preferences.edit().putBoolean("interactive_mode", interactiveEnabled).commit())
        val controller = ChatController(app, db, settings, preferences, factory, providerBalanceHost = { app.balances })
        val f = Fixture(app, db, settings, alias, controller)
        fixtures.add(f)
        awaitState(f) { controller.ready }
        assertNull(controller.problem)
        return f
    }
    private fun session(text: String) = object : ModelSession {
        override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
            sink(ModelEvent.TextDelta("body", text))
        }
        override fun cancel() {}
    }
    override fun tearDown() {
        try {
            fixtures.forEach { f ->
                f.controller.stop(); f.controller.close(); f.app.balances.close(); f.db.close()
                f.app.deleteDatabase("conversations.db"); f.app.filesDir.deleteRecursively()
                f.app.getSharedPreferences("model-settings", 0).edit().clear().commit()
                f.app.getSharedPreferences("conversation-ui", 0).edit().clear().commit()
                val keys = java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
                java.util.Collections.list(keys.aliases()).filter { it.startsWith("${f.alias}.") }
                    .forEach { keys.deleteEntry(it) }
            }
        } finally { super.tearDown() }
    }

    fun testFactoryFailurePreservesBothDraftsAndCanRetryWithoutGhostMessages() {
        var reject = true
        val factories = AtomicInteger(); val opens = AtomicInteger()
        val f = fresh {
            factories.incrementAndGet()
            if (reject) error("synthetic-secret-must-not-escape")
            CatalogFixturePort { opens.incrementAndGet(); session("accepted") }
        }
        val conversation = f.db.create("default")
        f.db.draft(conversation.id, "retained conversation draft"); f.db.draft("retained composer draft")
        val before = f.db.conversations()
        // Synchronous compatibility API is worker-only; UI uses owner-aware sendText.
        assertNull(f.controller.send(conversation, "retained conversation draft"))
        assertNull(f.controller.send(null, "retained composer draft"))
        assertEquals(before, f.db.conversations())
        assertTrue(f.db.messages(conversation.id).isEmpty())
        assertEquals("retained composer draft", f.db.draft())
        assertNull(f.controller.active)
        assertEquals(2, factories.get()); assertEquals(0, opens.get())
        assertTrue(f.controller.problem!!.contains("模型初始化失败"))
        assertFalse(f.controller.problem!!.contains("synthetic-secret"))
        reject = false
        assertNotNull(f.controller.send(conversation, "accepted"))
        awaitState(f) { f.controller.active == null }
        assertEquals(3, factories.get()); assertEquals(1, opens.get())
        assertEquals(2, f.db.messages(conversation.id).size)
        assertEquals(RunStatus.COMPLETED, f.db.messages(conversation.id).last().second.status)
        assertEquals("", f.db.conversations().single().draft)
    }

    fun testArchivedMissingImageDoesNotBlockTextButRetainedImageStillBlocks() {
        for (vision in listOf(false, true)) {
            val received = AtomicReference<List<Message>?>()
            val factories = AtomicInteger()
            val f = fresh(initialSettings = ModelSettings("https://example.invalid", "fixture-model", "fixture-key", false)) {
                factories.incrementAndGet()
                CatalogFixturePort { history -> received.set(history); session("accepted") }
            }
            // Capability overrides are model catalog fields, not connection preferences.
            val selection = checkNotNull(f.settings.modelCatalogSnapshot().selectionFor("fixture-model"))
            val record = selection.record
            val edited = record.copy(settings = record.settings.copy(visionOverride = vision))
            assertEquals(CatalogLocalEditResult.APPLIED, f.settings.modelCatalog.replaceSelection(selection, edited) { false })
            val conversation = f.db.create("default")
            val owner = MessageImageOwner(conversation.id.value, "archived-image-user")
            val missing = MessageImageReference(owner, UUID.randomUUID().toString(), "image/png", 3, "a".repeat(64), 1, 1)
            val user = Message(MessageId(owner.messageId), conversation.id, RunId("archived-image-run"), Message.USER_ROLE,
                listOf(MessageBlock.Image(missing)), RunStatus.COMPLETED)
            val reply = user.copy(id = MessageId("archived-image-reply"), role = Message.ASSISTANT_ROLE,
                blocks = listOf(MessageBlock.Text("answer", "old reply")), status = RunStatus.RUNNING)
            f.db.send(user, reply)
            f.db.save(reply.copy(status = RunStatus.COMPLETED))
            val context = app.daiyu.android.context.ContextService(f.app, f.db)
            val original = context.displayHistory(conversation.id)
            f.db.draft(conversation.id, "continue with text")
            assertEquals(vision, f.controller.freezeConversationProvider(conversation.id).settings.requestSnapshot().imageInputSupported)
            assertNull(f.controller.send(conversation, "continue with text"))
            val expectedProblem = if (vision) "本次上下文中的图片已缺失或损坏" else "本次上下文含图片，当前模型未确认支持图片输入"
            assertEquals(expectedProblem, f.controller.problem)
            assertEquals(0, factories.get())
            assertEquals("continue with text", f.db.conversations().single().draft)
            assertEquals(original, context.displayHistory(conversation.id))

            val archive = "archived-image"
            val hash = app.daiyu.android.context.PrivateBlobs(f.app).put(
                app.daiyu.android.context.ArchiveCodec.encodeDocument(original, original.size))
            f.db.writableDatabase.insertOrThrow("context_archives", null, android.content.ContentValues().apply {
                put("id", archive); put("conversation_id", conversation.id.value); put("prefix_count", original.size)
                put("revision", app.daiyu.android.domain.context.ContextRevision.digest(original))
                put("summary", "old image already summarized"); put("blob_hash", hash); put("created", 1); put("active", 1)
            })
            assertNotNull(f.controller.problem, f.controller.send(conversation, "continue with text"))
            awaitState(f) { f.controller.active == null }
            assertEquals(1, factories.get())
            val history = checkNotNull(received.get())
            assertEquals(2, history.size)
            assertEquals(MessageId("summary-$archive"), history.first().id)
            assertEquals("continue with text", (history.last().blocks.single() as MessageBlock.Text).text)
            assertEquals(original, context.displayHistory(conversation.id).take(original.size))
            assertEquals(RunStatus.COMPLETED, f.db.messages(conversation.id).last().second.status)
            assertEquals("", f.db.conversations().single().draft)
        }
    }

    fun testPreparationPrecedesReceiptAndUsesFrozenConfigurationAndTools() {
        lateinit var f: Fixture
        lateinit var conversation: Conversation
        val factories = AtomicInteger(); val opens = AtomicInteger()
        val opened = CountDownLatch(1)
        val openFailure = AtomicReference<Throwable>()
        f = fresh { config ->
            factories.incrementAndGet()
            assertTrue(f.db.messages(conversation.id).isEmpty())
            assertEquals("keep until accepted", f.db.conversations().single().draft)
            assertNull(f.controller.send(conversation, "reentrant duplicate"))
            object : CatalogFixturePort {
                override fun open(history: List<Message>): ModelSession = error("explicit frozen tools required")
                override fun open(history: List<Message>, tools: Set<ReadOnlyTool>): ModelSession = error("legacy enums must not swallow catalog")
                override fun open(history: List<Message>, definitions: List<ToolDefinition>): ModelSession {
                    try {
                        f.settings.save(config.copy(model="later-model", apiKey="later-key", batteryEnabled=false, deviceStatusEnabled=true))
                        opens.incrementAndGet()
                        assertEquals(expectedBaseCatalog, definitions.map { it.name })
                        assertEquals(expectedSideEffects, definitions.filter {it.sideEffect}.map {it.name}.toSet())
                        assertEquals("fixture-model", config.model)
                        assertEquals("fixture-key", config.apiKey)
                        val runTools = f.controller.fixtureRunTools(conversation.id)
                        val bound = runTools.javaClass.getDeclaredField("owner").apply { isAccessible = true }.get(runTools)
                            as app.daiyu.android.domain.runtime.RunExecutionOwner
                        val assistant = f.db.messages(conversation.id).last().second
                        assertTrue(bound.owns(assistant))
                        f.db.readableDatabase.rawQuery(
                            "SELECT owner,conversation_id,run_id FROM runtime_checkpoints WHERE message_id=?",
                            arrayOf(assistant.id.value)).use { row ->
                            assertTrue(row.moveToFirst())
                            assertEquals(bound.ownerId, row.getString(0))
                            assertEquals(bound.conversationId.value, row.getString(1))
                            assertEquals(bound.runId.value, row.getString(2))
                        }
                        return session(config.model)
                    } catch (failure: Throwable) {
                        openFailure.set(failure)
                        throw failure
                    } finally {
                        opened.countDown()
                    }
                }
            }
        }
        conversation = f.db.create("default"); f.db.draft(conversation.id, "keep until accepted")
        assertNotNull(f.controller.send(conversation, "accepted"))
        assertTrue("frozen catalog port did not open", opened.await(10, TimeUnit.SECONDS))
        openFailure.get()?.let { throw it }
        awaitState(f) { f.controller.active == null }
        assertEquals(1, factories.get()); assertEquals(1, opens.get())
        assertEquals("later-model", f.settings.load().model)
        val messages = f.db.messages(conversation.id)
        assertEquals(2, messages.size)
        assertEquals("fixture-model", messages.last().second.blocks.filterIsInstance<MessageBlock.Text>().single().text)
        assertEquals(RunStatus.COMPLETED, messages.last().second.status)
    }

    fun testConfigurationChangeDuringPreparationRejectsBeforeReceiptAndOpen() {
        lateinit var f: Fixture
        val opens = AtomicInteger()
        f = fresh { config ->
            f.settings.save(config.copy(batteryEnabled = false))
            CatalogFixturePort { opens.incrementAndGet(); session("must not run") }
        }
        val conversation = f.db.create("default")
        f.db.draft(conversation.id, "keep until fresh send")
        assertNull(f.controller.send(conversation, "keep until fresh send"))
        val bound = f.controller.freezeConversationProvider(conversation.id)
        assertEquals("fixture-model", bound.settings.model)
        assertFalse(bound.settings.batteryEnabled)
        assertEquals(0, opens.get())
        assertTrue(f.db.messages(conversation.id).isEmpty())
        assertEquals("keep until fresh send", f.db.conversations().single().draft)
        assertTrue(f.controller.problem?.contains("提供商选择或配置已变化") == true)
    }

    fun testTransactionFailureNeverOpensPreparedPort() {
        val factories = AtomicInteger(); val opens = AtomicInteger()
        val f = fresh {
            factories.incrementAndGet()
            CatalogFixturePort { opens.incrementAndGet(); session("must not run") }
        }
        val conversation = f.db.create("default"); f.db.draft(conversation.id, "retained")
        f.db.writableDatabase.execSQL("CREATE TRIGGER reject_send BEFORE INSERT ON messages BEGIN SELECT RAISE(ABORT,'synthetic'); END")
        assertNull(f.controller.send(conversation, "retained"))
        assertEquals(1, factories.get()); assertEquals(0, opens.get())
        assertTrue(f.db.messages(conversation.id).isEmpty())
        assertEquals("retained", f.db.conversations().single().draft)
        assertNull(f.controller.active)
    }    private class CatalogProbe : CatalogFixturePort {
        var definitions = emptyList<ToolDefinition>()
        var history = emptyList<Message>()
        var batches = emptyList<List<ToolInvocation>>()
        var firstUsage: ModelEvent.Usage? = null
        val returned = java.util.concurrent.CopyOnWriteArrayList<List<ToolOutput>>()
        var beforeReturn: () -> Unit = {}
        var afterAccepted: () -> Unit = {}
        override fun open(history: List<Message>): ModelSession = error("catalog required")
        override fun open(history: List<Message>, tools: Set<ReadOnlyTool>): ModelSession = error("enum route forbidden")
        override fun open(history: List<Message>, definitions: List<ToolDefinition>): ModelSession {
            this.history=history.toList();this.definitions=definitions.toList()
            afterAccepted()
            return object : ModelSession {
                private var turn=0
                override fun next(outputs:List<ToolOutput>,sink:(ModelEvent)->Unit) {
                    if (turn == 0 && outputs.isEmpty()) firstUsage?.let { sink(it) }
                    if(outputs.isNotEmpty()) returned.add(outputs.toList())
                    if(turn<batches.size) {
                        batches[turn++].forEach {sink(ModelEvent.ToolReady(it))}
                        beforeReturn()
                    } else sink(ModelEvent.TextFinal("done","catalog complete"))
                }
                override fun cancel() {}
            }
        }
    }
    private data class Archived(val conversation:Conversation,val id:String,val original:List<Message>)
    private fun archived(f:Fixture):Archived {
        val conversation=f.db.create("default")
        repeat(3) {n ->
            val run=RunId(UUID.randomUUID().toString())
            val user=Message(MessageId("u-$run"),conversation.id,run,"user",
                listOf(MessageBlock.Text("u","事实$n ".repeat(100))),RunStatus.COMPLETED)
            val reply=user.copy(id=MessageId("a-$run"),role="assistant",status=RunStatus.RUNNING,
                blocks=listOf(MessageBlock.Text("a","确认$n ".repeat(100))))
            f.db.send(user,reply);f.db.save(reply.copy(status=RunStatus.COMPLETED))
        }
        val service=app.daiyu.android.context.ContextService(f.app,f.db)
        val original=service.displayHistory(conversation.id)
        val id=service.compress(conversation.id,app.daiyu.android.domain.context.CompressionPolicy(keepTurns=1),
            app.daiyu.android.context.ContextSummarizer {"事实摘要"})!!
        service.recordUsage(app.daiyu.android.domain.context.UsageRecord("receipt-${conversation.id.value}",
            original.first().runId.value,conversation.id.value,100,20))
        return Archived(conversation,id,original)
    }
    private fun call(id:String,name:String,args:org.json.JSONObject)=ToolInvocation(ToolCallId(id),name,args.toString())
    private fun finish(f:Fixture,conversation:Conversation) {
        assertNotNull(f.controller.send(conversation,"catalog check"))
        awaitState(f) {f.controller.active==null}
        assertEquals(RunStatus.COMPLETED,f.db.messages(conversation.id).last().second.status)
    }
    private fun ledger(f:Fixture)=app.daiyu.android.integration.tools.SQLiteToolLedgerStore(f.db).use {store ->
        store.transaction {it.toList()}
    }
    fun testScreenControlScopesCatalogAndPreservesIndependentTools() {
        val probe = CatalogProbe()
        val f = fresh { probe }
        val first = f.db.create("default")
        val other = f.db.create("default")
        val withoutScreen = expectedBaseCatalog - setOf("screen", "screen_action", "launch_app")
        main { f.controller.cycleScreenControl(first.id) }
        finish(f, first)
        assertEquals(withoutScreen, probe.definitions.map { it.name })
        finish(f, other)
        assertEquals(expectedBaseCatalog, probe.definitions.map { it.name })
        main { f.controller.cycleScreenControl(first.id) }
        finish(f, other)
        assertEquals(withoutScreen, probe.definitions.map { it.name })
        main { f.controller.cycleScreenControl(first.id) }
        finish(f, first)
        assertEquals(expectedBaseCatalog, probe.definitions.map { it.name })
    }

    fun testDraftScreenControlFollowsAcceptedConversationOnly() {
        val probe = CatalogProbe()
        val f = fresh { probe }
        main {
            f.controller.cycleScreenControl(null)
            f.controller.interactiveMode.cycle(null)
        }
        val saved = checkNotNull(f.controller.send(null, "first message"))
        awaitState(f) { f.controller.active == null }
        assertFalse(probe.definitions.any { it.name == "screen" || it.name == "ask_user" })
        val cards = app.daiyu.android.config.InteractiveModePreference(f.controller.preferences)
        assertFalse(cards.snapshot(saved.id.value).enabled)
        assertTrue(cards.snapshot(null).enabled)
        val restored = app.daiyu.android.config.ScreenControlPreference(f.controller.preferences)
        assertFalse(restored.enabled(saved.id.value))
        assertTrue(restored.enabled(null))
        assertTrue(restored.enabled(f.db.create("default").id.value))
    }

    fun testScreenControlRevokesFrozenCatalogBeforeDispatch() {
        val probe = CatalogProbe()
        val f = fresh { probe }
        val c = f.db.create("default")
        probe.batches = listOf(listOf(call("revoked-screen", "screen", org.json.JSONObject().put("operation", "status"))))
        probe.afterAccepted = { f.controller.cycleScreenControl(c.id) }
        finish(f, c)
        assertTrue(probe.definitions.any { it.name == "screen" })
        assertFalse(org.json.JSONObject(probe.returned.single().single().output).getBoolean("ok"))
    }

    fun testQuestionCardsUseOwnConversationAndGlobalScopeWithoutRemovingScreenTools() {
        val probe = CatalogProbe()
        val f = fresh { probe }
        val first = f.db.create("default")
        val other = f.db.create("default")
        val cards = f.controller.interactiveMode
        val withoutCards = expectedBaseCatalog - "ask_user"
        cards.cycle(first.id.value)
        finish(f, first)
        assertEquals(withoutCards, probe.definitions.map { it.name })
        finish(f, other)
        assertEquals(expectedBaseCatalog, probe.definitions.map { it.name })
        cards.cycle(first.id.value)
        finish(f, other)
        assertEquals(withoutCards, probe.definitions.map { it.name })
        cards.cycle(first.id.value)
        finish(f, first)
        assertEquals(expectedBaseCatalog, probe.definitions.map { it.name })
    }

    fun testInteractiveModeMissingPreferenceDoesNotAdvertiseOrExecuteQuestion() {
        val probe = CatalogProbe()
        val f = fresh(interactiveEnabled = null) { probe }
        val c = f.db.create("default")
        probe.batches = listOf(listOf(call("ungranted-question", "ask_user", org.json.JSONObject())))
        finish(f, c)
        assertFalse(f.controller.preferences.contains("interactive_mode"))
        assertTrue(probe.definitions.none { it.name == "ask_user" })
        assertFalse(org.json.JSONObject(probe.returned.single().single().output).getBoolean("ok"))
        assertTrue(ledger(f).isEmpty())
    }

    fun testInteractiveModeEnablingDuringPreparationOnlyAffectsNextRun() {
        val probe = CatalogProbe()
        lateinit var f: Fixture
        f = fresh(interactiveEnabled = false) {
            check(f.controller.preferences.edit().putBoolean("interactive_mode", true).commit())
            probe
        }
        val c = f.db.create("default")
        finish(f, c)
        assertTrue(probe.definitions.none { it.name == "ask_user" })
        finish(f, c)
        assertEquals(1, probe.definitions.count { it.name == "ask_user" })
    }

    fun testInteractiveModeDisablingDuringPreparationKeepsCurrentGrantOnly() {
        val probe = CatalogProbe()
        lateinit var f: Fixture
        f = fresh {
            check(f.controller.preferences.edit().putBoolean("interactive_mode", false).commit())
            probe
        }
        val c = f.db.create("default")
        finish(f, c)
        assertEquals(1, probe.definitions.count { it.name == "ask_user" })
        finish(f, c)
        assertTrue(probe.definitions.none { it.name == "ask_user" })
    }

    fun testCatalogDefinitionsUseFrozenSettingsAndHostLocators() {
        val probe=CatalogProbe();lateinit var f:Fixture
        f=fresh {config ->
            probe.afterAccepted = { f.settings.save(config.copy(batteryEnabled=false,deviceStatusEnabled=true)) }
            probe
        }
        val c=f.db.create("default");finish(f,c)
        assertEquals(expectedBaseCatalog,probe.definitions.map {it.name})
        assertEquals(expectedSideEffects,probe.definitions.filter {it.sideEffect}.map {it.name}.toSet())
        val usage=probe.definitions.single {it.name=="context_usage"}
        val reply=f.db.messages(c.id).last().second
        assertTrue(usage.description.contains("省略branch_id"))
        assertFalse(usage.description.contains(c.id.value));assertFalse(usage.description.contains(reply.runId.value))
        assertFalse(org.json.JSONObject(usage.parameters).getBoolean("additionalProperties"))
    }
    fun testCatalogBatchWaitsForTerminalAndPersistsOrderedReceipts() {
        val probe=CatalogProbe();val f=fresh {probe};val a=archived(f)
        val service=app.daiyu.android.context.ContextService(f.app,f.db)
        val prior=service.prepareSend(a.conversation.id).messages
        val ready=CountDownLatch(1);val release=CountDownLatch(1)
        probe.firstUsage = ModelEvent.Usage(100, 20, 0)
        probe.batches=listOf(listOf(call("archive","context_archive_page",org.json.JSONObject()
            .put("offset",0).put("limit",2)),
            call("usage","context_usage",org.json.JSONObject().put("branch_id",a.conversation.id.value))))
        probe.beforeReturn={ready.countDown();check(release.await(10,TimeUnit.SECONDS))}
        try {
            assertNotNull(f.controller.send(a.conversation,"catalog check"))
            assertTrue(ready.await(5,TimeUnit.SECONDS))
            val pending=f.db.messages(a.conversation.id).last().second.blocks.filterIsInstance<MessageBlock.Tool>()
            assertEquals(2,pending.size);assertTrue(pending.all {it.result==null})
            assertTrue(ledger(f).isEmpty());assertTrue(probe.returned.isEmpty())
        } finally {release.countDown()}
        awaitState(f) {f.controller.active==null}
        val outputs=probe.returned.single()
        assertEquals(listOf(ToolCallId("archive"),ToolCallId("usage")),outputs.map {it.callId})
        val page=org.json.JSONObject(outputs[0].output);assertTrue(page.getBoolean("ok"))
        assertEquals(a.original.take(2),app.daiyu.android.context.ArchiveCodec.decode(
            page.getJSONArray("messages").toString().toByteArray(Charsets.UTF_8)))
        val usage = org.json.JSONObject(outputs[1].output)
        assertTrue(usage.getBoolean("ok"))
        assertEquals(1L, usage.getLong("requests"))
        assertEquals(1L, usage.getLong("reported_requests"))
        assertEquals(100L, usage.getLong("input_tokens"))
        assertEquals(20L, usage.getLong("output_tokens"))
        assertEquals(120L, usage.getLong("total_tokens"))
        assertEquals("provider_reported", usage.getString("source"))
        val reply=f.db.messages(a.conversation.id).last().second
        assertEquals(RunStatus.COMPLETED,reply.status)
        assertEquals(outputs.map {it.output},reply.blocks.filterIsInstance<MessageBlock.Tool>().map {it.result})
        assertEquals(prior,probe.history.dropLast(1))
        val archiveDefinition = probe.definitions.single {it.name=="context_archive_page"}
        assertTrue(archiveDefinition.description.contains("省略archive_id"))
        assertFalse(archiveDefinition.description.contains(a.id))
        val entries=ledger(f);assertEquals(2,entries.size)
        assertTrue(entries.all {it.state==app.daiyu.android.domain.tools.LedgerState.CONFIRMED && !it.isError &&
            it.sessionId==reply.runId.value && it.taskId==reply.runId.value})
    }
    fun testCatalogRejectsAnotherConversationWithoutLeakingItsData() {
        val probe=CatalogProbe();val f=fresh {probe};val a=archived(f);val b=archived(f)
        probe.batches=listOf(listOf(call("foreign-archive","context_archive_page",org.json.JSONObject().put("archive_id",b.id)),
            call("foreign-usage","context_usage",org.json.JSONObject().put("branch_id",b.conversation.id.value))))
        finish(f,a.conversation)
        val outputs=probe.returned.single();assertEquals(2,outputs.size)
        outputs.forEach {
            val result=org.json.JSONObject(it.output);assertFalse(result.getBoolean("ok"))
            assertEquals("invalid_arguments_or_archive_unavailable",result.getString("error"))
            assertFalse(result.has("messages"));assertFalse(result.has("requests"));assertFalse(result.has("total"))
        }
        val entries=ledger(f);assertEquals(2,entries.size)
        assertTrue(entries.all {it.state==app.daiyu.android.domain.tools.LedgerState.CONFIRMED && it.isError})
        assertEquals(b.original,app.daiyu.android.context.ContextService(f.app,f.db).displayHistory(b.conversation.id))
    }
    fun testCatalogInvalidArgumentsRejectWholeBatchBeforeReservation() {
        val probe=CatalogProbe();val f=fresh {probe};val c=f.db.create("default")
        probe.batches=listOf(listOf(call("valid-first","get_battery_status",org.json.JSONObject()),
            call("forged-scope","context_usage",org.json.JSONObject().put("branch_id",c.id.value)
                .put("scope",org.json.JSONObject().put("conversation_id","forged-owner")))))
        finish(f,c)
        val outputs=probe.returned.single();assertEquals(2,outputs.size)
        outputs.forEach {
            val result=org.json.JSONObject(it.output);assertFalse(result.getBoolean("ok"));assertFalse(result.getBoolean("executed"))
            assertEquals("invalid_arguments",result.getString("error"))
        }
        assertTrue(ledger(f).isEmpty())
        assertEquals(outputs.map {it.output},f.db.messages(c.id).last().second.blocks.filterIsInstance<MessageBlock.Tool>().map {it.result})
    }

    private fun installSkill(f:Fixture, body:String="old-body", revision:String?=null):app.daiyu.android.skills.InstalledSkill =
        app.daiyu.android.skills.SkillStore(f.app).install(listOf(app.daiyu.android.skills.SkillBundle(mapOf(
            "SKILL.md" to "---\nname: demo\ndescription: Demo\n---\n$body".toByteArray(),
            "references/guide.md" to "guide".toByteArray()))),
            if(revision==null) emptyMap() else mapOf("demo" to revision)).single().also { installed ->
                val store = f.controller.assistantStore
                val before = checkNotNull(store.read("default"))
                val id = "user:${installed.name}"
                if (id !in before.enabledSkillIds) {
                    store.compareAndSet(before, before.copy(enabledSkillIds = before.enabledSkillIds + id))
                }
            }
    private fun skillArguments(revision:String)=org.json.JSONObject().put("id","user:demo").put("revision",revision)

    fun testSkillsActualCatalogFreezesIndexAndBodyButRejectsChangedResource() {
        val probe=CatalogProbe();val f=fresh {probe};val old=installSkill(f)
        val c=f.db.create("default");var changed=false
        probe.batches=listOf(listOf(call("skill-list","skills_list",org.json.JSONObject()),
            call("skill-body","skills_read",skillArguments(old.revision)),
            call("skill-resource","skills_read_resource",skillArguments(old.revision).put("path","references/guide.md"))))
        probe.beforeReturn={
            assertFalse(android.os.Looper.myLooper()==android.os.Looper.getMainLooper())
            if(!changed) {
                changed=true
                installSkill(f,"new-body",old.revision)
                val store = f.controller.assistantStore
                val current = checkNotNull(store.read("default"))
                store.compareAndSet(current, current.copy(enabledSkillIds = emptyList()))
            }
        }
        finish(f,c)
        assertEquals(setOf("skills_list","skills_read","skills_read_resource"),probe.definitions.filter {it.name.startsWith("skills_")}.map {it.name}.toSet())
        assertEquals(expectedSideEffects,probe.definitions.filter {it.sideEffect}.map {it.name}.toSet())
        assertTrue(probe.definitions.single {it.name=="skills_list"}.description.contains(old.revision))
        val outputs=probe.returned.single();assertEquals(3,outputs.size)
        val index=org.json.JSONObject(outputs[0].output);assertTrue(index.getBoolean("ok"))
        val listed = index.getJSONArray("skills")
        val demo = (0 until listed.length()).map { listed.getJSONObject(it) }.single { it.getString("id") == "user:demo" }
        assertEquals(old.revision, demo.getString("revision"))
        val ids = (0 until listed.length()).map { listed.getJSONObject(it).getString("id") }
        assertEquals(1, ids.size)
        assertEquals(setOf("user:demo"), ids.toSet())
        val body=org.json.JSONObject(outputs[1].output);assertTrue(body.getBoolean("ok"));assertFalse(body.getBoolean("executable"))
        assertTrue(body.getString("content").endsWith("old-body"));assertFalse(body.getString("content").contains("new-body"))
        val resource=org.json.JSONObject(outputs[2].output);assertFalse(resource.getBoolean("ok"));assertEquals("skill_conflict",resource.getString("error"))
        val entries=ledger(f);assertEquals(3,entries.size);assertEquals(1,entries.count {it.isError})
        val reply=f.db.messages(c.id).last().second
        assertTrue(entries.all {it.sessionId==reply.runId.value && it.taskId==reply.runId.value})
        probe.batches=emptyList();probe.returned.clear();probe.beforeReturn={}
        finish(f,c)
        assertTrue(probe.definitions.none {it.name.startsWith("skills_")})
        assertEquals(3,ledger(f).size)
    }
    fun testSkillsInvalidWholeBatchDoesNotReserveAndInstallIsNotReachable() {
        val probe=CatalogProbe();val f=fresh {probe};val old=installSkill(f);val c=f.db.create("default")
        probe.batches=listOf(listOf(call("valid-skill","skills_read",skillArguments(old.revision)),
            call("bad-skill","skills_read_resource",skillArguments(old.revision).put("path","../secret"))))
        finish(f,c)
        probe.returned.single().forEach {output ->
            val result=org.json.JSONObject(output.output)
            assertFalse(result.getBoolean("ok"));assertFalse(result.getBoolean("executed"))
            assertEquals("preparation_failed",result.getString("error"))
        }
        assertTrue(ledger(f).isEmpty())
        probe.returned.clear();probe.batches=listOf(listOf(call("install","skills_install_from_github",org.json.JSONObject())))
        finish(f,c)
        assertEquals("unknown_tool",org.json.JSONObject(probe.returned.single().single().output).getString("error"))
        assertTrue(ledger(f).isEmpty())
        assertEquals(old.revision,app.daiyu.android.skills.SkillStore(f.app).list().single().revision)
    }
    fun testSkillsCaptureFailurePersistsFailedWithoutOpeningModelAndCanStartNextRun() {
        val opens=AtomicInteger();val f=fresh {CatalogFixturePort {opens.incrementAndGet();session("next-run")}}
        installSkill(f)
        val broken=File(f.app.filesDir,"runtime-skills-v1/installed/demo/SKILL.md")
        val original=broken.readBytes();broken.writeText("changed body")
        val c=f.db.create("default")
        assertNotNull(f.controller.send(c,"accepted before worker capture"))
        awaitState(f) {f.controller.active==null}
        assertEquals(0,opens.get());assertEquals(RunStatus.FAILED,f.db.messages(c.id).last().second.status)
        assertTrue(ledger(f).isEmpty());broken.writeBytes(original)
        finish(f,c);assertEquals(1,opens.get())
    }
    fun testStopBeforeSkillBatchExecutionPreventsReadAndLedgerReservation() {
        val probe=CatalogProbe();val f=fresh {probe};installSkill(f);val c=f.db.create("default")
        val entered=CountDownLatch(1);val release=CountDownLatch(1)
        probe.batches=listOf(listOf(call("stopped-skill","skills_list",org.json.JSONObject())))
        probe.beforeReturn={entered.countDown();check(release.await(10,TimeUnit.SECONDS))}
        try {
            assertNotNull(f.controller.send(c,"stop before read"))
            assertTrue(entered.await(5,TimeUnit.SECONDS))
            main {f.controller.stop()}
            assertTrue(ledger(f).isEmpty())
        } finally {release.countDown()}
        awaitState(f) {f.controller.active==null}
        assertEquals(RunStatus.STOPPED,f.db.messages(c.id).last().second.status)
        assertTrue(ledger(f).isEmpty());assertTrue(probe.returned.isEmpty())
    }

    fun testVoiceConversationUsesTheSameBrowserCatalogWithoutDeviceToolsOrChangingNativeSearch() {
        for (access in app.daiyu.android.browser.session.BrowserAccess.entries) {
            val probe = CatalogProbe()
            val frozen = AtomicReference<ModelSettings>()
            val f = fresh(initialSettings = ModelSettings("https://example.invalid", "gpt-6.1-sol", "fixture-key", true,
                requestOptions = app.daiyu.android.model.ProviderRequestOptions(openAiWebSearchEnabled = true))) {
                config -> frozen.set(config); probe
            }
            f.controller.browserSettings.save(app.daiyu.android.browser.BrowserSettings(access))
            val voiceStart = AtomicReference<ChatController.VoiceCallStart?>()
            val voiceCreated = CountDownLatch(1)
            main { f.controller.createVoiceCall(null) { voiceStart.set(it); voiceCreated.countDown() } }
            assertTrue(voiceCreated.await(10, TimeUnit.SECONDS))
            val conversation = checkNotNull(voiceStart.get()).conversation
            if (access == app.daiyu.android.browser.session.BrowserAccess.READ_ONLY) {
                probe.batches = listOf(listOf(call("blocked-navigation", "browser_write", org.json.JSONObject()
                    .put("action", "navigate").put("url", "https://example.invalid/search"))))
            }
            val receipt = AtomicReference<ChatController.TextSendResult>()
            val complete = CountDownLatch(1)
            main {
                assertTrue(f.controller.sendText(conversation, 0, 0, "用内置浏览器查询", voiceConversation = true) {
                    receipt.set(it); complete.countDown()
                })
            }
            assertTrue("voice receipt timeout", complete.await(10, TimeUnit.SECONDS))
            assertTrue(receipt.get() is ChatController.TextSendResult.Accepted)
            awaitState(f) { f.controller.active == null }
            val expected = if (access == app.daiyu.android.browser.session.BrowserAccess.DISABLED) emptySet()
                else setOf("browser_read", "browser_write")
            assertEquals(expected, probe.definitions.map { it.name }.toSet())
            assertTrue(frozen.get().requestOptions.voiceTextOnly)
            assertTrue(frozen.get().requestOptions.openAiWebSearchEnabled)
            assertEquals("gpt-6.1-sol", frozen.get().model)
            assertEquals(RunStatus.COMPLETED, f.db.messages(conversation.id).last().second.status)
            if (access == app.daiyu.android.browser.session.BrowserAccess.READ_ONLY) {
                val writeSchema = org.json.JSONObject(probe.definitions.single { it.name == "browser_write" }.parameters)
                val properties = writeSchema.getJSONObject("properties")
                val actions = properties.getJSONObject("action").getJSONArray("enum")
                assertEquals(setOf("new_tab", "close_tab"),
                    (0 until actions.length()).map { actions.getString(it) }.toSet())
                assertFalse(properties.has("url"))
                assertFalse(writeSchema.getBoolean("additionalProperties"))
                val rejected = org.json.JSONObject(probe.returned.single().single().output)
                assertFalse(rejected.getBoolean("ok")); assertFalse(rejected.getBoolean("executed"))
                assertEquals("invalid_arguments", rejected.getString("error"))
            }
            assertTrue(ledger(f).isEmpty())
        }
    }

}
