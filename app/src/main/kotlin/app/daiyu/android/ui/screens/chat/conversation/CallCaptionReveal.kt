package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.runtime.*

/** Pure text adapter over the conversation's character clock, including paced final snapshots. */
internal class CallCaptionTypingState {
    private var motion = MarkdownTypingState(emptyList())
    private var previous = ""
    private var current: MarkdownTypingTarget? = null
    fun update(text: String, complete: Boolean): MarkdownTypingTarget {
        current?.let { if (text == previous && complete == it.terminal) return it }
        var start = 0
        if (!text.startsWith(previous)) {
            val shown = current?.let { MarkdownTextBoundaries(previous).end(motion.visible(it)) } ?: 0
            start = revisedCaptionFrontier(previous, text, shown)
            motion = MarkdownTypingState(emptyList())
        }
        previous = text
        return checkNotNull(motion.update(listOf(MarkdownTypingPart(MarkdownTypingSource("caption", text), text.length)),
            start, streaming = !complete, terminal = complete, live = true, paceTerminal = true)).also { current = it }
    }
    fun visible(target: MarkdownTypingTarget) = motion.visible(target)
    fun pause(target: MarkdownTypingTarget) = motion.pause(target)
    fun advance(target: MarkdownTypingTarget, nanos: Long) = motion.advance(target, nanos)
}

/** Map the painted position across an in-place ASR revision, within the same caption epoch. */
private fun revisedCaptionFrontier(old: String, revised: String, shown: Int): Int {
    val prefix = old.commonPrefixWith(revised).length
    if (shown <= prefix) return shown
    val suffix = old.substring(prefix).commonSuffixWith(revised.substring(prefix)).length
    val oldEditEnd = old.length - suffix
    val newEditEnd = revised.length - suffix
    val mapped = when {
        // An unchanged tail that was visible stays visible, even when the correction changed length.
        shown >= oldEditEnd -> newEditEnd + shown - oldEditEnd
        // Inside a revised range, keep the painted frontier instead of replaying its prefix.
        else -> minOf(shown, newEditEnd)
    }
    return MarkdownTextBoundaries(revised).end(mapped)
}

@Composable
internal fun rememberCallCaptionReveal(text: String, complete: Boolean, running: Boolean,
    spokenCharacters: Int? = null): State<String> {
    if (spokenCharacters != null) {
        var end = spokenCharacters.coerceIn(0, text.length)
        if (end > 0 && end < text.length && text[end - 1].isHighSurrogate() && text[end].isLowSurrogate()) end--
        return rememberUpdatedState(text.take(end))
    }
    val motion = remember { CallCaptionTypingState() }
    val target = remember(text, complete) { motion.update(text, complete) }
    val boundaries = remember(text) { MarkdownTextBoundaries(text) }
    val active by rememberUpdatedState(running)
    val frame = produceState(MarkdownTypingFrame(target, target.start), target, running) {
        var shown = motion.visible(target)
        value = MarkdownTypingFrame(target, shown)
        if (!running) { motion.pause(target); return@produceState }
        while (shown < target.total) {
            shown = withFrameNanos { nanos ->
                if (active) motion.advance(target, nanos) else { motion.pause(target); motion.visible(target) }
            }
            value = MarkdownTypingFrame(target, shown)
        }
    }
    return remember(text, target, frame) { derivedStateOf {
        val shown = frame.value.let { if (it.target === target) it.visible else target.start }
        text.take(boundaries.end(shown))
    } }
}
