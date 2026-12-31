package app.daiyu.android.domain.delegation

import app.daiyu.android.domain.*
import app.daiyu.android.domain.runtime.RunExecutionOwner
import app.daiyu.android.domain.tools.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class ChildModelBatchTest {
    private val parent = Message(MessageId("parent"), ConversationId("conversation"), RunId("parent-run"),
        Message.ASSISTANT_ROLE, emptyList(), RunStatus.RUNNING)
    private val owner = RunExecutionOwner.issue(parent)
    private val capabilities = SessionCapabilities("session", setOf("delegation.text.review", "device.write"))
    private val authorization = TaskAuthorization("session", parent.runId.value)
    private fun context(auth: TaskAuthorization = authorization) = ToolExecutionContext(owner,
        ToolInvocation(ToolCallId("call"), "run_child_models", "{}"), auth) { false }
    private fun bind(batch: ChildModelBatch) = batch.apply { bind(owner, capabilities, authorization) }
    private fun port(body: (List<Message>, (ModelEvent) -> Unit) -> Unit): ModelPort = object : ModelPort {
        override fun open(history: List<Message>): ModelSession = error("legacy default tools")
        override fun open(history: List<Message>, definitions: List<app.daiyu.android.domain.ToolDefinition>): ModelSession {
            assertTrue(definitions.isEmpty()); assertTrue(history.all { it.runId != parent.runId })
            return object : ModelSession {
                override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) { body(history, sink) }
                override fun cancel() {}
            }
        }
    }

    @Test fun childRetryUsesOriginalSessionAndPreparesAcceptedPrefixOnlyWhenEnabled() {
        for (enabled in listOf(false, true)) {
            val opens = AtomicInteger(); val resumed = AtomicInteger(); val records = Records()
            val transport = ModelPort {
                opens.incrementAndGet()
                object : RequestRetryModelSession {
                    var prefix: String? = null
                    override val canResume = true
                    override fun prepareContinuation(continuation: RequestContinuation) { prefix = continuation.textPrefix }
                    override fun disconnectTransport() {}
                    override fun cancel() {}
                    override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                        sink(ModelEvent.TextDelta("part", "first "))
                        throw ModelRequestException(ModelFailure.NETWORK)
                    }
                    override fun resume(sink: (ModelEvent) -> Unit) {
                        check(prefix == "first ")
                        resumed.incrementAndGet()
                        sink(ModelEvent.TextFinal("end", "second"))
                    }
                }
            }
            val policy = app.daiyu.android.domain.runtime.ReconnectPolicy(maxAttempts = if (enabled) 1 else 0)
            val batch = bind(ChildModelBatch(mapOf("one" to ChildModelDefinition("pool", 1) {
                ChildRecoveryPort(transport, policy)
            }), store = records))
            try {
                batch.execute(context(), listOf(ChildModelTask("one", "task")))
                assertEquals(1, opens.get()); assertEquals(if (enabled) 1 else 0, resumed.get())
                val row = records.rows.values.single()
                assertEquals(if (enabled) ChildTaskStatus.COMPLETED else ChildTaskStatus.UNKNOWN, row.status)
                if (enabled) assertEquals("first second", row.text.replace("\n", ""))
            } finally { batch.close() }
        }
    }

    @Test fun oversizedAnswerRetainsFailureInsteadOfNetworkUncertainty() {
        val records = Records()
        val batch = bind(ChildModelBatch(mapOf("one" to ChildModelDefinition("pool", 1) {
            port { _, sink -> sink(ModelEvent.TextFinal("long", "大".repeat(22000))) }
        }), store = records))
        try {
            batch.execute(context(), listOf(ChildModelTask("one", "task")))
            assertEquals(ChildTaskStatus.FAILED, records.rows.values.single().status)
            assertEquals(CHILD_OUTPUT_LIMIT, records.rows.values.single().detail)
        } finally { batch.close() }
    }

    @Test fun ordinaryChildDoesNotCompactBeforeItsFirstCloudReceipt() {
        val compacted = AtomicInteger(); val requests = AtomicInteger()
        val child = port { history, sink ->
            assertEquals(0, compacted.get()); assertEquals("task", (history.single().blocks.single() as MessageBlock.Text).text)
            requests.incrementAndGet(); sink(ModelEvent.TextFinal("answer", "done"))
        }
        val runtime = object : app.daiyu.android.domain.runtime.RunContextRuntime {
            override val windowTokens = 272000L
            override val pressureThresholdTokens = 100L
            override fun localTokens(history: List<Message>, tools: List<app.daiyu.android.domain.ToolDefinition>) = if (compacted.get() == 0) 200L else 50L
            override fun compact(history: List<Message>, billedTokens: Long?, localTokens: Long,
                request: app.daiyu.android.domain.runtime.RequestCheckpoint, observe: (ModelEvent.Usage) -> Unit,
                admit: () -> Unit, cancelled: () -> Boolean): List<Message> {
                assertEquals(0, requests.get()); admit(); compacted.incrementAndGet()
                return listOf(history.first().copy(blocks = listOf(MessageBlock.Text("summary", "child summary"))))
            }
        }
        val records = Records()
        val childDefinition = ChildModelDefinition("pool", 0) { child }.withContext { runtime }
        val batch = bind(ChildModelBatch(mapOf("one" to childDefinition), store = records))
        try {
            val receipt = batch.execute(context(), listOf(ChildModelTask("one", "task"))) as ExecutionReceipt.Confirmed
            assertFalse(receipt.isError); assertEquals(0, compacted.get()); assertEquals(1, requests.get())
            assertEquals(ChildTaskStatus.COMPLETED, records.rows.values.single().status)
        } finally { batch.close() }
    }

    @Test fun ordinaryChildReportsConfirmedOverflowWithoutCompactingOrRetrying() {
        val summaries = AtomicInteger(); val requests = AtomicInteger()
        val child = port { _, _ ->
            requests.incrementAndGet()
            throw ModelRequestException(ModelFailure.CONTEXT_LIMIT)
        }
        val runtime = object : app.daiyu.android.domain.runtime.RunContextRuntime {
            override val windowTokens = 272000L
            override val pressureThresholdTokens = 100L
            override fun localTokens(history: List<Message>, tools: List<app.daiyu.android.domain.ToolDefinition>) = 100L
            override fun compact(history: List<Message>, billedTokens: Long?, localTokens: Long,
                request: app.daiyu.android.domain.runtime.RequestCheckpoint, observe: (ModelEvent.Usage) -> Unit,
                admit: () -> Unit, cancelled: () -> Boolean): List<Message> {
                admit(); summaries.incrementAndGet(); return history.take(1)
            }
        }
        val records = Records()
        val batch = bind(ChildModelBatch(mapOf("one" to ChildModelDefinition("pool", 0) { child }.withContext { runtime }), store = records))
        try {
            val receipt = batch.execute(context(), listOf(ChildModelTask("one", "task"))) as ExecutionReceipt.Confirmed
            assertTrue(receipt.isError); assertEquals(0, summaries.get()); assertEquals(1, requests.get())
            assertEquals(ChildTaskStatus.FAILED, records.rows.values.single().status)
            assertTrue(records.rows.values.single().detail.orEmpty().contains(ModelFailure.CONTEXT_LIMIT.userMessage))
        } finally { batch.close() }
    }

    @Test fun deletedModelRejectsNewSynchronousBatchBeforeAnyModelCreation() {
        val created = AtomicInteger()
        val definition = ChildModelDefinition("pool", 1, null, latest = null, selection = "saved-model",
            admissionAllowed = { false }) { created.incrementAndGet(); error("must not create") }
        val batch = bind(ChildModelBatch(mapOf("one" to definition)))
        try {
            assertEquals(ExecutionReceipt.NotExecuted("child_model_deleted"), batch.execute(context(), listOf(ChildModelTask("one", "task"))))
            assertEquals(0, created.get())
            assertTrue(batch.liveProfiles().isEmpty())
        } finally { batch.close() }
    }

    @Test fun liveProfilesReleaseEachCardIndependentlyRatherThanWaitingForWholeBatch() {
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val quick = port { _, sink -> sink(ModelEvent.TextFinal("quick", "done")) }
        val held = port { _, sink -> entered.countDown(); check(release.await(5, TimeUnit.SECONDS)); sink(ModelEvent.TextFinal("held", "done")) }
        val batch = bind(ChildModelBatch(mapOf("one" to ChildModelDefinition("quick", 1) { quick },
            "two" to ChildModelDefinition("held", 1) { held })))
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            val receipt = executor.submit<ExecutionReceipt> { batch.execute(context(), listOf(ChildModelTask("one", "quick"), ChildModelTask("two", "held"))) }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (batch.liveProfiles() != setOf("two") && System.nanoTime() < deadline) Thread.sleep(5)
            assertEquals(setOf("two"), batch.liveProfiles())
            release.countDown()
            assertTrue(receipt.get(5, TimeUnit.SECONDS) is ExecutionReceipt.Confirmed)
            while (batch.liveProfiles().isNotEmpty() && System.nanoTime() < deadline) Thread.sleep(5)
            assertTrue(batch.liveProfiles().isEmpty())
        } finally { release.countDown(); batch.close(); executor.shutdownNow() }
    }

    @Test fun explicitlySharedPoolSerializesAndZeroAddsNoLimit() {
        for (limit in listOf(1, 2, 0)) {
            val active = AtomicInteger(); val peak = AtomicInteger(); val ids = java.util.Collections.synchronizedSet(mutableSetOf<RunId>())
            val child = port { history, sink ->
                assertTrue(ids.add(history.single().runId))
                val n = active.incrementAndGet(); peak.updateAndGet { maxOf(it, n) }
                try { Thread.sleep(80); sink(ModelEvent.TextFinal("text", history.single().blocks.filterIsInstance<MessageBlock.Text>().single().text)) }
                finally { active.decrementAndGet() }
            }
            val first = ChildModelDefinition("shared", limit) { child }
            val batch = bind(ChildModelBatch(mapOf("one" to first, "two" to first)))
            try {
                val receipt = batch.execute(context(), listOf(ChildModelTask("one", "first"), ChildModelTask("two", "second"))) as ExecutionReceipt.Confirmed
                assertTrue(receipt.payload.indexOf("first") < receipt.payload.indexOf("second"))
                assertEquals(if (limit == 1) 1 else 2, peak.get()); assertEquals(2, ids.size)
            } finally { batch.close() }
        }
    }

    @Test fun independentProfilePoolsCanOverlapAtLimitOne() {
        val both = CountDownLatch(2)
        val child = port { _, sink -> both.countDown(); check(both.await(3, TimeUnit.SECONDS)); sink(ModelEvent.TextFinal("t", "answer")) }
        val batch = bind(ChildModelBatch(mapOf("one" to ChildModelDefinition("a", 1) { child },
            "two" to ChildModelDefinition("b", 1) { child })))
        try { assertTrue(batch.execute(context(), listOf(ChildModelTask("one", "1"), ChildModelTask("two", "2"))) is ExecutionReceipt.Confirmed) }
        finally { batch.close() }
    }

    @Test fun wholeInputValidationAndForeignAuthorizationDoNotCreateModels() {
        val created = AtomicInteger()
        val batch = bind(ChildModelBatch(mapOf("one" to ChildModelDefinition("pool", 1) { created.incrementAndGet(); error("not called") })))
        try {
            assertTrue(batch.execute(context(), listOf(ChildModelTask("one", "ok"), ChildModelTask("unknown", "bad"))) is ExecutionReceipt.NotExecuted)
            assertTrue(batch.execute(context(), emptyList()) is ExecutionReceipt.NotExecuted)
            assertTrue(batch.execute(context(), listOf(ChildModelTask("one", " "))) is ExecutionReceipt.NotExecuted)
            assertThrows(IllegalArgumentException::class.java) { batch.execute(context(TaskAuthorization("session", parent.runId.value)), listOf(ChildModelTask("one", "ok"))) }
            assertEquals(0, created.get())
        } finally { batch.close() }
    }

    @Test fun oversizedStreamAndUnexpectedToolsCannotReturnSuccessOrReopen() {
        for (event in listOf<ModelEvent>(ModelEvent.TextDelta("t", "x".repeat(65537)),
            ModelEvent.ToolReady(ToolInvocation(ToolCallId("evil"), "write_file", "{}")))) {
            val opened = AtomicInteger()
            val batch = bind(ChildModelBatch(mapOf("one" to ChildModelDefinition("pool", 1) {
                opened.incrementAndGet(); port { _, sink -> sink(event) }
            })))
            try {
                assertTrue(batch.execute(context(), listOf(ChildModelTask("one", "task"))) is ExecutionReceipt.Unknown)
                assertTrue(batch.execute(context(), listOf(ChildModelTask("one", "again"))) is ExecutionReceipt.NotExecuted)
                assertEquals(1, opened.get())
            } finally { batch.close() }
        }
    }

    @Test fun softWarningAllowsCompletionBeyondThresholdWithoutReopening() {
        val entered = CountDownLatch(1); val release = CountDownLatch(1); val cancelled = CountDownLatch(1); val idle = CountDownLatch(1)
        val warnings = AtomicInteger(); val opens = AtomicInteger(); val warned = CountDownLatch(1)
        val child = object : ModelPort {
            override fun open(history: List<Message>) = object : ModelSession {
                init { opens.incrementAndGet() }
                override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                    entered.countDown(); check(release.await(3, TimeUnit.SECONDS)); sink(ModelEvent.TextFinal("t", "late"))
                }
                override fun cancel() { cancelled.countDown() }
            }
        }
        val batch = bind(ChildModelBatch(mapOf("one" to ChildModelDefinition("pool", 1) { child }), warningMillis = 100,
            diagnostics = ChildTaskDiagnostics { event ->
                if (event.phase == ChildTaskDiagnosticPhase.EXECUTION_SOFT_WARNING) { warnings.incrementAndGet(); warned.countDown() }
            }))
        val result = AtomicReference<ExecutionReceipt>(); val failure = AtomicReference<Throwable>()
        val thread = Thread { try { result.set(batch.execute(context(), listOf(ChildModelTask("one", "task")))) } catch (e: Throwable) { failure.set(e) } }
        try {
            thread.start(); assertTrue(entered.await(3, TimeUnit.SECONDS)); assertTrue(warned.await(2, TimeUnit.SECONDS)); thread.join(250)
            assertTrue(thread.isAlive); assertNull(failure.get()); assertEquals(1L, cancelled.count)
            release.countDown(); thread.join(2000); assertFalse(thread.isAlive)
            assertTrue(result.get() is ExecutionReceipt.Confirmed)
            assertEquals(1, warnings.get()); assertEquals(1, opens.get())
            batch.closeWhenIdle { idle.countDown() }; assertTrue(idle.await(3, TimeUnit.SECONDS))
        } finally { release.countDown(); batch.close(); thread.join(3000) }
    }

    @Test fun transportCannotSwallowPolicyViolationAndReturnConfirmed() {
        for (bad in listOf<ModelEvent>(ModelEvent.TextDelta("t", "x".repeat(65537)),
            ModelEvent.ToolReady(ToolInvocation(ToolCallId("evil"), "write_file", "{}")))) {
            val events = java.util.concurrent.CopyOnWriteArrayList<ChildTaskDiagnosticEvent>()
            val opens = AtomicInteger()
            val batch = bind(ChildModelBatch(mapOf("one" to ChildModelDefinition("pool", 1) {
                opens.incrementAndGet()
                port { _, sink ->
                    sink(ModelEvent.TextFinal("good", "initial valid text"))
                    try { sink(bad) } catch (_: Exception) {}
                    try { sink(ModelEvent.TextFinal("late", "must not become success")) } catch (_: Exception) {}
                }
            }), diagnostics = ChildTaskDiagnostics { events.add(it) }))
            try {
                assertTrue(batch.execute(context(), listOf(ChildModelTask("one", "task"))) is ExecutionReceipt.Unknown)
                assertEquals(1, opens.get())
                assertEquals(1, events.count { it.phase == ChildTaskDiagnosticPhase.REQUEST_FAILED })
                assertFalse(events.any { it.phase == ChildTaskDiagnosticPhase.REQUEST_COMPLETED })
            } finally { batch.close() }
        }
    }

    @Test fun localFactoryFailureIsNotExecuted() {
        val batch = bind(ChildModelBatch(mapOf("one" to ChildModelDefinition("pool", 1) { error("local configuration failure") })))
        try { assertTrue(batch.execute(context(), listOf(ChildModelTask("one", "task"))) is ExecutionReceipt.NotExecuted) }
        finally { batch.close() }
    }

    @Test fun closeDuringLocalFactoryCannotOpenAfterNotExecuted() {
        val entered = CountDownLatch(1); val release = CountDownLatch(1); val idle = CountDownLatch(1); val opened = AtomicInteger()
        val batch = bind(ChildModelBatch(mapOf("one" to ChildModelDefinition("pool", 1) {
            entered.countDown(); check(release.await(3, TimeUnit.SECONDS))
            ModelPort { opened.incrementAndGet(); error("must not open") }
        })))
        val result = AtomicReference<ExecutionReceipt>(); val failure = AtomicReference<Throwable>()
        val thread = Thread { try { result.set(batch.execute(context(), listOf(ChildModelTask("one", "task")))) } catch (e: Throwable) { failure.set(e) } }
        try {
            thread.start(); assertTrue(entered.await(3, TimeUnit.SECONDS)); batch.closeWhenIdle { idle.countDown() }
            thread.join(2000); assertFalse(thread.isAlive); assertNull(failure.get())
            assertTrue(result.get() is ExecutionReceipt.NotExecuted); assertEquals(1L, idle.count)
            release.countDown(); assertTrue(idle.await(3, TimeUnit.SECONDS)); assertEquals(0, opened.get())
        } finally { release.countDown(); batch.close(); thread.join(3000) }
    }

    @Test fun closedBatchAcknowledgesWithoutStartingAnyModel() {
        val batch = bind(ChildModelBatch(mapOf("one" to ChildModelDefinition("pool", 1) { error("not called") })))
        val count = AtomicInteger(); batch.close(); batch.closeWhenIdle { count.incrementAndGet() }
        assertEquals(1, count.get()); assertTrue(batch.execute(context(), listOf(ChildModelTask("one", "task"))) is ExecutionReceipt.NotExecuted)
    }
    private class Records(private val failAt: String? = null) : ChildTaskStore {
        val rows = linkedMapOf<String, ChildTaskRecord>()
        val completed = CountDownLatch(1)
        @Synchronized override fun enqueue(parent: RunExecutionOwner, tasks: List<ChildTaskRecord>) {
            check(failAt != "enqueue")
            tasks.forEach { rows[it.owner.childRunId] = it }
        }
        @Synchronized override fun started(task: ChildTaskRecord) {
            check(failAt != "start"); rows[task.owner.childRunId] = task.copy(status = ChildTaskStatus.RUNNING)
        }
        @Synchronized override fun finished(task: ChildTaskRecord, status: ChildTaskStatus, text: String, detail: String?) {
            check(failAt != "finish"); rows[task.owner.childRunId] = task.copy(status = status, text = text, detail = detail)
            if (status == ChildTaskStatus.COMPLETED) completed.countDown()
        }
        @Synchronized override fun list(conversationId: String, limit: Int) =
            rows.values.filter { it.owner.conversationId == conversationId }.take(limit)
    }

    @Test fun journalCommitsQueueAndSendBoundaryBeforeModelAndPreservesCompletedResult() {
        val records = Records(); val opens = AtomicInteger()
        val child = port { history, sink ->
            opens.incrementAndGet()
            val row = records.list(parent.conversationId.value).single()
            assertEquals(ChildTaskStatus.RUNNING, row.status)
            assertEquals(owner.ownerId, row.parentOwnerId)
            assertEquals(parent.id.value, row.parentMessageId)
            assertEquals(history.single().runId.value, row.owner.childRunId)
            sink(ModelEvent.TextFinal("text", "durable result"))
        }
        val batch = bind(ChildModelBatch(mapOf("one" to ChildModelDefinition("pool", 1) { child }), store = records))
        try {
            assertTrue(batch.execute(context(), listOf(ChildModelTask("one", "task"))) is ExecutionReceipt.Confirmed)
            val row = records.list(parent.conversationId.value).single()
            assertEquals(ChildTaskStatus.COMPLETED, row.status); assertEquals("durable result", row.text)
            assertEquals(1, opens.get()); assertEquals("task", row.prompt)
        } finally { batch.close() }
    }

    @Test fun journalAdmissionAndStartFailuresNeverOpenModel() {
        for (stage in listOf("enqueue", "start")) {
            val records = Records(stage); val opens = AtomicInteger()
            val batch = bind(ChildModelBatch(mapOf("one" to ChildModelDefinition("pool", 1) {
                ModelPort { opens.incrementAndGet(); error("must not open") }
            }), store = records))
            try {
                assertTrue(batch.execute(context(), listOf(ChildModelTask("one", "task"))) is ExecutionReceipt.NotExecuted)
                assertEquals(0, opens.get())
                if (stage == "enqueue") assertTrue(records.rows.isEmpty())
                else assertEquals(ChildTaskStatus.NOT_EXECUTED, records.rows.values.single().status)
            } finally { batch.close() }
        }
    }

    @Test fun journalFinishFailureCannotReportConfirmedOrReopenRequest() {
        val records = Records("finish"); val opens = AtomicInteger()
        val child = port { _, sink -> opens.incrementAndGet(); sink(ModelEvent.TextFinal("t", "answer")) }
        val batch = bind(ChildModelBatch(mapOf("one" to ChildModelDefinition("pool", 1) { child }), store = records))
        try {
            assertTrue(batch.execute(context(), listOf(ChildModelTask("one", "task"))) is ExecutionReceipt.Unknown)
            assertEquals(ChildTaskStatus.RUNNING, records.rows.values.single().status)
            assertTrue(batch.execute(context(), listOf(ChildModelTask("one", "task"))) is ExecutionReceipt.NotExecuted)
            assertEquals(1, opens.get())
        } finally { batch.close() }
    }

    @Test fun factoryFailureIsRecordedAsUnsent() {
        val records = Records()
        val batch = bind(ChildModelBatch(mapOf("one" to ChildModelDefinition("pool", 1) { error("local factory") }), store = records))
        try {
            assertTrue(batch.execute(context(), listOf(ChildModelTask("one", "task"))) is ExecutionReceipt.NotExecuted)
            assertEquals(ChildTaskStatus.NOT_EXECUTED, records.rows.values.single().status)
            assertEquals("child_not_sent;phase=MODEL_OPEN;type=invalid_state", records.rows.values.single().detail)
        } finally { batch.close() }
    }

    @Test fun revokingOneProfilePausesWithoutCancellingItsUnaffectedBatchSibling() {
        val records = Records(); val valid = java.util.concurrent.atomic.AtomicBoolean(true)
        val entered = CountDownLatch(2); val cancelled = CountDownLatch(1); val finish = CountDownLatch(1)
        val bad = object : ModelPort {
            override fun open(history: List<Message>): ModelSession = object : ModelSession {
                override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                    entered.countDown(); check(finish.await(5, TimeUnit.SECONDS)); sink(ModelEvent.TextFinal("t", "old result"))
                }
                override fun cancel() { cancelled.countDown() }
            }
        }
        val good = port { _, sink -> entered.countDown(); check(finish.await(5, TimeUnit.SECONDS)); sink(ModelEvent.TextFinal("t", "kept")) }
        val batch = bind(ChildModelBatch(mapOf(
            "bad" to ChildModelDefinition("a", 1, null, null, "old", valid = valid::get) { bad },
            "good" to ChildModelDefinition("b", 1) { good }), store = records))
        val worker = Thread { batch.execute(context(), listOf(ChildModelTask("bad", "old"), ChildModelTask("good", "good"))) }
        try {
            worker.start(); assertTrue(entered.await(5, TimeUnit.SECONDS)); valid.set(false)
            batch.configurationChanged { null }; assertFalse(cancelled.await(100, TimeUnit.MILLISECONDS))
            finish.countDown()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (batch.snapshots().none { it.record.profileId == "bad" && it.pauseState == ChildTaskPauseState.PAUSED } && System.nanoTime() < deadline) Thread.sleep(5)
            assertTrue(batch.snapshots().any { it.record.profileId == "bad" && it.pauseState == ChildTaskPauseState.PAUSED && it.configurationPaused })
            assertTrue(worker.isAlive)
            assertTrue(records.completed.await(5, TimeUnit.SECONDS))
            assertEquals("kept", records.list(parent.conversationId.value).single { it.profileId == "good" }.text)
            assertEquals("old result", batch.snapshots().single { it.record.profileId == "bad" }.let { batch.progress(it.record.owner) })
        } finally { finish.countDown(); batch.close(); worker.join(5000); assertFalse(worker.isAlive) }
    }

    @Test fun failedSiblingCannotEraseAlreadyCommittedChildResult() {
        val records = Records()
        val good = port { _, sink -> sink(ModelEvent.TextFinal("t", "retained answer")) }
        val bad = port { _, _ -> check(records.completed.await(3, TimeUnit.SECONDS)); error("sent failure") }
        val batch = bind(ChildModelBatch(mapOf("good" to ChildModelDefinition("shared", 2) { good },
            "bad" to ChildModelDefinition("shared", 2) { bad }), store = records))
        val idle = CountDownLatch(1)
        try {
            assertTrue(batch.execute(context(), listOf(ChildModelTask("good", "first"), ChildModelTask("bad", "second"))) is ExecutionReceipt.Unknown)
            batch.closeWhenIdle { idle.countDown() }; assertTrue(idle.await(3, TimeUnit.SECONDS))
            val rows = records.list(parent.conversationId.value).associateBy { it.profileId }
            assertEquals(ChildTaskStatus.COMPLETED, rows.getValue("good").status)
            assertEquals("retained answer", rows.getValue("good").text)
            assertEquals(ChildTaskStatus.UNKNOWN, rows.getValue("bad").status)
        } finally { batch.close() }
    }


    @Test fun knownProviderFailuresKeepAllSixResultsAndNeverCancelSlowSiblings() {
        val records = Records(); val entered = CountDownLatch(6); val rejected = CountDownLatch(4)
        val calls = AtomicInteger()
        val child = port { history, sink ->
            calls.incrementAndGet(); entered.countDown(); check(entered.await(5, TimeUnit.SECONDS))
            val index = history.single().blocks.filterIsInstance<MessageBlock.Text>().single().text.toInt()
            if (index < 4) { rejected.countDown(); throw ModelRequestException(ModelFailure.RATE_LIMIT) }
            check(rejected.await(5, TimeUnit.SECONDS)); Thread.sleep(100)
            sink(ModelEvent.TextFinal("answer", "kept-$index"))
        }
        val batch = bind(ChildModelBatch(mapOf("one" to ChildModelDefinition("pool", 0) { child }), store = records))
        try {
            val result = batch.execute(context(), (0..5).map { ChildModelTask("one", "$it") }) as ExecutionReceipt.Confirmed
            assertTrue(result.isError); assertTrue(result.payload.startsWith("{\"ok\":false"))
            val rows = records.list(parent.conversationId.value).sortedBy { it.index }
            assertEquals(6, rows.size); assertEquals(6, calls.get())
            assertEquals(6, rows.map { it.owner.childRunId }.toSet().size)
            rows.take(4).forEach {
                assertEquals(ChildTaskStatus.FAILED, it.status)
                assertEquals(ModelRequestException(ModelFailure.RATE_LIMIT).detailedMessage, it.detail)
                assertTrue(result.payload.contains(it.owner.childRunId))
            }
            rows.drop(4).forEach {
                assertEquals(ChildTaskStatus.COMPLETED, it.status)
                assertTrue(result.payload.contains(it.text)); assertEquals("kept-${it.index}", it.text)
            }
            assertTrue(result.payload.contains("\"automatic_retry\":false"))
        } finally { batch.close() }
    }

    @Test fun confirmedRejectionFromOpenHasAConfirmedFailureReceiptWithoutRetry() {
        val opens = AtomicInteger(); val records = Records()
        val child = ModelPort { opens.incrementAndGet(); throw ModelRequestException(ModelFailure.AUTHENTICATION) }
        val events = java.util.concurrent.CopyOnWriteArrayList<ChildTaskDiagnosticEvent>()
        val batch = bind(ChildModelBatch(mapOf("one" to ChildModelDefinition("pool", 1) { child }.routed("provider", "actual-model")),
            store = records, diagnostics = ChildTaskDiagnostics { events.add(it) }))
        try {
            val result = batch.execute(context(), listOf(ChildModelTask("one", "task"))) as ExecutionReceipt.Confirmed
            assertTrue(result.isError); assertEquals(1, opens.get())
            assertEquals(ChildTaskStatus.FAILED, records.rows.values.single().status)
            val requests = events.filter { it.phase in setOf(ChildTaskDiagnosticPhase.REQUEST_OPEN, ChildTaskDiagnosticPhase.REQUEST_FAILED) }
            assertEquals(listOf(ChildTaskDiagnosticPhase.REQUEST_OPEN, ChildTaskDiagnosticPhase.REQUEST_FAILED), requests.map { it.phase })
            assertTrue(requests.all { it.model == ChildRequestModel("provider", "actual-model") })
            assertFalse(events.any { it.phase in setOf(ChildTaskDiagnosticPhase.FIRST_EVENT, ChildTaskDiagnosticPhase.REQUEST_COMPLETED) })
        } finally { batch.close() }
    }

    @Test fun swallowedRunnerFailureStillRecordsSafePhaseAndCategoryWithoutReopening() {
        val records = Records(); val calls = AtomicInteger()
        val batch = bind(ChildModelBatch(mapOf("one" to ChildModelDefinition("pool", 1) {
            port { _, _ -> calls.incrementAndGet(); throw IllegalStateException("token=PRIVATE_REQUEST") }
        }), store = records))
        val idle = CountDownLatch(1)
        try {
            assertTrue(batch.execute(context(), listOf(ChildModelTask("one", "task"))) is ExecutionReceipt.Unknown)
            batch.closeWhenIdle { idle.countDown() }; assertTrue(idle.await(5, TimeUnit.SECONDS))
            val record = records.rows.values.single()
            assertEquals(ChildTaskStatus.UNKNOWN, record.status)
            assertEquals("child_result_unconfirmed;phase=MODEL_REQUEST;type=invalid_state", record.detail)
            assertFalse(record.detail!!.contains("PRIVATE_REQUEST")); assertEquals(1, calls.get())
        } finally { batch.close() }
    }

    @Test fun transportUncertaintyKeepsUnknownAndPreservesSafeFailureReason() {
        for (kind in listOf(ModelFailure.NETWORK, ModelFailure.TIMEOUT, ModelFailure.INCOMPLETE, ModelFailure.PROTOCOL)) {
            val records = Records(); val calls = AtomicInteger()
            val batch = bind(ChildModelBatch(mapOf("one" to ChildModelDefinition("pool", 1) {
                port { _, _ -> calls.incrementAndGet(); throw ModelRequestException(kind) }
            }), store = records))
            val idle = CountDownLatch(1)
            try {
                assertTrue(batch.execute(context(), listOf(ChildModelTask("one", "task"))) is ExecutionReceipt.Unknown)
                batch.closeWhenIdle { idle.countDown() }; assertTrue(idle.await(5, TimeUnit.SECONDS))
                assertEquals(ChildTaskStatus.UNKNOWN, records.rows.values.single().status)
                val detail = requireNotNull(records.rows.values.single().detail)
                assertTrue(detail.startsWith(kind.userMessage + ";phase=MODEL_REQUEST;type="))
                assertTrue(detail.contains(kind.name + "\n\n")); assertTrue(detail.length <= ChildTaskRecord.MAX_DETAIL_CHARS); assertEquals(1, calls.get())
            } finally { batch.close() }
        }
    }

    @Test fun failedResultWriteCannotBecomeConfirmedAndPolicyRejectionCannotMasqueradeAsProviderFailure() {
        for (policyViolation in listOf(false, true)) {
            val records = Records(if (policyViolation) null else "finish")
            val child = port { _, sink ->
                if (policyViolation) try {
                    sink(ModelEvent.ToolReady(ToolInvocation(ToolCallId("evil"), "write_file", "{}")))
                } catch (_: Exception) {}
                throw ModelRequestException(ModelFailure.RATE_LIMIT)
            }
            val batch = bind(ChildModelBatch(mapOf("one" to ChildModelDefinition("pool", 1) { child }), store = records))
            try { assertTrue(batch.execute(context(), listOf(ChildModelTask("one", "task"))) is ExecutionReceipt.Unknown) }
            finally { batch.close() }
        }
    }

    @Test fun uncertainTextRequestDoesNotCancelOtherIndependentTextRequests() {
        val records = Records(); val entered = CountDownLatch(3); val failed = CountDownLatch(1)
        val child = port { history, sink ->
            entered.countDown(); check(entered.await(5, TimeUnit.SECONDS))
            val prompt = history.single().blocks.filterIsInstance<MessageBlock.Text>().single().text
            if (prompt == "bad") { failed.countDown(); throw ModelRequestException(ModelFailure.NETWORK) }
            check(failed.await(5, TimeUnit.SECONDS)); Thread.sleep(150)
            sink(ModelEvent.TextFinal("answer", "retained-$prompt"))
        }
        val batch = bind(ChildModelBatch(mapOf("one" to ChildModelDefinition("pool", 0) { child }), store = records))
        try {
            assertTrue(batch.execute(context(), listOf("bad", "slow-a", "slow-b").map { ChildModelTask("one", it) }) is ExecutionReceipt.Unknown)
            val rows = records.list(parent.conversationId.value)
            assertEquals(1, rows.count { it.status == ChildTaskStatus.UNKNOWN })
            assertEquals(setOf("retained-slow-a", "retained-slow-b"), rows.filter { it.status == ChildTaskStatus.COMPLETED }.map { it.text }.toSet())
        } finally { batch.close() }
    }

}
