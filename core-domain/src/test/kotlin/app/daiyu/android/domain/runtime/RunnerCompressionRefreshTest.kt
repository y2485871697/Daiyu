package app.daiyu.android.domain.runtime

import app.daiyu.android.domain.*
import org.junit.Assert.*
import org.junit.Test

class RunnerCompressionRefreshTest {
    private val initial = Message(MessageId("assistant"), ConversationId("c"), RunId("r"),
        Message.ASSISTANT_ROLE, emptyList(), RunStatus.RUNNING)
    private fun user(id: String) = initial.copy(id = MessageId(id), role = Message.USER_ROLE,
        status = RunStatus.COMPLETED, blocks = listOf(MessageBlock.Text(id, id)))
    private data class Choice(val automatic: Boolean, val model: String)
    private class Store : AtomicRuntimeStore {
        val checkpoints = mutableListOf<RunCheckpoint>()
        override fun commitCheckpoint(checkpoint: RunCheckpoint) { checkpoints += checkpoint }
        override fun reconcileCheckpoint(checkpoint: RunCheckpoint) = error("no recovery")
    }
    private inner class Runtime(start: Choice, private val saved: () -> Choice,
        private val thresholdRead: () -> Unit = {}) : RunContextRuntime {
        val summaries = mutableListOf<Choice>()
        override val automatic = start.automatic
        override val windowTokens = 1000L
        override fun localTokens(history: List<Message>, tools: List<ToolDefinition>) = when {
            history.any { it.id == MessageId("summary") } -> 10L
            history.any { row -> row.blocks.any { it is MessageBlock.Tool } } -> 900L
            else -> 100L
        }
        override fun compressionSnapshot(): RunContextRuntime {
            val selected = saved()
            return object : RunContextRuntime {
                override val automatic = selected.automatic
                override val windowTokens = this@Runtime.windowTokens
                override val pressureThresholdTokens: Long get() { thresholdRead(); return 800L }
                override fun localTokens(history: List<Message>, tools: List<ToolDefinition>) =
                    this@Runtime.localTokens(history, tools)
                override fun compact(history: List<Message>, billedTokens: Long?, localTokens: Long,
                    request: RequestCheckpoint, observe: (ModelEvent.Usage) -> Unit,
                    admit: () -> Unit, cancelled: () -> Boolean): List<Message> {
                    summaries += selected
                    admit()
                    return listOf(user("summary")) + history.takeLast(1)
                }
            }
        }
        override fun compact(history: List<Message>, billedTokens: Long?, localTokens: Long,
            request: RequestCheckpoint, observe: (ModelEvent.Usage) -> Unit,
            admit: () -> Unit, cancelled: () -> Boolean): List<Message>? = error("stale run configuration")
    }
    private var toolFinished = false
    private fun toolModel() = ModelPort { object : ModelSession {
        override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
            if (!toolFinished) {
                sink(ModelEvent.ToolReady(ToolInvocation(ToolCallId("read"), "read", "{}")))
                sink(ModelEvent.Usage(800, 5))
            } else sink(ModelEvent.TextFinal("answer", "done"))
        }
        override fun cancel() {}
    } }
    private fun runner(model: ModelPort, runtime: RunContextRuntime, tool: () -> String) = ChatRunner(
        model, object : ConversationStore { override fun save(message: Message) {} }, BatteryTool { _ -> tool() },
        RunnerOptions(runtimeStore = Store(), contextRuntime = runtime)) {}

    @Test fun automaticSwitchIsReloadedAfterAToolInBothDirections() {
        for (initialAutomatic in listOf(false, true)) {
            toolFinished = false
            var saved = Choice(initialAutomatic, "old")
            val runtime = Runtime(saved, { saved })
            var tools = 0
            val result = runner(toolModel(), runtime) {
                tools++; toolFinished = true; saved = Choice(!initialAutomatic, "new"); "once"
            }.run(initial, listOf(user("source")))
            assertEquals(RunStatus.COMPLETED, result.status)
            assertEquals(1, tools)
            assertEquals(if (initialAutomatic) emptyList<Choice>() else listOf(Choice(true, "new")), runtime.summaries)
            assertEquals("once", result.blocks.filterIsInstance<MessageBlock.Tool>().single().result)
        }
    }

    @Test fun pressureDecisionAndCompactionKeepTheSameConfigurationSnapshot() {
        var saved = Choice(false, "old")
        val runtime = Runtime(saved, { saved }) { if (saved.automatic) saved = Choice(false, "later") }
        val result = runner(toolModel(), runtime) {
            toolFinished = true; saved = Choice(true, "selected"); "once"
        }.run(initial, listOf(user("source")))
        assertEquals(RunStatus.COMPLETED, result.status)
        assertEquals(listOf(Choice(true, "selected")), runtime.summaries)
        assertEquals(Choice(false, "later"), saved)
    }

    @Test fun initialCloudReceiptDoesNotRetainAnEmptyAssistantInCompactedHistory() {
        run {
            val store = Store()
            val tail = user("tail")
            var opens = 0
            var summaries = 0
            val runtime = object : RunContextRuntime {
                override val automatic = true
                override val windowTokens = 1000L
                override val pressureThresholdTokens = 800L
                override val initialMeter = ContextMeterCheckpoint(cloudInputTokens = 800)
                override fun localTokens(history: List<Message>, tools: List<ToolDefinition>) = 100L
                override fun compact(history: List<Message>, billedTokens: Long?, localTokens: Long,
                    request: RequestCheckpoint, observe: (ModelEvent.Usage) -> Unit,
                    admit: () -> Unit, cancelled: () -> Boolean): List<Message> {
                    assertEquals(listOf(user("source"), tail), history)
                    summaries++
                    admit()
                    return listOf(user("summary"), history.last())
                }
            }
            val model = ModelPort {
                opens++
                assertEquals(listOf(user("summary"), tail), it)
                object : ModelSession {
                    override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                        assertTrue(outputs.isEmpty())
                        sink(ModelEvent.TextFinal("answer", "done"))
                    }
                    override fun cancel() {}
                }
            }
            val result = ChatRunner(model, object : ConversationStore { override fun save(message: Message) {} },
                BatteryTool { error("overflow recovery cannot execute tools") },
                RunnerOptions(runtimeStore = store, contextRuntime = runtime)) {}
                .run(initial, listOf(user("source"), tail))
            assertEquals(result.error, RunStatus.COMPLETED, result.status)
            assertEquals(1, opens)
            assertEquals(1, summaries)
            val terminal = store.checkpoints.last()
            assertEquals(ExecutionPhase.TERMINAL, terminal.phase)
            assertEquals(1, terminal.context!!.compactions)
            assertEquals(listOf(user("summary"), tail), terminal.history.dropLast(1))
            val replies = terminal.history.filter { it.id == initial.id }
            assertEquals(1, replies.size)
            assertEquals(listOf(MessageBlock.Text("answer", "done")), replies.single().blocks)
        }
    }

    @Test fun manualCompressionReceivesNewConfigurationWhileAutomaticIsOff() {
        var saved = Choice(false, "old")
        val runtime = Runtime(saved, { saved })
        lateinit var active: ChatRunner
        var completed = 0
        active = runner(toolModel(), runtime) {
            toolFinished = true; saved = Choice(false, "manual-new")
            assertTrue(active.requestCompaction({ it }) { applied, error ->
                assertTrue(applied); assertNull(error); completed++
            })
            "once"
        }
        val result = active.run(initial, listOf(user("source")))
        assertEquals(RunStatus.COMPLETED, result.status)
        assertEquals(1, completed)
        assertEquals(listOf(Choice(false, "manual-new")), runtime.summaries)
    }

    @Test fun smallerWindowPreflightsOnlyTheFirstOpenAndNeverPublishesAnEstimate() {
        exerciseShrink(356_249, expectSummary = true)
        exerciseShrink(217_600, expectSummary = true)
        exerciseShrink(217_599, expectSummary = false)
        exerciseShrink(356_249, expectSummary = false, automatic = false)
        exerciseShrink(356_249, expectSummary = false, shrank = false)
    }

    @Test fun smallerWindowCannotOpenOnSummaryFailureOrAnOversizedCandidate() {
        exerciseShrink(420_827, expectSummary = true, candidateSize = null)
        exerciseShrink(420_827, expectSummary = true, candidateSize = 272_001)
    }

    private fun exerciseShrink(size: Long, expectSummary: Boolean, automatic: Boolean = true,
        shrank: Boolean = true, candidateSize: Long? = 40_000) {
        val store = Store()
        val history = listOf(user("source"), user("tail"))
        val compacted = listOf(user("summary"), history.last())
        val order = mutableListOf<String>()
        val runtime = object : RunContextRuntime {
            override val automatic = automatic
            override val windowTokens = 272_000L
            override fun localTokens(history: List<Message>, tools: List<ToolDefinition>) =
                if (history == compacted) checkNotNull(candidateSize) else size
            override fun compact(history: List<Message>, billedTokens: Long?, localTokens: Long,
                request: RequestCheckpoint, observe: (ModelEvent.Usage) -> Unit,
                admit: () -> Unit, cancelled: () -> Boolean): List<Message> {
                assertEquals(listOf(user("source"), user("tail")), history)
                assertNull(billedTokens)
                assertEquals(size, localTokens)
                order += "compact"
                admit()
                if (candidateSize == null) error("summary failed")
                return compacted
            }
        }
        val model = ModelPort { sent ->
            order += "open"
            assertEquals(if (expectSummary) compacted else history, sent)
            object : ModelSession {
                override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                    sink(ModelEvent.Usage(356_346, 87)) // rejected, never causes another summary
                    sink(ModelEvent.TextFinal("answer", "done"))
                }
                override fun cancel() {}
            }
        }
        val result = ChatRunner(model, object : ConversationStore { override fun save(message: Message) {} },
            BatteryTool { error("no tools") }, RunnerOptions(runtimeStore = store, contextRuntime = runtime,
                preflightSmallerWindow = shrank)) {}.run(initial, history)
        val failed = candidateSize == null || candidateSize > runtime.windowTokens
        assertEquals(if (failed) RunStatus.FAILED else RunStatus.COMPLETED, result.status)
        assertEquals(when { failed -> listOf("compact"); expectSummary -> listOf("compact", "open")
            else -> listOf("open") }, order)
        assertTrue(store.checkpoints.all { it.context?.meter?.cloudInputTokens == null &&
            it.context?.meter?.pressureTokens == null && it.context?.calibration == null })
        assertEquals(if (!failed && expectSummary) 1 else 0, store.checkpoints.last().context!!.compactions)
    }
}
