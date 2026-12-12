package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.domain.Message
import app.daiyu.android.domain.MessageBlock
import app.daiyu.android.domain.RunStatus
import app.daiyu.android.domain.ToolInvocation
import app.daiyu.android.domain.runtime.TerminalExecutionTarget
import app.daiyu.android.domain.runtime.WaitTiming
import app.daiyu.android.integration.tools.WaitSecondsTool
import org.json.JSONObject

internal object RunningTerminalTargets {
    fun project(turns: List<ChatTurnUi>, owner: Message?, targets: Map<ToolInvocation, TerminalExecutionTarget>,
        waitTimings: Map<ToolInvocation, WaitTiming> = emptyMap()): List<ChatTurnUi> {
        val live = owner?.takeIf { it.role == Message.ASSISTANT_ROLE && it.status == RunStatus.RUNNING }
        val scope = live?.let { WorkStepOwnerUi(it.conversationId.value, it.runId.value, it.id.value) }
        val renderedKeys = mutableMapOf<String, MutableSet<String>>()
        fun record(value: WorkStepUi) {
            if (scope != null && value.owner == scope) renderedKeys.getOrPut(value.id) { mutableSetOf() }.add(value.renderKey)
        }
        turns.filterIsInstance<ChatTurnUi.Assistant>().forEach { turn ->
            turn.workProcess?.segments?.forEach { it.steps.forEach(::record) }
            turn.content.filterIsInstance<MessageContentUi.Tool>().forEach { record(it.step) }
            turn.reconnectSource?.content?.filterIsInstance<MessageContentUi.Tool>()?.forEach { record(it.step) }
        }
        val unresolved = live?.blocks.orEmpty().filterIsInstance<MessageBlock.Tool>()
            .groupBy { it.invocation.id.value }.mapNotNull { (id, blocks) ->
                blocks.singleOrNull()?.takeIf { it.result == null && renderedKeys[id]?.size == 1 }
            }
        val waiting = unresolved.mapNotNull { block ->
            waitTimings[block.invocation]?.let { block.invocation.id.value to it }
        }.toMap()
        val pending = unresolved.mapNotNull { block ->
            val id = block.invocation.id.value
            val target = targets[block.invocation] ?: return@mapNotNull null
            val receipt = JSONObject().put("backend", target.backend).put("uid", target.uid)
                .put("guest_uid", target.guestUid).put("root", target.root).put("host_root", target.hostRoot)
            val label = TerminalToolTarget.from(block.invocation.name, receipt)?.label ?: return@mapNotNull null
            id to (block.invocation.name to label)
        }.toMap()
        fun step(value: WorkStepUi): WorkStepUi {
            if (value.toolName == WaitSecondsTool.NAME) {
                // A local timing sample proves this exact invocation started, even if activeToolCalls
                // was cleared before the matching result became visible. It does not confirm success.
                val timing = waiting[value.id]?.takeIf {
                    scope != null && value.owner == scope && value.state != WorkStepState.NOT_EXECUTED
                }
                val start = timing?.startedAtNanos?.takeIf { timing.elapsedMillis == null && value.waitElapsedMillis == null }
                val finished = timing?.elapsedMillis
                return if (start == value.waitStartedAtNanos && finished == value.liveWaitElapsedMillis) value
                else value.copy(waitStartedAtNanos = start, liveWaitElapsedMillis = finished)
            }
            if (scope == null || value.owner != scope || value.category !in setOf("terminal", "background_job")) return value
            val label = pending[value.id]?.takeIf { it.first == value.toolName }?.second
            val awaiting = value.executionTargetLabel == null && value.state == WorkStepState.PENDING &&
                value.activity == ToolActivityUi.RUNNING && value.toolName in setOf("terminal_exec", "terminal_job_start")
            if (label == null || value.executionTargetLabel != null) {
                return if (value.awaitingExecutionTarget == awaiting) value else value.copy(awaitingExecutionTarget = awaiting)
            }
            return value.copy(name = "${value.name} · $label", executionTargetLabel = label, awaitingExecutionTarget = false)
        }
        fun content(items: List<MessageContentUi>): List<MessageContentUi> = items.map { item ->
            if (item !is MessageContentUi.Tool) item else {
                val value = step(item.step)
                if (value === item.step) item else item.copy(step = value)
            }
        }
        var changed = false
        val projected = turns.map { turn ->
            if (turn !is ChatTurnUi.Assistant) return@map turn
            val work = turn.workProcess?.let { process ->
                val segments = process.segments.map { segment ->
                    val steps = segment.steps.map(::step)
                    if (steps == segment.steps) segment else segment.copy(steps = steps)
                }
                if (segments == process.segments) process else process.copy(segments = segments)
            }
            val displayedContent = content(turn.content)
            val reconnect = turn.reconnectSource?.let { source ->
                val items = content(source.content)
                if (items == source.content) source else source.copy(content = items)
            }
            if (work === turn.workProcess && displayedContent == turn.content && reconnect === turn.reconnectSource) turn else {
                changed = true
                turn.copy(workProcess = work, content = displayedContent, reconnectSource = reconnect)
            }
        }
        return if (changed) projected else turns
    }
}
