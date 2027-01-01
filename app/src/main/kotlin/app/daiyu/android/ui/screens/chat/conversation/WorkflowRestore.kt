package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.daiyu.android.diagnostics.ChatGeometryTrace
import app.daiyu.android.timeline.ChatTimelineEntry

/** One latch per control and entry snapshot. Only called at commit. This owner
 * knows how to seed the live section, but has no access to scroll or gestures.
 * Readers observe the two states at their original sites, not at list entry. */
internal class WorkflowRestore {
    var applied by mutableStateOf(false)
        private set
    var interlude by mutableStateOf<ReopenedInterlude?>(null)
        private set

    fun install(control: ReplyPresentationControl, received: ChatTurnUi.Assistant,
        reconnects: List<ChatTimelineEntry.Reconnect>,
    ): RestoredWorkflow? {
        if (applied) return null
        // Earlier reconnect parts already own historical scopes. Only the last
        // part shares the live scope. Never seed a newer publication here.
        val part = if (reconnects.isEmpty()) null else reconnectTailPart(received, reconnects)
        val row = part?.turn?.listKey ?: received.listKey
        val snapshot = part?.workflow ?: received.workflowContent()
        val layout = control.workflowScope.restoreWorkflowSnapshot(row, snapshot)
        interlude = ReopenedInterlude.capture(row, snapshot)
        applied = true
        return RestoredWorkflow(control, row, snapshot, layout)
    }
}

// A synchronous result only. Do not keep the snapshot in the follower or the latch.
internal class RestoredWorkflow(
    private val control: ReplyPresentationControl,
    private val row: String,
    private val snapshot: AssistantWorkflowContent,
    // This receipt is for this install, never the next one with the same row key.
    val layout: FollowLayout,
) {
    fun traceRestore(visitEpoch: Long, commitEpoch: Long, armed: Boolean, hasInterlude: Boolean, tailContentSize: Int?) {
        val trace = ChatGeometryTrace
        val sections = snapshot.presentationSections()
        trace.sample("workflow_reopen_snapshot",
            "row" to trace.replayOwnerId(row), "reply" to control.diagnosticId,
            "scope" to control.workflowScope.diagnosticId, "sections" to sections.size,
            "visit_epoch" to visitEpoch, "commit_epoch" to commitEpoch,
            "layout_armed" to armed,
            "steps" to snapshot.steps.size, "interlude_candidate" to hasInterlude,
            "current_tail_content_count" to tailContentSize)
        sections.forEachIndexed { index, section ->
            val steps = section.withResolvedTerminalCards().steps
            val key = workflowSectionKey(row, index)
            val tools = steps.filterIsInstance<MessageContentUi.Tool>()
            val reasoning = steps.filterIsInstance<MessageContentUi.Reasoning>()
            trace.sample("workflow_reopen_section", "row" to trace.replayOwnerId(key),
                "scope" to control.workflowScope.diagnosticId, "section" to index,
                "admitted_entries" to control.workflowScope.admittedWorkflowSteps(key, steps),
                "tools" to tools.size, "completed_tools" to tools.count { it.step.state == WorkStepState.OK },
                "reasoning" to reasoning.size,
                "ended_reasoning" to reasoning.count { it.reported.activeSinceNanos == null },
                "received_body_chars" to control.workflowScope.reopenedBody(key).sumOf { it.text.length })
        }
    }
}
