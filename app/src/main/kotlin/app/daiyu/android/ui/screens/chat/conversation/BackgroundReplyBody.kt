package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.platform.LocalContext
import app.daiyu.android.diagnostics.ChatGeometryTrace
import app.daiyu.android.diagnostics.HapticTrace
import app.daiyu.android.diagnostics.RuntimeDiagnostics
import app.daiyu.android.diagnostics.WindowFramePerformance
import app.daiyu.android.diagnostics.RuntimeDiagnostics.Code as HC
import app.daiyu.android.domain.RunStatus
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/** Effect-local hints, not a second AST cache. Only the last section can survive a
 * collectLatest handoff. A cancelled parse never replaces the previous projection. */
internal class BackgroundMarkdown {
    private var section: String? = null
    private val hints = mutableMapOf<Pair<MarkdownParserIdentity, Boolean>, java.lang.ref.WeakReference<MarkdownProjection>>()

    fun clear() {
        section = null
        hints.clear()
    }

    suspend fun project(key: String, sources: List<MarkdownTypingSource>,
        parser: (String) -> List<app.daiyu.android.MarkdownBlock>, narration: Boolean = false): MarkdownProjection {
        if (section != key) {
            hints.clear()
            section = key
        }
        val slot = MarkdownParserIdentity(parser) to narration
        val previous = hints[slot]?.get()
        // Exact identity of the parser is part of the slot. Compare before allocating
        // request lists; an equal source with a different window is a different input.
        if (previous != null && previous.sources.size == sources.size && sources.indices.all { i ->
            previous.sources[i] == sources[i].text && previous.windows.getOrNull(i) == sources[i].window
        }) return previous
        val text = if (sources.size == 1) listOf(sources[0].text) else sources.map { it.text }
        val windows = if (sources.any { it.window != null }) sources.map { it.window } else emptyList()
        return projectMarkdown(text, parser, previous = previous, windows = windows).also {
            hints[slot] = java.lang.ref.WeakReference(it)
        }
    }
}

// One existing lane, never a second worker. The collector owns the cursor even
// when caught up or awaiting a strictly compatible append. Only advanceSection
// spends time and it still verifies the exact input before every tick. Releasing
// at every collectLatest cancellation would remount entire offscreen tables.
internal class ViewportBodyOwner {
    private var held: MarkdownInk? = null
    private var leading = false
    // Borrow only the exact displayed string we projected for the settled lead.
    // No AST, second baseline or strong reference to an obsolete source.
    private var input: java.lang.ref.WeakReference<String>? = null
    private var output: java.lang.ref.WeakReference<String>? = null
    fun offerLeading(source: MarkdownTypingSource, displayed: String) {
        val ink = held ?: return
        if (!leading || !ink.continuesViewport(this, source) || !ink.settledLeading(source) ||
            ink.position != displayed.length.toDouble() || output?.get() === displayed && input?.get() === source.text) return
        input = java.lang.ref.WeakReference(source.text)
        output = java.lang.ref.WeakReference(displayed)
    }
    fun displayedLeading(source: MarkdownTypingSource): String? {
        val ink = held ?: return null
        if (!leading || input?.get() != source.text || !ink.continuesViewport(this, source) ||
            !ink.settledLeading(source)) return null
        return output?.get()?.takeIf { it.length.toDouble() == ink.position }
    }
    fun prepare(source: MarkdownTypingSource?, isLeading: Boolean = false) {
        if (source == null || isLeading != leading || held?.continuesViewport(this, source) != true ||
            isLeading && held?.settledLeading(source) != true) release()
    }
    fun acquire(ink: MarkdownInk, isLeading: Boolean = false) {
        if (held !== ink || leading != isLeading) release()
        leading = isLeading
        held = ink
        ink.claimViewport(this)
    }
    fun release() {
        held?.releaseViewport(this)
        held = null
        input = null
        output = null
    }
}

internal fun AssistantWorkflowContent.singleViewportBody(): MarkdownTypingSource? {
    if (work != null || steps.isNotEmpty() || pending.isNotEmpty() || leading.isNotEmpty()) return null
    val item = body.singleOrNull() as? MessageContentUi.Text ?: return null
    if (item.markdownWindow != null || item.text.isEmpty()) return null
    return MarkdownTypingSource(item.itemId, item.text)
}

// A single immutable leading text has its own body lane before reasoning and
// tools. Never keep a reasoning/tool cursor or an answer gated by those steps.
internal fun AssistantWorkflowContent.viewportLeading(): MarkdownTypingSource? {
    if (steps.isEmpty() || sections.isNotEmpty()) return null
    val item = leading.singleOrNull() as? MessageContentUi.Text ?: return null
    if (item.markdownWindow != null || item.text.isEmpty()) return null
    fun sharesId(sibling: MessageContentUi) = sibling is MessageContentUi.Text && sibling.itemId == item.itemId
    if (body.any(::sharesId) || pending.any(::sharesId) || steps.any(::sharesId)) return null
    return MarkdownTypingSource(item.itemId, item.text)
}

/** Spends the retained ink cursor without a visible row or window frame. */
@Composable
internal fun BackgroundReplyBody(key: String, playback: ReplyPlayback, visualScope: WorkflowVisualScope,
    epoch: Long, background: () -> Boolean, read: (String) -> ChatTurnUi.Assistant?,
    onAdvance: (String, Boolean) -> Unit,
    requestComplete: Boolean,
    viewportDetached: () -> Boolean = { false },
    interlude: ReopenedInterlude? = null,
    readInterlude: () -> ReopenedInterlude? = { interlude },
    livePart: (ChatTurnUi.Assistant) -> ReconnectPart? = { null }) {
    // Observe the handoff inside the detached collector, not at list scope.
    val currentInterlude by rememberUpdatedState(readInterlude)
    val parser = LocalMarkdownParser.current
    val traceHost = WindowFramePerformance.forContext(LocalContext.current)
    val activityBackground by rememberUpdatedState(background)
    val currentRead by rememberUpdatedState(read)
    val currentAdvance by rememberUpdatedState(onAdvance)
    val currentLivePart by rememberUpdatedState(livePart)
    val currentViewportDetached by rememberUpdatedState(viewportDetached)
    // The viewport predicate is authoritative for a resumed window. Never require a
    // second, independently remembered callback to agree about which tail is clipped.
    fun currentBackground() = currentViewportDetached() || activityBackground()
    val currentRequestComplete by rememberUpdatedState(requestComplete)
    val currentPlayback by rememberUpdatedState(playback)
    // The mounted row suspends its ink on this same derived layout edge. Commit the
    // handoff with composition even if no further stream publication or drag arrives.
    // Only the ownership bit restarts the collector, never individual scroll offsets.
    val viewportOwner = viewportDetached()
    LaunchedEffect(key, playback.control, visualScope, parser, epoch, traceHost, viewportOwner) {
        fun uptime() = System.nanoTime() / 1_000_000L
        var reasoningTick = false
        var scheduled: kotlinx.coroutines.Job? = null
        fun ticker() = ReplyCharacterTicks(::uptime,
            { task, time -> scheduled = launch { delay((time - uptime()).coerceAtLeast(0)); task.run() } },
            { scheduled?.cancel() }) {
            if (currentBackground() && !currentPlayback.paused && !playback.control.finished &&
                !playback.control.stopped && currentRead(key)?.let { !reasoningTick || it.status == RunStatus.RUNNING } == true)
                currentAdvance(key, reasoningTick)
        }
        var ticks = ticker()
        var viewportTickAt: Long? = null
        fun viewportAdvance(now: Long, reasoning: Boolean) {
            val previousTick = viewportTickAt
            if (previousTick == null || now - previousTick >= ReplyCharacterTicks.PERIOD * 1_000_000L) {
                viewportTickAt = now
                currentAdvance(key, reasoning)
            }
        }
        var viewportGate: HC? = null
        var progress: DetachedReplyProgress? = null
        fun viewportDiagnostic(code: HC, remaining: Int = -1) {
            progress?.gate = code
            if (!RuntimeDiagnostics.enabled || !currentViewportDetached() || viewportGate == code) return
            viewportGate = code
            RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.REPLY_WAIT_DRAW, code, size = remaining.toLong())
        }
        // A transient null cancels collectLatest's active cursor. A completed reply has
        // no next delta to wake it, so observe one extra invalidation on that edge.
        val recheck = mutableIntStateOf(0)
        // collectLatest cancels on each network publication. Retain one clock sample
        // only for the same cursor within this effect (owner, parser, epoch, route).
        val markdown = BackgroundMarkdown()
        var previousInk: MarkdownInk? = null
        var previousFrame = 0L
        val identity = MarkdownParserIdentity(parser)
        val prefix = visualScope.backgroundPrefix(playback.control, identity, epoch)
        val owner = ViewportBodyOwner()
        var firstResume = true
        try {
            snapshotFlow {
                recheck.intValue
                val away = currentViewportDetached()
                // Don't let the outgoing effect acquire the same viewport cursor first.
                // Activity background playback must still start without a composition frame.
                if ((if (away) viewportOwner else activityBackground()) && !currentPlayback.paused &&
                    !playback.control.finished && !playback.control.stopped) currentRead(key)?.let {
                    BackgroundReplyInput(it, currentLivePart(it), currentRequestComplete, away, currentInterlude())
                } else null
            }.collectLatest { input ->
                // Count ownership changes instead of logging every stream chunk or frame. A new
                // publication may cancel projection before acquisition or before the first tick.
                progress = if (ChatGeometryTrace.active && (input?.viewportDetached ?: currentViewportDetached()))
                    (progress ?: DetachedReplyProgress()).apply { inputs++; gate = null }
                else null
                playback.control.detachedProgress = progress
                if (input == null) {
                    owner.release()
                    markdown.clear()
                    previousInk = null
                    if (!currentViewportDetached()) viewportGate = null
                    else viewportDiagnostic(if (currentPlayback.paused) HC.VIEWPORT_REPLY_PAUSED else HC.VIEWPORT_REPLY_INACTIVE)
                    if (currentBackground()) {
                        HapticTrace.mark(HC.BACKGROUND_READ_REJECTED)
                        val fallback = traceHost?.backgroundReplyTraceSink()
                        if (ChatGeometryTrace.active || fallback != null) ChatGeometryTrace.replyHandoff(fallback,
                            "reply" to playback.control.diagnosticId, "phase" to "no_active_projection",
                            "paused" to currentPlayback.paused, "finished" to playback.control.finished,
                            "stopped" to playback.control.stopped)
                    }
                    ticks.close()
                    ticks = ticker()
                    viewportTickAt = null
                    // Re-read the original snapshot, never spend the previous turn. A second
                    // null is equal in snapshotFlow: no polling when the source really left.
                    // A valid input, return to foreground or effect disposal cancels the wait.
                    if (viewportOwner && currentViewportDetached() && !currentPlayback.paused &&
                        !playback.control.finished && !playback.control.stopped) {
                        withFrameNanos { }
                        if (currentViewportDetached() && !currentPlayback.paused &&
                            !playback.control.finished && !playback.control.stopped) {
                            progress?.let { it.rechecks++ }
                            recheck.intValue++
                        }
                    }
                    return@collectLatest
                }
                val (turn, part, requestComplete, detachedAtAcquire) = input
                if (turn.stopRequested || !playback.control.pending(turn)) {
                    owner.release()
                    previousInk = null
                    viewportDiagnostic(HC.VIEWPORT_REPLY_NO_PENDING)
                    HapticTrace.mark(HC.BACKGROUND_NO_PENDING)
                    val fallback = traceHost?.backgroundReplyTraceSink()
                    if (ChatGeometryTrace.active || fallback != null) ChatGeometryTrace.replyHandoff(fallback,
                        "reply" to playback.control.diagnosticId, "phase" to "no_pending",
                        "viewport_detached" to detachedAtAcquire, "running" to (turn.status == RunStatus.RUNNING))
                    return@collectLatest
                }
                val source = part?.workflow ?: turn.workflowContent()
                val activity = source.work?.controlActivity
                if (activity == ToolActivityUi.PAUSED || activity == ToolActivityUi.PAUSING) {
                    owner.release()
                    previousInk = null
                    viewportDiagnostic(HC.VIEWPORT_REPLY_PAUSED)
                    return@collectLatest
                }
                val sections = source.presentationSections()
                // No carry-over across an Activity handoff, terminal, reconnect,
                // interlude or section boundary. Only the first BODY can be kept.
                val independent = if (viewportOwner && detachedAtAcquire && part == null && input.interlude == null &&
                    turn.status == RunStatus.RUNNING && !turn.reasoningStopped && !requestComplete)
                    sections.singleOrNull() else null
                val leading = independent?.viewportLeading()
                val continuous = leading ?: independent?.singleViewportBody()
                owner.prepare(continuous, leading != null)
                val rowKey = part?.turn?.listKey ?: key
                if (leading != null && currentViewportDetached() && !currentPlayback.paused &&
                    !playback.control.stopped && !playback.control.finished && currentRead(key) == turn) {
                    // Bind the existing, fully spent leading lane before suspending for
                    // a different part. No mutation of its source or advancement here.
                    val slot = "body:${workflowSectionKey(rowKey, 0)}"
                    val old = playback.control.leadingInk(slot, identity, epoch, leading)
                    if (old == null) owner.release()
                    else if (!old.detached) owner.acquire(old, isLeading = true)
                }
                suspend fun advanceSection(index: Int, section: AssistantWorkflowContent): Boolean {
                    val displayKey = workflowSectionKey(rowKey, index)
                    val sectionComplete = index < sections.lastIndex || requestComplete
                    val content = section.withResolvedTerminalCards().admitAnswerTail(sectionComplete)
                        .withLiveProse(visualScope.bodyWasReleased(displayKey))
                    val reasoning = content.steps.filterIsInstance<MessageContentUi.Reasoning>()
                    val stream = turn.status == RunStatus.RUNNING
                    val effectiveParser = if (stream && parser === defaultMarkdownParser) streamingMarkdownParser else parser
                    val narration = content.steps.mapNotNull { step ->
                        (step as? MessageContentUi.Text)?.let { MarkdownTypingSource(it.itemId, it.text, it.markdownWindow) }
                    }
                    val narrationProjection = if (narration.isEmpty()) null else
                        markdown.project(displayKey, narration, effectiveParser, narration = true)
                    val released = visualScope.bodyWasReleased(displayKey) || sectionComplete || content.work?.running != true &&
                        reasoning.none { it.reported.activeSinceNanos != null }
                    val sources = buildList {
                        for (it in content.leading) if (it is MessageContentUi.Text) {
                            add(BackgroundInkSource(MarkdownTypingSource(it.itemId, it.text, it.markdownWindow), DetachedLane.BODY))
                        }
                        reasoning.forEach {
                            add(BackgroundInkSource(MarkdownTypingSource(it.reported.itemId, it.reported.text, it.markdownWindow),
                                if (it.reported.activeSinceNanos != null) DetachedLane.ACTIVE_REASON else DetachedLane.ENDED_REASON))
                        }
                        if (released) for (it in content.body) if (it is MessageContentUi.Text) {
                            add(BackgroundInkSource(MarkdownTypingSource(it.itemId, it.text, it.markdownWindow), DetachedLane.BODY))
                        }
                    }
                    if (sources.isEmpty()) HapticTrace.mark(HC.BACKGROUND_WAIT)
                    // Use the same parser for a body part on either side of the viewport handoff.
                    val streamingPart = streamingBodyPart(part?.turn ?: turn, content, sectionComplete)
                    // Only the default, non-streaming parser on the same effect,
                    // slot, source and epoch. Do not put the finished introduction
                    // back into a changing group of thought/answer inputs.
                    val borrowed = if (leading != null && parser === defaultMarkdownParser &&
                        sources.firstOrNull()?.kind == DetachedLane.BODY && sources.first().source == leading &&
                        leading.id != streamingPart) owner.displayedLeading(leading) else null
                    val from = if (borrowed == null) 0 else 1
                    // Usually only the final thought or final body is left. Project that
                    // source directly, without a grouping map, boxed indices or a second
                    // intermediate list. Keep parser, slot and cancellation rules identical.
                    fun parserAt(index: Int) = sources[index].let { item ->
                        if (item.kind != DetachedLane.BODY || item.source.id == streamingPart) effectiveParser else parser
                    }
                    val display = Array(sources.size) { "" }
                    if (borrowed != null) display[0] = borrowed
                    if (sources.size == from + 1) {
                        val projected = markdown.project(displayKey, listOf(sources[from].source), parserAt(from))
                        display[from] = projected.displayTextAt(0)
                    } else if (sources.size > from && (from + 1 until sources.size).all { parserAt(it) === parserAt(from) }) {
                        // A batch of steps sharing one parser needs neither a map nor boxed indices.
                        val inputs = List(sources.size - from) { sources[from + it].source }
                        val projected = markdown.project(displayKey, inputs, parserAt(from))
                        for (i in inputs.indices) display[from + i] = projected.displayTextAt(i)
                    } else if (sources.size > from) {
                        val parserByIndex = (from until sources.size).groupBy { parserAt(it) }
                        parserByIndex.forEach { (mode, indices) ->
                            val inputs = indices.map { sources[it].source }
                            val projected = markdown.project(displayKey, inputs, mode)
                            indices.forEachIndexed { offset, index -> display[index] = projected.displayTextAt(offset) }
                        }
                    }
                    val leadingCount = content.leading.count { it is MessageContentUi.Text }
                    val bodySources = sources.mapNotNull { if (it.kind == DetachedLane.BODY) it.source else null }
                    val interludePrefix = if (turn.reasoningStopped) null else
                        input.interlude?.prefix(displayKey, section, hasSuccessor = index < sections.lastIndex)
                    val reopened = interludePrefix ?: visualScope.reopenedBody(displayKey)
                    val restored = if (reopened.isEmpty() || bodySources.isEmpty()) emptyMap() else {
                        // Leading prose precedes the card. A request boundary alone proves neither
                        // that the card closed nor that the newly admitted pending tail was seen.
                        val closed = content.work == null || visualScope.bodyWasReleased(displayKey) &&
                            visualScope.backgroundClosed(displayKey, content.steps)
                        val answerCount = if (released && (closed || interludePrefix != null)) section.body.count { it is MessageContentUi.Text } else 0
                        val parts = sources.mapIndexedNotNull { i, item ->
                            if (item.kind != DetachedLane.BODY) null
                            else MarkdownTypingPart(item.source, display[i].length, display[i])
                        }.take(leadingCount + answerCount)
                        // As in rememberMarkdownReveal, project the captured sources with the
                        // configured parser, then map into the current (possibly streaming) display.
                        val projection = if (parts.isEmpty() || reopened == bodySources) null else
                            projectMarkdown(reopened.map { it.text }, parser, windows = reopened.map { it.window })
                        reopenedMarkdownInk(reopened, projection, parts)
                    }
                    if (!currentBackground() || currentPlayback.paused || playback.control.stopped ||
                        playback.control.finished || currentRead(key) != turn) return false
                    val bodyLane = playback.control.lane("body:$displayKey", identity, epoch) {
                        visualScope.bodyBaseline(displayKey, bodySources)
                    }
                    val next = sources.mapIndexed { index, source ->
                        val lane = if (source.kind == DetachedLane.BODY) bodyLane
                            else playback.control.lane(reasoningPresentationLane(displayKey, source.source.id), identity, epoch) { emptyList() }
                        val shown = source.source
                        backgroundInkPart(lane, shown, display[index], source.kind,
                            if (source.kind == DetachedLane.BODY && (interludePrefix == null || index < leadingCount))
                                restored[shown.id] ?: 0 else 0)
                    }
                    val reasoningInk = reasoning.mapIndexed { index, step -> step.reported.itemId to next[leadingCount + index] }.toMap()
                    val handoff = visualScope.handoff(displayKey, reasoning.map { it.reported })
                    val workflowAdmission = content.work?.let { visualScope.owner(displayKey, content.steps, running = true) }
                    val narrationLane = workflowAdmission?.takeIf { narrationProjection != null }?.let { admission ->
                        playback.control.lane(admission, identity, epoch) { admission.liveBaseline(narration) }
                    }
                    val narrationParts = narrationProjection?.let { projection ->
                        narration.mapIndexed { index, source ->
                            val text = projection.displayTextAt(index)
                            source.id to MarkdownTypingPart(source.copy(window = projection.windows.getOrNull(index)), text.length, text)
                        }.toMap()
                    }.orEmpty()
                    val baselineLength = if (narrationLane == null || narrationLane.baseline.isEmpty()) 0 else {
                        val baseline = narrationLane.baseline
                        val projection = projectMarkdown(baseline.map { it.text }, effectiveParser, windows = baseline.map { it.window })
                        baseline.indices.sumOf { projection.displayTextAt(it).length }
                    }
                    if (!currentBackground() || currentPlayback.paused || currentRead(key) != turn) return false
                    val motion = narrationLane?.motion?.also { it.narration = false }
                    val narrationTarget = motion?.let {
                        it.receive(narration, System.nanoTime())
                        it.update(narrationParts.values.toList(), baselineLength, stream, !stream, live = stream)
                    }
                    var workflowIndex = 0
                    var narrationPrefix = 0
                    var admittedThrough = 0
                    val leadingInk = next.take(leadingCount)
                    val answerInk = next.drop(leadingCount + reasoning.size)
                    var restoreAfterClose = interludePrefix != null
                    var releaseReason: String? = null
                    fun traceHandoff(phase: String) {
                        val fallback = traceHost?.backgroundReplyTraceSink()
                        if (!ChatGeometryTrace.active && fallback == null) return
                        val bodyDisplayChars = leadingInk.sumOf { it.text.length } + answerInk.sumOf { it.text.length }
                        val bodyCursor = leadingInk.sumOf { it.ink.position.toInt().coerceAtMost(it.text.length) } +
                            answerInk.sumOf { it.ink.position.toInt().coerceAtMost(it.text.length) }
                        ChatGeometryTrace.replyHandoff(fallback, "reply" to playback.control.diagnosticId,
                            "phase" to phase, "release_reason" to releaseReason, "background" to currentBackground(), "epoch" to epoch,
                            "viewport_detached" to detachedAtAcquire,
                            "reconnect_part" to (part != null), "running" to stream,
                            "reasoning_items" to reasoningInk.size,
                            "reasoning_chars" to reasoningInk.values.sumOf { it.text.length },
                            "reasoning_cursor" to reasoningInk.values.sumOf { it.ink.position.toInt() },
                            "body_cursor" to bodyCursor, "body_display_chars" to bodyDisplayChars,
                            "body_remaining_chars" to (bodyDisplayChars - bodyCursor),
                            "narration_cursor" to if (motion != null && narrationTarget != null) motion.visible(narrationTarget) else 0,
                            "retained_scope" to visualScope.diagnosticId,
                            "narration_lane_instance" to narrationLane?.diagnosticId,
                            "workflow_steps" to content.steps.size, "workflow_cursor" to workflowIndex,
                            "background_admitted" to admittedThrough, "answer_released" to released,
                            "workflow_closed" to visualScope.backgroundClosed(displayKey, content.steps))
                    }
                    progress?.let { it.acquisitions++ }
                    traceHandoff("acquire")
                    val firstBody = next.firstOrNull()
                    val keep = continuous != null && firstBody != null && firstBody.kind == DetachedLane.BODY &&
                        sources.first().source == continuous && currentViewportDetached() &&
                        !currentPlayback.paused && !playback.control.stopped && !playback.control.finished &&
                        (if (leading == null) next.size == 1 && leadingCount == 0
                         else leadingCount == 1 && firstBody.ink.settledLeading(leading) &&
                             firstBody.ink.position == firstBody.text.length.toDouble())
                    if (keep) {
                        owner.acquire(checkNotNull(firstBody).ink, leading != null)
                        if (leading != null && parser === defaultMarkdownParser && leading.id != streamingPart)
                            owner.offerLeading(leading, display[0])
                        for (i in 1 until next.size) next[i].ink.detached = true
                    } else {
                        owner.release()
                        next.forEach { it.ink.detached = true }
                    }
                    var before: Long? = null
                    suspend fun nextFrame(): Long = if (detachedAtAcquire) withFrameNanos { it }
                        else { delay(16); System.nanoTime() }
                    try {
                        while (currentBackground() && !currentPlayback.paused && !playback.control.finished &&
                            !playback.control.stopped && currentRead(key) == turn) {
                            val now = nextFrame()
                            progress?.let { it.frames++ }
                            if (!currentBackground() || currentPlayback.paused || playback.control.finished ||
                                playback.control.stopped || currentRead(key) != turn) break
                            // Do not promote the answer while any earlier workflow step still owns playback.
                            var pending = leadingInk.firstOrNull { it.hasRemaining() }
                            var waitForSource = false
                            if (pending == null && workflowAdmission != null) {
                                visualScope.releaseLeading(displayKey)
                                if (motion != null && narrationTarget != null && motion.target !== narrationTarget) {
                                    releaseReason = "narration_target_replaced"
                                    break
                                }
                                while (workflowIndex < content.steps.size) {
                                    when (val item = content.steps[workflowIndex]) {
                                        is MessageContentUi.Text -> {
                                            val end = narrationPrefix + (narrationParts[item.itemId]?.length ?: 0)
                                            if (motion != null && narrationTarget != null && motion.visible(narrationTarget) < end) {
                                                // Only real inter-step prose progress, never a new snapshot or a tool arrival.
                                                if (motion.narrationDue(narrationTarget, end,
                                                        !stream || sectionComplete || workflowIndex < content.steps.lastIndex,
                                                        System.nanoTime())) motion.finish(narrationTarget, end)
                                                else motion.advance(narrationTarget, now, end) {
                                                    if (detachedAtAcquire && stream) viewportAdvance(now, false)
                                                }
                                                break
                                            }
                                            narrationPrefix = end
                                        }
                                        is MessageContentUi.Reasoning -> {
                                            val thought = reasoningInk[item.reported.itemId]
                                            if (thought != null && thought.kind == DetachedLane.ENDED_REASON && thought.hasRemaining()) {
                                                thought.ink.drain(true, System.nanoTime(), thought.text.length)
                                            }
                                            pending = thought?.takeIf { it.hasRemaining() }
                                            if (pending != null || item.reported.activeSinceNanos != null) {
                                                waitForSource = pending == null
                                                break
                                            }
                                            handoff.completeInBackground(item.reported, item.markdownWindow, epoch)
                                        }
                                        else -> Unit
                                    }
                                    workflowIndex++
                                }
                                val through = (workflowIndex + 1).coerceAtMost(content.steps.size)
                                if (admittedThrough < through) {
                                    visualScope.advanceBackgroundEntry(displayKey, content.steps, through)
                                    admittedThrough = through
                                }
                            }
                            // An unresolved terminal can remove the entire card after the raw
                            // successor has confirmed the interlude. Wait for leading ink in
                            // both cases, but never synthesize a closure for a filtered card.
                            if (pending == null && workflowIndex == content.steps.size && released &&
                                (content.work?.running != true || sectionComplete)) {
                                if (workflowAdmission != null) visualScope.closeInBackground(displayKey, content.steps)
                                if (restoreAfterClose) {
                                    answerInk.forEachIndexed { i, part ->
                                        val end = restored[bodySources[leadingCount + i].id] ?: 0
                                        if (end > 0) {
                                            if (app.daiyu.android.BuildConfig.APPLICATION_ID == "app.daiyu.android.synthetic") {
                                                val added = end - part.ink.position.toInt()
                                                if (added > 0) ChatGeometryTrace.replayWorkflow?.interlude(added, part.text.length, true)
                                            }
                                            part.ink.restorePrefix(end)
                                        }
                                    }
                                    restoreAfterClose = false
                                }
                            }
                            val waitForWorkflow = workflowAdmission != null && workflowIndex < content.steps.size
                            if (pending == null && !waitForWorkflow) pending = answerInk.firstOrNull { it.hasRemaining() }
                            if (pending == null) previousInk = null
                            if (pending == null && waitForWorkflow) {
                                viewportDiagnostic(if (waitForSource) HC.VIEWPORT_REPLY_WAITING_SOURCE else HC.VIEWPORT_REPLY_WAITING_WORKFLOW)
                                before = now
                                if (waitForSource) break
                                continue
                            }
                            if (pending == null) {
                                viewportDiagnostic(if (released && content.pending.isEmpty()) HC.VIEWPORT_REPLY_CAUGHT_UP
                                    else HC.VIEWPORT_REPLY_WAITING_WORKFLOW)
                                // Only a complete text-only projection can settle without a foreground workflow receipt.
                                if (part == null && sections.size == 1 && content.work == null && content.pending.isEmpty() && bodySources.isNotEmpty() &&
                                    (content.leading + content.body).all { it is MessageContentUi.Text })
                                    playback.control.settleBackgroundBody(turn, bodyLane)
                                if (released && content.pending.isEmpty()) {
                                    if (index < sections.lastIndex) {
                                        visualScope.finishBackgroundSection(displayKey, section)
                                        prefix.complete(index, section, bodyLane, sources.mapIndexedNotNull { i, item ->
                                            if (item.kind == DetachedLane.BODY) item.source to display[i].length else null
                                        })
                                    }
                                    return true
                                }
                                break
                            }
                            // A replaced network snapshot preserves sub-frame phase, not parse or scheduling debt.
                            val start = before ?: if (pending.ink === previousInk && now - previousFrame in 1L..50_000_000L)
                                previousFrame else now
                            previousInk = pending.ink
                            previousFrame = now
                            val seconds = (now - start).coerceIn(0L, 80_000_000L) / 1e9
                            val wake = System.nanoTime()
                            if (pending.kind == DetachedLane.BODY) {
                                val sealed = sectionComplete || !stream || pending !== (answerInk.lastOrNull() ?: leadingInk.lastOrNull()) ||
                                    (pending in leadingInk && content.steps.isNotEmpty())
                                if (pending.ink.drain(sealed, wake, pending.text.length)) {
                                    before = now
                                    continue
                                }
                            }
                            val credits = pending.ink.advanceDetachedGraphemes(pending.text, pending.boundaries,
                                pending.ink.linePacing.interval(seconds, wake),
                                viewportBody = detachedAtAcquire && turn.status == RunStatus.COMPLETED &&
                                    pending.kind == DetachedLane.BODY)
                            if (credits > 0) {
                                if (pending.kind == DetachedLane.BODY) {
                                    viewportDiagnostic(HC.VIEWPORT_REPLY_ADVANCING, pending.text.length - pending.ink.position.toInt())
                                    HapticTrace.mark(HC.BACKGROUND_CURSOR, pending.ink.position.toInt())
                                }
                                if (pending.kind.pulses(turn.status) || pending.continuesLiveReason(detachedAtAcquire || activityBackground(), turn.status)) {
                                    val reasoningPulse = pending.kind != DetachedLane.BODY
                                    if (reasoningTick != reasoningPulse) {
                                        ticks.close()
                                        ticks = ticker()
                                        reasoningTick = reasoningPulse
                                    }
                                    if (detachedAtAcquire) viewportAdvance(now, reasoningPulse)
                                    else ticks.offer(credits)
                                }
                            }
                            before = now
                        }
                    } finally {
                        traceHandoff("release")
                        if (!keep) next.forEach { it.ink.detached = false }
                        else {
                            for (i in 1 until next.size) next[i].ink.detached = false
                            if (!currentViewportDetached() || currentPlayback.paused ||
                                playback.control.stopped || playback.control.finished) owner.release()
                        }
                        if (narrationTarget != null) motion?.pause(narrationTarget)
                    }
                    return false
                }
                // Use the same section keys and order as the foreground. A blocked section
                // cannot spend later text's cursor while the window is detached.
                // Only skip whole boundaries that this scope actually completed in
                // order. A rewrite invalidates the suffix, including an equal later row.
                val first = prefix.resume(rowKey, sections)
                if (app.daiyu.android.BuildConfig.APPLICATION_ID == "app.daiyu.android.synthetic") {
                    ChatGeometryTrace.replayWorkflow?.let { replay ->
                        // Count the actual skipped range, never the unvalidated boundary count.
                        var bodies = 0
                        for (i in 0 until first) {
                            val section = sections[i]
                            if (section.body.any { it is MessageContentUi.Text && it.text.isNotEmpty() } ||
                                section.leading.any { it is MessageContentUi.Text && it.text.isNotEmpty() }) bodies++
                        }
                        replay.backgroundResume(first, bodies, firstResume, detachedAtAcquire)
                    }
                    firstResume = false
                }
                for (index in first..sections.lastIndex) {
                    if (!advanceSection(index, sections[index])) break
                }
            }
        } finally {
            owner.release()
            if (playback.control.detachedProgress === progress) playback.control.detachedProgress = null
            ticks.close()
        }
    }
}

private data class BackgroundReplyInput(val turn: ChatTurnUi.Assistant, val part: ReconnectPart?,
    val requestComplete: Boolean, val viewportDetached: Boolean, val interlude: ReopenedInterlude?)

private class BackgroundInkSource(val source: MarkdownTypingSource, val kind: DetachedLane)

internal class BackgroundInkPart(val ink: MarkdownInk, val text: String, val kind: DetachedLane) {
    val boundaries = MarkdownTextBoundaries(text)
    fun hasRemaining() = ink.position < text.length

    // The last chunk may end the thought while the same live ink is still typing.
    // A newly loaded ended summary starts at its full length and stays silent.
    fun continuesLiveReason(viewportDetached: Boolean, status: RunStatus) =
        viewportDetached && status == RunStatus.RUNNING && kind == DetachedLane.ENDED_REASON &&
            ink.baselineEnd < text.length
}

internal fun backgroundInkPart(lane: ReplyTypingLane, source: MarkdownTypingSource, text: String,
    kind: DetachedLane, restored: Int = 0): BackgroundInkPart {
    val previous = lane.inks[source.id]
    val baseline = if (kind == DetachedLane.ENDED_REASON || lane.baseline.any {
            it == source || it.id == source.id && it.text == source.text &&
                markdownTypingAppends(listOf(it), listOf(source))
        }) text.length else 0
    val retained = previous?.resumeDetached(source)
    val ink = retained ?: MarkdownInk(maxOf(baseline, restored), source).also {
        if (previous != null) HapticTrace.mark(HC.BODY_SOURCE_CHANGED)
        lane.inks[source.id] = it
    }
    if (app.daiyu.android.BuildConfig.APPLICATION_ID == "app.daiyu.android.synthetic" && kind == DetachedLane.BODY) {
        ChatGeometryTrace.replayWorkflow?.let { replay ->
            // Units are projected UTF-16 offsets per acquisition, not unique characters.
            // Do not credit a lane baseline, a rejected cursor or the same prefix twice.
            val kept = retained?.position?.toInt()?.coerceIn(0, text.length) ?: 0
            val start = if (retained == null) baseline else kept
            replay.backgroundBody(kept, (restored.coerceAtMost(text.length) - start).coerceAtLeast(0))
        }
    }
    if (restored > 0) ink.restorePrefix(restored)
    ink.dynamicPlayback = true
    if (kind == DetachedLane.ACTIVE_REASON) ink.drain(false, 0L, 0)
    ink.targetLength(text.length)
    return BackgroundInkPart(ink, text, kind)
}
