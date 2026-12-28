package app.daiyu.android.context

import app.daiyu.android.diagnostics.RuntimeDiagnostics
import app.daiyu.android.domain.*
import app.daiyu.android.domain.runtime.*
import app.daiyu.android.domain.tools.*
import app.daiyu.android.integration.tools.CatalogModelBridge
import app.daiyu.android.integration.tools.ScopedContextTools
import app.daiyu.android.model.MessagesRequest
import app.daiyu.android.model.NativeCompletionRequest
import app.daiyu.android.model.ProviderProtocol
import app.daiyu.android.model.ResponsesRequest
import app.daiyu.android.model.sessiongateway.SessionGateway
import app.daiyu.android.model.sessiongateway.SessionGatewayContext
import app.daiyu.android.model.sessiongateway.SessionGatewayRule
import app.daiyu.android.storage.ConversationDatabase
import app.daiyu.android.storage.ModelSettings
import app.daiyu.android.storage.SQLiteRuntimeStore
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [30])
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class ContextToolDefinitionStabilityTest {
    private lateinit var database: ConversationDatabase
    private lateinit var runtime: SQLiteRuntimeStore
    private lateinit var service: ContextService
    private lateinit var registry: ContextRegistry

    @Before fun setup() {
        val context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("conversations.db")
        database = ConversationDatabase(context)
        runtime = SQLiteRuntimeStore.acquire(database).also { it.recoverPending() }
        service = ContextService(context, database)
        registry = ContextRegistry(service)
    }

    @After fun cleanup() {
        if (::runtime.isInitialized) runtime.close()
        if (::database.isInitialized) database.close()
        RuntimeEnvironment.getApplication().deleteDatabase("conversations.db")
    }

    private data class Fixture(val owner: ConversationId, val runs: List<RunId>, val archive: String)

    private fun seed(): Fixture {
        val owner = database.create("default").id
        val runs = (0 until 4).map { RunId("run-$it-${owner.value}") }
        runs.forEachIndexed { index, run ->
            val user = Message(MessageId("user-${run.value}"), owner, run, "user",
                listOf(MessageBlock.Text("question", "事实$index ".repeat(80))), RunStatus.COMPLETED)
            val reply = user.copy(id = MessageId("reply-${run.value}"), role = "assistant",
                blocks = listOf(MessageBlock.Text("answer", "回答$index ".repeat(80))), status = RunStatus.RUNNING)
            database.send(user, reply)
            val request = RequestCheckpoint("request-$index-${owner.value}", "attempt-$index-${owner.value}", "owner-${owner.value}", RequestOperation.NEXT)
            runtime.commitCheckpoint(RunCheckpoint(reply.copy(status = RunStatus.COMPLETED), emptyList(),
                ExecutionPhase.TERMINAL, owner = request.owner, revision = 1, request = request,
                usage = listOf(RequestUsageCheckpoint(request, ModelEvent.Usage(100L * (index + 1), 20, 30)))))
        }
        val archive = checkNotNull(service.compress(owner, app.daiyu.android.domain.context.CompressionPolicy(keepTurns = 1),
            ContextSummarizer { "固定摘要" }))
        return Fixture(owner, runs, archive)
    }

    private fun tools(fixture: Fixture, run: RunId = fixture.runs.first(), archive: String? = fixture.archive,
                      scope: ContextRegistryScope = ContextRegistryScope(fixture.owner)) =
        ScopedContextTools.create(registry, scope, run, archive)

    private fun catalog(tools: List<RegisteredTool>) = ToolRegistry().also { registry -> tools.forEach { registry.register(it) } }.snapshot()
    private fun session(catalog: ToolCatalog) = SessionCapabilities("context-test", catalog.definitions.map { it.capability }.toSet())
    private fun definitions(fixture: Fixture, run: RunId = fixture.runs.first(), archive: String? = fixture.archive): List<app.daiyu.android.domain.ToolDefinition> {
        val catalog = catalog(tools(fixture, run, archive))
        return CatalogModelBridge(catalog, session(catalog), ToolLedger(InMemoryToolLedgerStore()), fixture.owner, run,
            TaskAuthorization("context-test", run.value)).definitions
    }

    private fun execute(tools: List<RegisteredTool>, name: String, json: String = "{}"): JSONObject {
        val tool = tools.single { it.definition.name == name }
        val receipt = tool.prepare(tool.definition.schema.parse(json)).execute() as ExecutionReceipt.Confirmed
        val result = JSONObject(receipt.payload)
        assertEquals(!result.getBoolean("ok"), receipt.isError)
        return result
    }

    private fun denied(result: JSONObject) {
        assertFalse(result.toString(), result.getBoolean("ok"))
        assertEquals("invalid_arguments_or_archive_unavailable", result.getString("error"))
        assertFalse(result.has("messages")); assertFalse(result.has("requests")); assertFalse(result.has("total"))
    }

    @Test fun completeDefinitionsStayEqualAcrossRunsConversationsAndArchiveLocators() {
        val a = seed(); val b = seed()
        val first = definitions(a)
        val next = definitions(a, a.runs.last(), b.archive)
        assertEquals(first, next)
        assertEquals(first, definitions(b))
        val metadata = catalog(tools(a)).definitions.map { ToolAdvertisement.from(it).toJson() }
        assertEquals(metadata, catalog(tools(b)).definitions.map { ToolAdvertisement.from(it).toJson() })
        for (identity in listOf(a.owner.value, b.owner.value, a.archive, b.archive) + a.runs.map { it.value } + b.runs.map { it.value }) {
            assertFalse(metadata.joinToString().contains(identity))
        }
        for (definition in first) {
            val schema = JSONObject(definition.parameters)
            assertEquals(if (definition.name == "read_compacted_history") 1 else 0, schema.getJSONArray("required").length())
            assertFalse(schema.getBoolean("additionalProperties"))
        }
        assertEquals(listOf("read_compacted_history", "context_usage"), tools(a, archive = null).map { it.definition.name })
        val runOnly = ContextRegistryScope(a.owner, authorizedRuns = setOf(ContextRunOwner(a.owner, a.runs.first())))
        assertEquals(listOf("context_usage"), tools(a, scope = runOnly).map { it.definition.name })
    }

    @Test fun everyProtocolSendsStableToolsAndSessionGatewayKeepsTheDurableConversation() {
        val a = seed()
        val first = definitions(a)
        val next = definitions(a, a.runs.last())
        fun wire(definitions: List<app.daiyu.android.domain.ToolDefinition>): List<JSONObject> = listOf(
            ResponsesRequest.body("gpt-fixture", JSONArray(), definitions),
            MessagesRequest.body("fixture", JSONArray(), definitions, 1000),
            NativeCompletionRequest.body(ModelSettings("https://example.com/v1", "fixture", "", false,
                protocol = ProviderProtocol.CHAT_COMPLETIONS), JSONArray(), definitions, "fixed instructions"),
            NativeCompletionRequest.body(ModelSettings("https://example.com", "fixture", "", false,
                protocol = ProviderProtocol.GEMINI), JSONArray(), definitions, "fixed instructions"))
        val before = wire(first); val after = wire(next)
        before.indices.forEach { index ->
            assertEquals(before[index].getJSONArray("tools").toString(), after[index].getJSONArray("tools").toString())
        }
        val context = SessionGatewayContext(a.owner)
        val rule = SessionGatewayRule()
        for (request in listOf(before.first(), after.first())) {
            SessionGateway.applyResponses(request, "https://example.com/v1/responses", rule, context)
            assertEquals(a.owner.value, request.getString("prompt_cache_key"))
        }
        assertEquals(mapOf("session-id" to a.owner.value, "thread-id" to a.owner.value),
            SessionGateway.headers("https://example.com/v1/responses", context, rule))
    }

    @Test fun omittedAndExplicitUsageTargetsKeepTheirOriginalMeanings() {
        val a = seed()
        val bound = tools(a, a.runs[1])
        assertEquals(200L, execute(bound, "context_usage").getLong("input_tokens"))
        assertEquals(100L, execute(bound, "context_usage", JSONObject().put("run_id", a.runs.first().value).toString()).getLong("input_tokens"))
        val branchOnly = JSONObject().put("branch_id", a.owner.value).toString()
        assertEquals(1000L, execute(bound, "context_usage", branchOnly).getLong("input_tokens"))
        val explicit = JSONObject().put("branch_id", a.owner.value).put("run_id", a.runs.last().value).toString()
        assertEquals(400L, execute(bound, "context_usage", explicit).getLong("input_tokens"))
        val usageTool = bound.single { it.definition.name == "context_usage" }
        val arguments = usageTool.definition.schema.parse("{}")
        usageTool.prepare(arguments)
        assertEquals("{}", arguments.canonicalJson())
        denied(execute(bound, "context_usage", "{\"run_id\":\"unknown\"}"))
        val shared = seed()
        val granted = tools(a, scope = ContextRegistryScope(a.owner, setOf(shared.owner)))
        assertEquals(1000L, execute(granted, "context_usage", JSONObject().put("branch_id", shared.owner.value).toString()).getLong("input_tokens"))
    }

    @Test fun identicalToolCallsAcrossRunsNeverReplayAnotherRunsResultOrWidenItsScope() {
        val a = seed(); val b = seed()
        val ledger = ToolLedger(InMemoryToolLedgerStore())
        fun dispatch(fixture: Fixture, run: RunId, json: String, call: String): DispatchOutcome {
            val catalog = catalog(tools(fixture, run))
            val runSession = SessionCapabilities(run.value, catalog.definitions.map { it.capability }.toSet())
            return ToolDispatcher(catalog, runSession, ledger).dispatch(TaskAuthorization(run.value, run.value),
                listOf(ToolInvocation(ToolCallId(call), "context_usage", json))).single().outcome
        }
        fun input(fixture: Fixture, run: RunId): Long {
            val result = dispatch(fixture, run, "{}", "same-call") as DispatchOutcome.Confirmed
            assertFalse(result.isError)
            return JSONObject(result.payload).getLong("input_tokens")
        }
        assertEquals(100L, input(a, a.runs.first()))
        assertEquals(400L, input(a, a.runs.last()))
        assertEquals(200L, input(b, b.runs[1]))
        val foreign = dispatch(b, b.runs[1], JSONObject().put("branch_id", a.owner.value).toString(), "foreign") as DispatchOutcome.Confirmed
        assertTrue(foreign.isError); denied(JSONObject(foreign.payload))
        database.delete(a.owner)
        val deleted = dispatch(a, a.runs.first(), "{}", "after-delete") as DispatchOutcome.Confirmed
        assertTrue(deleted.isError); denied(JSONObject(deleted.payload))
        assertEquals(200L, input(b, b.runs[1]))
    }

    @Test fun defaultsStillUseRunGrantsAndRejectForeignOrUnknownHostBindings() {
        val a = seed(); val b = seed()
        val grant = ContextRegistryScope(a.owner, authorizedRuns = setOf(ContextRunOwner(a.owner, a.runs.first())))
        val bound = tools(a, scope = grant)
        assertEquals(100L, execute(bound, "context_usage").getLong("input_tokens"))
        denied(execute(bound, "context_usage", JSONObject().put("branch_id", a.owner.value).toString()))
        denied(execute(bound, "context_usage", JSONObject().put("run_id", a.runs.last().value).toString()))
        denied(execute(tools(a, b.runs.first()), "context_usage"))
        denied(execute(tools(a, RunId("unknown-run")), "context_usage"))
        denied(execute(tools(a, scope = ContextRegistryScope(a.owner, authorizedRuns = emptySet())), "context_usage"))
        assertFalse(registry.forModel(ContextRegistryScope(a.owner)).execute("context_usage", JSONObject()).getBoolean("ok"))
    }

    private fun archiveFailures(): List<JSONObject> {
        val events = RuntimeDiagnostics.export()
        return (0 until events.length()).map { events.getJSONObject(it) }
            .filter { it.optString("stage").startsWith("ARCHIVE_TOOL_") }
    }

    private fun withArchiveDiagnostics(block: () -> Unit) {
        RuntimeDiagnostics.install(java.nio.file.Files.createTempDirectory("archive-trace").toFile())
        val previous = RuntimeDiagnostics.enabled
        RuntimeDiagnostics.clear()
        RuntimeDiagnostics.enabled = true
        try { block() } finally { RuntimeDiagnostics.clear(); RuntimeDiagnostics.enabled = previous }
    }

    @Test fun archiveRejectionsIdentifyTheStepButKeepTheSamePublicReceipt() {
        val a = seed(); val b = seed()
        val bound = tools(a)
        val page = "context_archive_page"
        val history = "read_compacted_history"
        fun ref(id: String) = JSONObject().put("archive_id", id).toString()
        withArchiveDiagnostics {
            assertTrue(execute(bound, page).getBoolean("ok"))
            val rejected = listOf(
                execute(bound, history, """{"mode":"archives","archive_id":"private-ref"}"""),
                execute(bound, page, ref(b.archive)),
                execute(bound, page, ref("private-ref")),
                execute(bound, history, ref("private-ref")),
                execute(bound, page, """{"fragment_offset":1000000}""")
            )
            database.writableDatabase.execSQL("UPDATE context_archives SET revision=? WHERE id=?",
                arrayOf("0".repeat(64), a.archive))
            for (result in rejected + execute(bound, page)) {
                denied(result)
                assertEquals(2, result.length())
            }
            val rows = archiveFailures()
            assertEquals(listOf("ARGUMENTS", "AUTHORIZATION", "NOT_PUBLISHED", "LIVE_RUN",
                "FRAGMENT_CURSOR", "PREFIX_VERIFY"), rows.map { it.getString("archive_step") })
            assertTrue(rows.all { it.getString("code") == "REJECTED" && it.getLong("elapsed_ms") >= 0 })
            val text = rows.joinToString()
            for (secret in listOf(a.archive, b.archive, a.owner.value, "private-ref", "事实0", "frames", "fragment_offset"))
                assertFalse(text.contains(secret))
        }
    }

    @Test fun archiveOomIsObservedWithoutSwallowingItOrWritingAfterClear() {
        val a = seed()
        val adapter = registry.forModel(ContextRegistryScope(a.owner))
        val page = "context_archive_page"
        fun failingArgs(failure: Throwable) = object : JSONObject() {
            override fun keys(): MutableIterator<String> = throw failure
        }
        withArchiveDiagnostics {
            val oom = OutOfMemoryError("private-error")
            try {
                adapter.execute(page, failingArgs(oom))
                fail("the original error must propagate")
            } catch (actual: OutOfMemoryError) { assertSame(oom, actual) }
            denied(adapter.execute(page, failingArgs(IllegalStateException("private-wrapper", oom))))
            val rows = archiveFailures()
            assertEquals(2, rows.size)
            assertTrue(rows.all { it.getString("code") == "OOM" && it.getString("archive_step") == "ARGUMENTS" })
            assertFalse(rows.joinToString().contains("private-"))
            val old = RuntimeDiagnostics.ArchiveTrace()
            RuntimeDiagnostics.clear()
            RuntimeDiagnostics.archiveToolFailure(page, oom, old)
            RuntimeDiagnostics.enabled = false
            denied(adapter.execute(page, JSONObject()))
            assertTrue(archiveFailures().isEmpty())
        }
    }

    @Test fun archiveDefaultsPreserveExplicitHistoricalIdsAndPersistedOwnerChecks() {
        val a = seed(); val b = seed()
        val bound = tools(a)
        assertEquals(a.archive, execute(bound, "context_archive_page").getString("archive_id"))
        val page = execute(bound, "context_archive_page", "{\"offset\":2,\"limit\":2}")
        assertEquals(2, page.getJSONArray("messages").length())
        val granted = tools(a, scope = ContextRegistryScope(a.owner, setOf(b.owner)))
        val explicit = JSONObject().put("archive_id", b.archive).toString()
        assertEquals(b.archive, execute(granted, "context_archive_page", explicit).getString("archive_id"))
        denied(execute(bound, "context_archive_page", explicit))
        denied(execute(tools(a, archive = b.archive), "context_archive_page"))
        denied(execute(tools(a, archive = "unknown-archive"), "context_archive_page"))
        database.writableDatabase.execSQL("UPDATE context_archives SET conversation_id=? WHERE id=?", arrayOf(a.owner.value, b.archive))
        denied(execute(tools(a, archive = b.archive), "context_archive_page"))
        denied(execute(tools(a, archive = b.archive), "context_archive_page", "{\"offset\":100}"))
    }

    @Test fun historyDirectoryIsOwnerOnlyAndOlderReferencesStillResolveByOriginalOffset() {
        val a = seed(); val b = seed()
        val name = "read_compacted_history"
        val bound = tools(a, archive = null)
        val db = database.writableDatabase
        val older = "older-archive"
        val firstTurn = service.archivePage(a.archive, limit = 2).messages
        val revision = app.daiyu.android.domain.context.ContextRevision.digest(firstTurn)
        for (id in listOf(older, "tool-prune-hidden")) {
            db.execSQL("""INSERT INTO context_archives(id,conversation_id,prefix_count,revision,summary,blob_hash,created,active)
                VALUES(?,?,2,?,'ready',?,1,0)""", arrayOf(id, a.owner.value, revision, SummaryReference.PHYSICAL.locator))
        }
        val directory = JSONObject().put("mode", "archives").put("archive_id", "@current").put("limit", 1)
        val first = execute(bound, name, directory.toString())
        assertEquals(a.archive, first.getJSONArray("archives").getJSONObject(0).getString("archive_id"))
        assertEquals(1, first.getInt("next_offset"))
        val second = execute(bound, name, directory.put("offset", 1).toString())
        assertTrue(second.isNull("next_offset"))
        val old = second.getJSONArray("archives").getJSONObject(0)
        assertEquals(older, old.getString("archive_id")); assertFalse(old.getBoolean("active"))
        assertFalse(old.has("summary")); assertFalse(old.has("blob_hash"))
        val query = JSONObject().put("archive_id", "context-checkpoint:$older").put("keyword", "回答0")
            .put("role", "assistant").put("message_id", firstTurn.last().id.value).put("limit", 1)
        val hit = execute(bound, name, query.toString())
        assertFalse(hit.has("messages")); assertEquals(2, hit.getInt("total"))
        val position = hit.getJSONArray("index").getJSONObject(0).getInt("offset")
        assertEquals(1, position)
        val raw = JSONObject().put("archive_id", older).put("offset", position).put("limit", 1)
        assertEquals(firstTurn.last().id.value,
            execute(bound, name, raw.toString()).getJSONArray("messages").getJSONObject(0).getString("id"))
        assertEquals(position, execute(bound, name, JSONObject(query.toString()).put("archive_id", a.archive).toString())
            .getJSONArray("index").getJSONObject(0).getInt("offset"))
        denied(execute(tools(b), name, query.toString()))
        denied(execute(tools(b), name, directory.put("archive_id", older).toString()))
        val scoped = registry.forModel(ContextRegistryScope(a.owner, authorizedRuns = emptySet()))
        denied(scoped.execute(name, directory.put("archive_id", "@current")))
        denied(scoped.execute(name, query))
        db.execSQL("UPDATE context_archives SET revision='stale' WHERE id=?", arrayOf(older))
        denied(execute(bound, name, query.put("offset", 100).toString()))
    }

    @Test fun historyFiltersAreStrictAndNotAvailableOnOtherRoutes() {
        val a = seed()
        val name = "read_compacted_history"
        val model = registry.forModel(ContextRegistryScope(a.owner))
        val args = JSONObject().put("archive_id", a.archive).put("mode", "index")
        denied(model.execute("context_archive_page", args))
        denied(registry.executeLocal(name, args))
        for (bad in listOf("owner" to a.owner.value, "fragment_offset" to 0, "keyword" to " ", "role" to "system",
            "from_ms" to -1L, "to_ms" to 1.5, "from_ms" to "123", "mode" to "unknown")) {
            denied(model.execute(name, JSONObject(args.toString()).put(bad.first, bad.second)))
        }
        denied(model.execute(name, JSONObject(args.toString()).put("from_ms", 2).put("to_ms", 1)))
        denied(model.execute(name, JSONObject(args.toString()).put("mode", "read").put("keyword", "a")))
        val time = 1_730_000_000_000L
        val result = execute(tools(a), name, args.put("from_ms", time).put("to_ms", time).toString())
        assertTrue(result.toString(), result.getBoolean("ok"))
    }

    @Test fun sealedHandoffWithoutRawTailRequiresResumeFrameAndResolvesTheEntirePrefix() {
        val a = seed()
        val run = RunId("sealed-run")
        val bound = tools(a, run, archive = null)
        val user = Message(MessageId("sealed-user"), a.owner, run, "user",
            listOf(MessageBlock.Text("input", "current input")), RunStatus.COMPLETED)
        val last = MessageBlock.Text("final", "last sealed output")
        val replyId = MessageId("sealed-reply")
        val reply = Message(replyId, a.owner, run, "assistant", listOf(last), RunStatus.RUNNING,
            historySegments = listOf(MessageHistorySegment(replyId, "assistant", listOf(last))))
        val archive = "sealed-archive"
        fun summary(resume: Boolean) = user.copy(id = MessageId("summary-$archive"), runId = RunId("summary-$archive"),
            blocks = listOf(MessageBlock.Text("summary", SummaryCheckpoint.frame(SummaryCheckpoint.forReplay("facts", archive), resume))))
        database.send(user, reply)
        val base = RunCheckpoint(reply, listOf(summary(false)), ExecutionPhase.TOOL_EXECUTING,
            owner = "sealed-owner", revision = 1, context = RunContextCheckpoint(compactions = 1,
                summaries = listOf(RequestCheckpoint("summary-request", "attempt", "sealed-owner", RequestOperation.NEXT))))
        runtime.commitCheckpoint(base)
        val args = JSONObject().put("archive_id", archive).put("offset", 9).toString()
        denied(execute(bound, "read_compacted_history", args))
        runtime.commitCheckpoint(base.copy(revision = 2, history = listOf(summary(true))))
        val page = execute(bound, "read_compacted_history", args)
        assertTrue(page.toString(), page.getBoolean("ok"))
        assertEquals(10, page.getInt("total"))
        assertTrue(page.getJSONArray("messages").toString().contains("last sealed output"))
        val first = execute(bound, "read_compacted_history", JSONObject().put("archive_id", archive).put("limit", 1).toString())
        assertTrue(first.getJSONArray("messages").toString().contains("事实0"))
        denied(execute(tools(a), "read_compacted_history", args))
    }

    @Test fun liveSummaryReadsOnlyTheAcceptedPrefixOfItsHostRunBeforePublication() {
        val a = seed(); val b = seed()
        val run = RunId("active-run")
        val bound = tools(a, run, archive = null) // Tool catalog predates the compaction.
        val name = "read_compacted_history"
        val user = Message(MessageId("new-user"), a.owner, run, "user",
            listOf(MessageBlock.Text("input", "current input")), RunStatus.COMPLETED)
        val first = MessageBlock.Text("first", "archived part")
        val last = MessageBlock.Text("last", "retained part")
        val replyId = MessageId("running-reply")
        val reply = Message(replyId, a.owner, run, "assistant", listOf(first, last), RunStatus.RUNNING,
            historySegments = listOf(first, last).map { MessageHistorySegment(replyId, "assistant", listOf(it)) })
        val archive = "live-archive"
        val summary = user.copy(id = MessageId("summary-$archive"), runId = RunId("summary-$archive"),
            blocks = listOf(MessageBlock.Text("summary", SummaryCheckpoint.frame(SummaryCheckpoint.forReplay("facts", archive)))))
        database.send(user, reply)
        val tail = MessageHistory.expand(listOf(reply)).last().copy(status = RunStatus.COMPLETED)
        val checkpoint = RunCheckpoint(reply, listOf(summary, tail), ExecutionPhase.TOOL_EXECUTING,
            owner = "active-owner", revision = 1, context = RunContextCheckpoint(compactions = 1,
                summaries = listOf(RequestCheckpoint("summary-request", "attempt", "active-owner", RequestOperation.NEXT))))
        runtime.commitCheckpoint(checkpoint)
        val args = JSONObject().put("archive_id", archive).put("limit", 1)
        val page = execute(bound, name, args.toString())
        assertTrue(page.toString(), page.getBoolean("ok"))
        assertEquals(10, page.getInt("total"))
        assertEquals(1, page.getInt("next_offset"))
        assertEquals(1, page.getJSONArray("messages").length())
        val end = execute(bound, name, args.put("archive_id", "context-checkpoint:$archive").put("offset", 9).toString())
        assertTrue(end.isNull("next_offset"))
        assertTrue(end.getJSONArray("messages").toString().contains("archived part"))
        assertFalse(end.toString().contains("retained part"))
        val search = JSONObject().put("archive_id", archive).put("keyword", "archived part")
        val hit = execute(bound, name, search.toString()).getJSONArray("index").getJSONObject(0)
        assertEquals(9, hit.getInt("offset"))
        assertEquals(0, execute(bound, name, search.put("keyword", "retained part").toString()).getJSONArray("index").length())
        denied(execute(tools(a), name, search.toString()))
        denied(execute(tools(b, run), name, search.toString()))
        assertNull(service.archiveOwner(archive))
        assertEquals(a.archive, execute(tools(a, run), "context_archive_page").getString("archive_id"))
        denied(execute(tools(a), name, args.toString()))
        denied(execute(tools(b, run), name, args.toString()))
        denied(execute(tools(a, run), "context_archive_page", args.toString()))
        denied(registry.forModel(ContextRegistryScope(a.owner)).execute(name, args))
        denied(registry.forModel(ContextRegistryScope(a.owner, authorizedRuns = emptySet())).forRun(run).execute(name, args))
        denied(execute(bound, name, JSONObject().put("archive_id", "missing").toString()))
        runtime.commitCheckpoint(checkpoint.copy(revision = 2, history = listOf(summary, tail.copy(blocks = listOf(first)))))
        denied(execute(bound, name, args.toString()))
        runtime.commitCheckpoint(checkpoint.copy(revision = 3, phase = ExecutionPhase.TERMINAL,
            message = reply.copy(status = RunStatus.COMPLETED)))
        denied(execute(bound, name, args.toString())) // No publisher on this test runtime; never use a stale checkpoint.
    }

    @Test fun optionalIdsDoNotAcceptNullWrongTypesEmptyIdsOrForgedAuthority() {
        val a = seed()
        val bound = tools(a)
        for ((name, values) in mapOf(
            "context_usage" to listOf("{\"branch_id\":null}", "{\"run_id\":null}", "{\"branch_id\":42}", "{\"branch_id\":\"\"}",
                "{\"run_id\":\"\"}", "{\"scope\":{}}", "{\"conversation_id\":\"other\"}"),
            "context_archive_page" to listOf("{\"archive_id\":null}", "{\"archive_id\":42}", "{\"archive_id\":\"\"}",
                "{\"offset\":-1}", "{\"limit\":0}", "{\"limit\":201}", "{\"owner\":\"other\"}"))) {
            val schema = bound.single { it.definition.name == name }.definition.schema
            for (json in values) assertNotNull(json, runCatching { schema.parse(json) }.exceptionOrNull())
        }
    }
}
