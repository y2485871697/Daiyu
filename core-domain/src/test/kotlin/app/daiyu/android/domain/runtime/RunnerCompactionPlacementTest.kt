package app.daiyu.android.domain.runtime

import app.daiyu.android.domain.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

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
    @Test fun failedCompressionStopsAtToolBoundaryWithoutReopeningOrReplaying() {
        for (manual in listOf(false, true)) verifyFailureAfterTool(manual)
    }

    private fun verifyFailureAfterTool(manual: Boolean) {
        var opens = 0; var nexts = 0; var tools = 0; var failures = 0; var finished = 0
        val sessionCancelled = CountDownLatch(1)
        val completions = mutableListOf<Pair<Boolean, String?>>()
        var capturedBoundary: Message? = null
        val checkpoints = mutableListOf<RunCheckpoint>()
        val runtime = object : RunContextRuntime {
            override val windowTokens = 1000L
            override fun localTokens(history: List<Message>, tools: List<ToolDefinition>) = 100L
            override fun beginCompaction(boundary: Message) { capturedBoundary = boundary }
            override fun compact(history: List<Message>, billedTokens: Long?, localTokens: Long,
                request: RequestCheckpoint, observe: (ModelEvent.Usage) -> Unit,
                admit: () -> Unit, cancelled: () -> Boolean): List<Message>? {
                admit(); observe(ModelEvent.Usage(40, 5)); throw ModelRequestException(ModelFailure.NETWORK)
            }
            override fun failed(reason: String) { failures++; assertEquals(ModelFailure.NETWORK.userMessage, reason) }
            override fun finishedCompaction() { finished++ }
        }
        val model = ModelPort {
            opens++
            object : ModelSession {
                override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                    nexts++
                    assertEquals(1, nexts)
                    sink(ModelEvent.TextFinal("before", "before failed compression"))
                    sink(ModelEvent.ToolReady(ToolInvocation(ToolCallId("read"), "read", "{}")))
                    sink(ModelEvent.Usage(900, 10))
                }
                override fun cancel() { sessionCancelled.countDown() }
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
                    if (manual) assertTrue(runner.requestCompaction { applied, reason ->
                        completions += applied to reason
                        assertFalse(runner.canAcceptCompactionRequest())
                    })
                })) {}
        val result = runner.run(initial, listOf(user))
        assertEquals(RunStatus.FAILED, result.status)
        assertEquals("上下文压缩失败，本轮已停止", result.error)
        assertEquals(1, opens); assertEquals(1, nexts); assertEquals(1, tools)
        assertTrue("session not cancelled", sessionCancelled.await(5, TimeUnit.SECONDS))
        assertEquals(1, failures); assertEquals(1, finished)
        if (manual) assertEquals(listOf(false to ModelFailure.NETWORK.userMessage), completions)
        else assertTrue(completions.isEmpty())
        val last = checkpoints.last()
        assertEquals(ExecutionPhase.TERMINAL, last.phase)
        assertEquals(result, last.message)
        assertEquals(1, last.usage.count { it.source == UsageRequestSource.SUMMARY })
        assertTrue(last.context!!.meter!!.cloudCompactionAttempted)
        assertNull(last.context!!.meter!!.pressureTokens)
        assertTrue(checkpoints.all { it.context?.compactions == 0 })
        assertEquals(capturedBoundary!!.blocks, result.blocks)
        assertEquals("done", result.blocks.filterIsInstance<MessageBlock.Tool>().single().result)
        assertEquals("before failed compression", result.blocks.filterIsInstance<MessageBlock.Text>().single().text)
    }

    @Test fun automaticFailureBeforeFirstRequestDoesNotOpenMainModel() {
        for (noRange in listOf(false, true)) {
            var opens = 0
            val failures = mutableListOf<String>()
            val runtime = object : RunContextRuntime {
                override val windowTokens = 1000L
                override val initialMeter = ContextMeterCheckpoint(cloudInputTokens = 900L)
                override fun localTokens(history: List<Message>, tools: List<ToolDefinition>) = 100L
                override fun compact(history: List<Message>, billedTokens: Long?, localTokens: Long,
                    request: RequestCheckpoint, observe: (ModelEvent.Usage) -> Unit,
                    admit: () -> Unit, cancelled: () -> Boolean): List<Message>? {
                    if (noRange) return null
                    admit(); error("摘要为空")
                }
                override fun failed(reason: String) { failures += reason }
            }
            val runner = ChatRunner(ModelPort { opens++; error("must not open") },
                object : ConversationStore { override fun save(message: Message) {} },
                BatteryTool { error("no tools") }, RunnerOptions(contextRuntime = runtime)) {}
            val result = runner.run(initial, listOf(user))
            assertEquals(RunStatus.FAILED, result.status)
            assertEquals(0, opens)
            assertEquals(listOf(if (noRange) "暂无可压缩的内容" else "摘要为空"), failures)
            assertFalse(runner.isCompacting())
        }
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
        assertEquals(RunStatus.FAILED, result.status); assertTrue(finished)
        assertTrue(checkpoints.all { it.context?.compactions == 0 })
        assertEquals("retained", result.blocks.filterIsInstance<MessageBlock.Text>().single().text)
    }
}
