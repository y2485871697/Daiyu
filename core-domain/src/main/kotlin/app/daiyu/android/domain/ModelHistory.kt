package app.daiyu.android.domain

import app.daiyu.android.domain.tools.toolFailureDiagnostic

/** A reported unknown outcome is not a successful execution receipt. ToolRecord/ledger stay
 * UNKNOWN; this payload only closes the model protocol and explicitly forbids replay. */
object ModelHistory {
    private const val LEGACY_UNKNOWN_TOOL_RESULT = "{\"ok\":false,\"outcome\":\"UNKNOWN\",\"replay_allowed\":false,\"message\":\"工具结果未知，任务已停止。请先查看执行记录，请仅使用只读方式核实\"}"
    const val UNKNOWN_TOOL_RESULT = "{\"ok\":false,\"outcome\":\"UNKNOWN\",\"replay_allowed\":false,\"message\":\"仅这项操作的结果未知。不要重放或用其它工具执行等价操作；可只读核实这项结果，并继续不依赖它的其余任务。\"}"

    // An ordinary browser scope revokes both admission paths on UNKNOWN, not just the write.
    const val BROWSER_SCOPE_UNKNOWN_CODE = "browser_run_outcome_unknown_no_retry"
    private const val BROWSER_SCOPE_UNKNOWN_RESULT = "{\"ok\":false,\"outcome\":\"UNKNOWN\",\"replay_allowed\":false,\"browser_available\":false,\"verification_available\":false,\"reason\":\"browser_run_outcome_unknown_no_retry\",\"message\":\"浏览器操作结果未确认。本次任务的浏览器读取和写入均已停用，等待不会恢复。不要重试、换工具重放或调用浏览器核实；仅汇报已确认的信息，并向用户说明哪些浏览步骤无法确认；仍可执行与该操作无关的步骤。\"}"
    private const val LEGACY_BROWSER_SCOPE_UNKNOWN_RESULT = "{\"ok\":false,\"outcome\":\"UNKNOWN\",\"replay_allowed\":false,\"reason\":\"browser_run_outcome_unknown_no_retry\",\"message\":\"浏览器操作结果未确认。本次任务的浏览器读取和写入均已停用，等待不会恢复。不要重试、换工具重放或调用浏览器核实；用已确认的信息继续其余独立步骤，或说明无法继续浏览。\"}"

    fun browserScopeNotExecutedResult(toolName: String, code: String): String? =
        if (toolName in setOf("browser_read", "browser_write") &&
            code == "run_tool_outcome_unknown_no_retry")
            "{\"ok\":false,\"executed\":false,\"replay_allowed\":false,\"browser_available\":false,\"error\":\"browser_run_outcome_unknown_no_retry\",\"message\":\"本次任务的浏览器读取和写入均已停用，等待不会恢复。不要继续调用浏览器；请继续不依赖该页面的步骤，或说明浏览器受阻。\"}"
        else null

    private val reasonPrefix = UNKNOWN_TOOL_RESULT.dropLast(1) + ",\"reason\":\""
    private val jobPrefix = UNKNOWN_TOOL_RESULT.dropLast(1) + ",\"job_id\":\""

    fun unknownToolResult(code: String): String {
        if (code == BROWSER_SCOPE_UNKNOWN_CODE) return BROWSER_SCOPE_UNKNOWN_RESULT
        if (toolFailureDiagnostic(code) != null || code == "receipt_persistence_failed") return reasonPrefix + code + "\"}"
        val terminal = TerminalUnknownDiagnostic.parse(code) ?: return UNKNOWN_TOOL_RESULT
        return UNKNOWN_TOOL_RESULT.dropLast(1) + (terminal.jobId?.let { ",\"job_id\":\"$it\"" } ?: "") +
            (terminal.reason?.let { ",\"reason\":\"$it\"" } ?: "") + "}"
    }

    fun isUnknownToolResult(result: String?): Boolean {
        if (result == UNKNOWN_TOOL_RESULT || result == LEGACY_UNKNOWN_TOOL_RESULT || result == BROWSER_SCOPE_UNKNOWN_RESULT ||
            result == LEGACY_BROWSER_SCOPE_UNKNOWN_RESULT) return true
        if (result == null || !result.endsWith("\"}")) return false
        if (result.startsWith(reasonPrefix)) {
            val reason = result.substring(reasonPrefix.length, result.length - 2)
            return toolFailureDiagnostic(reason) != null || TerminalUnknownDiagnostic.validatedReason(reason) != null
        }
        if (!result.startsWith(jobPrefix)) return false
        val parts = result.substring(jobPrefix.length, result.length - 2).split("\",\"reason\":\"", limit = 2)
        return TerminalUnknownDiagnostic.parse("terminal_outcome_unknown_no_resend:job_id=${parts[0]}" +
            if (parts.size == 2) ":reason=${parts[1]}" else "") != null
    }

    /** 旧终态的 null 结果按未知处理，活动调用保持待定。
     * 保留物理所有者和分段供授权及 CAS 使用，仅丢弃受影响分段的协议快照，再从块重建单一结果。
     * 已停止的工具轮次从块重建，避免沿用旧模型的原生协议或漏传已确认回执。
     * 持久运行结果保持不变，此处 COMPLETED 仅表示模型可读。
     */
    fun project(history: List<Message>): List<Message> {
        MessageHistory.validate(history)
        return history.map { row ->
            if (row.role != Message.ASSISTANT_ROLE || row.status == RunStatus.RUNNING) return@map row
            fun unknown(block: MessageBlock) = block is MessageBlock.Tool &&
                (block.result == null || isUnknownToolResult(block.result))
            val stoppedWithTools = row.status == RunStatus.STOPPED &&
                (row.blocks.any { it is MessageBlock.Tool } ||
                    row.historySegments.any { segment -> segment.blocks.any { it is MessageBlock.Tool } })
            val affected = row.blocks.any(::unknown) || row.historySegments.any { it.blocks.any(::unknown) }
            if (!affected && !stoppedWithTools) return@map row
            fun close(blocks: List<MessageBlock>) = blocks.map { block ->
                if (block is MessageBlock.Tool && (block.result == null || block.result == LEGACY_UNKNOWN_TOOL_RESULT)) block.copy(result = UNKNOWN_TOOL_RESULT) else block
            }
            row.copy(
                blocks = close(row.blocks),
                status = RunStatus.COMPLETED,
                protocolItems = if (stoppedWithTools || row.blocks.any(::unknown)) emptyList() else row.protocolItems,
                historySegments = row.historySegments.map { segment ->
                    if (segment.role != Message.ASSISTANT_ROLE || (!stoppedWithTools && !segment.blocks.any(::unknown))) segment
                    else segment.copy(blocks = close(segment.blocks), protocolItems = emptyList())
                }
            )
        }
    }

    /** Validate and return the model view without modifying originals. */
    fun requireResolvedTools(history: List<Message>): List<Message> {
        val projected = project(history)
        require(MessageHistory.expand(projected).none { row ->
            row.blocks.any { it is MessageBlock.Tool && it.result == null }
        }) { "保留的历史有未确认工具结果；请先核实结果" }
        return projected
    }
}
