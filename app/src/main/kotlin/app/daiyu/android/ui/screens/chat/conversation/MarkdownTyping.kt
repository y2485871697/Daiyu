package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import app.daiyu.android.MarkdownSourceWindow
import app.daiyu.android.domain.RunStatus
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Shared observations only. A mounted archive cannot advance, receive a network
 * update, own a playback lane or enqueue a character callback. */
@Stable
internal sealed interface MarkdownPresentation {
    val diagnosticOwner: Long
    val settled: Boolean
    fun settledAtVisibleFrontier(): Boolean
    fun bodyInkComplete(): Boolean
    fun applied(id: String, visible: Int)
    fun presented(id: String)
    fun wasDrawn(id: String, text: String, window: MarkdownSourceWindow?): Boolean
    fun limit(id: String): Int
    fun visibility(id: String): State<Int>
    fun hasSource(id: String, text: String, window: MarkdownSourceWindow?): Boolean
    fun ready(id: String, text: String, window: MarkdownSourceWindow? = null): Boolean
    fun existingInk(id: String): MarkdownInk?
}

@Stable
internal class MarkdownReveal(
    private val target: MarkdownTypingTarget?,
    private val frame: State<MarkdownTypingFrame>,
    private val exact: Boolean,
    budgets: MarkdownRevealBudgets = MarkdownRevealBudgets(derivedStateOf { target }, frame),
    internal val publication: MarkdownPaintPublication = MarkdownPaintPublication(),
    val inkEnabled: Boolean = false,
    override val diagnosticOwner: Long = 0L,
    private val requestedSources: Map<String, MarkdownTypingSource> = emptyMap(),
    private val inkBaseline: Map<String, Int>? = null,
    private val reopenedInk: Map<String, Int> = emptyMap(),
    val onDocumentAdvance: () -> Unit = {},
) : MarkdownPresentation {
    override fun existingInk(id: String) = publication.inks[id]
    fun displayText(id: String) = target?.parts?.firstOrNull { it.source.id == id }?.displayed.orEmpty()
    fun sealedPart(id: String): Boolean = exact && target != null &&
        (target.terminal || target.parts.lastOrNull()?.source?.id != id)

    // Only the exact sealed projection can lend its backlog to a section handoff. Leave
    // half a second at the ordinary peak rate, including the original easing at the end.
    fun bodyHandoffEnd(bounds: MarkdownTextBoundaries): Int =
        if (inkEnabled && exact && target?.terminal == true) bounds.tailStart(120) else 0

    // A zero-length display is resolved; a missing mapping is not. Only a
    // confirmed interlude needs this rendezvous before its first text mount.
    fun interludeReady(received: List<MarkdownTypingSource>): Boolean =
        exact && received.all { it.id in reopenedInk }

    fun inkFor(id: String, stopped: Boolean): MarkdownInk {
        val original = if (inkBaseline != null) inkBaseline[id] ?: 0 else target?.let { it.limit(id, it.start) } ?: 0
        val restored = reopenedInk[id] ?: 0
        val start = maxOf(original, restored)
        val part = target?.parts?.firstOrNull { it.source.id == id }
        val previous = publication.inks[id]
        val ink = if (previous != null && part != null) {
            if (renderIsBehindInk(id, previous)) previous
            else previous.forSource(part.source, start, stopped,
                exactRewriteEnd = part.length.takeIf { requestedSources[id] == part.source })
        } else previous ?: MarkdownInk(if (stopped) 0 else start, part?.source)
        if (!stopped && restored > 0) ink.restorePrefix(restored)
        publication.inks[id] = ink
        return ink
    }
    fun renderIsBehindInk(id: String, ink: MarkdownInk): Boolean {
        val parsed = target?.parts?.firstOrNull { it.source.id == id }?.source ?: return true
        val requested = requestedSources[id] ?: return false
        return ink.aheadOf(parsed, requested)
    }
    private val completion = derivedStateOf { exact && target != null && visible() >= target.total }
    override val settled: Boolean get() = completion.value && publication.settled(target)
    // Only sampled by the synthetic section observer, never a paint or a wake-up.
    internal fun replayRestoredChars(): Int = reopenedInk.values.sum()
    internal fun replayWaitFlags(): Int = publication.replayWaitFlags() or
        (if (!exact || target == null) 1 else 0) or
        (if (target != null && visible() < target.total) 2 else 0) or
        (if (!bodyInkComplete()) 4 else 0) or
        (if (publication.settledAtVisibleFrontier() && !publication.settled(target)) 8 else 0)
    override fun settledAtVisibleFrontier() = exact && target != null && publication.settledAtVisibleFrontier()
    override fun bodyInkComplete() = !inkEnabled || target?.parts?.all { part -> part.length == 0 ||
        publication.inks[part.source.id]?.covers(part.source, part.length) == true } == true
    override fun applied(id: String, visible: Int) {
        target?.let { publication.applied(it, id, visible) }
    }
    override fun presented(id: String) {
        target?.parts?.firstOrNull { it.source.id == id }?.takeIf { limit(id) >= it.length }?.let {
            publication.presented(id, it.source)
        }
    }
    override fun wasDrawn(id: String, text: String, window: MarkdownSourceWindow?): Boolean =
        ready(id, text, window) && (displayText(id).isEmpty() || publication.wasDrawn(id, text, window))

    fun drawn(id: String) {
        target?.parts?.firstOrNull { it.source.id == id }?.takeIf { limit(id) >= it.length }?.let {
            val inkComplete = !inkEnabled || publication.inks[id]?.covers(it.source, it.length) == true
            if (inkComplete && it.length > 0) publication.drawn(it.source)
        }
    }

    private fun visible(): Int = frame.value.let { if (it.target === target) it.visible else target?.start ?: 0 }
    private val limits = target?.let { current -> current.parts.associate { part ->
        part.source.id to budgets.visibility(part.source.id)
    } }.orEmpty()
    override fun limit(id: String): Int = limits[id]?.value ?: 0
    override fun visibility(id: String): State<Int> = limits[id] ?: hiddenMarkdownVisibility
    private val readiness = target?.parts?.associate { part ->
        part.source.id to (part.source to derivedStateOf { limit(part.source.id) >= part.length })
    }.orEmpty()
    override fun hasSource(id: String, text: String, window: MarkdownSourceWindow?): Boolean =
        readiness[id]?.first?.let { it.text == text && it.window == window } == true
    override fun ready(id: String, text: String, window: MarkdownSourceWindow?): Boolean =
        readiness[id]?.let { (source, state) -> source.text == text && source.window == window && state.value } == true
}

/** Keep leaf State identities across accepted network snapshots, not just reveal frames. */
@Stable
internal class MarkdownRevealBudgets(
    private val target: State<MarkdownTypingTarget?>,
    private val frame: State<MarkdownTypingFrame>,
    val publication: MarkdownPaintPublication = MarkdownPaintPublication(),
) {
    private val parts = mutableMapOf<String, State<Int>>()
    fun visibility(id: String): State<Int> = parts.getOrPut(id) {
        derivedStateOf(androidx.compose.runtime.structuralEqualityPolicy()) {
            val current = target.value
            val progress = frame.value
            current?.limit(id, if (progress.target === current) progress.visible else current.start) ?: 0
        }
    }
}

internal class MarkdownPaintPublication(val inks: MutableMap<String, MarkdownInk> = mutableMapOf(),
    val answerPaint: MutableMap<String, AnswerPaint> = mutableMapOf(),
    val initialSources: List<MarkdownTypingSource> = emptyList(), val diagnosticOwner: Long = 0L) {
    val bodyInkIds = mutableSetOf<String>()
    private val activeInk = mutableStateMapOf<Any, Unit>()
    fun inkPending(owner: Any, busy: Boolean) { if (busy) activeInk[owner] = Unit else activeInk.remove(owner) }
    var active by mutableStateOf(false)
    private val pending = mutableStateMapOf<Any, Unit>()
    private val published = mutableStateMapOf<String, MarkdownTypingSource>()
    private val drawn = mutableStateMapOf<String, MarkdownTypingSource>()
    fun drawn(source: MarkdownTypingSource) {
        if (ready && published[source.id] == source && drawn[source.id] != source) drawn[source.id] = source
    }
    fun wasDrawn(id: String, text: String, window: MarkdownSourceWindow?) =
        drawn[id]?.let { it.text == text && it.window == window } == true
    private var installingTarget: MarkdownTypingTarget? = null
    private val installing = mutableStateMapOf<String, Int>()
    private val readyState = MutableStateFlow(true)
    val readySignal = readyState.asStateFlow()
    private val wakeups = Channel<Unit>(Channel.CONFLATED)
    fun wake() { wakeups.trySend(Unit) }
    suspend fun awaitWakeup() { wakeups.receive() }
    private fun refreshReady() {
        // The writer already knows a map changed. Do not rebuild the observed
        // derivation on each blocker inside one batch of row admissions.
        val isReady = pending.isEmpty() && installing.isEmpty()
        readyState.value = isReady
        if (isReady) wake()
    }
    // Row registration, parking and each actual paint still update their own
    // blockers. A reader of the gate only needs the zero/nonzero edge, not
    // every map mutation while another column is outstanding.
    private val publicationReady = derivedStateOf(androidx.compose.runtime.structuralEqualityPolicy()) {
        pending.isEmpty() && installing.isEmpty()
    }
    private val inkIdle = derivedStateOf(androidx.compose.runtime.structuralEqualityPolicy()) { activeInk.isEmpty() }
    val ready: Boolean get() = publicationReady.value
    fun start(target: MarkdownTypingTarget) {
        if (installingTarget === target) return
        installingTarget = target
        installing.clear()
        refreshReady()
    }
    fun reserve(target: MarkdownTypingTarget, before: Int, visible: Int) {
        if (!active || visible <= before || installingTarget !== target) return
        target.parts.forEach { part ->
            val next = target.limit(part.source.id, visible)
            if (next > target.limit(part.source.id, before)) installing[part.source.id] = next
        }
        refreshReady()
    }
    fun applied(target: MarkdownTypingTarget, id: String, visible: Int) {
        if (installingTarget !== target || installing[id] != visible) return
        installing.remove(id)
        refreshReady()
    }
    fun setPending(owner: Any, value: Boolean) {
        androidx.compose.runtime.snapshots.Snapshot.withoutReadObservation {
            if (pending.containsKey(owner) != value) {
                if (value) pending[owner] = Unit else pending.remove(owner)
                refreshReady()
            }
        }
    }
    fun presented(id: String, source: MarkdownTypingSource) { published[id] = source }
    internal fun replayWaitFlags(): Int = (if (pending.isNotEmpty()) 16 else 0) or
        (if (installing.isNotEmpty()) 32 else 0) or (if (activeInk.isNotEmpty()) 64 else 0)
    fun settledAtVisibleFrontier(): Boolean = !active || inkIdle.value && ready
    fun settled(target: MarkdownTypingTarget?): Boolean = settledAtVisibleFrontier() &&
        (!active || target != null && target.parts.all { it.length == 0 || published[it.source.id] == it.source })
}

internal val LocalMarkdownPaintPublication = staticCompositionLocalOf<MarkdownPaintPublication?> { null }
internal val LocalMarkdownReceiptClock = staticCompositionLocalOf<() -> Long> { System::nanoTime }

internal val hiddenMarkdownVisibility: State<Int> = derivedStateOf { 0 }

internal data class MarkdownTypingFrame(val target: MarkdownTypingTarget?, val visible: Int)

internal fun MarkdownTypingState.frame(target: MarkdownTypingTarget?): MarkdownTypingFrame =
    MarkdownTypingFrame(target, target?.let(::visible) ?: 0)

internal fun markdownTypingCanAdvance(canAdvance: Boolean, playback: ReplyPlayback?): Boolean =
    canAdvance && playback?.paused != true && playback?.control?.stopped != true

@Composable
internal fun rememberMarkdownReveal(
    turn: ChatTurnUi.Assistant,
    projection: MarkdownProjection?,
    resetEpoch: Long = 0L,
    onVisibleAdvance: () -> Unit = {},
    enabled: Boolean = true,
    reasoningReady: (app.daiyu.android.domain.ReportedReasoning) -> Boolean = { true },
    blockedSources: Set<String> = emptySet(),
): MarkdownReveal {
    val prefix = turn.content.takeWhile { it !is MessageContentUi.Reasoning || reasoningReady(it.reported) }
    val sources = remember(prefix, turn.finalText, turn.content.isEmpty(), enabled) {
        if (turn.content.isEmpty()) listOf(MarkdownTypingSource("final", turn.finalText))
        else prefix.filterIsInstance<MessageContentUi.Text>().map { MarkdownTypingSource(it.itemId, it.text, it.markdownWindow) }
    }
    val requested = sources.map { it.text }
    val requestedWindows = sources.map { it.window }.takeIf { it.any { window -> window != null } }.orEmpty()
    val acceptsProjection = projection?.let { isMarkdownAppend(it.sources.take(requested.size), requested) &&
        markdownWindowsAppend(it.windows.take(requested.size), requestedWindows) } == true
    val prefixProjection = remember(projection, requested.size, acceptsProjection) {
        projection?.takeIf { acceptsProjection }?.let { parsed ->
            if (requested.size >= parsed.sources.size) parsed
            else MarkdownProjection(parsed.sources.take(requested.size), parsed.blocks, parsed.parser, parsed.displayText,
                parsed.windows.take(requested.size), parsed.windowBlocks, parsed.windowDisplayText)
        }
    }
    return rememberMarkdownReveal(sources, prefixProjection, turn.isStreaming,
        turn.status != RunStatus.RUNNING && prefix.size == turn.content.size, resetEpoch, onVisibleAdvance, enabled,
        blockedSources = blockedSources, live = turn.status == RunStatus.RUNNING)
}

@Composable
internal fun rememberMarkdownReveal(
    sources: List<MarkdownTypingSource>,
    projection: MarkdownProjection?,
    streaming: Boolean,
    terminal: Boolean,
    resetEpoch: Long = 0L,
    onVisibleAdvance: () -> Unit = {},
    enabled: Boolean = true,
    allowBaselinePrefix: Boolean = true,
    blockedSources: Set<String> = emptySet(),
    live: Boolean = streaming,
    paceTerminal: Boolean = false,
    initialBaseline: List<MarkdownTypingSource>? = null,
    presentationLane: Any? = null,
    awaitPaintAdmission: Boolean = false,
    streamSnapshot: Boolean = false,
    reopenedSources: List<MarkdownTypingSource> = emptyList(),
): MarkdownReveal {
    val currentAdvance by rememberUpdatedState(onVisibleAdvance)
    val currentAwaitPaintAdmission by rememberUpdatedState(awaitPaintAdmission)
    val parser = LocalMarkdownParser.current
    val identity = MarkdownParserIdentity(parser)
    val playback = LocalReplyPlayback.current
    val presentationActive = LocalChatPresentationActive.current
    val cursorDetached = LocalReplyCursorDetached.current && presentationLane != null && playback != null
    val typingPaused = playback?.paused == true || !presentationActive || cursorDetached
    val retainedLane = remember(playback?.control, presentationLane, identity, resetEpoch) {
        presentationLane?.let { slot -> playback?.control?.lane(slot, identity, resetEpoch) { initialBaseline ?: sources } }
    }
    val baseline = remember(identity, resetEpoch, retainedLane) { retainedLane?.baseline ?: (initialBaseline ?: sources).toList() }
    // Route activation changes the clock, not the shape or compatibility of these sources.
    val baselineTexts = remember(baseline) { baseline.map { it.text } }
    val baselineWindows = remember(baseline) { baseline.map { it.window } }
    val matchesBaseline = remember(sources, baseline) { sources == baseline }
    val baselineProjection = if (matchesBaseline) projection else rememberMarkdownProjection(baselineTexts,
        windows = baselineWindows)
    val baselineLength = remember(baselineProjection, baseline, matchesBaseline, allowBaselinePrefix) {
        if (baseline.isEmpty()) 0 else markdownTypingBaselineLength(baselineProjection, baselineTexts,
            allowPrefix = matchesBaseline && allowBaselinePrefix, windows = baselineWindows)
    }
    val partIds = remember(sources) { sources.map { it.id } }
    val compatible = remember(projection, baseline, sources, allowBaselinePrefix) {
        projection?.let { allowBaselinePrefix || isMarkdownAppend(baselineTexts, it.sources) ||
            !markdownTypingAppends(baseline, sources) } == true
    }
    val parts = remember(partIds, projection, compatible) {
        projection?.takeIf { compatible }?.let { parsed -> partIds.take(parsed.sources.size).mapIndexed { index, id ->
            val displayed = MarkdownTypingSource(id, parsed.sources[index], parsed.windows.getOrNull(index))
            val displayText = parsed.displayTextAt(index)
            MarkdownTypingPart(displayed, displayText.length, displayText)
        } }
    }
    val motion = remember(identity, resetEpoch, retainedLane) { retainedLane?.motion ?: MarkdownTypingState(baseline) }
    val receiptClock = LocalMarkdownReceiptClock.current
    val receivedMotion = remember(motion, sources, typingPaused, cursorDetached) {
        if (!cursorDetached) motion.receive(sources, receiptClock(), paused = typingPaused)
        motion
    }
    val exactProjection = remember(projection, sources) {
        projection?.sources == sources.map { it.text } &&
            projection?.windows.orEmpty() == sources.map { it.window }.takeIf { it.any { window -> window != null } }.orEmpty()
    }
    val targetTerminal = terminal && exactProjection
    val restoreSources = reopenedSources.takeUnless { playback?.let { it.paused || it.control.stopped } == true }.orEmpty()
    val restoreProjection = if (restoreSources.isEmpty() || restoreSources == sources) null else
        rememberMarkdownProjection(restoreSources.map { it.text }, windows = restoreSources.map { it.window })
    val reopenedInk = remember(restoreSources, restoreProjection, parts) {
        reopenedMarkdownInk(restoreSources, restoreProjection, parts.orEmpty())
    }
    val reopenedPrefix = remember(parts, reopenedInk) {
        var count = 0L
        for (part in parts.orEmpty()) {
            val received = reopenedInk[part.source.id] ?: 0
            count += received
            if (received < part.length) break
        }
        count.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }
    if (replayWorkflowSampling && restoreSources.isNotEmpty() && reopenedPrefix > 0) {
        val projected = remember(parts) { parts.orEmpty().sumOf { it.length } }
        androidx.compose.runtime.DisposableEffect(motion, reopenedPrefix, projected) {
            app.daiyu.android.diagnostics.ChatGeometryTrace.replayWorkflow?.interlude(reopenedPrefix, projected, false)
            onDispose { }
        }
    }
    val target = remember(motion, parts, baselineLength, streaming, targetTerminal, live, paceTerminal, cursorDetached, reopenedPrefix) {
        if (cursorDetached && !streamSnapshot) motion.target
        else receivedMotion.update(parts, baselineLength, streaming, targetTerminal, live, paceTerminal, reopenedPrefix = reopenedPrefix)
    }
    val advanceLimit = remember(target, blockedSources) {
        target?.parts?.takeWhile { it.source.id !in blockedSources }?.sumOf { it.length.toLong() }
            ?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt() ?: 0
    }
    val sourcesCompatible = remember(target, sources) {
        target?.let { markdownTypingAppends(it.parts.map { part -> part.source }, sources) } == true
    }
    val stoppedPlayback = playback?.control?.stopped == true
    val finishImmediately = playback?.control?.let { it.finished && !it.stopped } == true
    val canAdvance = enabled && sourcesCompatible && !typingPaused && playback?.control?.stopped != true
    val diagnosticOwner = remember(motion) { app.daiyu.android.diagnostics.ChatGeometryTrace.newId() }
    SideEffect {
        if (app.daiyu.android.diagnostics.ChatGeometryTrace.active)
            app.daiyu.android.diagnostics.ChatGeometryTrace.record("reply_reveal_source",
                "owner" to diagnosticOwner, "reply" to playback?.control?.diagnosticId, "epoch" to resetEpoch,
                "lane" to when (val slot = presentationLane) {
                    is List<*> -> if (slot.firstOrNull() == "reasoning") "reasoning" else "other"
                    is WorkflowVisualAdmission -> "narration"
                    is String -> if (slot.startsWith("body:")) "body" else "other"
                    else -> "other"
                },
                "lane_instance" to retainedLane?.diagnosticId,
                "retained_cursor" to retainedLane?.inks?.values?.sumOf { it.position.toInt() },
                "source_count" to sources.size,
                "source_chars" to sources.sumOf { it.text.length }, "baseline_chars" to baseline.sumOf { it.text.length },
                "baseline_origin" to when { retainedLane != null -> "retained"; initialBaseline != null -> "provided"; else -> "snapshot" },
                "advance_limit" to advanceLimit, "reopened_prefix_chars" to reopenedPrefix,
                "enabled" to enabled, "terminal" to targetTerminal,
                "finish_immediately" to finishImmediately, "presentation_active" to presentationActive,
                "typing_paused" to typingPaused, "can_advance" to canAdvance,
                "projection_exact" to exactProjection, "projection_compatible" to sourcesCompatible,
                "stopped" to (playback?.control?.stopped == true))
    }
    val currentCanAdvance by rememberUpdatedState(canAdvance)
    val currentPlayback by rememberUpdatedState(playback)
    val clearance = LocalStreamingTextClearance.current
    val textClearance by rememberUpdatedState(clearance)
    val publication = remember(identity, resetEpoch, motion) { MarkdownPaintPublication(retainedLane?.inks ?: mutableMapOf(), retainedLane?.answerPaint ?: mutableMapOf(), baseline, diagnosticOwner) }
    if (retainedLane != null && app.daiyu.android.diagnostics.ChatGeometryTrace.active) SideEffect {
        retainedLane.diagnosticOwner = diagnosticOwner
        retainedLane.diagnosticReady = publication.readySignal
        retainedLane.diagnosticLimit = advanceLimit
        if (presentationLane is String && presentationLane.startsWith("body:")) {
            retainedLane.diagnosticSource = sources.sumOf { it.text.length.toLong() }
            retainedLane.diagnosticReopened = reopenedPrefix
            retainedLane.diagnosticExact = exactProjection
        }
        retainedLane.diagnosticCanAdvance = canAdvance
    }
    val frame = produceState(motion.frame(target), target, canAdvance, advanceLimit, finishImmediately, streamSnapshot, cursorDetached, enabled, sourcesCompatible, stoppedPlayback) {
        withContext(Dispatchers.Main.immediate) {
            val current = target ?: return@withContext
            if (cursorDetached) {
                // This is layout admission only; the detached lane still owns the painted cursor.
                if (streamSnapshot && enabled && sourcesCompatible && !stoppedPlayback) value = MarkdownTypingFrame(current,
                    motion.finish(current, minOf(current.total, advanceLimit)))
                return@withContext
            }
            publication.start(current)
            var shown = motion.visible(current)
            value = MarkdownTypingFrame(current, shown)
            if (finishImmediately) {
                val finished = motion.finish(current)
                if (currentAwaitPaintAdmission) publication.reserve(current, shown, finished)
                value = MarkdownTypingFrame(current, finished)
                return@withContext
            }
            if (!canAdvance) { motion.pause(current); return@withContext }
            val end = maxOf(shown, current.boundary(minOf(current.total, advanceLimit)))
            motion.narration = presentationLane is WorkflowVisualAdmission
            if (shown < end) {
                val controlWakeups = launch(start = CoroutineStart.UNDISPATCHED) {
                    snapshotFlow {
                        Triple(currentAwaitPaintAdmission, markdownTypingCanAdvance(currentCanAdvance, currentPlayback), textClearance?.held == true)
                    }.collect { publication.wake() }
                }
                try {
                    while (shown < end) {
                        val trace = app.daiyu.android.diagnostics.ChatGeometryTrace
                        var waitStarted = 0L
                        var heldAtStart = false
                        var readyAtStart = false
                        var waitFinished = false
                        try {
                            while (markdownTypingCanAdvance(currentCanAdvance, currentPlayback) &&
                                (if (textClearance?.held == true) streamSnapshot else currentAwaitPaintAdmission && !publication.ready)) {
                                if (waitStarted == 0L && trace.active) {
                                    waitStarted = System.nanoTime()
                                    heldAtStart = textClearance?.held == true
                                    readyAtStart = publication.ready
                                }
                                publication.awaitWakeup()
                            }
                            waitFinished = true
                        } finally {
                            if (waitStarted != 0L && trace.active) {
                                val elapsedMs = (System.nanoTime() - waitStarted) / 1_000_000L
                                if (elapsedMs >= 250L) trace.sample("reply_reveal_draw_wait", "owner" to diagnosticOwner,
                                    "elapsed_ms" to elapsedMs, "visible_chars" to shown, "target_chars" to end,
                                    "outcome" to if (!waitFinished) "cancelled" else if (
                                        markdownTypingCanAdvance(currentCanAdvance, currentPlayback)) "released" else "playback_blocked",
                                    "held_at_start" to heldAtStart, "ready_at_start" to readyAtStart,
                                    "held" to (textClearance?.held == true), "publication_ready" to publication.ready)
                            }
                        }
                        withFrameNanos { frameNanos ->
                            val before = shown
                            shown = when {
                                !markdownTypingCanAdvance(currentCanAdvance, currentPlayback) -> {
                                    motion.pause(current)
                                    motion.visible(current)
                                }
                                textClearance?.held == true -> {
                                    motion.hold(current, frameNanos)
                                    motion.visible(current)
                                }
                                currentAwaitPaintAdmission && !publication.ready -> motion.visible(current)
                                else -> motion.advance(current, frameNanos, end, streamSnapshot) {
                                    // Document leaves report their own draw; other leaves still use the lane callback.
                                    if (!streamSnapshot && (publication.answerPaint.isEmpty() && publication.bodyInkIds.isEmpty() || current.parts.any { part ->
                                            val id = part.source.id
                                            id !in publication.bodyInkIds && id !in publication.answerPaint && current.limit(id, end) > current.limit(id, before)
                                        })) currentAdvance()
                                }
                            }
                            if (currentAwaitPaintAdmission) publication.reserve(current, before, shown)
                            value = MarkdownTypingFrame(current, shown)
                        }
                    }
                } finally {
                    controlWakeups.cancel()
                }
            }
            if (end < current.total) motion.pause(current)
        }
    }
    val typingPending = remember(frame, target, canAdvance, advanceLimit) { derivedStateOf(androidx.compose.runtime.structuralEqualityPolicy()) {
        canAdvance && target != null && frame.value.let { progress ->
            (if (progress.target === target) progress.visible else target.start) < minOf(target.total, advanceLimit)
        }
    } }.value
    val presentationPending = remember(frame, target, enabled, sourcesCompatible) { derivedStateOf(androidx.compose.runtime.structuralEqualityPolicy()) {
        enabled && sourcesCompatible && target != null && frame.value.let { progress ->
            (if (progress.target === target) progress.visible else target.start) < target.total
        }
    } }.value
    // Observe both edges in composition, not inside SideEffect. A one-character
    // append can finish entirely in the leaf without recomposing this caller.
    // Publish only after apply; the ink and native paint gates remain independent.
    SideEffect { if (!cursorDetached) playback?.control?.reportPending(motion, presentationPending) }
    val currentCursorDetached by rememberUpdatedState(cursorDetached)
    DisposableEffect(playback?.control, motion, retainedLane) {
        onDispose {
            if (retainedLane != null && retainedLane.diagnosticOwner == diagnosticOwner) {
                retainedLane.diagnosticOwner = null
                retainedLane.diagnosticReady = null
                retainedLane.diagnosticLimit = null
                retainedLane.diagnosticCanAdvance = null
            }
            if (!currentCursorDetached) motion.target?.let { if (retainedLane == null) motion.pause(it) else motion.detach(it) }
            playback?.control?.reportPending(motion, false)
        }
    }
    val clearanceOwner = remember(motion) { Any() }
    SideEffect { clearance?.setTypingPending(clearanceOwner, typingPending) }
    DisposableEffect(clearance, clearanceOwner) {
        onDispose { clearance?.setTypingPending(clearanceOwner, false) }
    }
    val exact = remember(exactProjection, baselineLength, target, parts, sources) {
        exactProjection && baselineLength != null && target != null &&
            target.parts == parts && target.parts.map { it.source } == sources
    }
    // The layout frontier may already admit the entire received snapshot; only the initial baseline is silent.
    val inkBaseline = remember(streamSnapshot, baselineProjection, baseline, parts) {
        if (!streamSnapshot) null else {
            val parsed = baselineProjection
            val byId = parts.orEmpty().associateBy { it.source.id }
            baseline.mapIndexedNotNull { index, source ->
                val part = byId[source.id] ?: return@mapIndexedNotNull null
                if (parsed == null || parsed.sources.getOrNull(index) != source.text ||
                    !markdownTypingAppends(listOf(source), listOf(part.source))) return@mapIndexedNotNull null
                source.id to parsed.displayTextAt(index).length.coerceAtMost(part.length)
            }.toMap()
        }
    }
    val currentTarget = rememberUpdatedState(target)
    val budgets = remember(identity, resetEpoch, frame, publication) { MarkdownRevealBudgets(currentTarget, frame, publication) }
    val requestedSources = remember(sources) { sources.associateBy { it.id } }
    return remember(target, frame, exact, budgets, streamSnapshot, sources, inkBaseline, reopenedInk) {
        MarkdownReveal(target, frame, exact, budgets, budgets.publication, streamSnapshot, diagnosticOwner,
            requestedSources, inkBaseline, reopenedInk) { currentAdvance() }
    }
}

/** Route only source-compatible ink from the captured reopen snapshot into the static prefix. */
internal fun reopenedMarkdownInk(sources: List<MarkdownTypingSource>, projection: MarkdownProjection?,
    parts: List<MarkdownTypingPart>): Map<String, Int> {
    if (sources.isEmpty() || parts.isEmpty()) return emptyMap()
    val snapshot = sources.withIndex().associateBy { it.value.id }
    return parts.mapNotNull { part ->
        val (index, source) = snapshot[part.source.id] ?: return@mapNotNull null
        val length = when {
            // A projection that hasn't caught up yet can show only what has actually been parsed.
            markdownTypingAppends(listOf(part.source), listOf(source)) -> part.length
            markdownTypingAppends(listOf(source), listOf(part.source)) -> {
                // The old prefix and the new body are parsed independently. Never
                // infer a formatted prefix from the raw length or a stale window.
                if (projection == null || projection.sources.getOrNull(index) != source.text ||
                    projection.windows.getOrNull(index) != source.window) return@mapNotNull null
                val displayed = projection.displayTextAt(index)
                val baseline = MarkdownTypingPart(source, displayed.length, displayed)
                MarkdownTextBoundaries(part.displayed).floor(mappedMarkdownFrontier(baseline, part, baseline.length))
            }
            else -> 0
        }
        part.source.id to length
    }.toMap()
}

internal fun markdownTypingBaselineLength(
    projection: MarkdownProjection?,
    baseline: List<String>,
    allowPrefix: Boolean,
    windows: List<app.daiyu.android.MarkdownSourceWindow?> = emptyList(),
): Int? = projection?.takeIf { (it.sources == baseline || (allowPrefix && isMarkdownAppend(it.sources, baseline))) &&
    (it.windows == windows.takeIf { requested -> requested.any { window -> window != null } }.orEmpty() ||
        allowPrefix && markdownWindowsAppend(it.windows, windows.takeIf { requested -> requested.any { window -> window != null } }.orEmpty())) }?.let { parsed ->
    parsed.sources.indices.sumOf { parsed.displayTextAt(it).length.toLong() }
        .coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
}
