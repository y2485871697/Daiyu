package app.daiyu.android.domain

import app.daiyu.android.domain.context.ContextRevision
import app.daiyu.android.domain.context.compressiblePrefix
import app.daiyu.android.domain.context.isCompleteContextPrefix
import app.daiyu.android.domain.context.estimateTokens
import org.junit.Assert.*
import org.junit.Test

class ModelHistoryTest {
    private val tool = MessageBlock.Tool(ToolInvocation(ToolCallId("old-call"), "run_child_models", "{}"))
    private val old = Message(MessageId("old"), ConversationId("c"), RunId("old-run"),
        Message.ASSISTANT_ROLE, listOf(tool), RunStatus.FAILED, "工具结果未知，任务已停止。请先查看执行记录",
        protocolItems = listOf("opaque-provider-snapshot"))

    @Test fun onlyInvalidMemoryHandleSuggestsRereadingWithoutSpendingTheAttempt() {
        fun result(code: String) = notExecutedToolResult("assistant_memory_delete", code)
        val invalid = result("assistant_memory_invalid_entry")
        assertTrue(invalid.contains("\"executed\":false"))
        assertTrue(invalid.contains("\"error\":\"assistant_memory_invalid_entry\""))
        assertTrue(invalid.contains("未消耗本轮修改次数"))
        assertTrue(invalid.contains("assistant_memory_read"))
        assertTrue(invalid.contains("entries[].entry_id"))
        assertTrue(invalid.contains("不要猜编号"))
        assertTrue(result("assistant_memory_revision_conflict").contains("本轮不要重试"))
        assertTrue(result("assistant_memory_write_already_attempted").contains("不能再次"))
        assertTrue(result("unknown_effect_protected").contains("不要重放"))
        for (code in listOf("assistant_memory_revision_conflict", "assistant_memory_write_already_attempted",
            "unknown_effect_protected", "unknown_effect_no_replay", "batch_contains_unknown_replay")) {
            assertFalse(result(code).contains("可在本轮提交"))
        }
    }

    @Test fun terminalPathRejectionIsSafeAndKeepsNotExecutedSemantics() {
        val code = "backend_path_changed_not_executed"
        val label = "reuse:su:transport:component:inode"
        val detail = app.daiyu.android.domain.tools.TerminalPathChange.parse(code, label)
        val result = notExecutedToolResult("terminal_exec", code, detail)
        assertTrue(result.contains("\"executed\":false"))
        assertTrue(result.contains("\"error\":\"$code\""))
        assertTrue(result.contains("\"path_change\":\"$label\""))
        assertFalse(notExecutedToolResult("other", code, detail).contains(label))
        assertNull(app.daiyu.android.domain.tools.TerminalPathChange.parse(code, "$label:12345"))
        assertNull(app.daiyu.android.domain.tools.TerminalPathChange.parse("other", label))
        assertTrue(notExecutedToolResult("terminal_exec", "linux_workspace_transport_changed").contains("terminal_workspace_read"))
    }

    @Test fun unknownTerminalDiagnosticSurvivesProjectionWithoutAcceptingArbitraryText() {
        val job = "00000000-0000-0000-0000-000000000001"
        val result = ModelHistory.unknownToolResult(TerminalUnknownDiagnostic.encode(job, "status_read_failed"))
        assertTrue(result.contains("\"job_id\":\"$job\""))
        assertTrue(result.contains("\"reason\":\"status_read_failed\""))
        assertTrue(ModelHistory.isUnknownToolResult(result))
        assertTrue(ModelHistory.isUnknownToolResult(ModelHistory.unknownToolResult("terminal_outcome_unknown_no_resend:job_id=$job")))
        assertTrue(ModelHistory.isUnknownToolResult(ModelHistory.unknownToolResult("receipt_persistence_failed")))
        assertTrue(ModelHistory.isUnknownToolResult(ModelHistory.unknownToolResult(TerminalUnknownDiagnostic.encode(null, "wait_interrupted"))))
        assertFalse(ModelHistory.isUnknownToolResult(result.replace("status_read_failed", "private text")))
    }

    @Test fun terminalLegacyNullAndExplicitUnknownShareIdempotentReadOnlyProjection() {
        for (status in RunStatus.values().filter { it != RunStatus.RUNNING }) {
            val original = listOf(old.copy(status = status))
            val revision = ContextRevision.digest(original)
            val projected = ModelHistory.project(original)
            ModelHistory.requireResolvedTools(original)
            assertEquals(RunStatus.COMPLETED, projected.single().status)
            assertEquals(tool.copy(result = ModelHistory.UNKNOWN_TOOL_RESULT), projected.single().blocks.single())
            assertTrue(projected.single().protocolItems.isEmpty())
            assertEquals(projected, ModelHistory.project(projected))
            assertNull((original.single().blocks.single() as MessageBlock.Tool).result)
            assertEquals(status, original.single().status)
            assertEquals(revision, ContextRevision.digest(original))
            assertTrue(estimateTokens(original) >= ModelHistory.UNKNOWN_TOOL_RESULT.toByteArray().size)
        }
    }

    @Test fun activePendingIsNeitherSealedNorAdmitted() {
        val running = listOf(old.copy(status = RunStatus.RUNNING))
        assertEquals(running, ModelHistory.project(running))
        assertNotNull(runCatching { ModelHistory.requireResolvedTools(running) }.exceptionOrNull())
    }

    @Test fun normalCompletedProtocolAndConfirmedNegativePayloadsAreUnchanged() {
        for (payload in listOf("{\"ok\":false,\"error\":\"denied\"}",
            "{\"ok\":false,\"executed\":false,\"error\":\"not_allowed\"}")) {
            val confirmed = old.copy(status = RunStatus.COMPLETED, error = null,
                blocks = listOf(tool.copy(result = payload)))
            assertEquals(listOf(confirmed), ModelHistory.project(listOf(confirmed)))
        }
    }

    @Test fun mixedSegmentProjectionKeepsOrderAndOnlyDropsAffectedOpaqueSnapshot() {
        val confirmed = tool.copy(invocation = tool.invocation.copy(id = ToolCallId("known")), result = "denied")
        val first = MessageHistorySegment(old.id, Message.ASSISTANT_ROLE, listOf(confirmed), listOf("known-opaque"))
        val user = MessageHistorySegment(MessageId("supplement"), Message.USER_ROLE,
            listOf(MessageBlock.Text("u", "continue")))
        val last = MessageHistorySegment(old.id, Message.ASSISTANT_ROLE, listOf(tool), old.protocolItems)
        val owner = old.copy(blocks = listOf(confirmed, tool), historySegments = listOf(first, user, last))
        val projected = ModelHistory.project(listOf(owner)).single()
        assertEquals(first, projected.historySegments[0])
        assertEquals(user, projected.historySegments[1])
        assertTrue(projected.historySegments[2].protocolItems.isEmpty())
        assertEquals(projected.blocks, projected.historySegments.filter { it.role == Message.ASSISTANT_ROLE }.flatMap { it.blocks })
        val expanded = MessageHistory.expand(listOf(projected))
        assertEquals(listOf("assistant", "user", "assistant"), expanded.map { it.role })
        assertEquals(listOf("denied", ModelHistory.UNKNOWN_TOOL_RESULT), expanded.flatMap { it.blocks }
            .filterIsInstance<MessageBlock.Tool>().map { it.result })
        assertNull((owner.historySegments.last().blocks.single() as MessageBlock.Tool).result)
    }

    @Test fun stoppedToolHandoffKeepsReceiptsAndOrderWithoutChangingTheDurableOwner() {
        val confirmed = tool.copy(result = "existing receipt")
        val confirmedDenial = tool.copy(invocation = tool.invocation.copy(id = ToolCallId("denied")),
            result = "{\"ok\":false,\"executed\":false}")
        val first = MessageHistorySegment(old.id, Message.ASSISTANT_ROLE, listOf(confirmed), old.protocolItems)
        val user = MessageHistorySegment(MessageId("supplement"), Message.USER_ROLE,
            listOf(MessageBlock.Text("u", "continue")))
        val last = MessageHistorySegment(old.id, Message.ASSISTANT_ROLE, listOf(confirmedDenial), old.protocolItems)
        val owner = old.copy(status = RunStatus.STOPPED, error = null,
            blocks = listOf(confirmed, confirmedDenial), historySegments = listOf(first, user, last))
        val revision = ContextRevision.digest(listOf(owner))
        val projected = ModelHistory.requireResolvedTools(listOf(owner))
        val rows = MessageHistory.expand(projected)
        assertEquals(listOf("assistant", "user", "assistant"), rows.map { it.role })
        assertTrue(rows.all { it.status == RunStatus.COMPLETED && it.protocolItems.isEmpty() })
        assertEquals(listOf(confirmed, confirmedDenial), rows.flatMap { it.blocks }.filterIsInstance<MessageBlock.Tool>())
        assertEquals(projected, ModelHistory.project(projected))
        assertEquals(RunStatus.STOPPED, owner.status)
        assertEquals(revision, ContextRevision.digest(listOf(owner)))
        assertEquals(old.protocolItems, owner.historySegments.first().protocolItems)
    }

    @Test fun projectionDoesNotAuthorizeCompressionOfFailedOriginals() {
        val user = old.copy(id = MessageId("u"), role = Message.USER_ROLE, status = RunStatus.COMPLETED,
            blocks = listOf(MessageBlock.Text("u", "question")), protocolItems = emptyList(), error = null)
        val rows = listOf(user, old)
        assertEquals(0, compressiblePrefix(rows, 1))
        assertFalse(isCompleteContextPrefix(rows, rows.size))
    }

    @Test fun normalFollowUpRunnerReceivesClosedHistoryWithoutExecutingOldCalls() {
        val next = old.copy(id = MessageId("next"), runId = RunId("next-run"),
            blocks = emptyList(), status = RunStatus.RUNNING, error = null, protocolItems = emptyList())
        val laterUser = next.copy(id = MessageId("later-user"), role = Message.USER_ROLE,
            status = RunStatus.COMPLETED, blocks = listOf(MessageBlock.Text("q", "normal later question")))
        val laterAnswer = laterUser.copy(id = MessageId("later-answer"), role = Message.ASSISTANT_ROLE,
            blocks = listOf(MessageBlock.Text("a", "normal later answer")))
        val history = listOf(old, laterUser, laterAnswer)
        var opens = 0
        val runner = ChatRunner(ModelPort { supplied ->
            opens++
            assertEquals(ModelHistory.project(history), supplied)
            object : ModelSession {
                override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                    assertTrue(outputs.isEmpty())
                    sink(ModelEvent.TextFinal("new", "done"))
                }
                override fun cancel() {}
            }
        }, object : ConversationStore { override fun save(message: Message) {} },
            BatteryTool { error("historical calls must never execute") }) {}
        assertEquals(RunStatus.COMPLETED, runner.run(next, history).status)
        assertEquals(1, opens)
        assertNull((old.blocks.single() as MessageBlock.Tool).result)
    }

    @Test fun runnerRejectsActivePendingBeforeOpeningModel() {
        var opens = 0
        val runner = ChatRunner(ModelPort { opens++; error("must not open") },
            object : ConversationStore { override fun save(message: Message) {} }, BatteryTool { error("must not execute") }) {}
        val next = old.copy(id = MessageId("next"), runId = RunId("new-run"), status = RunStatus.RUNNING,
            blocks = emptyList(), protocolItems = emptyList())
        assertEquals(RunStatus.FAILED, runner.run(next, listOf(old.copy(status = RunStatus.RUNNING))).status)
        assertEquals(0, opens)
    }

    @Test fun sealingReportedUnknownSegmentNeverDropsItsCallOrChangesItsMeaning() {
        val ended = old.copy(blocks = listOf(tool.copy(result = ModelHistory.UNKNOWN_TOOL_RESULT)),
            protocolItems = emptyList())
        val segments = RunnerHistorySegments(ended)
        val sealed = segments.sealSession(ended, emptyList())
        assertEquals(ended.blocks, sealed.historySegments.flatMap { it.blocks })
        assertEquals(RunStatus.FAILED, sealed.status)
    }
}
