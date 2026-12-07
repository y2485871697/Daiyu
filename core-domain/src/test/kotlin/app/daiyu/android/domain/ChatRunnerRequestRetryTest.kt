package app.daiyu.android.domain

import app.daiyu.android.domain.runtime.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class ChatRunnerRequestRetryTest {
    private class Runtime : AtomicRuntimeStore {
        val writes = mutableListOf<RunCheckpoint>()
        var onCommit: (RunCheckpoint) -> Unit = {}
        override fun commitCheckpoint(checkpoint: RunCheckpoint) { writes.add(checkpoint); onCommit(checkpoint) }
        override fun reconcileCheckpoint(checkpoint: RunCheckpoint) = error("no recovery")
    }
    private open class Budget : TransportReconnectBudget {
        override fun check() {}
        override fun setPaused(paused: Boolean, revision: Long) {}
        override fun attach(disconnect: () -> Unit) = AutoCloseable {}
        override fun finish(status: String) {}
    }
    private abstract class Session : RequestRetryModelSession {
        val continuations = mutableListOf<RequestContinuation>()
        override fun prepareContinuation(continuation: RequestContinuation) { continuations.add(continuation) }
        override val canResume = true
        override fun cancel() {}
        override fun disconnectTransport() {}
    }
    private fun initial() = Message(MessageId("a"), ConversationId("c"), RunId("r"), "assistant", emptyList(), RunStatus.RUNNING)
    private fun port(session: ModelSession) = object : ModelPort {
        override fun open(history: List<Message>) = session
        override fun open(history: List<Message>, tools: Set<ReadOnlyTool>) = session
        override fun open(history: List<Message>, definitions: List<ToolDefinition>) = session
    }
    private fun runner(session: ModelSession, runtime: Runtime, tools: BatteryTool = BatteryTool { error("no tools") },
        delayMillis: Long = 0, budget: () -> TransportReconnectBudget = { Budget() }) = ChatRunner(port(session),
        object : ConversationStore { override fun save(message: Message) = error("atomic only") }, tools,
        RunnerOptions(runtimeStore = runtime, reconnect = ReconnectPolicy(delayMillis = delayMillis, budgetFactory = TransportReconnectBudgetFactory { _, _, _ -> budget() }))) {}

    @Test fun terminalToolConfirmationFailureIsNotRetriedOrReopenedOnPause() {
        for (pause in listOf(false, true)) {
            val runtime = Runtime()
            var requests = 0
            lateinit var runner: ChatRunner
            val session = object : Session() {
                override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                    assertEquals(1, ++requests)
                    sink(ModelEvent.TextDelta("m", "partial"))
                    if (pause) assertTrue(runner.pause())
                    throw ModelRequestException(ModelFailure.PROTOCOL, ModelRequestDiagnostic(transport = ModelTransportDiagnostic(
                        ModelTransportPhase.DECODING, ModelTransportCause.PROTOCOL, ModelRequestKind.POST,
                        12, 8, 3, 0, true, false, streamStage = ModelStreamStage.RESPONSE_COMPLETED,
                        streamIssue = ModelStreamIssue.TOOL_UNCONFIRMED)))
                }
                override fun resume(sink: (ModelEvent) -> Unit) = error("cannot resume a rejected terminal confirmation")
            }
            runner = ChatRunner(port(session), object : ConversationStore {
                override fun save(message: Message) = error("atomic only")
            }, BatteryTool { error("unconfirmed tool must not run") }, RunnerOptions(runtimeStore = runtime,
                reconnect = ReconnectPolicy(failures = setOf(ModelFailure.PROTOCOL),
                    budgetFactory = TransportReconnectBudgetFactory { _, _, _ -> error("must not start reconnect budget") }))) {}
            val worker = AtomicReference<Message>(); val failure = AtomicReference<Throwable>()
            val task = thread { try { worker.set(runner.run(initial(), emptyList())) } catch (error: Throwable) { failure.set(error) } }
            try {
                task.join(3_000)
                assertFalse("rejected terminal confirmation must not wait on pause or reopen", task.isAlive)
                failure.get()?.let { throw AssertionError(it) }
                val result = checkNotNull(worker.get())
                assertEquals(RunStatus.FAILED, result.status)
                assertTrue(result.error.orEmpty().contains("缺少此前声明的工具调用"))
                assertEquals(listOf("partial"), result.blocks.filterIsInstance<MessageBlock.Text>().map { it.text })
                assertEquals(1, requests)
            } finally { runner.stop(); task.join(3_000) }
        }
    }

    @Test fun currentRequestRetriesBeyondTwentyWithoutAppendingFailedAttempts() {
        var retries = 0; var budgets = 0
        val runtime = Runtime()
        val session = object : Session() {
            override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                sink(ModelEvent.TextDelta("same", "discard")); throw ModelRequestException(ModelFailure.NETWORK)
            }
            override fun resume(sink: (ModelEvent) -> Unit) {
                retries++
                if (retries <= 25) { sink(ModelEvent.TextDelta("same", "discard")); throw ModelRequestException(ModelFailure.NETWORK) }
                sink(ModelEvent.TextFinal("new-id", "fresh")); sink(ModelEvent.Usage(7, 2))
            }
        }
        val result = runner(session, runtime, budget = { budgets++; Budget() }).run(initial(), emptyList())
        assertEquals(RunStatus.COMPLETED, result.status)
        assertEquals(listOf("discard", "fresh"), result.blocks.filterIsInstance<MessageBlock.Text>().map { it.text })
        assertEquals(26, retries); assertEquals(1, budgets)
        assertEquals(27, runtime.writes.last().usageRequests.map { it.requestId }.distinct().size)
    }

    @Test fun retryAfterToolKeepsItsReceiptAndExactOutputsWithoutReexecuting() {
        var nexts = 0; var retries = 0; var tools = 0
        val runtime = Runtime()
        var retained = emptyList<ToolOutput>()
        val session = object : Session() {
            override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                nexts++
                if (nexts == 1) {
                    sink(ModelEvent.ToolReady(ToolInvocation(ToolCallId("done"), "get_battery_status", "{}")))
                } else {
                    retained = outputs.toList()
                    sink(ModelEvent.TextDelta("m", "old partial"))
                    sink(ModelEvent.ToolReady(ToolInvocation(ToolCallId("unconfirmed"), "get_battery_status", "{}")))
                    throw ModelRequestException(ModelFailure.NETWORK)
                }
            }
            override fun resume(sink: (ModelEvent) -> Unit) {
                retries++; assertEquals(listOf(ToolOutput(ToolCallId("done"), "saved-result")), retained)
                sink(ModelEvent.TextFinal("different", "new answer"))
            }
        }
        val result = runner(session, runtime, BatteryTool { tools++; "saved-result" }).run(initial(), emptyList())
        assertEquals(RunStatus.COMPLETED, result.status)
        assertEquals(1, tools); assertEquals(2, nexts); assertEquals(1, retries)
        assertEquals(listOf("old partial", "new answer"), result.blocks.filterIsInstance<MessageBlock.Text>().map { it.text })
        assertEquals("old partial", session.continuations.single().textPrefix)
        assertTrue(result.blocks.none { it is MessageBlock.Tool && it.invocation.id.value == "unconfirmed" })
        assertEquals(3, runtime.writes.last().usageRequests.size)
    }

    @Test(timeout = 10000) fun pauseAndFastResumeBeforeFirstNextNeverRequireARecoveryCursor() {
        for (fast in listOf(false, true)) {
            val runtime = Runtime(); val paused = CountDownLatch(1)
            var triggered = false; var nexts = 0; var budgets = 0
            lateinit var runner: ChatRunner
            val session = object : Session() {
                override val canResume = false
                override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) { nexts++; sink(ModelEvent.TextFinal("m", "ok")) }
                override fun resume(sink: (ModelEvent) -> Unit) = error("no request has been sent")
            }
            runtime.onCommit = { checkpoint ->
                if (!triggered && checkpoint.phase == ExecutionPhase.STREAMING && checkpoint.request?.operation == RequestOperation.NEXT) {
                    triggered = true; assertTrue(runner.pause()); if (fast) assertTrue(runner.resume())
                }
                if (checkpoint.phase == ExecutionPhase.PAUSED) paused.countDown()
            }
            runner = runner(session, runtime, delayMillis = 60_000, budget = { budgets++; Budget() })
            val result = AtomicReference<Message>(); val failure = AtomicReference<Throwable>()
            val worker = thread { try { result.set(runner.run(initial(), emptyList())) } catch (error: Throwable) { failure.set(error) } }
            try {
                if (!fast) { assertTrue(paused.await(3, TimeUnit.SECONDS)); assertEquals(0, nexts); assertTrue(runner.resume()) }
                worker.join(3_000); assertFalse(worker.isAlive); failure.get()?.let { throw AssertionError(it) }
                assertEquals(RunStatus.COMPLETED, result.get().status); assertEquals(1, nexts); assertEquals(0, budgets)
            } finally { runner.stop(); worker.join(3_000) }
        }
    }

    @Test fun pauseAndFastResumeDuringOrdinaryStreamRejectsLateDeliveryAndReplays() {
        val runtime = Runtime()
        lateinit var runner: ChatRunner
        var resumes = 0
        var budgets = 0
        val session = object : Session() {
            override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                sink(ModelEvent.TextDelta("m", "discard"))
                assertTrue(runner.pause())
                assertTrue(runner.resume())
                sink(ModelEvent.TextFinal("m", "late"))
                fail("paused transport must reject late delivery")
            }
            override fun resume(sink: (ModelEvent) -> Unit) {
                resumes++
                sink(ModelEvent.TextFinal("replacement", "fresh"))
            }
        }
        runner = runner(session, runtime, delayMillis = 60_000, budget = { budgets++; Budget() })
        val result = runner.run(initial(), emptyList())
        assertEquals(RunStatus.COMPLETED, result.status)
        assertEquals(1, resumes)
        assertEquals(0, budgets)
        assertTrue(runtime.writes.none { it.phase == ExecutionPhase.RECONNECTING })
        assertEquals(listOf("discard", "fresh"), result.blocks.filterIsInstance<MessageBlock.Text>().map { it.text })
    }

    @Test(timeout = 15000) fun ordinaryPauseCancellationWaitsWithoutStartingReconnectOrBackoff() {
        for (kind in listOf("network", "timeout", "interrupted", "observed-network", "observed-timeout")) {
            val runtime = Runtime()
            val paused = CountDownLatch(1)
            lateinit var runner: ChatRunner
            var resumes = 0; var budgets = 0
            runtime.onCommit = { if (it.phase == ExecutionPhase.PAUSED) paused.countDown() }
            val session = object : Session() {
                override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                    sink(ModelEvent.TextDelta("m", "partial"))
                    assertTrue(runner.pause())
                    throw ModelRequestException(if (kind.endsWith("timeout")) ModelFailure.TIMEOUT else ModelFailure.NETWORK,
                        diagnostic = if (kind.startsWith("observed")) ModelRequestDiagnostic(transport = ModelTransportDiagnostic(
                            ModelTransportPhase.READING_STREAM, ModelTransportCause.IO, ModelRequestKind.POST,
                            12, 8, 1, 2, true, false)) else null,
                        transportInterrupted = kind == "interrupted")
                }
                override fun resume(sink: (ModelEvent) -> Unit) {
                    resumes++; sink(ModelEvent.TextFinal("replacement", "fresh"))
                }
            }
            runner = runner(session, runtime, delayMillis = 60_000, budget = { budgets++; Budget() })
            val result = AtomicReference<Message>(); val failure = AtomicReference<Throwable>()
            val worker = thread { try { result.set(runner.run(initial(), emptyList())) } catch (e: Throwable) { failure.set(e) } }
            try {
                assertTrue(kind, paused.await(3, TimeUnit.SECONDS))
                assertEquals(kind, 0, resumes)
                assertTrue(runner.resume())
                worker.join(3000); assertFalse(kind, worker.isAlive)
                failure.get()?.let { throw AssertionError(it) }
                assertEquals(kind, RunStatus.COMPLETED, result.get().status)
                assertEquals(kind, 1, resumes); assertEquals(kind, 0, budgets)
                assertTrue(kind, runtime.writes.none { it.phase == ExecutionPhase.RECONNECTING })
                assertEquals(kind, listOf("partial", "fresh"), result.get().blocks.filterIsInstance<MessageBlock.Text>().map { it.text })
                assertEquals(kind, 2, runtime.writes.last().usageRequests.size)
            } finally { runner.stop(); worker.join(3000) }
        }
    }

    @Test fun stopAtReconnectCheckpointNeverStartsRetryOrAcceptsLateEvents() {
        val runtime = Runtime()
        lateinit var runner: ChatRunner
        var resumes = 0
        var staleSink: ((ModelEvent) -> Unit)? = null
        val session = object : Session() {
            override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                staleSink = sink
                sink(ModelEvent.TextDelta("m", "before stop"))
                throw ModelRequestException(ModelFailure.NETWORK)
            }
            override fun resume(sink: (ModelEvent) -> Unit) { resumes++; error("stopped run must not retry") }
        }
        runtime.onCommit = { if (it.phase == ExecutionPhase.RECONNECTING) runner.stop() }
        runner = runner(session, runtime)
        val result = runner.run(initial(), emptyList())
        assertEquals(RunStatus.STOPPED, result.status)
        assertEquals(0, resumes)
        val writes = runtime.writes.size
        checkNotNull(staleSink)(ModelEvent.TextFinal("m", "late"))
        assertEquals(writes, runtime.writes.size)
        assertEquals(RunStatus.STOPPED, runtime.writes.last().message.status)
    }
    @Test fun continuationCommitIsFinalControlAdmissionBoundary() {
        for (control in listOf("stop", "pause", "deadline")) {
            val runtime = Runtime()
            lateinit var runner: ChatRunner
            var triggered = false
            var expired = false
            var resumes = 0
            val session = object : Session() {
                override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                    sink(ModelEvent.TextDelta("m", "partial"))
                    throw ModelRequestException(ModelFailure.NETWORK)
                }
                override fun resume(sink: (ModelEvent) -> Unit) { resumes++; sink(ModelEvent.TextFinal("m", "fresh")) }
            }
            runtime.onCommit = { checkpoint ->
                if (!triggered && checkpoint.phase == ExecutionPhase.STREAMING && checkpoint.usageRequests.size == 2 && checkpoint.message.blocks.filterIsInstance<MessageBlock.Text>().any { it.text == "partial" }) {
                    triggered = true
                    when (control) {
                        "stop" -> runner.stop()
                        "pause" -> { assertTrue(runner.pause()); assertTrue(runner.resume()) }
                        else -> expired = true
                    }
                }
            }
            runner = runner(session, runtime, budget = { object : Budget() {
                override fun check() { if (expired) throw TransportReconnectDeadlineException() }
            } })
            val result = runner.run(initial(), emptyList())
            assertTrue(control, triggered)
            assertTrue(control, result.blocks.filterIsInstance<MessageBlock.Text>().any { it.text == "partial" })
            assertEquals(control, if (control == "pause") 1 else 0, resumes)
            assertEquals(control, when (control) {
                "stop" -> RunStatus.STOPPED
                "pause" -> RunStatus.COMPLETED
                else -> RunStatus.FAILED
            }, result.status)
        }
    }

    @Test fun twoDisconnectsKeepBodyReasoningAndCumulativeFinalOnlyReplacesSuffix() {
        val runtime = Runtime()
        val finishes = mutableListOf<Pair<Int, String>>()
        var budgets = 0
        val session = object : Session() {
            var resumed = 0
            override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                sink(ModelEvent.TextDelta("m", "first "))
                sink(ModelEvent.ReasoningFinal("r", "earlier thinking"))
                throw ModelRequestException(ModelFailure.NETWORK)
            }
            override fun resume(sink: (ModelEvent) -> Unit) {
                resumed++
                sink(ModelEvent.Usage(10, 1))
                sink(ModelEvent.InputEstimate(9))
                assertTrue(finishes.none { it.first == resumed })
                if (resumed == 1) {
                    assertEquals("first ", continuations.last().textPrefix)
                    sink(ModelEvent.TextDelta("m", "second"))
                    assertEquals(resumed to "succeeded", finishes.last())
                    sink(ModelEvent.TextFinal("m", "second "))
                    sink(ModelEvent.ReasoningFinal("r", "later thinking"))
                    throw ModelRequestException(ModelFailure.NETWORK)
                }
                assertEquals("first second ", continuations.last().textPrefix)
                sink(ModelEvent.TextDelta("m", "third"))
                sink(ModelEvent.TextFinal("m", "third!"))
                sink(ModelEvent.TextFinal("m", "third!"))
            }
        }
        val result = runner(session, runtime, budget = {
            val id = ++budgets
            object : Budget() { override fun finish(status: String) { finishes.add(id to status) } }
        }).run(initial(), emptyList())
        assertEquals(RunStatus.COMPLETED, result.status)
        assertEquals("first second third!", result.blocks.filterIsInstance<MessageBlock.Text>().joinToString("") { it.text })
        assertEquals(listOf("earlier thinking", "later thinking"), result.historySegments.flatMap { it.reportedReasoning }.map { it.text })
        assertEquals(2, budgets)
        assertEquals(listOf(1 to "succeeded", 2 to "succeeded"), finishes)
        assertEquals(3, runtime.writes.last().usageRequests.map { it.requestId }.distinct().size)
        assertEquals(2, runtime.writes.last().usage.size)
    }

    @Test fun usageOnlyAndUnchangedFinalDoNotRecoverTheError() {
        val runtime = Runtime()
        val statuses = mutableListOf<String>()
        val session = object : Session() {
            override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                sink(ModelEvent.TextDelta("m", "prefix"))
                throw ModelRequestException(ModelFailure.NETWORK)
            }
            override fun resume(sink: (ModelEvent) -> Unit) {
                sink(ModelEvent.Usage(3, 0)); sink(ModelEvent.InputEstimate(3))
                sink(ModelEvent.TextFinal("m", "prefix"))
                sink(ModelEvent.ReasoningFinal("r", "  "))
                sink(ModelEvent.ProtocolOutput(emptyList()))
                assertTrue(statuses.isEmpty())
                sink(ModelEvent.TextDelta("next", "new"))
                assertEquals(listOf("succeeded"), statuses)
            }
        }
        val result = runner(session, runtime, budget = {
            object : Budget() { override fun finish(status: String) { statuses.add(status) } }
        }).run(initial(), emptyList())
        assertEquals(RunStatus.COMPLETED, result.status)
        assertEquals("prefixnew", result.blocks.filterIsInstance<MessageBlock.Text>().joinToString("") { it.text })
    }

}
