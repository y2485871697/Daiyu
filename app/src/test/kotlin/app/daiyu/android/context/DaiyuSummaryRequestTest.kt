package app.daiyu.android.context

import app.daiyu.android.domain.*
import app.daiyu.android.model.SummaryReasoningLevel
import org.junit.Assert.*
import org.junit.Test

class DaiyuSummaryRequestTest {
    private val row = Message(MessageId("u"), ConversationId("c"), RunId("r"), Message.USER_ROLE,
        listOf(MessageBlock.Text("source", "evidence")), RunStatus.COMPLETED)
    private val truncated = ModelRequestException(ModelFailure.INCOMPLETE,
        ModelRequestDiagnostic(confirmedOutputLimit = true))

    @Test fun confirmedCapRetriesOnceWithFreshAdmissionAndNeverKeepsPartialText() {
        for (stopAgain in listOf(false, true)) {
            val limits = mutableListOf<Int>()
            val deadlines = mutableListOf<SummaryRequestDeadline>()
            val order = mutableListOf<String>()
            var admissions = 0
            val source = listOf(row)
            fun admit(): BoundSummaryModel {
                val attempt = ++admissions
                val transport = object : SummaryModelTransport, DaiyuSummaryOutputPolicy {
                    override val initialOutputLimit = 8_000
                    override fun retryLimit(current: Int) = current * 2
                    override fun openWithoutTools(history: List<Message>, deadline: SummaryRequestDeadline): ModelSession = error("expected budgeted open")
                    override fun openSummary(history: List<Message>, tools: List<ToolDefinition>, systemPrompt: String?,
                        deadline: SummaryRequestDeadline, reasoning: SummaryReasoningLevel,
                        cancellation: ContextPreparationCancellation, outputLimit: Int, inputBytes: Long): ModelSession {
                        assertSame(source, history)
                        assertTrue(tools.isEmpty())
                        limits += outputLimit; deadlines += deadline; order += "open-$attempt"
                        return object : ModelSession {
                            override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                                if (attempt == 1 || stopAgain) {
                                    sink(ModelEvent.TextDelta("same", "partial")); throw truncated
                                }
                                sink(ModelEvent.TextDelta("same", "final"))
                            }
                            override fun cancel() { order += "close-$attempt" }
                        }
                    }
                }
                return BoundSummaryModel(SummaryModelBinding("p", "m"), transport, 32_000, 22_000,
                    { SummaryRequestDeadline(10_000) })
            }
            val model = admit()
            val request = DaiyuSummaryRequest(model, ContextPreparationCancellation(), model.startDeadline(), ::admit)
            if (stopAgain) assertSame(truncated, assertThrows(ModelRequestException::class.java) { request.complete(source, DaiyuCompaction.payloadBytes(source)) })
            else assertEquals("final", request.complete(source, DaiyuCompaction.payloadBytes(source)))
            assertEquals(listOf(8_000, 16_000), limits)
            assertEquals(listOf("open-1", "close-1", "open-2", "close-2"), order)
            assertSame(deadlines[0], deadlines[1])
            assertEquals(2, admissions)
        }
    }

    @Test fun wireCapsRemainBoundedWithoutInputPricing() {
        assertEquals(8_000, CatalogSummaryExecutionPolicy.summaryOutputLimit(32_000))
        assertEquals(8_192, CatalogSummaryExecutionPolicy.summaryOutputLimit(32_768))
        assertEquals(16_384, CatalogSummaryExecutionPolicy.summaryOutputLimit(1_000_000))
    }

    @Test fun idleCompactionLeavesOrphanUserHistoryAndCanArchiveFinishedExchange() {
        val reply = row.copy(id = MessageId("reply"), role = Message.ASSISTANT_ROLE)
        assertEquals(0, DaiyuCompaction.cut(listOf(row), 32_000, idle = true))
        assertEquals(0, DaiyuCompaction.cut(listOf(row, reply.copy(status = RunStatus.RUNNING)), 32_000, idle = true))
        assertEquals(2, DaiyuCompaction.cut(listOf(row, reply), 32_000, idle = true))
        val orphan = row.copy(id = MessageId("pending-user"), runId = RunId("pending-run"))
        assertEquals(2, DaiyuCompaction.cut(listOf(row, reply, orphan), 32_000, idle = true))
        val running = reply.copy(id = MessageId("pending-assistant"), runId = orphan.runId, status = RunStatus.RUNNING)
        assertEquals(2, DaiyuCompaction.cut(listOf(row, reply, orphan, running), 32_000, idle = true))
    }

    @Test fun opaqueReplayDoesNotPinNewestBatchOrExcuseAnExpandingSummary() {
        fun assistant(name: String) = row.copy(id = MessageId(name), role = "assistant", blocks = emptyList(),
            protocolItems = listOf("""{"type":"reasoning","encrypted_content":"not-a-token-price"}"""))
        val old = assistant("old")
        val newest = assistant("new")
        val history = listOf(row, old, newest)
        assertEquals(history.size, DaiyuCompaction.cut(history, 32_000))
        val largerSummary = row.copy(blocks = listOf(MessageBlock.Text("body", "summary ".repeat(60))))
        val prefix = history.dropLast(1)
        assertThrows(IllegalArgumentException::class.java) {
            CompressionInput(prefix, "revision").requireReduction(DaiyuCompaction.payloadBytes(prefix), largerSummary)
        }
    }

    @Test fun abandonedToolDoesNotPinRepeatedCompactionToTheExistingCheckpoint() {
        val previous = row.copy(id = MessageId("summary-previous"), blocks = listOf(MessageBlock.Text(
            "summary", SummaryCheckpoint.frame("previous checkpoint"))))
        val invocation = ToolInvocation(ToolCallId("unconfirmed"), "terminal_exec", "{}")
        val unresolved = row.copy(id = MessageId("abandoned"), role = Message.ASSISTANT_ROLE,
            blocks = listOf(MessageBlock.Tool(invocation, null)), protocolItems = listOf(
                """{"type":"function_call","call_id":"unconfirmed","name":"terminal_exec","arguments":"{}"}"""))
        val oversized = row.copy(id = MessageId("oversized"), role = Message.ASSISTANT_ROLE,
            blocks = listOf(MessageBlock.Text("body", "old output ".repeat(40_000))))
        val newest = row.copy(id = MessageId("new"), role = Message.ASSISTANT_ROLE,
            protocolItems = listOf("""{"type":"reasoning","encrypted_content":"newest"}"""))
        for (status in listOf(RunStatus.INTERRUPTED, RunStatus.STOPPED, RunStatus.FAILED)) {
            val abandoned = unresolved.copy(status = status)
            val history = listOf(previous, abandoned, oversized, newest)
            val cut = DaiyuCompaction.cut(history, 272_000)
            assertEquals(history.size, cut)
            assertTrue(history.drop(cut).isEmpty())
            val prepared = DaiyuSummaryEvidence.prepare(history.take(cut), ContextPreparationCancellation(), null)
            val evidence = prepared.messages[1]
            assertEquals(invocation, (evidence.blocks.single() as MessageBlock.Tool).invocation)
            assertEquals(ModelHistory.UNKNOWN_TOOL_RESULT, (evidence.blocks.single() as MessageBlock.Tool).result)
            assertTrue(evidence.protocolItems.isEmpty())
            assertNull((abandoned.blocks.single() as MessageBlock.Tool).result)
            assertEquals(unresolved.protocolItems, abandoned.protocolItems)
            val replacement = previous.copy(blocks = listOf(MessageBlock.Text("summary", SummaryCheckpoint.frame("merged"))))
            assertTrue(DaiyuCompaction.payloadBytes(listOf(replacement) + history.drop(cut)) < DaiyuCompaction.payloadBytes(history) / 10)
        }
        for (status in listOf(RunStatus.RUNNING, RunStatus.COMPLETED)) {
            val blocked = listOf(previous, unresolved.copy(status = status), oversized, newest)
            assertEquals(1, TokenTailCompression.availableCuts(blocked).last())
            assertEquals(0, DaiyuCompaction.cut(blocked, 272_000))
        }
    }

    @Test fun toolPruningPreservesUnicodeAndDoesNotMutateOriginal() {
        val raw = "😀".repeat(9_000)
        val source = row.copy(role = "assistant", blocks = listOf(MessageBlock.Tool(
            ToolInvocation(ToolCallId("call"), "test", "{}"), raw)))
        val archived = mutableListOf<Message>()
        val prepared = DaiyuSummaryEvidence.prepare(listOf(source), ContextPreparationCancellation()) { original, _ ->
            archived += original
            "example"
        }
        val replacement = (prepared.messages.single().blocks.single() as MessageBlock.Tool).result.orEmpty()
        assertEquals(listOf(source), archived)
        assertTrue(replacement.startsWith("😀".repeat(4096) + "\n"))
        assertTrue(replacement.endsWith("\n" + "😀".repeat(1024)))
        assertTrue(replacement.contains("context-checkpoint:example；read_compacted_history"))
        assertEquals(raw, (source.blocks.single() as MessageBlock.Tool).result)
    }
}
