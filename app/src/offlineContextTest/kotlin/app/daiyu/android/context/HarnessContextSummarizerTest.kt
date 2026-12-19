package app.daiyu.android.context

import app.daiyu.android.domain.*
import app.daiyu.android.model.SummaryReasoningLevel
import app.daiyu.android.model.ProviderHttpFailure
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class HarnessContextSummarizerTest {
    private val input = CompressionInput(listOf(Message(MessageId("u"), ConversationId("c"), RunId("r"),
        "user", listOf(MessageBlock.Text("source", "evidence")), RunStatus.COMPLETED)), "revision")

    @Test fun checkpointTargetScalesWithPrefixAndOmitsFixedSectionsForShortInputs() {
        assertEquals(255L, compactionCheckpointTarget(511))
        val short = HarnessCompactionPrompt.forCheckpointTarget(compactionCheckpointTarget(511))
        assertTrue(short.contains("under about 255 UTF-8 bytes"))
        assertTrue(short.contains("no headings"))
        assertFalse(short.contains("## Primary Request"))
        assertEquals(256L, compactionCheckpointTarget(512))
        assertEquals(1500L, compactionCheckpointTarget(3000))
        assertEquals(16_384L, compactionCheckpointTarget(100000))
        assertEquals(HarnessCompactionPrompt.instruction, HarnessCompactionPrompt.forCheckpointTarget(null))
        val directive = HarnessCompactionPrompt.forCheckpointTarget(compactionCheckpointTarget(6000))
        assertTrue(directive.startsWith(HarnessCompactionPrompt.instruction))
        assertTrue(directive.contains("under about 3000 UTF-8 bytes"))
    }

    @Test fun strictReplayRepairKeepsTheTargetAndAllEightRequiredHeadings() {
        val prompts = mutableListOf<String>()
        val reply = SummaryCheckpoint.sections.joinToString("\n") { "## $it\n- fact" }
        fun model() = BoundSummaryModel(SummaryModelBinding("p", "m"), SummaryModelTransport { history, _ ->
            prompts += (history.last().blocks.single() as MessageBlock.Text).text
            object : ModelSession {
                override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                    sink(ModelEvent.TextFinal("summary", if (prompts.size == 1) "invalid" else reply))
                }
                override fun cancel() {}
            }
        }, 20000, 15000, { SummaryRequestDeadline(10000) }, requireCheckpointFormat = true)
        assertEquals(reply, HarnessContextSummarizer(model(), ContextPreparationCancellation(), nextModel = ::model)
            .summarize(input.copy(checkpointTargetBytes = 255L)))
        assertEquals(2, prompts.size)
        assertTrue(prompts.last().contains("只修复"))
        for (prompt in prompts) {
            assertTrue(prompt.contains("255 UTF-8 字节"))
            assertTrue(SummaryCheckpoint.sections.all { prompt.contains("## $it") })
        }
        assertEquals(SummaryCheckpoint.instruction, SummaryCheckpoint.instructionFor(null))
    }

    @Test fun onlyAnExplicitReasoningRejectionNegotiatesOnceWithTheSameReplayAndDeadline() {
        val levels = mutableListOf<SummaryReasoningLevel>()
        val histories = mutableListOf<List<Message>>()
        val deadlines = mutableListOf<SummaryRequestDeadline>()
        val order = mutableListOf<String>()
        var bounds = 0
        fun model(): BoundSummaryModel {
            val index = ++bounds
            return BoundSummaryModel(SummaryModelBinding("p", "m"), object : SummaryModelTransport {
                override fun openWithoutTools(history: List<Message>, deadline: SummaryRequestDeadline): ModelSession = error("no projection")
                override fun openReplay(history: List<Message>, tools: List<ToolDefinition>, systemPrompt: String,
                    deadline: SummaryRequestDeadline, reasoning: SummaryReasoningLevel,
                    cancellation: ContextPreparationCancellation): ModelSession {
                    levels += reasoning; histories += history; deadlines += deadline; order += "open-$index"
                    return object : ModelSession {
                        override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                            if (index == 1) throw ModelRequestException(ModelFailure.REQUEST,
                                ModelRequestDiagnostic(httpStatus = 400, reasoningLevelRejected = true))
                            sink(ModelEvent.TextFinal("summary", "kept"))
                        }
                        override fun cancel() { order += "cancel-$index" }
                    }
                }
            }, 4000, 3000, { SummaryRequestDeadline(10000) },
                reasoningLevels = listOf(SummaryReasoningLevel.OFF, SummaryReasoningLevel.LOW))
        }
        assertEquals("kept", HarnessContextSummarizer(model(), ContextPreparationCancellation(), nextModel = ::model).summarize(input))
        assertEquals(listOf(SummaryReasoningLevel.OFF, SummaryReasoningLevel.LOW), levels)
        assertEquals(histories[0], histories[1]); assertSame(deadlines[0], deadlines[1])
        assertTrue(order.indexOf("cancel-1") < order.indexOf("open-2")); assertEquals(2, bounds)
    }

    @Test fun unknownFailuresNeverRebindAndManualExhaustionReturnsLastError() {
        for (explicit in listOf(false, true)) {
            var bounds = 0
            val levels = mutableListOf<SummaryReasoningLevel>()
            val failures = mutableListOf<ModelRequestException>()
            fun model(): BoundSummaryModel {
                bounds++
                return BoundSummaryModel(SummaryModelBinding("p", "m"), object : SummaryModelTransport {
                    override fun openWithoutTools(history: List<Message>, deadline: SummaryRequestDeadline): ModelSession = error("no projection")
                    override fun openReplay(history: List<Message>, tools: List<ToolDefinition>, systemPrompt: String,
                        deadline: SummaryRequestDeadline, reasoning: SummaryReasoningLevel,
                        cancellation: ContextPreparationCancellation): ModelSession {
                        levels += reasoning
                        val failure = ModelRequestException(ModelFailure.REQUEST,
                            ModelRequestDiagnostic(httpStatus = 400, reasoningLevelRejected = explicit))
                        failures += failure
                        return object : ModelSession {
                            override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) { throw failure }
                            override fun cancel() {}
                        }
                    }
                }, 4000, 3000, { SummaryRequestDeadline(10000) },
                    reasoningLevels = SummaryReasoningLevel.entries)
            }
            val caught = assertThrows(ModelRequestException::class.java) {
                HarnessContextSummarizer(model(), ContextPreparationCancellation(), nextModel = ::model).summarize(input)
            }
            assertSame(failures.last(), caught)
            assertEquals(if (explicit) SummaryReasoningLevel.entries else listOf(SummaryReasoningLevel.OFF), levels)
            assertEquals(levels.size, bounds)
        }
    }

    @Test fun automaticNegotiatesBeforeChangingRoutesAndRestartsAtOff() {
        for (exhaustFirst in listOf(false, true)) {
            val attempts = mutableListOf<String>()
            val cancellation = ContextPreparationCancellation()
            var claims = 0
            fun port() = BoundSummaryUsagePort("c", { claims++ }) {}
            fun bind(route: String, usage: BoundSummaryUsagePort): BoundSummaryModel {
                val transport = object : SummaryModelTransport {
                    override fun openWithoutTools(history: List<Message>, deadline: SummaryRequestDeadline): ModelSession = error("no projection")
                    override fun openReplay(history: List<Message>, tools: List<ToolDefinition>, systemPrompt: String,
                        deadline: SummaryRequestDeadline, reasoning: SummaryReasoningLevel,
                        cancellation: ContextPreparationCancellation): ModelSession {
                        usage.claim()
                        attempts += "$route:$reasoning"
                        return object : ModelSession {
                            override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                                if ((route == "A" && exhaustFirst) || reasoning < SummaryReasoningLevel.LOW) {
                                    val error = JSONObject().put("type", "invalid_request_error")
                                    when (reasoning) {
                                        SummaryReasoningLevel.OFF -> error.put("code", "unsupported_value")
                                            .put("message", "Unsupported value: 'reasoning.effort' does not support 'none'")
                                        SummaryReasoningLevel.MINIMAL -> error.put("param", "reasoning.effort")
                                            .put("message", "'minimal' is not supported")
                                        else -> error.put("code", "unsupported_value").put("param", "reasoning.effort")
                                    }
                                    throw ProviderHttpFailure.event(error)
                                }
                                sink(ModelEvent.TextFinal("summary", "kept"))
                            }
                            override fun cancel() {}
                        }
                    }
                }
                return BoundSummaryModel(SummaryModelBinding("p", route), transport, 4000, 3000,
                    { SummaryRequestDeadline(10000) }, reasoningLevels = SummaryReasoningLevel.entries).also { model ->
                    model.rebind = { fresh -> bind(route, fresh) }
                }
            }
            val first = resolveSummaryQueue(listOf("A", "B", "C"), port(), cancellation::check) { route, usage ->
                bind(route, checkNotNull(usage))
            }
            val text = OrderedSummary(first, cancellation::check, ::port) { model, next ->
                HarnessContextSummarizer(model, cancellation, nextModel = next)
            }.summarize(input)
            assertEquals("kept", text)
            val expected = if (exhaustFirst) SummaryReasoningLevel.entries.map { "A:$it" } +
                listOf("B:OFF", "B:MINIMAL", "B:LOW") else listOf("A:OFF", "A:MINIMAL", "A:LOW")
            assertEquals(expected, attempts)
            assertEquals(expected.size, claims)
        }
    }

    @Test fun unrelatedAndParameterRejectionsNeverNegotiate() {
        val unrelated = JSONObject().put("code", "unsupported_value")
            .put("message", "Unsupported value: temperature cannot be set with reasoning.effort")
        assertFalse(ProviderHttpFailure.event(unrelated).diagnostic!!.reasoningLevelRejected)
        for (param in listOf("temperature", "reasoning.summary", "thinking.budget_tokens", "reasoning.effort")) {
            val error = JSONObject().put("param", param).put("type", "invalid_request_error")
                .put("code", if (param == "reasoning.effort") "unsupported_parameter" else "unsupported_value")
                .put("message", "'minimal' is not supported with reasoning.effort")
            assertFalse(ProviderHttpFailure.event(error).diagnostic!!.reasoningLevelRejected)
        }
    }
}
