package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.diagnostics.ChatGeometryTrace

/** Observe the source before visibility filtering; never change the display or the tool state. */
internal data class TerminalWorkflowTail private constructor(
    val sourceCount: Int,
    val visibleCount: Int,
    private val key: String?,
    val state: WorkStepState?,
    val activity: ToolActivityUi?,
    val awaitingDispatch: Boolean?,
    val hasTarget: Boolean?,
    val visible: Boolean?,
) {
    fun record(rowKey: String) {
        val trace = ChatGeometryTrace
        if (!trace.active) return
        trace.sample("workflow_terminal_tail", "row" to trace.replayOwnerId(rowKey),
            "source_terminal_count" to sourceCount, "visible_terminal_count" to visibleCount,
            "terminal" to trace.replayOwnerId(key), "state" to state?.name, "activity" to activity?.name,
            "awaiting_dispatch" to awaitingDispatch, "has_target" to hasTarget, "visible" to visible)
    }

    companion object {
        fun capture(steps: List<MessageContentUi>): TerminalWorkflowTail {
            var count = 0
            var visibleCount = 0
            var tail: WorkStepUi? = null
            for (item in steps) {
                val step = (item as? MessageContentUi.Tool)?.step ?: continue
                if (step.category != "terminal" && step.category != "background_job") continue
                count++
                if (step.isVisibleInWorkflow) visibleCount++
                tail = step
            }
            return TerminalWorkflowTail(count, visibleCount, tail?.renderKey, tail?.state, tail?.activity,
                tail?.awaitingDispatch, tail?.let { !it.executionTargetLabel.isNullOrBlank() }, tail?.isVisibleInWorkflow)
        }
    }
}
