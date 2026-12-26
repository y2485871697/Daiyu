package app.daiyu.android.domain.runtime

import app.daiyu.android.domain.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger

class RunnerCompressionSendGateTest {
    private val initial = Message(MessageId("answer"), ConversationId("c"), RunId("r"),
        Message.ASSISTANT_ROLE, emptyList(), RunStatus.RUNNING)
    private fun user(id: String) = initial.copy(id = MessageId(id), role = Message.USER_ROLE,
        status = RunStatus.COMPLETED, blocks = listOf(MessageBlock.Text(id, id)))
    @Test fun creationAndActiveSummaryQueueWithoutCancellingOrCommittingEarly() {
        exercise(fail = false, stop = false)
    }
    @Test fun failureClosesRunAndClearsCompressionGate() { exercise(fail = true, stop = false) }
    @Test fun stopRemainsAvailableDuringCompression() { exercise(fail = false, stop = true) }
    private fun exercise(fail: Boolean, stop: Boolean) {
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val summaries = AtomicInteger(); val cancels = AtomicInteger(); val committed = AtomicInteger()
        lateinit var runner: ChatRunner
        val receipts = CopyOnWriteArrayList<SupplementAdmission>()
        fun enqueue(id: String) {
            assertTrue(runner.isCompacting())
            assertFalse(runner.canAcceptCompactionRequest())
            assertFalse(runner.requestCompaction())
            assertTrue(runner.admitSupplement(user(id), receipts::add))
            assertTrue(receipts.isEmpty())
            assertFalse(runner.supplement(user("legacy-blocked")))
            assertEquals(0, committed.get())
        }
        val runtime = object : RunContextRuntime {
            override val automatic = false
            override val windowTokens = 1000L
            override fun localTokens(history: List<Message>, tools: List<ToolDefinition>) = 100L
            override fun compact(history: List<Message>, billedTokens: Long?, localTokens: Long,
                request: RequestCheckpoint, observe: (ModelEvent.Usage) -> Unit,
                admit: () -> Unit, cancelled: () -> Boolean): List<Message> {
                enqueue("active"); assertEquals(0, cancels.get()); summaries.incrementAndGet()
                admit()
                if (fail) throw ModelRequestException(ModelFailure.NETWORK)
                return listOf(user("summary")) + history.takeLast(1)
            }
            override fun finishedCompaction() {
                assertFalse(runner.isCompacting())
                assertFalse(runner.requestCompaction())
            }
            override fun cancel() { cancels.incrementAndGet() }
        }
        val store = object : AtomicSupplementRuntimeStore {
            override fun commitCheckpoint(checkpoint: RunCheckpoint) = Unit
            override fun reconcileCheckpoint(checkpoint: RunCheckpoint): RunCheckpoint = error("no recovery")
            override fun commitSupplement(checkpoint: RunCheckpoint, supplement: Message) { committed.incrementAndGet() }
        }
        var tools = 0
        runner = ChatRunner(ModelPort { object : ModelSession {
            override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                sink(ModelEvent.InputEstimate(100))
                if (tools == 0) sink(ModelEvent.ToolReady(ToolInvocation(ToolCallId("read"), "read", "{}")))
                else { assertFalse(runner.isCompacting()); sink(ModelEvent.TextFinal("done", "ok")) }
            }
            override fun cancel() = Unit
        } }, object : ConversationStore { override fun save(message: Message) = Unit }, BatteryTool {
            tools++
            assertTrue(runner.requestCompaction(create = {
                entered.countDown(); check(release.await(5, TimeUnit.SECONDS)); runtime
            }))
            "done"
        }, RunnerOptions(runtimeStore = store, contextRuntime = runtime)) {}
        val task = FutureTask { runner.run(initial, (1..4).map { user("old-$it") }) }
        val worker = Thread(task); worker.start()
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            enqueue("creating"); assertEquals(0, cancels.get())
            if (stop) runner.stop()
            release.countDown()
            val expected = when { stop -> RunStatus.STOPPED; fail -> RunStatus.FAILED; else -> RunStatus.COMPLETED }
            assertEquals(expected, task.get(5, TimeUnit.SECONDS).status)
            assertFalse(runner.isCompacting())
            assertEquals(if (stop) 0 else 1, summaries.get())
            val ids = if (stop) listOf("creating") else listOf("creating", "active")
            assertEquals(if (fail || stop) 0 else ids.size, committed.get())
            assertEquals(ids.map { if (fail || stop) SupplementAdmission.Rejected(MessageId(it))
                else SupplementAdmission.Accepted(MessageId(it)) }, receipts)
        } finally { release.countDown(); runner.stop(); worker.join(5000) }
    }

    @Test fun manualWinsWhileAutomaticSettingsAreBeingRead() = raceForSlot(manualFirst = true)
    @Test fun automaticWaitRejectsManualEvenBeforeItsNoticeIsPublished() = raceForSlot(manualFirst = false)

    private fun raceForSlot(manualFirst: Boolean) {
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        var readingUsage = false; var waits = 0; var clears = 0; var attempts = 0
        var summaries = 0; var completions = 0; var tools = 0; var nexts = 0
        lateinit var runner: ChatRunner
        fun hold() { entered.countDown(); check(release.await(5, TimeUnit.SECONDS)) }
        val runtime = object : RunContextRuntime {
            override val windowTokens = 1000L
            override fun localTokens(history: List<Message>, tools: List<ToolDefinition>) = 100L
            override fun compressionSnapshot(): RunContextRuntime {
                if (readingUsage && manualFirst) hold()
                return this
            }
            override fun waitingForCompaction(boundary: Message) {
                if (!manualFirst) hold()
                waits++
            }
            override fun clearCompactionWaiting() { clears++ }
            override fun automaticCompactionDecision(input: Long, threshold: Long, attempted: Boolean) {
                if (attempted) attempts++
            }
            override fun compact(history: List<Message>, billedTokens: Long?, localTokens: Long,
                request: RequestCheckpoint, observe: (ModelEvent.Usage) -> Unit,
                admit: () -> Unit, cancelled: () -> Boolean): List<Message> {
                assertEquals(1, tools)
                assertTrue(runner.isCompacting())
                assertFalse(runner.requestCompaction())
                summaries++; admit()
                return listOf(user("summary")) + history.takeLast(1)
            }
        }
        val store = object : AtomicRuntimeStore {
            override fun commitCheckpoint(checkpoint: RunCheckpoint) = Unit
            override fun reconcileCheckpoint(checkpoint: RunCheckpoint): RunCheckpoint = error("no recovery")
        }
        runner = ChatRunner(ModelPort { object : ModelSession {
            override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                if (++nexts == 1) {
                    sink(ModelEvent.ToolReady(ToolInvocation(ToolCallId("read"), "read", "{}")))
                    readingUsage = true
                    sink(ModelEvent.Usage(800, 1))
                    sink(ModelEvent.Usage(810, 2))
                    readingUsage = false
                } else {
                    assertTrue(runner.canAcceptCompactionRequest())
                    sink(ModelEvent.TextFinal("done", "ok"))
                }
            }
            override fun cancel() = Unit
        } }, object : ConversationStore { override fun save(message: Message) = Unit }, BatteryTool {
            assertFalse(runner.requestCompaction())
            tools++; "done"
        }, RunnerOptions(runtimeStore = store, contextRuntime = runtime)) {}
        val task = FutureTask { runner.run(initial, listOf(user("old"))) }
        val worker = Thread(task); worker.start()
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertEquals(manualFirst, runner.canAcceptCompactionRequest())
            assertEquals(manualFirst, runner.requestCompaction { applied, reason ->
                assertTrue(applied); assertNull(reason); assertFalse(runner.requestCompaction()); completions++
            })
            assertFalse(runner.canAcceptCompactionRequest())
            assertFalse(runner.requestCompaction())
            release.countDown()
            assertEquals(RunStatus.COMPLETED, task.get(5, TimeUnit.SECONDS).status)
            assertEquals(1, summaries); assertEquals(1, tools); assertEquals(2, nexts)
            assertEquals(if (manualFirst) 1 else 0, completions)
            assertEquals(if (manualFirst) 0 else 1, waits)
            assertEquals(waits, clears); assertEquals(waits, attempts)
        } finally { release.countDown(); runner.stop(); worker.join(5000) }
    }

    @Test fun disablingAutomaticAtToolBoundaryReleasesWaitForLaterManualRequest() {
        var enabled = true; var tools = 0; var waits = 0; var clears = 0; var summaries = 0
        lateinit var runner: ChatRunner
        val runtime = object : RunContextRuntime {
            override val automatic get() = enabled
            override val windowTokens = 1000L
            override fun localTokens(history: List<Message>, tools: List<ToolDefinition>) = 100L
            override fun waitingForCompaction(boundary: Message) { waits++ }
            override fun clearCompactionWaiting() { clears++ }
            override fun compact(history: List<Message>, billedTokens: Long?, localTokens: Long,
                request: RequestCheckpoint, observe: (ModelEvent.Usage) -> Unit,
                admit: () -> Unit, cancelled: () -> Boolean): List<Message> {
                assertFalse(enabled); summaries++; admit()
                return listOf(user("summary")) + history.takeLast(1)
            }
        }
        runner = ChatRunner(ModelPort { object : ModelSession {
            override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                if (tools == 0) {
                    sink(ModelEvent.ToolReady(ToolInvocation(ToolCallId("read"), "read", "{}")))
                    sink(ModelEvent.Usage(800, 1))
                } else {
                    assertEquals(1, clears)
                    assertTrue(runner.requestCompaction())
                    sink(ModelEvent.TextFinal("done", "ok"))
                }
            }
            override fun cancel() = Unit
        } }, object : ConversationStore { override fun save(message: Message) = Unit }, BatteryTool {
            assertEquals(1, waits); assertFalse(runner.requestCompaction())
            enabled = false; tools++; "done"
        }, RunnerOptions(contextRuntime = runtime)) {}
        assertEquals(RunStatus.COMPLETED, runner.run(initial, listOf(user("old"))).status)
        assertEquals(1, summaries); assertEquals(1, clears)
    }
}
