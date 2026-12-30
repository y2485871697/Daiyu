package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.diagnostics.ChatGeometryTrace
import app.daiyu.android.domain.RunStatus
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.compositionLocalOf

// Count the UI source, not network bytes or visible glyphs. Mixed content supersedes legacy fields.
internal fun ChatTurnUi.Assistant.diagnosticTextLength(): Long = if (content.isNotEmpty()) {
    content.sumOf { (it as? MessageContentUi.Text)?.text?.length?.toLong() ?: 0L }
} else leadingContent.sumOf { it.text.length.toLong() } +
    if (finalContent.isEmpty()) finalText.length.toLong() else finalContent.sumOf { it.text.length.toLong() }

// Main-thread diagnostic counters for a single interval away from the bottom. Never hold a turn,
// parser, row or callback. The detached worker can run while the mounted target stays unchanged.
internal class DetachedReplyProgress {
    var inputs = 0L
    var acquisitions = 0L
    var rechecks = 0L
    var frames = 0L
    var gate: app.daiyu.android.diagnostics.RuntimeDiagnostics.Code? = null
}

internal class ReplyPresentationControl(
    private val rowKey: String?,
    initiallyLive: Boolean,
) {
    private var observedLive by mutableStateOf(initiallyLive)
    // The control can outlive the mounted row. Keep its own weak comparison,
    // not the row or its readiness state, across repeated pending/settled checks.
    private val revision = ReplyRevisionPolicy()
    private var settledTurn by mutableStateOf<ChatTurnUi.Assistant?>(null, revision)
    private var terminalDrawReceipt by mutableStateOf<ChatTurnUi.Assistant?>(null, revision)
    private var runtimeObserved by mutableStateOf(initiallyLive)
    // Diagnostic observation only. Updating it during SideEffect must not recompose the reply.
    private var terminalGateObservation: Pair<ChatTurnUi.Assistant, TerminalReplyGates>? = null

    fun observeTerminalGates(turn: ChatTurnUi.Assistant, gates: TerminalReplyGates) {
        if (matches(turn) && turn.status == RunStatus.COMPLETED && terminalDrawReceipt == null)
            terminalGateObservation = turn to gates
    }

    fun terminalGates(turn: ChatTurnUi.Assistant): TerminalReplyGates? =
        terminalGateObservation?.takeIf { it.first == turn }?.second

    // Presence only: null until released, then true until a real run takes ownership again.
    private var backgroundControlReceipt by mutableStateOf<Boolean?>(null)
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
        !hasTerminalDrawReceipt(turn) && (!revision.equivalent(settledTurn, turn) || hasUnspentInk())

    fun matches(turn: ChatTurnUi.Assistant) = turn.listKey == rowKey
    fun observeLive(runtimeOwnsRun: Boolean = false) {
        runtimeObserved = true
        observedLive = true
        // Only a real run can reopen composer controls after this reply was displayed.
        if (runtimeOwnsRun) {
            terminalDrawReceipt = null
            backgroundControlReceipt = null
            terminalGateObservation = null
        }
    }
    fun hasObservedLive() = observedLive

    // The draw receipt is snapshot-exact for rendering, but relinquishing the composer is
    // sticky for this reply. Reloading a saved projection must not bring Pause back.
    fun needsComposerControls(turn: ChatTurnUi.Assistant) = matches(turn) && runtimeObserved &&
        !finished && !turn.stopRequested && !turn.reasoningStopped &&
        terminalDrawReceipt == null && backgroundControlReceipt == null && when (turn.status) {
            RunStatus.RUNNING, RunStatus.COMPLETED -> true
            else -> false
        }
    fun hasTerminalDrawReceipt(turn: ChatTurnUi.Assistant) = revision.equivalent(terminalDrawReceipt, turn)
    // A failed or interrupted reply may still need layout, but that work cannot expose run controls.
    fun pending(turn: ChatTurnUi.Assistant) = (turn.status == RunStatus.RUNNING || turn.status == RunStatus.COMPLETED) &&
        matches(turn) && observedLive && !finished && !hasTerminalDrawReceipt(turn) &&
        (!revision.equivalent(settledTurn, turn) || pendingLanes.isNotEmpty() || hasUnspentInk())
    private fun hasUnspentInk() = lanes.values.any { lane -> lane.inks.values.any { it.hasRemaining } }
    fun setSettled(turn: ChatTurnUi.Assistant, settled: Boolean) {
        if (!matches(turn)) return
        if (settled) {
            settledTurn = turn
            if (turn.status == RunStatus.COMPLETED && !terminalInkPending(turn)) terminalFeedbackArmed = false
        }
        // Removing a lazy row revokes its viewport readiness, not an already displayed terminal reply.
        else if (turn.status == RunStatus.RUNNING && revision.equivalent(settledTurn, turn)) settledTurn = null
    }
    fun confirmTerminalDraw(turn: ChatTurnUi.Assistant) {
        if (!matches(turn) || finished || turn.status != RunStatus.COMPLETED || turn.stopRequested) return
        terminalDrawReceipt = turn
        terminalGateObservation = null
        terminalFeedbackArmed = false
    }
    fun canReleaseDetachedControls(turn: ChatTurnUi.Assistant) = turn.status == RunStatus.COMPLETED &&
        needsComposerControls(turn) && revision.equivalent(settledTurn, turn) && pendingLanes.isEmpty() && !hasUnspentInk()

    // The current mounted row reports terminal presentation complete, but scroll detachment
    // forbids a foreground draw receipt. Relinquish only the composer, not the cursor or draw state.
    fun releaseDetachedControls(turn: ChatTurnUi.Assistant) {
        if (!canReleaseDetachedControls(turn)) return
        backgroundControlReceipt = true
        terminalGateObservation = null
        terminalFeedbackArmed = false
    }

    fun settleBackgroundBody(turn: ChatTurnUi.Assistant, lane: ReplyTypingLane) {
        if (!matches(turn) || turn.status != RunStatus.COMPLETED || lane.inks.values.any { it.hasRemaining }) return
        clearLanePending(lane)
        settledTurn = turn
        if (pendingLanes.isEmpty() && !hasUnspentInk()) backgroundControlReceipt = true
        if (!terminalInkPending(turn)) terminalFeedbackArmed = false
    }

    // Only currently mounted body lanes. A retained lane for a previous reconnect cut
    // can have a full cursor even while the replacement is typing from zero.
    fun traceSwitchBody(selection: Long, elapsed: Long, liveRow: String) {
        if (!ChatGeometryTrace.active) return
        val liveSlot = "body:$liveRow"
        val sectionPrefix = "$liveSlot:workflow-section:"
        var mounted = 0
        var waiting = 0
        var source = 0L
        var cursor = 0L
        var target = 0L
        var pending: ReplyTypingLane? = null
        var pendingPart: MarkdownTypingPart? = null
        var pendingInk: MarkdownInk? = null
        var previousCut = false
        for ((key, lane) in lanes) {
            val slot = key.slot as? String ?: continue
            if (!slot.startsWith("body:") || lane.diagnosticOwner == null) continue
            mounted++
            source += lane.diagnosticSource
            val parsed = lane.motion.target ?: continue
            for (part in parsed.parts) {
                val ink = lane.inks[part.source.id]
                val position = ink?.position ?: 0.0
                cursor += position.toLong()
                target += part.length
                if (position >= part.length) continue
                waiting++
                if (pending == null || pendingInk == null && ink != null) {
                    pending = lane
                    pendingPart = part
                    pendingInk = ink
                    previousCut = slot != liveSlot && !slot.startsWith(sectionPrefix)
                }
            }
        }
        val lane = pending
        val part = pendingPart
        val ink = pendingInk
        ChatGeometryTrace.sample("reply_switch_body", "switch" to selection, "elapsed_ms" to elapsed,
            "reply" to diagnosticId, "mounted_lanes" to mounted, "source_chars" to source,
            "target_chars" to target, "cursor_chars" to cursor, "pending_parts" to waiting,
            "lane_instance" to lane?.diagnosticId, "owner" to lane?.diagnosticOwner,
            "earlier_cut" to lane?.let { previousCut }, "exact" to lane?.diagnosticExact,
            "lane_source_chars" to lane?.diagnosticSource, "lane_reopened_chars" to lane?.diagnosticReopened,
            "lane_admitted_chars" to lane?.let { it.motion.target?.let(it.motion::visible) },
            "can_advance" to lane?.diagnosticCanAdvance, "part_chars" to part?.length,
            "initial_chars" to ink?.baselineEnd, "part_cursor" to ink?.position,
            "last_drawn_chars" to ink?.diagnosticDrawCursor, "first_glyph_cursor" to ink?.firstGlyphCursor,
            "first_glyph_route" to ink?.firstGlyphRoute, "feedback_frontier" to ink?.feedbackFrontier)
    }

    /** Read-only snapshot for sparse background/foreground diagnostics. */
    fun diagnosticBodyProgress(): Pair<Int, Long> {
        val inks = lanes.filterKeys { (it.slot as? String)?.startsWith("body:") == true }.values
            .flatMap { it.inks.values }
        return inks.size to inks.sumOf { it.position.toLong() }
    }

    var detachedProgress: DetachedReplyProgress? = null

    // Inspect the first unfinished answer part without creating a lane, admitting text or acknowledging draw.
    fun traceTerminalBody(phase: String, gesture: Long) = traceBodyProgress(phase, gesture, running = false)

    fun traceBodyProgress(phase: String, gesture: Long, running: Boolean) {
        if (!ChatGeometryTrace.active) return
        val bodies = lanes.filterKeys { (it.slot as? String)?.startsWith("body:") == true }.values
        fun firstPending(body: ReplyTypingLane) = body.motion.target?.parts?.indexOfFirst { part ->
            part.length > 0 && (body.inks[part.source.id]?.position ?: 0.0) < part.length
        } ?: -1
        val lane = bodies.firstOrNull { firstPending(it) >= 0 } ?: bodies.lastOrNull()
        val target = lane?.motion?.target
        val index = lane?.let { firstPending(it) }?.takeIf { it >= 0 } ?: target?.parts?.lastIndex
        val part = index?.let { target?.parts?.getOrNull(it) }
        val ink = part?.let { lane?.inks?.get(it.source.id) }
        val admitted = if (target != null && part != null && lane != null)
            target.limit(part.source.id, lane.motion.visible(target)) else null
        val away = detachedProgress
        ChatGeometryTrace.sample(if (running) "reply_running_body" else "reply_terminal_body",
            "reply" to diagnosticId, "phase" to phase, "owner" to lane?.diagnosticOwner,
            "publication_ready" to lane?.diagnosticReady?.value, "advance_limit" to lane?.diagnosticLimit,
            "can_advance" to lane?.diagnosticCanAdvance, "parsed_source_chars" to part?.source?.text?.length,
            "ink_source_chars" to ink?.diagnosticSourceChars, "ink_target_chars" to ink?.diagnosticTargetChars,
            "feedback_frontier" to ink?.feedbackFrontier,
            "all_body_cursor_chars" to bodies.sumOf { body -> body.inks.values.sumOf { it.position.toLong() } },
            "all_body_target_chars" to bodies.sumOf { body -> body.inks.values.sumOf { it.diagnosticTargetChars.toLong() } },
            "away_inputs" to away?.inputs, "away_acquisitions" to away?.acquisitions,
            "away_frames" to away?.frames, "away_gate" to away?.gate?.name, "away_rechecks" to away?.rechecks,
            "gesture" to gesture, "body_lanes" to bodies.size, "lane_instance" to lane?.diagnosticId,
            "part_index" to index, "part_chars" to part?.length,
            "admitted_chars" to admitted, "cursor_chars" to ink?.position, "layout_chars" to ink?.layoutPosition,
            "last_drawn_chars" to ink?.diagnosticDrawCursor, "ink_detached" to ink?.detached,
            "can_step" to if (ink != null && part != null && admitted != null) ink.canStep(part.displayed, admitted) else null,
            "pending_lanes" to pendingLanes.size)
    }

    fun lane(slot: Any, parser: MarkdownParserIdentity, epoch: Long, baseline: () -> List<MarkdownTypingSource>): ReplyTypingLane =
        lanes.getOrPut(LaneKey(slot, parser, epoch)) { ReplyTypingLane(baseline().toList()) }
    // A lookup during a viewport handoff must not seed or create a typing lane.
    fun leadingInk(slot: String, parser: MarkdownParserIdentity, epoch: Long, source: MarkdownTypingSource) =
        lanes[LaneKey(slot, parser, epoch)]?.inks?.get(source.id)?.takeIf { it.settledLeading(source) }
    fun skipLane(slot: Any, reason: ReplyLaneSkip) {
        val skipped = lanes.keys.filter { it.slot == slot }
        skipped.forEach { key -> lanes.remove(key)?.let { lane ->
            if (app.daiyu.android.diagnostics.ChatGeometryTrace.active)
                app.daiyu.android.diagnostics.ChatGeometryTrace.record("reply_reveal_lane_removed",
                    "reply" to diagnosticId, "lane_instance" to lane.diagnosticId,
                    "epoch" to key.epoch, "reason" to reason.name, "reasoning" to (slot is List<*> && slot.firstOrNull() == "reasoning"),
                    "cursor" to lane.inks.values.sumOf { it.position.toInt() })
            clearLanePending(lane)
        } }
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

/** No text, conversation identifiers or tool details. */
internal data class TerminalReplyGates(
    val rowReady: Boolean,
    val revealSettled: Boolean,
    val terminalDrawn: Boolean,
    val pageActive: Boolean,
    val scrollResumed: Boolean,
    val positionPending: Boolean,
    val retainingRows: Boolean,
    val currentTurn: Boolean,
    val detached: Boolean,
    val playbackBound: Boolean,
)

/** Controller-scoped, main-thread cache. Mounting a different running chat cannot replace this chat's cursor. */
internal class ChatReplyPresentationRetention(private val capacity: Int = 8) {
    init { require(capacity > 0) }

    // A null control remembers that this exact row may reopen as idle history. It is
    // NOT evidence of layout, foreground draw, delivered tools or a running cursor.
    private data class Entry(val row: String, val control: ReplyPresentationControl?)
    // One recent reply per conversation; older same-chat replies render as history, not from live cursors.
    private val entries = linkedMapOf<String, Entry>()

    val diagnosticId by lazy(LazyThreadSafetyMode.NONE) { ChatGeometryTrace.newId() }

    fun find(conversation: String?, row: String?): ReplyPresentationControl? {
        val entry = conversation?.let(entries::get)
        val retained = entry?.takeIf { row != null && it.row == row }?.control
        // A speculative lookup never claims ownership or changes eviction order. Only the active page writes.
        if (ChatGeometryTrace.active) ChatGeometryTrace.sample("reply_retention_lookup",
            "retention" to diagnosticId,
            "conversation" to ChatGeometryTrace.replayOwnerId(conversation),
            "row" to ChatGeometryTrace.replayOwnerId(row),
            "stored_conversation" to ChatGeometryTrace.replayOwnerId(conversation.takeIf { entry != null }),
            "stored_row" to ChatGeometryTrace.replayOwnerId(entry?.row),
            "stored_reply" to entry?.control?.diagnosticId,
            "result" to when {
                conversation == null || row == null -> "missing_key"
                retained != null -> "hit"
                entry?.row == row -> "history"
                entry != null -> "other_row"
                entries.isEmpty() -> "empty"
                else -> "other_conversation"
            })
        return retained
    }

    fun historyHint(conversation: String?, row: String?): Boolean {
        val entry = entries[conversation ?: return false] ?: return false
        return entry.row == row && entry.control == null
    }

    // Only the committed page may surrender the controller's strong reference.
    // A mounted row can still need its actual ink, workflow or exact draw receipt:
    // do not clear lanes, synthesize receipts, call finish, or change eviction order.
    fun releaseToHistory(conversation: String, turn: ChatTurnUi.Assistant, showing: ReplyPresentationControl,
        restoredFrom: ReplyPresentationControl? = null) {
        val entry = entries[conversation] ?: return
        val retained = entry.control ?: return
        if (entry.row != turn.listKey || !retained.matches(turn) || !showing.matches(turn) ||
            turn.isStreaming || turn.reasoningStopped || turn.workflowPrefixSealed ||
            retained.stopped || retained.pauseRequested || showing.stopped || showing.pauseRequested) return
        if (retained === showing) {
            // In particular, a detached composer release is not a draw receipt.
            if (turn.status != RunStatus.COMPLETED || !showing.hasTerminalDrawReceipt(turn)) return
        } else {
            // The page selected a fresh, finished history baseline at mount. Never
            // retire a different cursor installed while that page was speculative.
            if (retained !== restoredFrom || !showing.finished || showing.hasObservedLive() ||
                (turn.status != RunStatus.COMPLETED && turn.status != RunStatus.FAILED)) return
        }
        entries[conversation] = Entry(entry.row, null)
    }

    fun retain(conversation: String, row: String, presentation: ReplyPresentationControl) {
        val previous = entries[conversation]
        if (entries.keys.lastOrNull() == conversation && previous?.row == row && previous.control === presentation) return
        val next = Entry(row, presentation)
        entries.remove(conversation)
        entries[conversation] = next
        val evicted = if (entries.size > capacity) entries.keys.first().also { entries.remove(it) } else null
        if (ChatGeometryTrace.active && (previous != next || evicted != null)) {
            ChatGeometryTrace.sample("reply_retention_write",
                "retention" to diagnosticId,
                "conversation" to ChatGeometryTrace.replayOwnerId(conversation),
                "row" to ChatGeometryTrace.replayOwnerId(row), "reply" to presentation.diagnosticId,
                "previous_conversation" to ChatGeometryTrace.replayOwnerId(conversation.takeIf { previous != null }),
                "previous_row" to ChatGeometryTrace.replayOwnerId(previous?.row),
                "previous_reply" to previous?.control?.diagnosticId,
                "evicted_conversation" to ChatGeometryTrace.replayOwnerId(evicted))
        }
    }
}

// The row's decorated disclosure/test key is not the reply identity used by detached playback.
internal fun reasoningPresentationLane(replyKey: String, itemId: String): List<String> =
    listOf("reasoning", replyKey, itemId)

internal enum class ReplyLaneSkip { WORKFLOW_HANDOFF, NARRATION_BASELINE, REASONING_HIDDEN, REASONING_STATIC }

/** Process-local correlation only; the composite key is never written to the trace. */
internal fun replyDrawSourceId(row: String?, lane: String, item: String): Long? =
    row?.let { ChatGeometryTrace.replayOwnerId("draw:${it.length}:$it:$lane:$item") }

internal class ReplyTypingLane(val baseline: List<MarkdownTypingSource>) {
    // Plain diagnostic fields only. Keep neither a mounted publication nor its source texts alive.
    var diagnosticOwner: Long? = null
    var diagnosticReady: kotlinx.coroutines.flow.StateFlow<Boolean>? = null
    var diagnosticLimit: Int? = null
    var diagnosticSource = 0L
    var diagnosticReopened = 0
    var diagnosticExact = false
    var diagnosticCanAdvance: Boolean? = null
    val diagnosticId by lazy(LazyThreadSafetyMode.NONE) { app.daiyu.android.diagnostics.ChatGeometryTrace.newId() }
    val inks = mutableStateMapOf<String, MarkdownInk>()
    val answerPaint = mutableMapOf<String, AnswerPaint>()
    val motion = MarkdownTypingState(baseline)
}

internal data class ReplyPlayback(val control: ReplyPresentationControl, val runtimePaused: Boolean) {
    val paused: Boolean get() = !control.finished && (runtimePaused || control.pauseRequested)
}

internal val LocalReplyPlayback = compositionLocalOf<ReplyPlayback?> { null }
// Viewport ownership is not a user pause; labels and transport keep their real state.
internal val LocalReplyCursorDetached = compositionLocalOf { false }

internal fun reasoningDisplayLabel(thinking: Boolean, paused: Boolean): String = when {
    thinking && paused -> "已暂停"
    thinking -> "正在思考…"
    else -> "已思考"
}
