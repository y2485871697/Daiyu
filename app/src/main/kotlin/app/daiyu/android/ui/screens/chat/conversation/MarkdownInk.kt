package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.diagnostics.HapticTrace
import app.daiyu.android.diagnostics.RuntimeDiagnostics.Code as HC


import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.text.TextLayoutResult

/** Position is a fractional UTF-16 offset for drawing; the clock spends graphemes, not code units. */
internal class MarkdownInk(start: Int, private var source: MarkdownTypingSource? = null) {
    fun forSource(next: MarkdownTypingSource, baseline: Int, stopped: Boolean, exactRewriteEnd: Int? = null): MarkdownInk {
        if (stopped) return this
        val previous = source
        if (previous == null || previous != next && !markdownTypingAppends(listOf(previous), listOf(next))) {
            // The renderer can allocate ink before the first parse. That placeholder is not a rewrite.
            val rewrite = exactRewriteEnd != null && previous != null && previous.id == next.id && previous.text.isNotEmpty()
            val start = if (rewrite) checkNotNull(exactRewriteEnd) else baseline
            val trace = app.daiyu.android.diagnostics.ChatGeometryTrace
            if (trace.active) trace.record("reply_ink_source",
                "previous_chars" to previous?.text?.length, "source_chars" to next.text.length,
                "previous_cursor_chars" to position, "start_chars" to start, "silent_rewrite" to rewrite)
            return MarkdownInk(start, next)
        }
        source = next
        return this
    }

    private var documentEnd by mutableIntStateOf(start)
    private val remaining = derivedStateOf { position < documentEnd }
    val hasRemaining: Boolean get() = remaining.value
    fun targetLength(length: Int) { documentEnd = length }

    private var leafEnds = emptyList<Int>()
    fun layoutLeaves(ends: List<Int>) { leafEnds = ends }

    val baselineEnd = start
    var position by mutableDoubleStateOf(start.toDouble()); private set
    private val paintedEnds = mutableMapOf<Int, Double>()
    fun paintPosition(offset: Int, length: Int, stopped: Boolean): Double {
        val visible = (position - offset).coerceIn(0.0, length.toDouble())
        if (stopped) return (paintedEnds[offset] ?: 0.0).coerceAtMost(visible)
        if (position >= offset && position <= offset.toDouble() + length) lastDrawnProgress = position
        paintedEnds[offset] = visible
        return visible
    }
    fun paintPositionForWrap(offset: Int): Double = paintedEnds[offset] ?: 0.0
    fun paintedLength(offset: Int): Int = (paintedEnds[offset] ?: 0.0).toInt()
    private var tickFrontier = start
    var hasPaintedGlyph by mutableStateOf(false)
        private set
    fun resumePainted(next: MarkdownTypingSource): MarkdownInk? {
        val previous = source ?: return null
        if (!hasPaintedGlyph || previous != next && !markdownTypingAppends(listOf(previous), listOf(next))) return null
        source = next
        return this
    }
    fun aheadOf(parsed: MarkdownTypingSource, requested: MarkdownTypingSource): Boolean {
        val current = source ?: return false
        return parsed != current && markdownTypingAppends(listOf(parsed), listOf(current)) &&
            markdownTypingAppends(listOf(current), listOf(requested))
    }
    fun resumeDetached(next: MarkdownTypingSource): MarkdownInk? {
        val previous = source ?: return null
        if (previous != next && !markdownTypingAppends(listOf(previous), listOf(next))) return null
        source = next
        return this
    }
    fun covers(next: MarkdownTypingSource, length: Int) = source == next && position >= length
    var onGlyphDrawn: ((Int) -> Unit)? = null
    fun reportDraw(offset: Int, whole: Int, boundaries: MarkdownTextBoundaries) {
        val end = offset + whole
        if (end > 0 && !hasPaintedGlyph) hasPaintedGlyph = true
        if (end <= tickFrontier) return
        var start = (tickFrontier - offset).coerceAtLeast(0)
        tickFrontier = end
        val notify = onGlyphDrawn ?: run { HapticTrace.mark(HC.INK_NO_LISTENER); return }
        var count = 0
        while (start < whole && count < ReplyCharacterTicks.BURST) {
            start = boundaries.next(start)
            count++
        }
        if (count > 0) { HapticTrace.mark(HC.INK_DRAW, count); notify(count) }
    }
    private var lastDrawnProgress by mutableDoubleStateOf(-1.0)

    fun canStep(text: String, limit: Int): Boolean = position >= limit ||
        lastDrawnProgress == position || text.getOrNull(position.toInt()) == '\uFFFC'

    // Layout may include the first glyph to bootstrap draw, never an entire unpainted batch.
    fun layoutEnd(admitted: Int, stopped: Boolean): Int {
        val frontier = if (stopped) lastDrawnProgress.coerceAtLeast(0.0) else position
        val bootstrap = if (!stopped && frontier == 0.0) 1 else 0
        return maxOf(bootstrap, kotlin.math.ceil(frontier).toInt()).coerceAtMost(admitted)
    }

    fun visibleHeight(layout: TextLayoutResult, offset: Int, stopped: Boolean): Int {
        val length = layout.layoutInput.text.length
        val local = if (stopped) paintedEnds[offset] ?: 0.0 else position - offset
        if (local < 0.0 || length == 0 || stopped && local == 0.0) return 0
        if (local == 0.0) return kotlin.math.ceil(layout.getLineBottom(0)).toInt()
        if (local >= length) return layout.size.height
        val last = (kotlin.math.ceil(local).toInt() - 1).coerceIn(0, length - 1)
        return kotlin.math.ceil(layout.getLineBottom(layout.getLineForOffset(last))).toInt()
    }

    fun advance(text: String, boundaries: MarkdownTextBoundaries, limit: Int, seconds: Double) {
        if (detached || !canStep(text, limit)) return
        step(text, boundaries, limit, seconds)
    }

    val glyphPaint by lazy(LazyThreadSafetyMode.NONE) { Paint() }
    var detached by mutableStateOf(false)
    // This is the same cursor the next on-screen layout will read, not a motor queue.
    fun advanceDetached(text: String, boundaries: MarkdownTextBoundaries, seconds: Double): Boolean =
        advanceDetachedGraphemes(text, boundaries, seconds) > 0

    fun advanceDetachedGraphemes(text: String, boundaries: MarkdownTextBoundaries, seconds: Double): Int {
        if (!detached || position >= text.length) return 0
        step(text, boundaries, text.length, seconds)
        val end = boundaries.floor(position.toInt())
        if (end <= tickFrontier) return 0
        var start = boundaries.floor(tickFrontier)
        tickFrontier = end
        var count = 0
        while (start < end && count < ReplyCharacterTicks.BURST) {
            val next = boundaries.next(start)
            if ((start until next).any { text[it] != '\uFFFC' }) count++
            start = next
        }
        return count
    }

    private fun step(text: String, boundaries: MarkdownTextBoundaries, limit: Int, seconds: Double) {
        val admittedEnd = boundaries.floor(limit.coerceIn(0, text.length))
        val leafIndex = leafEnds.binarySearch(position.toInt()).let { if (it >= 0) it + 1 else -it - 1 }
        val end = if (detached) admittedEnd else minOf(admittedEnd, leafEnds.getOrNull(leafIndex) ?: admittedEnd)
        if (position >= end) return
        var start = boundaries.floor(position.toInt())
        var next = boundaries.next(start)
        val fraction = (position - start) / (next - start)
        // At 48 remaining graphemes the upstream speed already saturates (48 / .2 == 240).
        var scan = start
        var count = 0
        while (scan < admittedEnd && count < 49) { scan = boundaries.next(scan); count++ }
        var budget = ((count - fraction) / .2).coerceIn(36.0, 240.0) * seconds.coerceIn(0.0, .05) + fraction
        while (budget >= 1.0 && next <= end) {
            start = next
            budget -= 1.0
            if (start == end) break
            next = boundaries.next(start)
        }
        val cursor = if (start == end) end.toDouble() else start + (next - start) * budget
        val integer = kotlin.math.round(cursor)
        // A few accumulated ULPs must not admit an extra, effectively invisible glyph.
        position = if (kotlin.math.abs(cursor - integer) <= Math.ulp(cursor) * 4) integer else cursor
    }
}

internal val LocalMarkdownInk = staticCompositionLocalOf<MarkdownInk?> { null }
internal val LocalInkOffset = staticCompositionLocalOf { -1 }

@Composable
internal fun rememberPartInk(reveal: MarkdownReveal, id: String, bodyPaintFeedback: Boolean = false): MarkdownInk? {
    if (!reveal.inkEnabled) return null
    val text = reveal.displayText(id)
    val bounds = remember(text) { MarkdownTextBoundaries(text) }
    val currentText by rememberUpdatedState(text)
    val currentBounds by rememberUpdatedState(bounds)
    val admission = reveal.visibility(id)
    val stopped = LocalReplyPlayback.current?.control?.stopped == true
    val ink = remember(reveal, id, stopped) { reveal.inkFor(id, stopped) }
    val paused = ink.detached || LocalReplyPlayback.current?.let { it.paused || it.control.stopped } == true || !LocalChatPresentationActive.current
    val busy by remember(ink, admission) { derivedStateOf { ink.position < admission.value.toDouble() } }
    val control = LocalReplyPlayback.current?.control
    val playback = LocalReplyPlayback.current
    val currentPlayback by rememberUpdatedState(playback)
    val clearance = LocalStreamingTextClearance.current
    val latestFeedback by rememberUpdatedState(reveal.onDocumentAdvance)
    if (bodyPaintFeedback) DisposableEffect(ink, paused, reveal.publication, id) {
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        val ticks = ReplyCharacterTicks(android.os.SystemClock::uptimeMillis,
            { task, time -> handler.postAtTime(task, time) }, { handler.removeCallbacks(it) }) {
            if (!paused && currentPlayback?.let { it.paused || it.control.stopped } != true) latestFeedback()
            else HapticTrace.mark(HC.INK_CALLBACK_BLOCKED)
        }
        reveal.publication.bodyInkIds.add(id)
        ink.onGlyphDrawn = if (paused) null else ticks::offer
        onDispose { ticks.close(); ink.onGlyphDrawn = null; reveal.publication.bodyInkIds.remove(id) }
    }
    val following = busy && !paused
    SideEffect { clearance?.setTypingPending(ink, following) }
    DisposableEffect(ink, clearance) { onDispose { clearance?.setTypingPending(ink, false) } }
    SideEffect {
        if (!reveal.renderIsBehindInk(id, ink)) ink.targetLength(text.length)
        reveal.publication.inkPending(ink, busy && control?.stopped != true)
        control?.reportPending(ink, busy)
    }
    DisposableEffect(ink, control) { onDispose { reveal.publication.inkPending(ink, false); control?.reportPending(ink, false) } }
    LaunchedEffect(ink, admission, busy, paused) {
        if (busy && !paused) {
            var before = withFrameNanos { it }
            while (ink.position < admission.value.toDouble() && !ink.detached) {
                withFrameNanos { now ->
                    // advance rejects unpainted ink; blocked frames must not accrue time debt.
                    if (currentPlayback?.let { it.paused || it.control.stopped } != true)
                        ink.advance(currentText, currentBounds, admission.value, (now - before) / 1e9)
                    before = now
                }
            }
        }
    }
    return ink
}

internal fun ContentDrawScope.drawMarkdownInk(layout: TextLayoutResult?, ink: MarkdownInk?, offset: Int,
    boundaries: MarkdownTextBoundaries?, stopped: Boolean) {
    if (ink == null || boundaries == null) { drawContent(); return }
    if (layout == null) return
    val end = layout.layoutInput.text.length
    val p = ink.paintPosition(offset, end, stopped)
    if (p >= end) { drawContent(); if (!stopped && end > 0) ink.reportDraw(offset, end, boundaries); return }
    val whole = boundaries.floor(p.toInt())
    val scope = this
    if (whole > 0) clipPath(layout.getPathForRange(0, whole)) { scope.drawContent() }
    val next = boundaries.next(whole).coerceAtMost(end)
    if (p > whole && next > whole) {
        val glyph = layout.getPathForRange(whole, next)
        clipPath(glyph) {
            val canvas = drawContext.canvas
            canvas.saveLayer(glyph.getBounds(), ink.glyphPaint.apply { alpha = ((p - whole) / (next - whole)).toFloat() })
            try { scope.drawContent() } finally { canvas.restore() }
        }
    }
    if (!stopped && whole > 0) ink.reportDraw(offset, whole, boundaries)
}
