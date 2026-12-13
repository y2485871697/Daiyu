package app.daiyu.android.integration.tools

import app.daiyu.android.delegation.SubAgentDescriptor
import app.daiyu.android.domain.*
import app.daiyu.android.domain.delegation.*
import app.daiyu.android.domain.runtime.RunExecutionOwner
import app.daiyu.android.domain.runtime.RunnerOptions
import app.daiyu.android.domain.tools.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class RunChildTasksTest {
    @get:org.junit.Rule val liveOwners = LiveRunnerOwners()
    private class Journal : ChildTaskStore {
        val enqueues = AtomicInteger()
        val rows = linkedMapOf<String, ChildTaskRecord>()
        var failAdmission = false
        @Synchronized override fun enqueue(parent: RunExecutionOwner, tasks: List<ChildTaskRecord>) {
            enqueues.incrementAndGet(); tasks.forEach { rows[it.owner.childRunId] = it }; check(!failAdmission)
        }
        @Synchronized override fun started(task: ChildTaskRecord) { rows[task.owner.childRunId] = task.copy(status = ChildTaskStatus.RUNNING) }
        @Synchronized override fun finished(task: ChildTaskRecord, status: ChildTaskStatus, text: String, detail: String?) {
            rows[task.owner.childRunId] = task.copy(status = status, text = text, detail = detail)
        }
        private val commands = linkedMapOf<String, Pair<String, ChildTaskRecord>>()
        val commandWrites = AtomicInteger()
        @Synchronized override fun get(owner: ChildRunOwner) = rows[owner.childRunId]?.takeIf { it.owner == owner }
        @Synchronized override fun commandReceipt(command: ChildTaskCommand): ChildTaskCommandReceipt? = commands[command.callId]?.let {
            if (it.first == command.fingerprint()) ChildTaskCommandReceipt.Accepted(it.second)
            else ChildTaskCommandReceipt.Rejected("child_request_conflict")
        }
        @Synchronized override fun enqueueCommand(parent: RunExecutionOwner, command: ChildTaskCommand, successor: ChildTaskRecord): ChildTaskCommandReceipt {
            commandReceipt(command)?.let { return it }
            val source = get(command.source.owner) ?: return ChildTaskCommandReceipt.Rejected("child_source_stale")
            command.validateSource(source)?.let { return ChildTaskCommandReceipt.Rejected(it) }
            rows[source.owner.childRunId] = source.copy(revision = source.revision + 1)
            rows[successor.owner.childRunId] = successor
            commandWrites.incrementAndGet(); commands[command.callId] = command.fingerprint() to successor
            return ChildTaskCommandReceipt.Accepted(successor)
        }
        @Synchronized override fun list(conversationId: String, limit: Int) = rows.values.filter { it.owner.conversationId == conversationId }.take(limit)
    }
    private val message = Message(MessageId("parent"), ConversationId("conversation"), RunId("run"),
        Message.ASSISTANT_ROLE, emptyList(), RunStatus.RUNNING)
    private fun owner() = liveOwners.issue(message)
    private class Held : ModelPort {
        val opened = AtomicInteger()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        override fun open(history: List<Message>): ModelSession = error("empty tools required")
        override fun open(history: List<Message>, definitions: List<app.daiyu.android.domain.ToolDefinition>): ModelSession {
            assertTrue(definitions.isEmpty()); opened.incrementAndGet()
            return object : ModelSession {
                override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                    entered.countDown(); check(release.await(5, TimeUnit.SECONDS)); sink(ModelEvent.TextFinal("text", "retained result"))
                }
                override fun cancel() { cancelled.countDown() }
            }
        }
    }
    private fun call(id: String = "call", profile: String = "review") = ToolInvocation(ToolCallId(id), RunChildTasks.TOOL_NAME,
        """{"tasks":[{"profile_id":"$profile","prompt":"Review this task"}]}""")
    private fun close(supervisor: RetainedChildTasks, model: Held) {
        model.release.countDown(); val done = CountDownLatch(1); supervisor.closeWhenIdle { done.countDown() }
        assertTrue(done.await(5, TimeUnit.SECONDS))
    }

    @Test fun backgroundToolAdvertisesTheAdmittedProfileWithoutGrantingReviewTools() {
        val supervisor = RetainedChildTasks(Journal())
        val owner = owner()
        val grants = SessionCapabilities("session", setOf(RunChildTasks.CAPABILITY))
        val models = mapOf("review" to ChildModelDefinition("pool", 0) { error("no model request") })
        val binding = supervisor.bind(owner, grants, TaskAuthorization("session", owner.runId.value), models)
        val profile = SubAgentDescriptor("review", "执行", "review", null)
        val tasks = RunChildTasks(supervisor, binding, models.keys, initialProfiles = listOf(profile))
        try {
            assertTrue(tasks.tool().definition.description.contains(profile.routingJson().toString()))
            assertEquals("text_only", profile.routingJson().getString("tool_policy"))
        } finally { tasks.close(); supervisor.closeWhenIdle {} }
    }

    @Test fun realDispatcherReturnsDurableAdmissionAndParentCloseDoesNotCancelChild() {
        val journal = Journal(); val model = Held(); val owner = owner()
        val caps = SessionCapabilities("session", setOf(RunChildTasks.CAPABILITY)); val auth = TaskAuthorization("session", "run")
        val supervisor = RetainedChildTasks(journal)
        val binding = supervisor.bind(owner, caps, auth, mapOf("review" to ChildModelDefinition("pool", 1) { model }))
        val adapter = RunChildTasks(supervisor, binding, setOf("review")); val ledger = InMemoryToolLedgerStore()
        val dispatcher = ToolDispatcher(ToolRegistry().register(adapter.tool()).snapshot(), caps, ToolLedger(ledger))
        try {
            val result = dispatcher.dispatchOwned(auth, listOf(call()), owner).single().outcome as DispatchOutcome.Confirmed
            val payload = JSONObject(result.payload)
            assertTrue(payload.getBoolean("accepted")); assertFalse(payload.getBoolean("completed"))
            assertEquals(1, payload.getJSONArray("tasks").length()); assertEquals(1, journal.enqueues.get())
            assertTrue(model.entered.await(3, TimeUnit.SECONDS)); adapter.close()
            assertEquals(1L, model.cancelled.count)
            val replay = dispatcher.dispatchOwned(auth, listOf(call()), owner).single().outcome as DispatchOutcome.Confirmed
            assertTrue(replay.replayed); assertEquals(result.payload, replay.payload)
            assertTrue(dispatcher.dispatchOwned(auth, listOf(call("new")), owner).single().outcome is DispatchOutcome.NotExecuted)
            assertEquals(1, model.opened.get()); assertEquals(1, journal.enqueues.get())
            model.release.countDown()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (supervisor.snapshots(binding).any { !it.settled } && System.nanoTime() < deadline) Thread.sleep(5)
            assertTrue(supervisor.snapshots(binding).all { it.settled })
        } finally { close(supervisor, model) }
        assertEquals(ChildTaskStatus.COMPLETED, journal.list("conversation").single().status)
        assertEquals("retained result", journal.list("conversation").single().text)
    }

    @Test fun ordinaryBatchDelegationReturnsAdmissionAndRunsOtherToolsBeforeChildFinishes() {
        val journal = Journal(); val child = Held(); val supervisor = RetainedChildTasks(journal)
        val models = mapOf("review" to ChildModelDefinition("pool", 1) { child })
        val legacy = RunChildModels(ChildModelBatch(mapOf("review" to ChildModelDefinition("legacy", 1) {
            error("ordinary delegation must not use the synchronous batch")
        })), setOf("review"))
        val fastCalls = AtomicInteger()
        val fast = object : RegisteredTool {
            override val definition = app.daiyu.android.domain.tools.ToolDefinition("fast_read", 1, "Read fixture",
                "fixture.read", ToolEffect.READ_ONLY, ToolSchema(emptyList()))
            override fun prepare(arguments: ToolArguments) = PreparedTool {
                fastCalls.incrementAndGet(); ExecutionReceipt.Confirmed("fast result")
            }
        }
        val caps = SessionCapabilities("session", setOf(RunChildModels.CAPABILITY, RunChildTasks.CAPABILITY, "fixture.read"))
        val catalog = RunCatalogTools(ToolRegistry().register(fast), caps, ToolLedger(InMemoryToolLedgerStore()),
            message.conversationId, message.runId, children = legacy,
            backgroundFactory = { owner, grants, auth ->
                RunChildTasks(supervisor, supervisor.bind(owner, grants, auth, models), models.keys)
            }) { grants, auth -> app.daiyu.android.skills.SkillRunSession.create(auth, grants.enabled, emptyList()) }
        var rounds = 0
        val parentPort = app.daiyu.android.CatalogFixturePort { object : ModelSession {
            override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                if (rounds++ == 0) {
                    sink(ModelEvent.ToolReady(call().copy(name = RunChildModels.TOOL_NAME)))
                    sink(ModelEvent.ToolReady(ToolInvocation(ToolCallId("fast"), "fast_read", "{}")))
                } else {
                    assertEquals(2, outputs.size)
                    val receipt = JSONObject(outputs.first().output)
                    assertTrue(receipt.getBoolean("accepted")); assertFalse(receipt.getBoolean("completed"))
                    assertFalse(receipt.has("results")); assertFalse(outputs.first().output.contains("retained result"))
                    assertTrue(child.entered.await(3, TimeUnit.SECONDS))
                    assertEquals(1L, child.release.count); assertEquals(1, fastCalls.get())
                    sink(ModelEvent.TextFinal("parent", "continued while child is working"))
                }
            }
            override fun cancel() {}
        } }
        try {
            val result = ChatRunner(parentPort, object : ConversationStore { override fun save(message: Message) {} },
                catalog, RunnerOptions(receiptBatchExecutor = catalog)) {}.run(message, emptyList())
            assertEquals(RunStatus.COMPLETED, result.status); assertEquals(2, rounds)
            catalog.close()
            assertEquals(1L, child.cancelled.count)
            assertEquals(1, journal.enqueues.get()); assertEquals(1, child.opened.get())
            child.release.countDown()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (journal.list("conversation").single().status == ChildTaskStatus.RUNNING &&
                System.nanoTime() < deadline) Thread.sleep(5)
            assertEquals(ChildTaskStatus.COMPLETED, journal.list("conversation").single().status)
            assertEquals("retained result", journal.list("conversation").single().text)
        } finally { catalog.close(); close(supervisor, child) }
    }

    @Test fun wholeBatchValidationAndExplicitCapabilityPrecedeJournalAndNetwork() {
        val journal = Journal(); val model = Held(); val owner = owner()
        val caps = SessionCapabilities("session", setOf(RunChildTasks.CAPABILITY)); val auth = TaskAuthorization("session", "run")
        val supervisor = RetainedChildTasks(journal)
        val binding = supervisor.bind(owner, caps, auth, mapOf("review" to ChildModelDefinition("pool", 1) { model }))
        val registry = ToolRegistry().register(RunChildTasks(supervisor, binding, setOf("review")).tool()).snapshot()
        val ledger = InMemoryToolLedgerStore()
        try {
            val dispatcher = ToolDispatcher(registry, caps, ToolLedger(ledger))
            assertTrue(dispatcher.dispatchOwned(auth, listOf(call(), call("bad", "unknown")), owner).all { it.outcome is DispatchOutcome.NotExecuted })
            val disabled = ToolDispatcher(registry, SessionCapabilities("session", emptySet()), ToolLedger(ledger))
            assertTrue(disabled.dispatchOwned(auth, listOf(call()), owner).single().outcome is DispatchOutcome.NotExecuted)
            assertEquals(0, journal.enqueues.get()); assertEquals(0, model.opened.get()); assertTrue(ledger.transaction { it.toList() }.isEmpty())
        } finally { close(supervisor, model) }
    }

    @Test fun toolIntentRejectsReviewBeforeAnyChildAdmissionButDisabledToolsAreAccepted() {
        val journal = Journal(); val model = Held(); val owner = owner()
        val caps = SessionCapabilities("session", setOf(RunChildTasks.CAPABILITY)); val auth = TaskAuthorization("session", "run")
        val supervisor = RetainedChildTasks(journal)
        val binding = supervisor.bind(owner, caps, auth, mapOf("review" to ChildModelDefinition("pool", 1) { model }))
        val registry = ToolRegistry().register(RunChildTasks(supervisor, binding, setOf("review")).tool()).snapshot()
        try {
            val dispatcher = ToolDispatcher(registry, caps, ToolLedger(InMemoryToolLedgerStore()))
            for ((index, options) in listOf("\"tool_names\":[\"terminal_workspace_read\"]",
                "\"browser_access\":\"read_only\"", "\"browser_access\":\"full\"").withIndex()) {
                val invocation = call("wrong-role-$index").copy(arguments =
                    """{"tasks":[{"profile_id":"review","prompt":"Review"},{"profile_id":"review","prompt":"Read",$options}]}""")
                val result = dispatcher.dispatchOwned(auth, listOf(invocation), owner).single().outcome
                assertEquals("child_tools_require_implementation", (result as DispatchOutcome.NotExecuted).code)
            }
            assertEquals(0, journal.enqueues.get()); assertEquals(0, model.opened.get())
            val textOnly = call("text-only").copy(arguments =
                """{"tasks":[{"profile_id":"review","prompt":"Review","tool_names":[],"browser_access":"disabled"}]}""")
            assertTrue(dispatcher.dispatchOwned(auth, listOf(textOnly), owner).single().outcome is DispatchOutcome.Confirmed)
            assertEquals(1, journal.enqueues.get())
        } finally { close(supervisor, model) }
    }

    @Test fun unknownAdmissionNeverCreatesModelOrReplaysLedgerEntry() {
        val journal = Journal().apply { failAdmission = true }; val model = Held(); val owner = owner()
        val caps = SessionCapabilities("session", setOf(RunChildTasks.CAPABILITY)); val auth = TaskAuthorization("session", "run")
        val supervisor = RetainedChildTasks(journal)
        val binding = supervisor.bind(owner, caps, auth, mapOf("review" to ChildModelDefinition("pool", 1) { model }))
        val dispatcher = ToolDispatcher(ToolRegistry().register(RunChildTasks(supervisor, binding, setOf("review")).tool()).snapshot(), caps, ToolLedger(InMemoryToolLedgerStore()))
        try {
            repeat(2) { assertTrue(dispatcher.dispatchOwned(auth, listOf(call()), owner).single().outcome is DispatchOutcome.Unknown) }
            assertEquals(1, journal.enqueues.get()); assertEquals(0, model.opened.get())
        } finally { close(supervisor, model) }
    }

    @Test fun pauseAndResumeForwardExactOwnerWithoutReopeningOrReadmittingAfterParentClose() {
        val journal = Journal(); val model = Held(); val owner = owner()
        val caps = SessionCapabilities("session", setOf(RunChildTasks.CAPABILITY)); val auth = TaskAuthorization("session", "run")
        val supervisor = RetainedChildTasks(journal)
        val binding = supervisor.bind(owner, caps, auth, mapOf("review" to ChildModelDefinition("pool", 1) { model }))
        val adapter = RunChildTasks(supervisor, binding, setOf("review"))
        val dispatcher = ToolDispatcher(ToolRegistry().register(adapter.tool()).snapshot(), caps, ToolLedger(InMemoryToolLedgerStore()))
        try {
            assertTrue(dispatcher.dispatchOwned(auth, listOf(call()), owner).single().outcome is DispatchOutcome.Confirmed)
            assertTrue(model.entered.await(3, TimeUnit.SECONDS))
            adapter.close()
            val child = adapter.snapshots().single().record.owner
            val impostors = listOf(child.copy(conversationId = "other"), child.copy(parentRunId = "other"),
                child.copy(taskGroupId = "other"), child.copy(generation = child.generation + 1),
                child.copy(childRunId = "other"), child.copy(assistantMessageId = "other"))
            impostors.forEach {
                assertEquals(ChildTaskControlReceipt.STALE, adapter.pause(it))
                assertEquals(ChildTaskControlReceipt.STALE, adapter.resume(it))
            }
            assertEquals(ChildTaskControlReceipt.PENDING, adapter.pause(child))
            assertEquals(ChildTaskPauseState.PENDING, adapter.snapshots().single().pauseState)
            // An in-flight read is not PAUSED. Resume retracts intent on the same session.
            assertEquals(ChildTaskControlReceipt.RESUMED, adapter.resume(child))
            assertEquals(ChildTaskPauseState.ACTIVE, adapter.snapshots().single().pauseState)
            assertEquals(1, model.opened.get()); assertEquals(1, journal.enqueues.get())
            assertEquals(1L, model.cancelled.count)
            assertEquals(ChildTaskStop.REQUESTED, adapter.stop(child))
            assertEquals(ChildTaskControlReceipt.STALE, adapter.pause(child))
            assertEquals(ChildTaskControlReceipt.STALE, adapter.resume(child))
            assertEquals(ChildTaskPauseState.ACTIVE, adapter.snapshots().single().pauseState)
        } finally { close(supervisor, model) }
    }

    @Test fun hostCommandRefreshesNewProfilesAndKeepsDurableReplayWhenConfigurationFails() {
        val journal = Journal(); val model = Held().apply { release.countDown() }; val oldModel = Held(); val owner = owner()
        val caps = SessionCapabilities("session", setOf(RunChildTasks.CAPABILITY)); val auth = TaskAuthorization("session", "run")
        val supervisor = RetainedChildTasks(journal)
        val original = ChildModelDefinition("pool", 1) { oldModel }
        val models = mapOf("review" to original, "added" to ChildModelDefinition("added-pool", 1) { model })
        var unavailable = false; var refreshes = 0
        val binding = supervisor.bind(owner, caps, auth, mapOf("review" to original))
        val adapter = RunChildTasks(supervisor, binding, setOf("review"), currentModels = {
            refreshes++; check(!unavailable); models
        })
        val source = ChildTaskRecord(ChildRunOwner("conversation", "run", "source-group", 1, "source", "source-message"),
            owner.assistantMessageId.value, owner.ownerId, 0, "review", "original")
        journal.enqueue(owner, listOf(source)); journal.started(source); journal.finished(source, ChildTaskStatus.COMPLETED, "original result")
        val completed = checkNotNull(journal.get(source.owner))
        val command = ChildTaskCommand("host-command", completed, ChildTaskCommandKind.APPEND, "added", "extra")
        val invocation = ToolInvocation(ToolCallId("host-call"), "direct_child_task", "{}")
        try {
            val accepted = adapter.command(invocation, command) as ChildTaskCommandReceipt.Accepted
            assertEquals("added", accepted.task.profileId); assertEquals(1, journal.commandWrites.get())
            assertEquals(completed.copy(revision = 1), journal.get(source.owner))
            unavailable = true
            val beforeReplay = refreshes
            assertEquals(accepted, adapter.command(invocation, command))
            assertEquals(beforeReplay, refreshes); assertEquals(1, journal.commandWrites.get())
            val next = command.copy(callId = "new-command", source = checkNotNull(journal.get(source.owner)))
            assertEquals(ChildTaskCommandReceipt.Rejected("child_model_configuration_unavailable"), adapter.command(invocation, next))
            assertEquals(1, journal.commandWrites.get()); assertTrue(model.entered.await(3, TimeUnit.SECONDS))
        } finally { close(supervisor, model) }
        assertEquals(1, model.opened.get()); assertEquals(0, oldModel.opened.get())
    }

    @Test fun schemaDoesNotExposeToolsWritesOrRecursiveDelegation() {
        val model = Held(); val owner = owner(); val caps = SessionCapabilities("session", setOf(RunChildTasks.CAPABILITY))
        val auth = TaskAuthorization("session", "run"); val supervisor = RetainedChildTasks(Journal())
        val binding = supervisor.bind(owner, caps, auth, mapOf("review" to ChildModelDefinition("pool", 1) { model }))
        try {
            val tool = RunChildTasks(supervisor, binding, setOf("review")).tool()
            assertEquals(ToolEffect.READ_ONLY, tool.definition.effect)
            assertEquals("delegation.text.background_review", tool.definition.capability)
            assertThrows(IllegalArgumentException::class.java) { tool.definition.schema.parse("""{"tasks":[{"profile_id":"review","prompt":"Review"}],"tools":["write_file"]}""") }
        } finally { close(supervisor, model) }
    }
}
