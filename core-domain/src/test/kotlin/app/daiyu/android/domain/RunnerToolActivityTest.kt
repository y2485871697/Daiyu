package app.daiyu.android.domain

import app.daiyu.android.domain.runtime.*
import app.daiyu.android.domain.tools.DispatchOutcome
import app.daiyu.android.domain.tools.ToolDispatchResult
import org.junit.Assert.*
import org.junit.Test

class RunnerToolActivityTest {
    private fun initial() = Message(MessageId("activity"), ConversationId("activity"), RunId("activity"),
        Message.ASSISTANT_ROLE, emptyList(), RunStatus.RUNNING)

    @Test fun sequentialCallsOnlyMarkTheExecutingCallAndClearBeforeTheNextModelTurn() {
        val calls = listOf("a", "b").map { ToolInvocation(ToolCallId(it), "lookup", "{}") }
        lateinit var runner: ChatRunner
        var round = 0
        val executed = mutableListOf<ToolCallId>()
        val port = ModelPort { object : ModelSession {
            override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                if (round++ == 0) calls.forEach { sink(ModelEvent.ToolReady(it)) }
                else {
                    assertTrue(runner.state().activeToolCalls.isEmpty())
                    sink(ModelEvent.TextFinal("body", "done"))
                }
            }
            override fun cancel() {}
        } }
        runner = ChatRunner(port, object : ConversationStore {
            override fun save(message: Message) {}
        }, BatteryTool { call ->
            assertEquals(ExecutionPhase.TOOL_EXECUTING, runner.state().phase)
            assertFalse(runner.state().preparingBatch)
            assertEquals(setOf(call.id), runner.state().activeToolCalls)
            executed += call.id
            "ok"
        }) {}
        assertEquals(RunStatus.COMPLETED, runner.run(initial(), emptyList()).status)
        assertEquals(calls.map { it.id }, executed)
        assertTrue(runner.state().activeToolCalls.isEmpty())
    }

    @Test fun unknownResultDoesNotLeaveAnyCallActive() {
        lateinit var runner: ChatRunner
        val port = ModelPort { object : ModelSession {
            override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                sink(ModelEvent.ToolReady(ToolInvocation(ToolCallId("a"), "lookup", "{}")))
            }
            override fun cancel() {}
        } }
        runner = ChatRunner(port, object : ConversationStore {
            override fun save(message: Message) {}
        }, BatteryTool { throw IllegalStateException("uncertain") }) {}
        assertEquals(RunStatus.FAILED, runner.run(initial(), emptyList()).status)
        assertTrue(runner.state().activeToolCalls.isEmpty())
    }

    @Test fun batchPreparationIsScopedToCheckpointWritesAndNeverReplacesAdmission() {
        for (useReceipts in listOf(true, false)) for (failAt in 0..2) {
            val start = initial()
            val calls = listOf("a", "b").map { ToolInvocation(ToolCallId(it), "lookup", "{}") }
            val ids = calls.map { it.id }.toSet()
            val writes = mutableListOf<ToolDisposition>()
            val display = mutableListOf<Boolean>()
            var started: Long? = null
            var entered = 0
            var round = 0
            lateinit var runner: ChatRunner
            val runtime = object : RuntimeStore {
                override fun save(checkpoint: RunCheckpoint) {
                    if (checkpoint.phase != ExecutionPhase.TOOL_EXECUTING || entered > 0) return
                    val live = runner.state()
                    assertEquals(ids, live.activeToolCalls)
                    assertTrue(live.preparingBatch)
                    assertNotNull(live.batchPreparationNs)
                    if (writes.isEmpty()) started = live.batchPreparationNs
                    assertEquals(started, live.batchPreparationNs)
                    assertEquals(calls, checkpoint.tools.map { it.invocation })
                    writes.add(checkpoint.tools.map { it.disposition }.distinct().single())
                    if (writes.size == failAt) error("checkpoint rejected")
                }
            }
            val port = ModelPort { object : ModelSession {
                override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                    assertTrue(runner.state().activeToolCalls.isEmpty())
                    assertFalse(runner.state().preparingBatch)
                    if (round++ == 0) for (call in calls) {
                        sink(ModelEvent.ToolReady(call))
                        assertTrue(display.isEmpty())
                        assertNull(runner.state().batchPreparationNs)
                        assertFalse(runner.state().preparingBatch)
                        assertTrue(runner.state().activeToolCalls.isEmpty())
                    } else {
                        assertEquals(calls.map { it.id }, outputs.map { it.callId })
                        sink(ModelEvent.TextFinal("body", "done"))
                    }
                }
                override fun cancel() {}
            } }
            fun enter(batch: List<ToolInvocation>) {
                assertEquals(0, failAt)
                assertEquals(listOf(ToolDisposition.READY, ToolDisposition.IN_FLIGHT), writes)
                assertEquals(calls, batch)
                assertEquals(ids, runner.state().activeToolCalls)
                assertFalse(runner.state().preparingBatch)
                assertNotNull(started)
                assertEquals(started, runner.state().batchPreparationNs)
                entered++
            }
            val options = RunnerOptions(runtimeStore = runtime,
                onToolBatchActivity = { owner ->
                    assertTrue(owner.owns(start))
                    assertFalse(owner.owns(start.copy(id = MessageId("other"))))
                    assertEquals(ids, runner.state().activeToolCalls)
                    display.add(runner.state().preparingBatch)
                    error("display observer must not affect execution")
                },
                receiptBatchExecutor = if (!useReceipts) null else ReceiptBatchToolExecutor { _, batch, _ ->
                    enter(batch)
                    batch.map { ToolDispatchResult(it.id, DispatchOutcome.Confirmed("ok", false)) }
                },
                batchExecutor = if (useReceipts) null else BatchToolExecutor { _, batch, _ ->
                    enter(batch)
                    batch.map { ToolOutput(it.id, "ok") }
                })
            runner = ChatRunner(port, object : ConversationStore {
                override fun save(message: Message) {}
            }, BatteryTool { error("not sequential") }, options) {}
            val result = runner.run(start, emptyList())
            assertEquals(if (failAt == 0) RunStatus.COMPLETED else RunStatus.FAILED, result.status)
            assertEquals(if (failAt == 0) 1 else 0, entered)
            assertEquals(if (failAt == 0) listOf(true, false) else listOf(true), display)
            assertEquals(if (failAt == 0) 2 else failAt, writes.size)
            assertNull(runner.state().batchPreparationNs)
            assertFalse(runner.state().preparingBatch)
            assertTrue(runner.state().activeToolCalls.isEmpty())
        }
    }
}
