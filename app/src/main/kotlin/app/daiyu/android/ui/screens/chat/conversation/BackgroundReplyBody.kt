package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import app.daiyu.android.diagnostics.HapticTrace
import app.daiyu.android.diagnostics.RuntimeDiagnostics.Code as HC
import app.daiyu.android.domain.RunStatus
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/** Spends the retained ink cursor without a window frame; returning reads that same cursor. */
@Composable
internal fun BackgroundReplyBody(key: String, playback: ReplyPlayback, visualScope: WorkflowVisualScope,
    epoch: Long, background: () -> Boolean, read: (String) -> ChatTurnUi.Assistant?,
    onAdvance: (String, Boolean) -> Unit,
    requestComplete: Boolean,
    livePart: (ChatTurnUi.Assistant) -> ReconnectPart? = { null }) {
    val parser = LocalMarkdownParser.current
    val currentBackground by rememberUpdatedState(background)
    val currentRead by rememberUpdatedState(read)
    val currentAdvance by rememberUpdatedState(onAdvance)
    val currentLivePart by rememberUpdatedState(livePart)
    val currentRequestComplete by rememberUpdatedState(requestComplete)
    val currentPlayback by rememberUpdatedState(playback)
    LaunchedEffect(key, playback.control, parser, epoch) {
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
        var before = 0L
        try {
            snapshotFlow { if (currentBackground() && !currentPlayback.paused && !playback.control.finished &&
                !playback.control.stopped) currentRead(key)?.let { Triple(it, currentLivePart(it), currentRequestComplete) } else null }.collectLatest { input ->
                if (input == null) {
                    if (currentBackground()) HapticTrace.mark(HC.BACKGROUND_READ_REJECTED)
                    ticks.close()
                    ticks = ticker()
                    before = 0L
                    return@collectLatest
                }
                val (turn, part, requestComplete) = input
                if (!playback.control.pending(turn)) { HapticTrace.mark(HC.BACKGROUND_NO_PENDING); return@collectLatest }
                val displayKey = part?.turn?.listKey ?: key
                val content = (part?.workflow ?: turn.workflowContent()).withResolvedTerminalCards().admitAnswerTail(requestComplete)
                val reasoning = content.steps.filterIsInstance<MessageContentUi.Reasoning>()
                val released = visualScope.bodyWasReleased(displayKey) || requestComplete || content.work?.running != true &&
                    reasoning.none { it.reported.activeSinceNanos != null }
                val sources = buildList {
                    content.leading.filterIsInstance<MessageContentUi.Text>().forEach {
                        add(BackgroundInkSource(MarkdownTypingSource(it.itemId, it.text, it.markdownWindow), DetachedLane.BODY))
                    }
                    reasoning.forEach {
                        add(BackgroundInkSource(MarkdownTypingSource(it.reported.itemId, it.reported.text, it.markdownWindow),
                            if (it.reported.activeSinceNanos != null) DetachedLane.ACTIVE_REASON else DetachedLane.ENDED_REASON))
                    }
                    if (released) content.body.filterIsInstance<MessageContentUi.Text>().forEach {
                        add(BackgroundInkSource(MarkdownTypingSource(it.itemId, it.text, it.markdownWindow), DetachedLane.BODY))
                    }
                }
                if (sources.isEmpty()) HapticTrace.mark(HC.BACKGROUND_WAIT)
                val projected = projectMarkdown(sources.map { it.source.text },
                    if (turn.status == RunStatus.RUNNING && parser === defaultMarkdownParser) streamingMarkdownParser else parser,
                    windows = sources.map { it.source.window })
                if (!currentBackground() || currentPlayback.paused || currentRead(key) != turn) return@collectLatest
                val bodySources = sources.filter { it.kind == DetachedLane.BODY }.map { it.source }
                val identity = MarkdownParserIdentity(parser)
                val bodyLane = playback.control.lane("body:$displayKey", identity, epoch) {
                    visualScope.bodyBaseline(displayKey, bodySources)
                }
                val next = sources.mapIndexed { index, source ->
                    val lane = if (source.kind == DetachedLane.BODY) bodyLane
                        else playback.control.lane(listOf("reasoning", displayKey, source.source.id), identity, epoch) { emptyList() }
                    val shown = source.source.copy(window = projected.windows.getOrNull(index))
                    backgroundInkPart(lane, shown, projected.displayTextAt(index), source.kind)
                }
                next.forEach { it.ink.detached = true }
                if (before == 0L) before = System.nanoTime()
                try {
                    while (currentBackground() && !currentPlayback.paused && !playback.control.finished &&
                        !playback.control.stopped && currentRead(key) == turn) {
                        val pending = next.firstOrNull { it.ink.position < it.text.length }
                        if (pending == null) {
                            // Only a complete text-only projection can settle without a foreground workflow receipt.
                            if (part == null && content.work == null && content.pending.isEmpty() && bodySources.isNotEmpty() &&
                                (content.leading + content.body).all { it is MessageContentUi.Text })
                                playback.control.settleBackgroundBody(turn, bodyLane)
                            before = 0L
                            break
                        }
                        val now = System.nanoTime()
                        // A replaced network snapshot preserves sub-frame phase, not parse or scheduling debt.
                        val seconds = (now - before).coerceIn(0L, 16_000_000L) / 1e9
                        val credits = pending.ink.advanceDetachedGraphemes(pending.text, pending.boundaries, seconds)
                        if (credits > 0) {
                            if (pending.kind == DetachedLane.BODY) HapticTrace.mark(HC.BACKGROUND_CURSOR, pending.ink.position.toInt())
                            if (pending.kind.pulses(turn.status)) {
                                val reasoningPulse = pending.kind == DetachedLane.ACTIVE_REASON
                                if (reasoningTick != reasoningPulse) {
                                    ticks.close()
                                    ticks = ticker()
                                    reasoningTick = reasoningPulse
                                }
                                ticks.offer(credits)
                            }
                        }
                        before = now
                        delay(16)
                    }
                } finally {
                    next.forEach { it.ink.detached = false }
                }
            }
        } finally { ticks.close() }
    }
}

private class BackgroundInkSource(val source: MarkdownTypingSource, val kind: DetachedLane)

internal class BackgroundInkPart(val ink: MarkdownInk, val text: String, val kind: DetachedLane) {
    val boundaries = MarkdownTextBoundaries(text)
}

internal fun backgroundInkPart(lane: ReplyTypingLane, source: MarkdownTypingSource, text: String,
    kind: DetachedLane): BackgroundInkPart {
    val previous = lane.inks[source.id]
    val baseline = if (kind == DetachedLane.ENDED_REASON || lane.baseline.any {
            it == source || it.id == source.id && it.text == source.text &&
                markdownTypingAppends(listOf(it), listOf(source))
        }) text.length else 0
    val ink = previous?.resumeDetached(source) ?: MarkdownInk(baseline, source).also {
        if (previous != null) HapticTrace.mark(HC.BODY_SOURCE_CHANGED)
        lane.inks[source.id] = it
    }
    ink.targetLength(text.length)
    return BackgroundInkPart(ink, text, kind)
}
