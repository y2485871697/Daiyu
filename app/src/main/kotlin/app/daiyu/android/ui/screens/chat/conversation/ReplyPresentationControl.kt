package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.domain.RunStatus
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf

internal class ReplyPresentationControl(
    private val rowKey: String?,
    initiallyLive: Boolean,
) {
    private var observedLive by mutableStateOf(initiallyLive)
    private var settledTurn by mutableStateOf<ChatTurnUi.Assistant?>(null)
    private var terminalDrawReceipt by mutableStateOf<ChatTurnUi.Assistant?>(null)
    private var runtimeObserved by mutableStateOf(initiallyLive)
    private var backgroundControlReceipt by mutableStateOf<ChatTurnUi.Assistant?>(null)
    var pauseRequested by mutableStateOf(false)
        private set
    var finished by mutableStateOf(false)
        private set

    private data class LaneKey(val slot: Any, val parser: MarkdownParserIdentity, val epoch: Long)
    private val lanes = mutableMapOf<LaneKey, ReplyTypingLane>()
    // One active reply owns its visual state even if its window is rebuilt.
    val workflowScope = WorkflowVisualScope(baseline = false)
    val diagnosticId by lazy(LazyThreadSafetyMode.NONE) { app.daiyu.android.diagnostics.ChatGeometryTrace.newId() }
    private val pendingLanes = mutableStateMapOf<Any, Unit>()

    // Only seeing this very reply run arms its terminal draw callbacks. History can
    // report pending layout work, but neither that nor remounting may arm feedback.
    private var terminalFeedbackArmed = false
    fun updateFeedback(turn: ChatTurnUi.Assistant) {
        if (!matches(turn)) return
        if (turn.status == RunStatus.RUNNING) terminalFeedbackArmed = !turn.stopRequested
        else if (turn.status != RunStatus.COMPLETED || !terminalInkPending(turn)) terminalFeedbackArmed = false
    }
    fun permitsTerminalFeedback(turn: ChatTurnUi.Assistant) = terminalFeedbackArmed &&
        turn.status == RunStatus.COMPLETED && !turn.stopRequested && !pauseRequested && terminalInkPending(turn)

    // Workflow motion can keep the composer busy without a glyph left to pulse.
    private fun terminalInkPending(turn: ChatTurnUi.Assistant) = matches(turn) && observedLive && !finished &&
        !hasTerminalDrawReceipt(turn) && (settledTurn != turn || hasUnspentInk())

    fun matches(turn: ChatTurnUi.Assistant) = turn.listKey == rowKey
    fun observeLive() { runtimeObserved = true; observedLive = true }
    fun hasObservedLive() = observedLive

    // Lane readiness can oscillate during layout/remount. Only a terminal receipt (or stopping)
    // relinquishes the composer control for this reply. A historical lane cannot acquire it.
    fun needsComposerControls(turn: ChatTurnUi.Assistant) = matches(turn) && runtimeObserved &&
        !finished && !turn.stopRequested && !turn.reasoningStopped && when (turn.status) {
            RunStatus.RUNNING -> true
            RunStatus.COMPLETED -> !hasTerminalDrawReceipt(turn) && backgroundControlReceipt != turn
            else -> false
        }
    fun hasTerminalDrawReceipt(turn: ChatTurnUi.Assistant) = terminalDrawReceipt == turn
    // A failed or interrupted reply may still need layout, but that work cannot expose run controls.
    fun pending(turn: ChatTurnUi.Assistant) = (turn.status == RunStatus.RUNNING || turn.status == RunStatus.COMPLETED) &&
        matches(turn) && observedLive && !finished && !hasTerminalDrawReceipt(turn) &&
        (settledTurn != turn || pendingLanes.isNotEmpty() || hasUnspentInk())
    private fun hasUnspentInk() = lanes.values.any { lane -> lane.inks.values.any { it.hasRemaining } }
    fun setSettled(turn: ChatTurnUi.Assistant, settled: Boolean) {
        if (!matches(turn)) return
        if (settled) {
            settledTurn = turn
            if (turn.status == RunStatus.COMPLETED && !terminalInkPending(turn)) terminalFeedbackArmed = false
        }
        // Removing a lazy row revokes its viewport readiness, not an already displayed terminal reply.
        else if (turn.status == RunStatus.RUNNING && settledTurn == turn) settledTurn = null
    }
    fun confirmTerminalDraw(turn: ChatTurnUi.Assistant) {
        if (!matches(turn) || finished || turn.status != RunStatus.COMPLETED || turn.stopRequested) return
        terminalDrawReceipt = turn
        terminalFeedbackArmed = false
    }
    fun settleBackgroundBody(turn: ChatTurnUi.Assistant, lane: ReplyTypingLane) {
        if (!matches(turn) || turn.status != RunStatus.COMPLETED || lane.inks.values.any { it.hasRemaining }) return
        clearLanePending(lane)
        settledTurn = turn
        if (pendingLanes.isEmpty() && !hasUnspentInk()) backgroundControlReceipt = turn
        if (!terminalInkPending(turn)) terminalFeedbackArmed = false
    }

    fun lane(slot: Any, parser: MarkdownParserIdentity, epoch: Long, baseline: () -> List<MarkdownTypingSource>): ReplyTypingLane =
        lanes.getOrPut(LaneKey(slot, parser, epoch)) { ReplyTypingLane(baseline().toList()) }
    fun skipLane(slot: Any) {
        val skipped = lanes.keys.filter { it.slot == slot }
        skipped.forEach { key -> lanes.remove(key)?.let(::clearLanePending) }
    }
    private fun clearLanePending(lane: ReplyTypingLane) {
        pendingLanes.remove(lane.motion)
        lane.inks.values.forEach { pendingLanes.remove(it) }
    }
    fun reportPending(token: Any, pending: Boolean) {
        if (pending && !finished) { observedLive = true; pendingLanes[token] = Unit }
        else pendingLanes.remove(token)
    }
    fun pause(paused: Boolean) { if (!finished) pauseRequested = paused }
    var stopped by mutableStateOf(false)
        private set
    fun stopAtVisible() { if (observedLive) stopped = true; finish() }
    fun finish() { finished = true; pauseRequested = false }
}

internal class ChatReplyPresentationRetention {
    private var owner: Pair<String, String>? = null
    private var control: ReplyPresentationControl? = null

    fun find(conversation: String?, row: String?): ReplyPresentationControl? =
        control.takeIf { conversation != null && row != null && owner == (conversation to row) }

    fun retain(conversation: String, row: String, presentation: ReplyPresentationControl) {
        owner = conversation to row
        control = presentation
    }
}

internal class ReplyTypingLane(val baseline: List<MarkdownTypingSource>) {
    val inks = mutableStateMapOf<String, MarkdownInk>()
    val answerPaint = mutableMapOf<String, AnswerPaint>()
    val motion = MarkdownTypingState(baseline)
}

internal data class ReplyPlayback(val control: ReplyPresentationControl, val runtimePaused: Boolean) {
    val paused: Boolean get() = !control.finished && (runtimePaused || control.pauseRequested)
}

internal val LocalReplyPlayback = staticCompositionLocalOf<ReplyPlayback?> { null }
// Viewport ownership is not a user pause; labels and transport keep their real state.
internal val LocalReplyCursorDetached = staticCompositionLocalOf { false }

internal fun reasoningDisplayLabel(thinking: Boolean, paused: Boolean): String = when {
    thinking && paused -> "已暂停"
    thinking -> "正在思考…"
    else -> "已思考"
}
