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
    // Each transform returns its input when unchanged. Never mutate a published snapshot.
    private inline fun <T : Any> List<T>.mapChanges(transform: (T) -> T): List<T> {
        var copy: MutableList<T>? = null
        for ((index, item) in withIndex()) {
            val next = transform(item)
            if (next !== item) {
                val result = copy ?: toMutableList().also { copy = it }
                result[index] = next
            }
        }
        return copy ?: this
    }

    private inline fun List<ChatTurnUi>.visitSteps(visit: (WorkStepUi) -> Unit) {
        for (turn in this) if (turn is ChatTurnUi.Assistant) {
            turn.workProcess?.segments?.forEach { it.steps.forEach(visit) }
            for (item in turn.content) if (item is MessageContentUi.Tool) visit(item.step)
            turn.reconnectSource?.content?.forEach { if (it is MessageContentUi.Tool) visit(it.step) }
        }
    }

    // All non-wait rewrites and both occurrence lookups require the live owner.
    // A previous wait clock is the exception: clearing it is owner-independent.
    // Inspect the same three sources as projection, including reconnect coordinates.
    internal fun independentOf(rows: List<ChatTurnUi>, owner: WorkStepOwnerUi): Boolean {
        rows.visitSteps { step ->
            if (step.owner == owner || step.waitStartedAtNanos != null || step.liveWaitElapsedMillis != null) return false
        }
        return true
    }

    private fun List<ChatTurnUi>.candidates(scope: WorkStepOwnerUi?) =
        if (this is StreamingTurns) stepRows(scope) else this

    fun project(turns: List<ChatTurnUi>, owner: Message?, targets: Map<ToolInvocation, TerminalExecutionTarget>,
        waitTimings: Map<ToolInvocation, WaitTiming> = emptyMap(),
        previousTurns: List<ChatTurnUi> = emptyList()): List<ChatTurnUi> {
        val live = owner?.takeIf { it.role == Message.ASSISTANT_ROLE && it.status == RunStatus.RUNNING }
        val scope = live?.let { WorkStepOwnerUi(it.conversationId.value, it.runId.value, it.id.value) }
        val trace = app.daiyu.android.diagnostics.ChatGeometryTrace
        val liveBlocks = live?.blocks.orEmpty()
        val hasPending = liveBlocks.any { it is MessageBlock.Tool && it.result == null }
        val renderedKeys = mutableMapOf<String, MutableSet<String>>()
        var missingDispatch = false
        // A finished batch needs no occurrence lookup, but stale wait clocks still need clearing below.
        if (scope != null && (hasPending || previousTurns.isNotEmpty() && trace.active)) {
            turns.candidates(scope).visitSteps { value ->
                if (value.owner == scope) {
                    renderedKeys.getOrPut(value.id) { mutableSetOf() }.add(value.renderKey)
                    if (value.awaitingDispatch && value.state == WorkStepState.PENDING) missingDispatch = true
                }
            }
        }
        val unresolved = if (!hasPending) emptyList() else liveBlocks.filterIsInstance<MessageBlock.Tool>()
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
        // A batch can clear activeToolCalls before the result is published. Admission is
        // per live occurrence, independent of tool kind. Don't retain a snapshot or payload.
        val admitted = mutableMapOf<String, String>() // render key -> tool name
        if (missingDispatch && previousTurns.isNotEmpty() && unresolved.isNotEmpty()) {
            val eligible = unresolved.associateTo(mutableMapOf()) { it.invocation.id.value to it.invocation.name }
            previousTurns.candidates(scope).visitSteps { previous ->
                if (previous.owner != scope) return@visitSteps
                val name = eligible[previous.id] ?: return@visitSteps
                val key = renderedKeys.getValue(previous.id).single()
                // The same occurrence can be projected into content, work and reconnect.
                // A conflicting occurrence or a retired card disqualifies the whole id.
                if (previous.renderKey != key || previous.toolName != name || previous.dedicatedKey != null ||
                    previous.state != WorkStepState.PENDING || !previous.isVisibleInWorkflow) {
                    eligible.remove(previous.id)
                    admitted.remove(key)
                } else admitted[key] = name
            }
        }
        fun keepAdmitted(value: WorkStepUi): WorkStepUi {
            if (!value.awaitingDispatch || value.state != WorkStepState.PENDING || value.dedicatedKey != null ||
                admitted[value.renderKey] != value.toolName) return value
            // Only fill the missing display marker. Current controls and all actual receipts win.
            val activity = when (value.activity) {
                ToolActivityUi.PENDING, ToolActivityUi.QUEUED -> ToolActivityUi.RUNNING
                else -> value.activity
            }
            return value.copy(awaitingDispatch = false, activity = activity)
        }
        fun step(value: WorkStepUi): WorkStepUi {
            if (value.toolName == WaitSecondsTool.NAME) {
                // A local timing sample proves this exact invocation started, even if activeToolCalls
                // was cleared before the matching result became visible. It does not confirm success.
                val timing = waiting[value.id]?.takeIf {
                    scope != null && value.owner == scope && value.state != WorkStepState.NOT_EXECUTED
                }
                val start = timing?.startedAtNanos?.takeIf { timing.elapsedMillis == null && value.waitElapsedMillis == null }
                val finished = timing?.elapsedMillis
                val timed = if (start == value.waitStartedAtNanos && finished == value.liveWaitElapsedMillis) value
                else value.copy(waitStartedAtNanos = start, liveWaitElapsedMillis = finished)
                return if (scope != null && timed.owner == scope) keepAdmitted(timed) else timed
            }
            if (scope == null || value.owner != scope) return value
            if (value.category != "terminal" && value.category != "background_job") return keepAdmitted(value)
            val label = pending[value.id]?.takeIf { it.first == value.toolName }?.second
            val awaiting = value.executionTargetLabel == null && value.state == WorkStepState.PENDING &&
                value.activity == ToolActivityUi.RUNNING &&
                (value.toolName == "terminal_exec" || value.toolName == "terminal_job_start")
            val resolved = if (label == null || value.executionTargetLabel != null) {
                if (value.awaitingExecutionTarget == awaiting) value else value.copy(awaitingExecutionTarget = awaiting)
            } else value.copy(name = "${value.name} · $label", executionTargetLabel = label, awaitingExecutionTarget = false)
            // A previous row is never evidence for a terminal execution target.
            return if (label != null) keepAdmitted(resolved) else resolved
        }
        fun content(items: List<MessageContentUi>): List<MessageContentUi> = items.mapChanges { item ->
            if (item !is MessageContentUi.Tool) item else {
                val value = step(item.step)
                if (value === item.step) item else item.copy(step = value)
            }
        }
        val projected = turns.projectTurns(stepScope = scope) { _, turn ->
            if (turn !is ChatTurnUi.Assistant) return@projectTurns turn
            val work = turn.workProcess?.let { process ->
                var restoredDispatch = false
                val segments = process.segments.mapChanges { segment ->
                    val steps = segment.steps.mapChanges { original ->
                        val next = step(original)
                        if (original.awaitingDispatch && !next.awaitingDispatch) restoredDispatch = true
                        next
                    }
                    if (steps === segment.steps) segment else segment.copy(steps = steps)
                }
                // The original summary predates projection. A queued sibling must not make
                // the header revert to awaiting dispatch while these cards are still running.
                when {
                    segments === process.segments -> process
                    restoredDispatch && process.running -> process.copy(segments = segments, summary = runningWorkSummary(segments))
                    else -> process.copy(segments = segments)
                }
            }
            val displayedContent = content(turn.content)
            val reconnect = turn.reconnectSource?.let { source ->
                val items = content(source.content)
                if (items === source.content) source else source.copy(content = items)
            }
            if (work === turn.workProcess && displayedContent === turn.content && reconnect === turn.reconnectSource) turn
            else turn.copy(workProcess = work, content = displayedContent, reconnectSource = reconnect)
        }
        if (trace.active && previousTurns.isNotEmpty()) {
            // A target can disappear without a count or streaming change. Compare the same
            // occurrence only; no labels, invocation arguments or durable identifiers in logs.
            fun lastTerminal(rows: List<ChatTurnUi>): WorkStepUi? {
                val tail = rows.lastOrNull() as? ChatTurnUi.Assistant ?: return null
                return tail.workProcess?.segments?.asReversed()?.firstNotNullOfOrNull { segment ->
                    segment.steps.lastOrNull { it.category == "terminal" || it.category == "background_job" }
                }
            }
            val before = lastTerminal(previousTurns)
            val after = lastTerminal(projected)
            if (before != null && after != null && before.owner != null && before.owner == after.owner &&
                before.renderKey == after.renderKey && before.toolName == after.toolName &&
                before.isVisibleInWorkflow != after.isVisibleInWorkflow) {
                val blocks = live?.blocks.orEmpty().filterIsInstance<MessageBlock.Tool>()
                    .filter { it.invocation.id.value == after.id }
                val block = blocks.singleOrNull()
                trace.sample("terminal_projection_visibility",
                    "terminal" to trace.replayOwnerId(after.renderKey),
                    "visible" to after.isVisibleInWorkflow, "owner_matches" to (scope == after.owner),
                    "matching_blocks" to blocks.size, "render_keys" to (renderedKeys[after.id]?.size ?: 0),
                    "result_present" to (block?.result != null),
                    "exact_target" to (block != null && targets.containsKey(block.invocation)),
                    "resolved_label" to pending.containsKey(after.id), "admitted" to (after.renderKey in admitted),
                    "awaiting_dispatch" to after.awaitingDispatch, "state" to after.state.name)
            }
        }
        return projected
    }
}
