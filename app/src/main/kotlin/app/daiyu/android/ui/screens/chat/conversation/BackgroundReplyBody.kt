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

/** Spends the retained ink cursor without a window frame; returning reads that same cursor. */
@Composable
internal fun BackgroundReplyBody(key: String, playback: ReplyPlayback, visualScope: WorkflowVisualScope,
    epoch: Long, background: () -> Boolean, read: (String) -> ChatTurnUi.Assistant?,
    onAdvance: (String, Boolean) -> Unit) {
    val parser = LocalMarkdownParser.current
    val currentBackground by rememberUpdatedState(background)
    val currentRead by rememberUpdatedState(read)
    val currentAdvance by rememberUpdatedState(onAdvance)
    val currentPlayback by rememberUpdatedState(playback)
    LaunchedEffect(key, playback.control, parser, epoch) {
        snapshotFlow { if (currentBackground() && !currentPlayback.paused && !playback.control.finished &&
            !playback.control.stopped) currentRead(key) else null }.collectLatest { turn ->
            if (turn == null || !playback.control.pending(turn)) return@collectLatest
            val content = turn.workflowContent()
            val reasoning = content.steps.filterIsInstance<MessageContentUi.Reasoning>()
            val released = visualScope.bodyWasReleased(key) || content.hasLiveAnswerTail() || content.work?.running != true &&
                reasoning.none { it.reported.activeSinceNanos != null }
            val sources = buildList {
                content.leading.filterIsInstance<MessageContentUi.Text>().forEach {
                    add(BackgroundInkSource("body:$key", MarkdownTypingSource(it.itemId, it.text, it.markdownWindow), DetachedLane.BODY))
                }
                reasoning.forEach {
                    add(BackgroundInkSource(listOf("reasoning", key, it.reported.itemId),
                        MarkdownTypingSource(it.reported.itemId, it.reported.text, it.markdownWindow),
                        if (it.reported.activeSinceNanos != null) DetachedLane.ACTIVE_REASON else DetachedLane.ENDED_REASON))
                }
                if (released) (content.body + content.pending).filterIsInstance<MessageContentUi.Text>().forEach {
                    add(BackgroundInkSource("body:$key", MarkdownTypingSource(it.itemId, it.text, it.markdownWindow), DetachedLane.BODY))
                }
            }
            val projected = projectMarkdown(sources.map { it.source.text },
                if (turn.status == RunStatus.RUNNING && parser === defaultMarkdownParser) streamingMarkdownParser else parser,
                windows = sources.map { it.source.window })
            if (!currentBackground() || currentPlayback.paused || currentRead(key) != turn) return@collectLatest
            val next = sources.mapIndexed { index, part ->
                val lane = playback.control.lane(part.slot, MarkdownParserIdentity(parser), epoch) {
                    if (part.kind == DetachedLane.BODY) visualScope.bodyBaseline(key,
                        sources.filter { it.kind == DetachedLane.BODY }.map { it.source }) else emptyList()
                }
                backgroundInkPart(lane, part.source, projected.displayTextAt(index), part.kind)
            }
            next.forEach { it.ink.detached = true }
            var before = System.nanoTime()
            try {
                while (currentBackground() && !currentPlayback.paused && !playback.control.finished &&
                    !playback.control.stopped && currentRead(key) == turn) {
                    val part = next.firstOrNull { it.ink.position < it.text.length } ?: break
                    val now = System.nanoTime()
                    if (part.ink.advanceDetached(part.text, part.boundaries, (now - before) / 1e9)) {
                        if (part.kind == DetachedLane.BODY) HapticTrace.mark(HC.BACKGROUND_CURSOR, part.ink.position.toInt())
                        if (part.kind.pulses(turn.status)) currentAdvance(key, part.kind == DetachedLane.ACTIVE_REASON)
                    }
                    before = now
                    delay(16)
                }
            } finally { next.forEach { it.ink.detached = false } }
        }
    }
}

private class BackgroundInkSource(val slot: Any, val source: MarkdownTypingSource, val kind: DetachedLane)

internal class BackgroundInkPart(val ink: MarkdownInk, val text: String, val kind: DetachedLane) {
    val boundaries = MarkdownTextBoundaries(text)
}

internal fun backgroundInkPart(lane: ReplyTypingLane, source: MarkdownTypingSource, text: String,
    kind: DetachedLane): BackgroundInkPart {
    val previous = lane.inks[source.id]
    val baseline = if (kind == DetachedLane.ENDED_REASON || lane.baseline.any { it.id == source.id }) text.length else 0
    val ink = previous?.resumeDetached(source) ?: MarkdownInk(if (previous != null) text.length else baseline, source)
        .also { lane.inks[source.id] = it }
    ink.targetLength(text.length)
    return BackgroundInkPart(ink, text, kind)
}
