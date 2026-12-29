package app.daiyu.android.domain.runtime

import app.daiyu.android.domain.*
import org.junit.Assert.*
import org.junit.Test

class RunnerContextRuntimeTest {
    private val initial = Message(MessageId("assistant"), ConversationId("c"), RunId("r"),
        "assistant", emptyList(), RunStatus.RUNNING)
    private fun user(id: String, text: String) = initial.copy(id = MessageId(id), role = "user",
        status = RunStatus.COMPLETED, blocks = listOf(MessageBlock.Text(id, text)))
    private class Store : AtomicRuntimeStore {
        val snapshots = mutableListOf<RunCheckpoint>()
        override fun commitCheckpoint(checkpoint: RunCheckpoint) { snapshots += checkpoint }
        override fun reconcileCheckpoint(checkpoint: RunCheckpoint) = error("no recovery")
    }
    @Test fun reopenedSessionKeepsItsPreparedPolicyThroughItsFirstNext() {
        var configured = "a"; var prepared = ""; var opens = 0; var tools = 0
        val runtime = object : RunContextRuntime {
            override val windowTokens = 272000L
            override val pressureThresholdTokens = 999999L
            override fun headerIdentity(tools: List<ToolDefinition>) = prepared
            override fun localTokens(history: List<Message>, tools: List<ToolDefinition>) = 10L
            override fun compact(history: List<Message>, billedTokens: Long?, localTokens: Long,
                request: RequestCheckpoint, observe: (ModelEvent.Usage) -> Unit,
                admit: () -> Unit, cancelled: () -> Boolean): List<Message>? = null
        }
        val model = object : ModelPort {
            override fun prepareRequest() { prepared = configured }
            override fun open(history: List<Message>): ModelSession {
                val selected = prepared; val index = ++opens
                if (index == 2) configured = "c"
                return object : RequestRebindingModelSession {
                    override fun needsRebind() = selected != configured
                    override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                        assertEquals(selected, prepared)
                        if (index == 1) {
                            configured = "b"
                            sink(ModelEvent.ToolReady(ToolInvocation(ToolCallId("read"), "read", "{}")))
                        } else sink(ModelEvent.TextFinal("answer", "done"))
                    }
                    override fun cancel() {}
                }
            }
        }
        val result = ChatRunner(model, object : ConversationStore { override fun save(message: Message) {} },
            BatteryTool { tools++; "once" }, RunnerOptions(contextRuntime = runtime)) {}.run(initial, listOf(user("u", "task")))
        assertEquals(RunStatus.COMPLETED, result.status)
        assertEquals(2, opens); assertEquals(1, tools); assertEquals("b", prepared)
    }

    @Test fun selectionChangeDuringPreparationSealsCompletedToolsBeforeOpeningTheNewModel() {
        var prepared = "a"; var preparations = 0; var opens = 0; var sends = 0; var tools = 0
        val runtime = object : RunContextRuntime {
            override val automatic = false
            override val windowTokens = 272000L
            override fun headerIdentity(tools: List<ToolDefinition>) = prepared
            override fun localTokens(history: List<Message>, tools: List<ToolDefinition>) = 10L
            override fun compact(history: List<Message>, billedTokens: Long?, localTokens: Long,
                request: RequestCheckpoint, observe: (ModelEvent.Usage) -> Unit,
                admit: () -> Unit, cancelled: () -> Boolean): List<Message>? = null
        }
        val model = object : ModelPort {
            override fun prepareRequest() { if (++preparations == 2) prepared = "b" }
            override fun open(history: List<Message>): ModelSession {
                val selected = prepared; val index = ++opens
                if (index == 2) {
                    val calls = MessageHistory.expand(history).flatMap { it.blocks }.filterIsInstance<MessageBlock.Tool>()
                    assertEquals("once", calls.single().result)
                    assertEquals(ToolCallId("read"), calls.single().invocation.id)
                }
                return object : RequestRebindingModelSession {
                    override fun needsRebind() = selected != prepared
                    override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                        if (selected != prepared) throw ModelPreparationChangedException()
                        sends++
                        assertTrue(outputs.isEmpty())
                        if (index == 1) sink(ModelEvent.ToolReady(ToolInvocation(ToolCallId("read"), "read", "{}")))
                        else sink(ModelEvent.TextFinal("answer", "done"))
                    }
                    override fun cancel() {}
                }
            }
        }
        val result = ChatRunner(model, object : ConversationStore { override fun save(message: Message) {} },
            BatteryTool { tools++; "once" }, RunnerOptions(contextRuntime = runtime)) {}.run(initial, listOf(user("u", "task")))
        assertEquals(RunStatus.COMPLETED, result.status)
        assertEquals(2, opens); assertEquals(2, sends); assertEquals(1, tools)
    }

    @Test fun reopenedSessionKeepsItsFirstNextAcrossAnExplicitBoundaryPause() {
        var configured = "a"; var prepared = ""; var opens = 0
        val pauseOnce = java.util.concurrent.atomic.AtomicBoolean()
        val paused = java.util.concurrent.CountDownLatch(1)
        lateinit var runner: ChatRunner
        val runtime = object : RunContextRuntime {
            override val automatic: Boolean get() {
                if (opens == 2 && pauseOnce.compareAndSet(false, true)) assertTrue(runner.pause())
                return false
            }
            override val windowTokens = 272000L
            override fun headerIdentity(tools: List<ToolDefinition>) = prepared
            override fun localTokens(history: List<Message>, tools: List<ToolDefinition>) = 10L
            override fun compact(history: List<Message>, billedTokens: Long?, localTokens: Long,
                request: RequestCheckpoint, observe: (ModelEvent.Usage) -> Unit,
                admit: () -> Unit, cancelled: () -> Boolean): List<Message>? = null
        }
        val store = object : AtomicRuntimeStore {
            override fun commitCheckpoint(checkpoint: RunCheckpoint) {
                if (checkpoint.phase == ExecutionPhase.PAUSED) paused.countDown()
            }
            override fun reconcileCheckpoint(checkpoint: RunCheckpoint) = error("no recovery")
        }
        val model = object : ModelPort {
            override fun prepareRequest() { prepared = configured }
            override fun open(history: List<Message>): ModelSession {
                val selected = prepared; val index = ++opens
                return object : RequestRebindingModelSession {
                    override fun needsRebind() = selected != configured
                    override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                        assertEquals(selected, prepared)
                        if (index == 1) {
                            configured = "b"
                            sink(ModelEvent.ToolReady(ToolInvocation(ToolCallId("read"), "read", "{}")))
                        } else {
                            assertEquals("b", selected)
                            sink(ModelEvent.TextFinal("answer", "done"))
                        }
                    }
                    override fun cancel() {}
                }
            }
        }
        runner = ChatRunner(model, object : ConversationStore { override fun save(message: Message) {} },
            BatteryTool { "once" }, RunnerOptions(runtimeStore = store, contextRuntime = runtime)) {}
        val result = java.util.concurrent.FutureTask { runner.run(initial, listOf(user("u", "task"))) }
        val worker = Thread(result); worker.start()
        try {
            assertTrue(paused.await(5, java.util.concurrent.TimeUnit.SECONDS))
            configured = "c"
            assertTrue(runner.resume())
            assertEquals(RunStatus.COMPLETED, result.get(5, java.util.concurrent.TimeUnit.SECONDS).status)
            assertEquals(2, opens); assertEquals("b", prepared)
        } finally { runner.stop(); worker.join(5000) }
    }

    @Test fun realUsageCompactsWithinToolRunWithNoLocalCalibrationAndNoOutputReplay() {
        val store = Store(); var opens = 0; var tools = 0; var summaries = 0
        val imageBoundaries = mutableListOf<Pair<FileImageBatchBoundary, Int>>()
        val diagnostics = object : RunDiagnostics {
            override fun begin(stage: RunDiagnosticStage) = RunDiagnosticSpan { }
            override fun fileImageBatchLeftPending(boundary: FileImageBatchBoundary, count: Int) {
                imageBoundaries += boundary to count
            }
        }
        val waitingBoundaries = mutableListOf<Message>()
        var waitingCleared = 0
        var compactionFinished = 0
        val retained = user("summary", "short")
        val runtime = object : RunContextRuntime {
            override val windowTokens = 1000L
            override val pressureThresholdTokens = 800L
            override fun headerIdentity(tools: List<ToolDefinition>) = "test-header"
            override fun waitingForCompaction(boundary: Message) {
                assertEquals(0, tools); assertEquals(0, summaries)
                waitingBoundaries += boundary
            }
            override fun clearCompactionWaiting() {
                assertEquals(1, tools); assertEquals(1, summaries)
                waitingCleared++
            }
            override fun finishedCompaction() {
                assertEquals(1, tools); assertEquals(1, summaries)
                compactionFinished++
            }
            override fun localTokens(history: List<Message>, tools: List<ToolDefinition>) =
                history.sumOf { 10L + it.blocks.size * 10L }
            override fun compact(history: List<Message>, billedTokens: Long?, localTokens: Long,
                request: RequestCheckpoint, observe: (ModelEvent.Usage) -> Unit,
                admit: () -> Unit, cancelled: () -> Boolean): List<Message>? {
                if (history.firstOrNull() == retained) return null
                summaries++
                assertTrue(history.any { row -> row.blocks.any { it is MessageBlock.Tool && it.result == "done" } })
                assertNull(store.snapshots.last().context!!.calibration)
                assertEquals(900L, billedTokens)
                assertEquals(0L, localTokens)
                admit()
                assertEquals(request, store.snapshots.last().context!!.summaries.single())
                observe(ModelEvent.Usage(40, 5))
                return listOf(retained) + history.takeLast(1)
            }
        }
        val model = ModelPort { history ->
            opens++
            if (opens == 2) assertEquals(retained, history.first())
            object : ModelSession {
                override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                    assertTrue(outputs.isEmpty())
                    sink(ModelEvent.InputEstimate(100))
                    if (tools == 0) {
                        sink(ModelEvent.ToolReady(ToolInvocation(ToolCallId("call"), "read_image", "{}")))
                        sink(ModelEvent.Usage(900, 10))
                    } else sink(ModelEvent.TextFinal("end", "answer"))
                }
                override fun cancel() {}
            }
        }
        val runner = ChatRunner(model, object : ConversationStore { override fun save(message: Message) {} },
            BatteryTool { tools++; "done" }, RunnerOptions(runtimeStore = store, contextRuntime = runtime, diagnostics = diagnostics)) {}
        val result = runner.run(initial, listOf(user("u", "long source")))
        assertEquals(RunStatus.COMPLETED, result.status)
        assertEquals(1, tools); assertEquals(1, summaries); assertEquals(2, opens)
        assertEquals(listOf(FileImageBatchBoundary.COMPACTION to 1), imageBoundaries)
        assertEquals(1, waitingBoundaries.size)
        assertEquals(1, waitingCleared)
        assertEquals(1, compactionFinished)
        assertTrue(waitingBoundaries.single().blocks.any { it is MessageBlock.Tool })
        assertTrue(result.blocks.any { it is MessageBlock.Tool && it.result == "done" })
        val last = store.snapshots.last()
        assertEquals(retained, last.history.first())
        assertEquals(1, last.usage.count { it.source == UsageRequestSource.SUMMARY })
        assertEquals(1, last.context!!.summaries.size)
    }
    @Test fun wireEstimateAndOutputOnlyUsageDoNotReplaceCanonicalInputPressure() {
        val store = Store(); var compact = 0
        val runtime = object : RunContextRuntime {
            override val windowTokens = 1000L
            override fun localTokens(history: List<Message>, tools: List<ToolDefinition>) = 100L
            override fun compact(history: List<Message>, billedTokens: Long?, localTokens: Long,
                request: RequestCheckpoint, observe: (ModelEvent.Usage) -> Unit,
                admit: () -> Unit, cancelled: () -> Boolean): List<Message>? { compact++; return null }
        }
        val model = ModelPort { object : ModelSession {
            override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                sink(ModelEvent.InputEstimate(9000)); sink(ModelEvent.Usage(null, 1000))
                sink(ModelEvent.TextFinal("t", "answer"))
            }
            override fun cancel() {}
        } }
        val result = ChatRunner(model, object : ConversationStore { override fun save(message: Message) {} },
            BatteryTool { "unused" }, RunnerOptions(runtimeStore = store, contextRuntime = runtime)) {}.run(initial, emptyList())
        assertEquals(RunStatus.COMPLETED, result.status); assertEquals(0, compact)
        assertNull(store.snapshots.last().context!!.calibration)
    }
    @Test fun failedFinalCompactionRetainsLatestCloudCorrection() {
        for (correction in listOf<Long?>(900L, 100L, null)) {
            val store = Store(); var compact = 0; var failures = 0; var opens = 0
            val runtime = object : RunContextRuntime {
                override val windowTokens = 1000L
                override fun failed(reason: String) {
                    assertEquals("暂无可压缩的内容", reason); failures++
                }
                override fun localTokens(history: List<Message>, tools: List<ToolDefinition>) = 100L
                override fun compact(history: List<Message>, billedTokens: Long?, localTokens: Long,
                    request: RequestCheckpoint, observe: (ModelEvent.Usage) -> Unit,
                    admit: () -> Unit, cancelled: () -> Boolean): List<Message>? { compact++; return null }
            }
            val model = ModelPort { opens++; object : ModelSession {
                override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                    sink(ModelEvent.InputEstimate(100)); sink(ModelEvent.Usage(900, 10)); sink(ModelEvent.Usage(correction, 10))
                    sink(ModelEvent.TextFinal("t", "answer"))
                }
                override fun cancel() {}
            } }
            val result = ChatRunner(model, object : ConversationStore { override fun save(message: Message) {} },
                BatteryTool { "unused" }, RunnerOptions(runtimeStore = store, contextRuntime = runtime)) {}.run(initial, emptyList())
            assertEquals(RunStatus.FAILED, result.status); assertEquals(1, compact)
            assertEquals(1, failures); assertEquals(1, opens)
            assertEquals(correction, store.snapshots.last().usage.single().snapshot.inputTokens)
            assertEquals(correction ?: 900L, store.snapshots.last().context!!.meter!!.cloudInputTokens)
            assertNull(store.snapshots.last().context!!.meter!!.pressureTokens)
            assertNull(store.snapshots.last().context!!.pressure)
        }
    }

    @Test fun finalReplyCompactsAndCommitsWithoutAnotherMainModelRequest() {
        val store = Store(); var opens = 0; var summaries = 0
        val marker = user("summary", "short")
        val runtime = object : RunContextRuntime {
            override val windowTokens = 1000L
            override val pressureThresholdTokens = 800L
            override fun localTokens(history: List<Message>, tools: List<ToolDefinition>) = 100L
            override fun compact(history: List<Message>, billedTokens: Long?, localTokens: Long,
                request: RequestCheckpoint, observe: (ModelEvent.Usage) -> Unit,
                admit: () -> Unit, cancelled: () -> Boolean): List<Message> {
                summaries++
                assertTrue(history.last().blocks.any { it is MessageBlock.Text && it.text == "answer" })
                admit(); observe(ModelEvent.Usage(30, 4))
                return listOf(marker) + history.takeLast(1)
            }
        }
        val model = ModelPort { opens++; object : ModelSession {
            override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                sink(ModelEvent.TextFinal("t", "answer")); sink(ModelEvent.Usage(800, 10))
            }
            override fun cancel() {}
        } }
        val result = ChatRunner(model, object : ConversationStore { override fun save(message: Message) {} },
            BatteryTool { error("unexpected tool") }, RunnerOptions(runtimeStore = store, contextRuntime = runtime)) {}
            .run(initial, listOf(user("source", "original")))
        assertEquals(RunStatus.COMPLETED, result.status)
        assertEquals(1, summaries); assertEquals(1, opens)
        assertEquals(1, store.snapshots.last().context!!.compactions)
        assertEquals(marker, store.snapshots.last().history.first())
    }

    @Test fun belowThresholdAndImplausibleCloudReceiptsNeverCreatePressure() {
        for (receipt in listOf(ModelEvent.Usage(799, 1000), ModelEvent.Usage(1301, 10),
                ModelEvent.Usage(inputTokens = 1200, outputTokens = 10, cachedTokens = 1100))) {
            val store = Store(); var summaries = 0
            val runtime = object : RunContextRuntime {
                override val windowTokens = 1000L
                override fun localTokens(history: List<Message>, tools: List<ToolDefinition>) = 100L
                override fun compact(history: List<Message>, billedTokens: Long?, localTokens: Long,
                    request: RequestCheckpoint, observe: (ModelEvent.Usage) -> Unit,
                    admit: () -> Unit, cancelled: () -> Boolean): List<Message>? { summaries++; return null }
            }
            val model = ModelPort { object : ModelSession {
                override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                    sink(ModelEvent.InputEstimate(900)); sink(receipt); sink(ModelEvent.TextFinal("text", "answer"))
                }
                override fun cancel() {}
            } }
            val result = ChatRunner(model, object : ConversationStore { override fun save(message: Message) {} },
                BatteryTool { "unused" }, RunnerOptions(runtimeStore = store, contextRuntime = runtime)) {}.run(initial, emptyList())
            assertEquals(RunStatus.COMPLETED, result.status)
            assertEquals(0, summaries)
            assertNull(store.snapshots.last().context!!.pressure)
        }
    }

    @Test fun reportedZeroIsKnownButInvalidCloudSnapshotDoesNotOverwriteAcceptedInput() {
        for ((receipt, expected) in listOf(0L to 0L, 1301L to 700L, 1200L to 1200L)) {
            val store = Store()
            val runtime = object : RunContextRuntime {
                override val windowTokens = 1000L
                override fun localTokens(history: List<Message>, tools: List<ToolDefinition>) = 100L
                override fun compact(history: List<Message>, billedTokens: Long?, localTokens: Long,
                    request: RequestCheckpoint, observe: (ModelEvent.Usage) -> Unit,
                    admit: () -> Unit, cancelled: () -> Boolean): List<Message>? = null
            }
            val model = ModelPort { object : ModelSession {
                override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                    sink(ModelEvent.InputEstimate(100)); sink(ModelEvent.Usage(700, 10)); sink(ModelEvent.Usage(receipt, 10))
                    sink(ModelEvent.TextFinal("text", "answer"))
                }
                override fun cancel() {}
            } }
            val result = ChatRunner(model, object : ConversationStore { override fun save(message: Message) {} },
                BatteryTool { "unused" }, RunnerOptions(runtimeStore = store, contextRuntime = runtime)) {}.run(initial, emptyList())
            // Only 1200 is accepted above the threshold; the fixture has no compressible range.
            assertEquals(if (receipt == 1200L) RunStatus.FAILED else RunStatus.COMPLETED, result.status)
            assertEquals(expected, store.snapshots.last().context!!.meter!!.cloudInputTokens)
        }
    }

    @Test fun reconnectRetainsCloudPressureWithoutRecreatingLocalAnchors() {
        val store = Store(); var opens = 0; var nexts = 0; var resumes = 0; var summaries = 0
        lateinit var original: RequestCheckpoint
        val checkedStore = object : AtomicRuntimeStore {
            override fun commitCheckpoint(checkpoint: RunCheckpoint) {
                checkpoint.context?.let { state ->
                    listOfNotNull(state.input?.request, state.calibration?.request, state.pressure)
                        .forEach { require(it in checkpoint.usageRequests) }
                }
                store.commitCheckpoint(checkpoint)
            }
            override fun reconcileCheckpoint(checkpoint: RunCheckpoint): RunCheckpoint = error("no recovery")
        }
        fun assertAnchors(checkpoint: RunCheckpoint, request: RequestCheckpoint) {
            val state = checkNotNull(checkpoint.context)
            assertNull(state.input); assertNull(state.calibration)
            assertEquals(900L, state.meter!!.cloudInputTokens)
            assertNull(state.pressure)
            assertEquals(listOf(request), checkpoint.usageRequests)
        }
        val runtime = object : RunContextRuntime {
            override val windowTokens = 1000L
            override fun localTokens(history: List<Message>, tools: List<ToolDefinition>) = 70L
            override fun compact(history: List<Message>, billedTokens: Long?, localTokens: Long,
                request: RequestCheckpoint, observe: (ModelEvent.Usage) -> Unit,
                admit: () -> Unit, cancelled: () -> Boolean): List<Message>? { summaries++; return null }
        }
        val model = ModelPort {
            opens++
            object : ResumableModelSession {
                override val canResume = true
                override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                    nexts++; assertTrue(outputs.isEmpty())
                    original = checkNotNull(store.snapshots.last().request)
                    assertEquals(RequestOperation.NEXT, original.operation)
                    sink(ModelEvent.InputEstimate(100)); sink(ModelEvent.Usage(900, 10))
                    assertAnchors(store.snapshots.last(), original)
                    throw ModelRequestException(ModelFailure.NETWORK)
                }
                override fun resume(sink: (ModelEvent) -> Unit) {
                    resumes++
                    val admitted = store.snapshots.last(); val resumed = checkNotNull(admitted.request)
                    assertEquals(ExecutionPhase.STREAMING, admitted.phase); assertTrue(admitted.requestUnconfirmed)
                    assertEquals(RequestOperation.RESUME, resumed.operation)
                    assertEquals(original.requestId, resumed.requestId); assertEquals(original.owner, resumed.owner)
                    assertNotEquals(original.attemptId, resumed.attemptId); assertAnchors(admitted, resumed)
                    sink(ModelEvent.Usage(100, 12))
                    assertNull(store.snapshots.last().context!!.pressure)
                    sink(ModelEvent.TextFinal("answer", "ok"))
                }
                override fun cancel() {}
            }
        }
        val result = ChatRunner(model, object : ConversationStore {
            override fun save(message: Message) = error("atomic only")
        }, BatteryTool { error("no tools") }, RunnerOptions(reconnect = ReconnectPolicy(1),
            runtimeStore = checkedStore, contextRuntime = runtime)) {}.run(initial, emptyList())
        assertEquals(RunStatus.FAILED, result.status)
        assertEquals("ok", result.blocks.filterIsInstance<MessageBlock.Text>().single().text)
        assertEquals(1, opens); assertEquals(1, nexts); assertEquals(1, resumes)
        assertTrue(store.snapshots.any { it.phase == ExecutionPhase.RECONNECTING })
        val last = store.snapshots.last(); val request = checkNotNull(last.request)
        assertEquals(ExecutionPhase.TERMINAL, last.phase); assertFalse(last.requestUnconfirmed)
        assertEquals(RequestOperation.RESUME, request.operation)
        assertNull(last.context!!.calibration)
        assertEquals(100L, last.context!!.meter!!.cloudInputTokens)
        assertNull(last.context!!.pressure)
        assertEquals(1, summaries) // Accepted pressure survives resume and is handled once at completion.
        assertTrue(last.context!!.meter!!.cloudCompactionAttempted)
        assertNull(last.context!!.meter!!.pressureTokens)
        assertEquals(RequestUsageCheckpoint(request, ModelEvent.Usage(100, 12)), last.usage.single())
    }
    @Test fun manualCompressionIsDeferredPastToolsAndBeforeReopenEvenWithSupplementAndAutoDisabled() {
        val store = Store(); var opens = 0; var tools = 0; var compactions = 0; var completed = 0
        lateinit var runner: ChatRunner
        val marker = user("summary", "retained")
        val runtime = object : RunContextRuntime {
            override val automatic = false
            override val windowTokens = 1000L
            override fun localTokens(history: List<Message>, tools: List<ToolDefinition>) = 100L
            override fun compact(history: List<Message>, billedTokens: Long?, localTokens: Long,
                request: RequestCheckpoint, observe: (ModelEvent.Usage) -> Unit,
                admit: () -> Unit, cancelled: () -> Boolean): List<Message> {
                assertEquals(1, tools); assertEquals(1, opens)
                assertTrue(history.any { it.id == MessageId("supplement") })
                assertTrue(history.any { row -> row.blocks.any { it is MessageBlock.Tool && it.result == "done" } })
                admit(); observe(ModelEvent.Usage(10, 4)); compactions++
                return listOf(marker) + history.takeLast(1)
            }
        }
        val model = ModelPort { history ->
            opens++
            if (opens == 2) { assertEquals(1, compactions); assertEquals(marker, history.first()) }
            object : ModelSession {
                override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                    sink(ModelEvent.InputEstimate(100)); sink(ModelEvent.Usage(900, 1))
                    if (tools == 0) sink(ModelEvent.ToolReady(ToolInvocation(ToolCallId("call"), "read", "{}")))
                    else sink(ModelEvent.TextFinal("answer", "ok"))
                }
                override fun cancel() {}
            }
        }
        runner = ChatRunner(model, object : ConversationStore { override fun save(message: Message) {} },
            BatteryTool {
                assertTrue(runner.requestCompaction({ runtime }) { applied, error ->
                    assertTrue(applied); assertNull(error); completed++
                })
                assertEquals(0, compactions)
                assertTrue(runner.supplement(user("supplement", "also keep this")))
                tools++; "done"
            }, RunnerOptions(runtimeStore = store, contextRuntime = runtime)) {}
        assertEquals(RunStatus.COMPLETED, runner.run(initial, listOf(user("old", "history"))).status)
        assertEquals(2, opens); assertEquals(1, compactions); assertEquals(1, completed)
    }

    @Test fun stopSettlesQueuedManualCompressionExactlyOnceWithoutOpeningSummary() {
        var summaries = 0; var completions = 0
        lateinit var runner: ChatRunner
        val runtime = object : RunContextRuntime {
            override val windowTokens = 1000L
            override fun localTokens(history: List<Message>, tools: List<ToolDefinition>) = 100L
            override fun compact(history: List<Message>, billedTokens: Long?, localTokens: Long,
                request: RequestCheckpoint, observe: (ModelEvent.Usage) -> Unit,
                admit: () -> Unit, cancelled: () -> Boolean): List<Message>? { summaries++; return null }
        }
        val model = ModelPort { object : ModelSession {
            override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                sink(ModelEvent.ToolReady(ToolInvocation(ToolCallId("call"), "read", "{}")))
            }
            override fun cancel() {}
        } }
        runner = ChatRunner(model, object : ConversationStore { override fun save(message: Message) {} }, BatteryTool {
            assertTrue(runner.requestCompaction({ summaries++; runtime }) { applied, _ ->
                assertFalse(applied); completions++; error("observer failure")
            }); runner.stop(); "done"
        }, RunnerOptions(runtimeStore = Store(), contextRuntime = runtime)) {}
        assertEquals(RunStatus.STOPPED, runner.run(initial, emptyList()).status)
        assertEquals(0, summaries); assertEquals(1, completions)
    }

    @Test fun swallowedSummaryAdmissionFailureStillStopsFurtherWritesAndRequests() {
        var commits = 0; var failedAt = -1; var opens = 0
        val store = object : AtomicRuntimeStore {
            override fun commitCheckpoint(checkpoint: RunCheckpoint) {
                commits++
                if (checkpoint.context?.summaries?.isNotEmpty() == true) {
                    failedAt = commits; error("disk failure")
                }
            }
            override fun reconcileCheckpoint(checkpoint: RunCheckpoint): RunCheckpoint = error("no recovery")
        }
        lateinit var runner: ChatRunner
        val runtime = object : RunContextRuntime {
            override val automatic = false
            override val windowTokens = 1000L
            override fun localTokens(history: List<Message>, tools: List<ToolDefinition>) = 100L
            override fun compact(history: List<Message>, billedTokens: Long?, localTokens: Long,
                request: RequestCheckpoint, observe: (ModelEvent.Usage) -> Unit,
                admit: () -> Unit, cancelled: () -> Boolean): List<Message> {
                try { admit() } catch (_: PersistenceException) {}
                return listOf(user("forged", "must not apply"))
            }
        }
        runner = ChatRunner(ModelPort { opens++; object : ModelSession {
            override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                assertTrue(runner.requestCompaction({ runtime }))
                sink(ModelEvent.TextFinal("answer", "ok"))
            }
            override fun cancel() {}
        } }, object : ConversationStore { override fun save(message: Message) {} }, BatteryTool { "unused" },
            RunnerOptions(runtimeStore = store, contextRuntime = runtime)) {}
        val result = runner.run(initial, emptyList())
        assertEquals(RunStatus.FAILED, result.status)
        assertTrue(failedAt > 0); assertEquals(failedAt, commits); assertEquals(1, opens)
    }

    @Test fun growingLocalEstimateDoesNotPauseOrReplayTools() {
        for (calibrated in listOf(false, true)) {
            val store = Store(); var nexts = 0; var tools = 0
            val runtime = object : RunContextRuntime {
                override val automatic = false
                override val windowTokens = 272000L
                override fun localTokens(history: List<Message>, tools: List<ToolDefinition>) = 280000L
                override fun compact(history: List<Message>, billedTokens: Long?, localTokens: Long,
                    request: RequestCheckpoint, observe: (ModelEvent.Usage) -> Unit,
                    admit: () -> Unit, cancelled: () -> Boolean): List<Message>? = error("automatic disabled")
            }
            val result = ChatRunner(ModelPort { object : ModelSession {
                override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                    if (++nexts == 1) {
                        sink(ModelEvent.InputEstimate(240000)); if (calibrated) sink(ModelEvent.Usage(240000, 1))
                        sink(ModelEvent.ToolReady(ToolInvocation(ToolCallId("once"), "read", "{}")))
                    } else { assertEquals("done", outputs.single().output); sink(ModelEvent.TextFinal("answer", "continued")) }
                }
                override fun cancel() {}
            } }, object : ConversationStore { override fun save(message: Message) {} }, BatteryTool { tools++; "done" },
                RunnerOptions(runtimeStore = store, contextRuntime = runtime)) {}.run(initial, listOf(user("old", "source")))
            assertEquals(RunStatus.COMPLETED, result.status); assertEquals(2, nexts); assertEquals(1, tools)
            assertTrue(store.snapshots.all { it.context?.capacity == null && it.phase != ExecutionPhase.PAUSED })
        }
    }

    @Test fun nonCompactableRuntimeDoesNotBlockOnLocalCapacityEstimate() {
        val store = Store(); var opens = 0
        val runtime = object : RunContextRuntime {
            override val automatic = false
            override val canCompact = false
            override val windowTokens = 1000L
            override val sendBudgetTokens = 900L
            override fun localTokens(history: List<Message>, tools: List<ToolDefinition>) = 901L
            override fun compact(history: List<Message>, billedTokens: Long?, localTokens: Long,
                request: RequestCheckpoint, observe: (ModelEvent.Usage) -> Unit,
                admit: () -> Unit, cancelled: () -> Boolean): List<Message>? = error("not compactable")
        }
        val result = ChatRunner(ModelPort { opens++; object : ModelSession {
            override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) { sink(ModelEvent.TextFinal("answer", "ok")) }
            override fun cancel() {}
        } }, object : ConversationStore { override fun save(message: Message) {} }, BatteryTool { error("no tools") },
            RunnerOptions(runtimeStore = store, contextRuntime = runtime)) {}.run(initial, listOf(user("u", "history")))
        assertEquals(RunStatus.COMPLETED, result.status); assertEquals(1, opens)
        assertTrue(store.snapshots.all { it.context?.capacity == null })
    }

    @Test fun pauseDuringCloudTriggeredCompactionStartRemainsExplicitlyResumable() {
        val starting = java.util.concurrent.CountDownLatch(1)
        val startReleased = java.util.concurrent.CountDownLatch(1)
        val userPaused = java.util.concurrent.CountDownLatch(1)
        val compressed = java.util.concurrent.atomic.AtomicBoolean()
        val opens = java.util.concurrent.atomic.AtomicInteger()
        val runtime = object : RunContextRuntime {
            override val windowTokens = 1000L
            override val pressureThresholdTokens = 800L
            override val initialMeter = ContextMeterCheckpoint(cloudInputTokens = 800L)
            override fun beginCompaction(boundary: Message) {
                starting.countDown()
                check(startReleased.await(5, java.util.concurrent.TimeUnit.SECONDS))
            }
            override fun compact(history: List<Message>, billedTokens: Long?, localTokens: Long,
                request: RequestCheckpoint, observe: (ModelEvent.Usage) -> Unit,
                admit: () -> Unit, cancelled: () -> Boolean): List<Message> {
                admit(); compressed.set(true); return listOf(user("summary", "kept"))
            }
        }
        val store = object : AtomicRuntimeStore {
            override fun commitCheckpoint(checkpoint: RunCheckpoint) {
                if (checkpoint.phase == ExecutionPhase.PAUSED && checkpoint.context?.capacity == null) userPaused.countDown()
            }
            override fun reconcileCheckpoint(checkpoint: RunCheckpoint) = error("no recovery")
        }
        val runner = ChatRunner(ModelPort {
            opens.incrementAndGet()
            object : ModelSession {
                override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                    sink(ModelEvent.TextFinal("answer", "continued"))
                }
                override fun cancel() {}
            }
        }, object : ConversationStore { override fun save(message: Message) {} }, BatteryTool { error("no tool") },
            RunnerOptions(runtimeStore = store, contextRuntime = runtime)) {}
        val result = java.util.concurrent.FutureTask { runner.run(initial, listOf(user("old", "source"))) }
        val worker = Thread(result)
        worker.start()
        try {
            assertTrue(starting.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue(runner.pause())
            startReleased.countDown()
            assertTrue("user pause must commit before the provider request", userPaused.await(2, java.util.concurrent.TimeUnit.SECONDS))
            assertFalse(runner.state().contextLimited)
            assertTrue(runner.resume())
            assertEquals(RunStatus.COMPLETED, result.get(5, java.util.concurrent.TimeUnit.SECONDS).status)
            assertEquals(1, opens.get())
            assertFalse(compressed.get())
        } finally { startReleased.countDown(); runner.stop(); worker.join(5000) }
    }

    @Test fun persistedMeterSeedsTheNextRunWithoutBecomingBilledUsage() {
        val store = Store()
        val seed = ContextMeterCheckpoint(anchorHeader = "header", anchorEstimate = 100, anchorSurface = 100,
            anchorUsageTotal = 600, overflowRetries = 1, pressureTokens = 590, sampledSurfaceTokens = 90, surfaceTokens = 100)
        val runtime = object : RunContextRuntime {
            override val automatic = false
            override val windowTokens = 1000L
            override val initialMeter = seed
            override fun headerIdentity(tools: List<ToolDefinition>) = "header"
            override fun localTokens(history: List<Message>, tools: List<ToolDefinition>) = 120L
            override fun compact(history: List<Message>, billedTokens: Long?, localTokens: Long,
                request: RequestCheckpoint, observe: (ModelEvent.Usage) -> Unit,
                admit: () -> Unit, cancelled: () -> Boolean): List<Message>? = null
        }
        val result = ChatRunner(ModelPort { object : ModelSession {
            override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) { sink(ModelEvent.TextFinal("answer", "ok")) }
            override fun cancel() {}
        } }, object : ConversationStore { override fun save(message: Message) {} }, BatteryTool { error("no tools") },
            RunnerOptions(runtimeStore = store, contextRuntime = runtime)) {}.run(initial, emptyList())
        assertEquals(RunStatus.COMPLETED, result.status)
        assertTrue(store.snapshots.all { it.usage.isEmpty() })
        assertTrue(store.snapshots.any { it.context?.meter?.anchorUsageTotal == 600L })
        assertTrue(store.snapshots.all { it.context?.meter?.overflowRetries == 0 })
    }

    @Test fun firstRequestDoesNotCompactFromLocalEstimateAndMissingCloudUsage() {
        for (noRangeAfterFirst in listOf(false, true)) {
            val store = Store(); var summaries = 0; var opens = 0
            val runtime = object : RunContextRuntime {
                override val windowTokens = 1000L
                override val pressureThresholdTokens = 800L
                override fun localTokens(history: List<Message>, tools: List<ToolDefinition>) = 900L
                override fun compact(history: List<Message>, billedTokens: Long?, localTokens: Long,
                    request: RequestCheckpoint, observe: (ModelEvent.Usage) -> Unit,
                    admit: () -> Unit, cancelled: () -> Boolean): List<Message>? {
                    summaries++
                    if (noRangeAfterFirst && summaries == 2) return null
                    admit(); return listOf(user("summary$summaries", "short"))
                }
            }
            val result = ChatRunner(ModelPort { opens++; object : ModelSession {
                override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) { sink(ModelEvent.TextFinal("t", "ok")) }
                override fun cancel() {}
            } }, object : ConversationStore { override fun save(message: Message) {} }, BatteryTool { error("no tools") },
                RunnerOptions(runtimeStore = store, contextRuntime = runtime)) {}.run(initial, listOf(user("u", "source")))
            assertEquals(RunStatus.COMPLETED, result.status)
            assertEquals(0, summaries); assertEquals(1, opens)
            assertTrue(store.snapshots.all { it.context?.capacity == null })
        }
    }

    @Test fun explicitOverflowAtOpenOrNextRetriesOnlyOnceAndHonorsAutomaticSwitch() {
        for (automatic in listOf(false, true)) for (atOpen in listOf(false, true)) {
            val store = Store(); var opens = 0; var nexts = 0; var summaries = 0
            val runtime = object : RunContextRuntime {
                override val automatic = automatic
                override val windowTokens = 1000L
                override val pressureThresholdTokens = 800L
                override fun localTokens(history: List<Message>, tools: List<ToolDefinition>) = 100L
                override fun compact(history: List<Message>, billedTokens: Long?, localTokens: Long,
                    request: RequestCheckpoint, observe: (ModelEvent.Usage) -> Unit,
                    admit: () -> Unit, cancelled: () -> Boolean): List<Message> {
                    summaries++; admit(); return listOf(user("summary", "short"))
                }
            }
            val model = ModelPort {
                opens++
                if (atOpen) throw ModelRequestException(ModelFailure.CONTEXT_LIMIT)
                object : ModelSession {
                    override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                        nexts++; throw ModelRequestException(ModelFailure.CONTEXT_LIMIT)
                    }
                    override fun cancel() {}
                }
            }
            val result = ChatRunner(model, object : ConversationStore { override fun save(message: Message) {} },
                BatteryTool { error("no tools") }, RunnerOptions(runtimeStore = store, contextRuntime = runtime)) {}.run(initial,
                    listOf(user("u1", "source"), user("u2", "tail")))
            assertEquals(RunStatus.FAILED, result.status)
            assertEquals(if (automatic) 1 else 0, summaries)
            assertEquals(if (automatic) 2 else 1, opens)
            assertEquals(if (atOpen) 0 else opens, nexts)
            assertEquals(summaries, store.snapshots.last().context!!.meter!!.overflowRetries)
            if (automatic) assertTrue(result.error.orEmpty().contains("已停止重试"))
        }
    }

    @Test fun successfulToolRoundRearmsOverflowWithoutReplayingAnyTool() {
        val store = Store(); var sends = 0; var summaries = 0; var tools = 0
        val runtime = object : RunContextRuntime {
            override val windowTokens = 20_000L
            override fun localTokens(history: List<Message>, tools: List<ToolDefinition>): Long = error("local estimate")
            override fun compact(history: List<Message>, billedTokens: Long?, localTokens: Long,
                request: RequestCheckpoint, observe: (ModelEvent.Usage) -> Unit,
                admit: () -> Unit, cancelled: () -> Boolean): List<Message> {
                if (summaries == 1) assertTrue(history.any { row -> row.blocks.any { it is MessageBlock.Tool && it.result == "done" } })
                admit(); summaries++
                return listOf(user("summary-$summaries", "short"))
            }
        }
        val model = ModelPort { object : ModelSession {
            override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                when (++sends) {
                    1, 3 -> throw ModelRequestException(ModelFailure.CONTEXT_LIMIT)
                    2 -> sink(ModelEvent.ToolReady(ToolInvocation(ToolCallId("once"), "read", "{}")))
                    4 -> { assertTrue(outputs.isEmpty()); sink(ModelEvent.TextFinal("answer", "ok")) }
                    else -> error("unbounded retry")
                }
            }
            override fun cancel() {}
        } }
        val result = ChatRunner(model, object : ConversationStore { override fun save(message: Message) {} },
            BatteryTool { tools++; "done" }, RunnerOptions(runtimeStore = store, contextRuntime = runtime)) {}
            .run(initial, listOf(user("old", "history"), user("current", "question")))
        assertEquals(result.error, RunStatus.COMPLETED, result.status)
        assertEquals(4, sends); assertEquals(2, summaries); assertEquals(1, tools)
        assertEquals(0, store.snapshots.last().context!!.meter!!.overflowRetries)
    }

    @Test fun freshProactiveSummaryOrPartialOutputDoesNotGetRetriedOnOverflow() {
        for (proactive in listOf(true, false)) {
            var sends = 0; var summaries = 0
            val runtime = object : RunContextRuntime {
                override val windowTokens = 20_000L
                override val initialMeter = if (proactive) ContextMeterCheckpoint(cloudInputTokens = 19_500L) else null
                override fun compact(history: List<Message>, billedTokens: Long?, localTokens: Long,
                    request: RequestCheckpoint, observe: (ModelEvent.Usage) -> Unit,
                    admit: () -> Unit, cancelled: () -> Boolean): List<Message> {
                    admit(); summaries++; return listOf(user("summary", "short"), history.last())
                }
            }
            val model = ModelPort { object : ModelSession {
                override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                    sends++
                    if (!proactive) sink(ModelEvent.TextFinal("answer", "partial"))
                    throw ModelRequestException(ModelFailure.CONTEXT_LIMIT)
                }
                override fun cancel() {}
            } }
            val result = ChatRunner(model, object : ConversationStore { override fun save(message: Message) {} },
                BatteryTool { error("no tools") }, RunnerOptions(runtimeStore = Store(), contextRuntime = runtime)) {}
                .run(initial, listOf(user("old", "history"), user("current", "question")))
            assertEquals(RunStatus.FAILED, result.status); assertEquals(1, sends)
            assertEquals(if (proactive) 1 else 0, summaries)
        }
    }

    @Test fun changedHeaderDoesNotReuseAHighCloudAnchor() {
        val store = Store(); var summaries = 0
        val runtime = object : RunContextRuntime {
            override val windowTokens = 1000L
            override val pressureThresholdTokens = 800L
            override val initialMeter = ContextMeterCheckpoint(anchorHeader = "old", anchorEstimate = 100,
                anchorSurface = 100, anchorUsageTotal = 900, cloudInputTokens = 900)
            override fun headerIdentity(tools: List<ToolDefinition>) = "new"
            override fun localTokens(history: List<Message>, tools: List<ToolDefinition>) = 100L
            override fun compact(history: List<Message>, billedTokens: Long?, localTokens: Long,
                request: RequestCheckpoint, observe: (ModelEvent.Usage) -> Unit,
                admit: () -> Unit, cancelled: () -> Boolean): List<Message>? { summaries++; return null }
        }
        val result = ChatRunner(ModelPort { object : ModelSession {
            override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) { sink(ModelEvent.TextFinal("t", "ok")) }
            override fun cancel() {}
        } }, object : ConversationStore { override fun save(message: Message) {} }, BatteryTool { error("no tools") },
            RunnerOptions(runtimeStore = store, contextRuntime = runtime)) {}.run(initial, listOf(user("u", "source")))
        assertEquals(RunStatus.COMPLETED, result.status); assertEquals(0, summaries)
    }

    @Test fun successfulCompactionConsumesCloudPressureWithoutReusingAnyOldEstimate() {
        val store = Store(); var summaries = 0; var opens = 0
        val runtime = object : RunContextRuntime {
            override val windowTokens = 1000L
            override val pressureThresholdTokens = 800L
            override val initialMeter = ContextMeterCheckpoint(anchorHeader = "same", anchorEstimate = 100,
                anchorSurface = 100, anchorUsageTotal = 1000, cloudInputTokens = 800)
            override fun headerIdentity(tools: List<ToolDefinition>) = "same"
            override fun localTokens(history: List<Message>, tools: List<ToolDefinition>) = 100L - summaries * 10
            override fun compact(history: List<Message>, billedTokens: Long?, localTokens: Long,
                request: RequestCheckpoint, observe: (ModelEvent.Usage) -> Unit,
                admit: () -> Unit, cancelled: () -> Boolean): List<Message> {
                summaries++; admit(); return listOf(user("summary-$summaries", "short"))
            }
        }
        val model = ModelPort {
            opens++; assertEquals(1, summaries)
            object : ModelSession {
                override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                    sink(ModelEvent.TextFinal("t", "ok"))
                }
                override fun cancel() {}
            }
        }
        val result = ChatRunner(model, object : ConversationStore { override fun save(message: Message) {} },
            BatteryTool { error("no tools") }, RunnerOptions(runtimeStore = store, contextRuntime = runtime)) {}.run(initial,
                listOf(user("old", "original"), user("tail", "latest")))
        assertEquals(RunStatus.COMPLETED, result.status)
        assertEquals(1, summaries); assertEquals(1, opens)
        assertTrue(store.snapshots.any { it.context?.compactions == 1 && it.context?.meter?.cloudInputTokens == null })
        assertTrue(store.snapshots.last().context!!.meter!!.cloudCompactionAttempted)
    }

    @Test fun consecutiveHighCloudReceiptsDoNotRepeatUntilProviderReportsBelowTheThreshold() {
        var requests = 0; var tools = 0; var summaries = 0
        val runtime = object : RunContextRuntime {
            override val windowTokens = 1000L
            override val pressureThresholdTokens = 800L
            override fun localTokens(history: List<Message>, tools: List<ToolDefinition>) = 9999L
            override fun compact(history: List<Message>, billedTokens: Long?, localTokens: Long,
                request: RequestCheckpoint, observe: (ModelEvent.Usage) -> Unit,
                admit: () -> Unit, cancelled: () -> Boolean): List<Message>? {
                summaries++
                admit(); return listOf(user("summary-$summaries", "short")) + history.takeLast(1)
            }
        }
        val model = ModelPort { object : ModelSession {
            override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                requests++
                assertEquals(listOf(0, 1, 1, 1, 2)[requests - 1], summaries)
                if (requests < 5) {
                    sink(ModelEvent.Usage(listOf(800L, 920L, 799L, 801L)[requests - 1], 2000))
                    if (requests == 1) sink(ModelEvent.Usage(750L, 2000)) // Accepted high receipt stays queued.
                    sink(ModelEvent.ToolReady(ToolInvocation(ToolCallId("read-$requests"), "read", "{}")))
                } else sink(ModelEvent.TextFinal("answer", "done"))
            }
            override fun cancel() {}
        } }
        val runner = ChatRunner(model, object : ConversationStore { override fun save(message: Message) {} },
            BatteryTool { tools++; "done" }, RunnerOptions(runtimeStore = Store(), contextRuntime = runtime)) {}
        assertEquals(RunStatus.COMPLETED, runner.run(initial, listOf(user("source", "text"))).status)
        assertEquals(4, tools); assertEquals(2, summaries)
    }

}
