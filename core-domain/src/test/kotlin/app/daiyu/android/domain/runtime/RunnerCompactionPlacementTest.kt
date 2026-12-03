package app.daiyu.android.domain.runtime

import app.daiyu.android.domain.*
import org.junit.Assert.*
import org.junit.Test

class RunnerCompactionPlacementTest {
    private val initial = Message(MessageId("assistant"), ConversationId("c"), RunId("r"),
        Message.ASSISTANT_ROLE, emptyList(), RunStatus.RUNNING)
    private val user = initial.copy(id = MessageId("user"), role = Message.USER_ROLE, status = RunStatus.COMPLETED,
        blocks = listOf(MessageBlock.Text("user", "original evidence")))
    @Test fun stoppedRunnerRejectsManualCompressionBeforeAnyWaitingCanBePublished() {
        var opened = 0
        val runtime = object : RunContextRuntime {
            override val windowTokens = 1000L
            override fun localTokens(history: List<Message>, tools: List<ToolDefinition>) = 0L
            override fun compact(history: List<Message>, billedTokens: Long?, localTokens: Long,
                request: RequestCheckpoint, observe: (ModelEvent.Usage) -> Unit,
                admit: () -> Unit, cancelled: () -> Boolean): List<Message>? = error("stopped runner must not compress")
        }
        val runner = ChatRunner(ModelPort { opened++; error("stopped runner must not reopen the model") },
            object : ConversationStore { override fun save(message: Message) {} }, BatteryTool { error("no tools") },
            RunnerOptions(contextRuntime = runtime)) {}
        runner.stop()
        assertFalse(runner.canAcceptCompactionRequest())
        var completed = false
        assertFalse(runner.requestCompaction { _, _ -> completed = true })
        assertFalse(completed)
        assertEquals(0, opened)
    }

    @Test fun boundaryIsCapturedAfterToolResultsAndActivityEndsOnlyAfterAcceptedCheckpoint() {
        val checkpoints = mutableListOf<RunCheckpoint>()
        var opens = 0; var nexts = 0; var tools = 0; var finished = false
        var capturedBoundary: Message? = null
        val runtime = object : RunContextRuntime {
            override val windowTokens = 1000L
            override fun localTokens(history: List<Message>, tools: List<ToolDefinition>) = 100L
            override fun beginCompaction(boundary: Message) {
                assertEquals(1, tools); assertEquals(1, nexts)
                assertTrue(boundary.historySegments.isNotEmpty())
                assertTrue(MessageHistory.expand(listOf(boundary)).last().blocks.any { it is MessageBlock.Tool && it.result == "done" })
                capturedBoundary = boundary
            }
            override fun compact(history: List<Message>, billedTokens: Long?, localTokens: Long,
                request: RequestCheckpoint, observe: (ModelEvent.Usage) -> Unit,
                admit: () -> Unit, cancelled: () -> Boolean): List<Message> {
                admit()
                return listOf(user.copy(id = MessageId("summary-one"))) + history.takeLast(1)
            }
            override fun finishedCompaction() {
                assertEquals(1, nexts)
                assertEquals(1, checkpoints.last().context!!.compactions)
                assertTrue(checkpoints.last().message.historySegments.isNotEmpty())
                finished = true
            }
        }
        val model = ModelPort {
            opens++
            if (opens > 1) assertTrue(finished)
            object : ModelSession {
                override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                    nexts++
                    if (nexts == 1) {
                        sink(ModelEvent.TextFinal("before", "before compression"))
                        sink(ModelEvent.ToolReady(ToolInvocation(ToolCallId("read"), "read", "{}")))
                        sink(ModelEvent.Usage(900, 10))
                    } else sink(ModelEvent.TextFinal("after", "after compression"))
                }
                override fun cancel() {}
            }
        }
        val store = object : AtomicRuntimeStore {
            override fun commitCheckpoint(checkpoint: RunCheckpoint) { checkpoints += checkpoint }
            override fun reconcileCheckpoint(checkpoint: RunCheckpoint) = error("no recovery")
        }
        lateinit var runner: ChatRunner
        runner = ChatRunner(model, object : ConversationStore { override fun save(message: Message) {} },
            BatteryTool { tools++; "done" }, RunnerOptions(runtimeStore = store, contextRuntime = runtime,
                onRequestCompletedBoundary = {
                    if (nexts == 1) assertTrue(runner.requestCompaction())
                })) {}
        val result = runner.run(initial, listOf(user))
        assertEquals(RunStatus.COMPLETED, result.status)
        assertTrue(finished); assertEquals(1, tools); assertEquals(2, nexts)
        assertEquals(MessageHistory.expand(listOf(capturedBoundary!!)), MessageHistory.expand(listOf(result)).take(1).map { it.copy(status = RunStatus.RUNNING) })
        val segments = MessageHistory.expand(listOf(result))
        assertEquals(2, segments.size)
        assertTrue(segments.first().blocks.any { it is MessageBlock.Text && it.text == "before compression" })
        assertTrue(segments.last().blocks.any { it is MessageBlock.Text && it.text == "after compression" })
    }
    @Test fun failedCompressionFreezesBoundaryAndReopensWithRetainedToolResultWithoutReexecutingIt() {
        var opens = 0; var nexts = 0; var tools = 0; var failures = 0; var finished = 0
        var capturedBoundary: Message? = null
        val checkpoints = mutableListOf<RunCheckpoint>()
        val runtime = object : RunContextRuntime {
            override val windowTokens = 1000L
            override fun localTokens(history: List<Message>, tools: List<ToolDefinition>) = 100L
            override fun beginCompaction(boundary: Message) { capturedBoundary = boundary }
            override fun compact(history: List<Message>, billedTokens: Long?, localTokens: Long,
                request: RequestCheckpoint, observe: (ModelEvent.Usage) -> Unit,
                admit: () -> Unit, cancelled: () -> Boolean): List<Message>? {
                admit(); throw ModelRequestException(ModelFailure.NETWORK)
            }
            override fun failed(reason: String) { failures++; assertEquals(ModelFailure.NETWORK.userMessage, reason) }
            override fun finishedCompaction() { finished++ }
        }
        val model = ModelPort { history ->
            opens++
            if (opens == 2) {
                assertEquals(1, failures); assertEquals(1, finished)
                assertEquals(1, history.flatMap { it.blocks }.filterIsInstance<MessageBlock.Tool>().count { it.result == "done" })
            }
            object : ModelSession {
                override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                    nexts++
                    assertTrue(outputs.isEmpty()) // The reopened history contains the confirmed tool result.
                    if (nexts == 1) {
                        sink(ModelEvent.TextFinal("before", "before failed compression"))
                        sink(ModelEvent.ToolReady(ToolInvocation(ToolCallId("read"), "read", "{}")))
                        sink(ModelEvent.Usage(900, 10))
                    } else sink(ModelEvent.TextFinal("after", "after failed compression"))
                }
                override fun cancel() {}
            }
        }
        val store = object : AtomicRuntimeStore {
            override fun commitCheckpoint(checkpoint: RunCheckpoint) { checkpoints += checkpoint }
            override fun reconcileCheckpoint(checkpoint: RunCheckpoint) = error("no recovery")
        }
        lateinit var runner: ChatRunner
        runner = ChatRunner(model, object : ConversationStore { override fun save(message: Message) {} },
            BatteryTool { tools++; "done" }, RunnerOptions(runtimeStore = store, contextRuntime = runtime,
                onRequestCompletedBoundary = {
                    if (nexts == 1) assertTrue(runner.requestCompaction())
                })) {}
        val result = runner.run(initial, listOf(user))
        assertEquals(RunStatus.COMPLETED, result.status)
        assertEquals(2, opens); assertEquals(2, nexts); assertEquals(1, tools)
        assertEquals(1, failures); assertEquals(1, finished)
        assertTrue(checkpoints.last().context!!.meter!!.cloudCompactionAttempted)
        assertNull(checkpoints.last().context!!.meter!!.pressureTokens)
        assertTrue(checkpoints.all { it.context?.compactions == 0 })
        val segments = MessageHistory.expand(listOf(result))
        assertEquals(2, segments.size)
        assertEquals(MessageHistory.expand(listOf(capturedBoundary!!)).single().blocks, segments.first().blocks)
        assertTrue(segments.first().blocks.any { it is MessageBlock.Text && it.text == "before failed compression" })
        assertTrue(segments.last().blocks.any { it is MessageBlock.Text && it.text == "after failed compression" })
    }

    @Test fun failedCandidateStillClosesActivityWithoutPublishingSuccessfulCompaction() {
        var began = false; var failed = false; var finished = false
        val runtime = object : RunContextRuntime {
            override val windowTokens = 1000L
            override fun localTokens(history: List<Message>, tools: List<ToolDefinition>) = 100L
            override fun beginCompaction(boundary: Message) { began = true }
            override fun compact(history: List<Message>, billedTokens: Long?, localTokens: Long,
                request: RequestCheckpoint, observe: (ModelEvent.Usage) -> Unit,
                admit: () -> Unit, cancelled: () -> Boolean): List<Message>? = error("invalid candidate")
            override fun failed(reason: String) { assertTrue(began); failed = true }
            override fun finishedCompaction() { assertTrue(failed); finished = true }
        }
        val checkpoints = mutableListOf<RunCheckpoint>()
        val store = object : AtomicRuntimeStore {
            override fun commitCheckpoint(checkpoint: RunCheckpoint) { checkpoints += checkpoint }
            override fun reconcileCheckpoint(checkpoint: RunCheckpoint) = error("no recovery")
        }
        val model = ModelPort { object : ModelSession {
            override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                sink(ModelEvent.TextFinal("answer", "retained")); sink(ModelEvent.Usage(900, 10))
            }
            override fun cancel() {}
        } }
        lateinit var runner: ChatRunner
        runner = ChatRunner(model, object : ConversationStore { override fun save(message: Message) {} },
            BatteryTool { error("no tools") }, RunnerOptions(runtimeStore = store, contextRuntime = runtime,
                onRequestCompletedBoundary = { assertTrue(runner.requestCompaction()) })) {}
        val result = runner.run(initial, listOf(user))
        assertEquals(RunStatus.COMPLETED, result.status); assertTrue(finished)
        assertTrue(checkpoints.all { it.context?.compactions == 0 })
        assertEquals("retained", result.blocks.filterIsInstance<MessageBlock.Text>().single().text)
    }
}
