package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.diagnostics.ReplayFrameProbe
import app.daiyu.android.diagnostics.ScrollDrawTiming
import app.daiyu.android.diagnostics.ScrollTextTiming

import app.daiyu.android.diagnostics.HapticTrace
import app.daiyu.android.diagnostics.ChatGeometryTrace.BodyPace
import app.daiyu.android.diagnostics.RuntimeDiagnostics.Code as HC


import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.text.TextLayoutResult

internal const val REPLY_DRAIN_MS = 200L

// Only the native draw path can write these facts. A scheduled cursor, a
// measured paragraph and a selection rebind are not evidence of a draw.
private class MarkdownDrawReceipts {
    var lastDrawnProgress by ReplayFrameProbe.tag(ReplayFrameProbe.Source.INK_PAINT, mutableDoubleStateOf(-1.0))
        private set
    var lastReceiptStart = -1; private set
    var lastReceiptLength = -1; private set

    var firstGlyphCursor: Double? = null; private set
    var firstGlyphRoute: String? = null; private set
    var hasPaintedGlyph by ReplayFrameProbe.tag(ReplayFrameProbe.Source.INK, mutableStateOf(false))
        private set
    private val paintedEnds = mutableMapOf<Int, Double>()
    val ends: Map<Int, Double> get() = paintedEnds

    fun visiblePosition(offset: Int, length: Int, stopped: Boolean, cursor: Double): Double {
        val visible = (cursor - offset).coerceIn(0.0, length.toDouble())
        if (stopped) return (paintedEnds[offset] ?: 0.0).coerceAtMost(visible)
        return visible
    }

    fun confirmPosition(offset: Int, length: Int, cursor: Double, visible: Double) {
        acknowledgeDraw(offset, length, cursor)
        paintedEnds[offset] = visible
    }
    fun acknowledgeDraw(offset: Int, length: Int, cursor: Double) {
        if (cursor >= offset && cursor <= offset.toDouble() + length) {
            if (app.daiyu.android.diagnostics.ChatGeometryTrace.active) {
                lastReceiptStart = offset
                lastReceiptLength = length
            }
            lastDrawnProgress = cursor
        }
    }
    // A mask can expose a prefix, but not the current scheduled endpoint.
    // Remember it for stop/wrap without moving the native draw gate backwards.
    fun paintedPrefix(offset: Int, whole: Int) { paintedEnds[offset] = whole.toDouble() }
    fun paintPositionForWrap(offset: Int): Double = paintedEnds[offset] ?: 0.0
    fun paintedLength(offset: Int): Int = (paintedEnds[offset] ?: 0.0).toInt()

    inline fun recordGlyph(offset: Int, whole: Int, lastAdvanceRoute: String?,
        crossinline position: @DisallowComposableCalls () -> Double,
    ) {
        val end = offset + whole
        if (whole > 0 && firstGlyphCursor == null) {
            firstGlyphCursor = Snapshot.withoutReadObservation { position() }
            firstGlyphRoute = lastAdvanceRoute ?: "initial"
        }
        // This is a receipt, not an input to this draw. The state setter already
        // suppresses equal writes; the first true must wake readers, not the writer.
        if (end > 0) hasPaintedGlyph = true
    }
}

/** Position is a fractional UTF-16 offset for drawing; the clock spends graphemes, not code units. */
internal class MarkdownInk(start: Int, private var source: MarkdownTypingSource? = null,
    private val archiveMount: ArchiveProse.Mount? = null) : MarkdownLeafInk, MarkdownWrapInput {
    val archiveProse get() = archiveMount?.prose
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

    private var documentEnd by ReplayFrameProbe.tag(ReplayFrameProbe.Source.INK, mutableIntStateOf(start))
    private val remaining = derivedStateOf(structuralEqualityPolicy()) { position < documentEnd }
    val hasRemaining: Boolean get() = remaining.value
    fun targetLength(length: Int) { documentEnd = length }

    private var leafEnds = emptyList<Int>()
    fun layoutLeaves(ends: List<Int>) { leafEnds = ends }

    // Synthetic, pre-step count. The display offsets strictly increase. No layout
    // or a different length is unknown, not evidence that a section was painted.
    fun replayLeafStops(cursor: Double, total: Int): Int {
        if (leafEnds.lastOrNull() != total) return -1
        val next = leafEnds.binarySearch(cursor.toInt()).let { if (it >= 0) it + 1 else -it - 1 }
        return leafEnds.size - next
    }

    override val baselineEnd = start
    override var position by ReplayFrameProbe.tag(ReplayFrameProbe.Source.INK, mutableDoubleStateOf(start.toDouble())); private set
    // Only layout and paint may lag. Progress, completion and feedback always use position.
    private var published by ReplayFrameProbe.tag(ReplayFrameProbe.Source.INK_PAINT, mutableDoubleStateOf(start.toDouble()))
    val layoutPosition: Double get() = published
    private var belowViewport = false
    fun bodyBelowViewport(below: Boolean) {
        belowViewport = below
        if (!below) published = position
    }

    private val receipts = MarkdownDrawReceipts()
    // Existing diagnostic probes inspect these offsets. This is a read-only view of
    // the same storage, not a second history or another snapshot subscription.
    private val paintedEnds: Map<Int, Double> = receipts.ends
    private val lastDrawnProgress get() = receipts.lastDrawnProgress

    private fun paintCursor(offset: Int, end: Double): State<Double> = derivedStateOf(structuralEqualityPolicy()) {
        val cursor = layoutPosition
        when {
            cursor < offset -> Double.NEGATIVE_INFINITY
            cursor > end -> Double.POSITIVE_INFINITY
            else -> cursor
        }
    }

    // Compatibility entry for existing native cells and direct receipt callers.
    fun paintPosition(offset: Int, length: Int, stopped: Boolean, cursor: Double = position): Double {
        val visible = receipts.visiblePosition(offset, length, stopped, cursor)
        if (!stopped) receipts.confirmPosition(offset, length, cursor, visible)
        return visible
    }
    fun acknowledgeDraw(offset: Int, length: Int, cursor: Double = position) =
        receipts.acknowledgeDraw(offset, length, cursor)
    override fun paintPositionForWrap(offset: Int) = receipts.paintPositionForWrap(offset)
    override fun paintedLength(offset: Int) = receipts.paintedLength(offset)
    override fun measuredLines(offset: Int, length: Int, wraps: List<Int>) = linePacing.measured(offset, length, wraps)

    private var tickFrontier = start
    override val feedbackFrontier: Int get() = tickFrontier

    // Re-entering an appended part may reuse the original cursor with an older
    // baseline. Require BOTH the layout and the already spent feedback range to
    // be strictly past this table. This is never evidence of a native draw.
    fun pastTable(start: Int, length: Int) = pastSpentRange(start, length)

    // A batched restore may cross multiple native paragraphs in one frame. This
    // licenses preparing the earlier leaf, not publishing or drawing it.
    override fun pastSpentRange(start: Int, length: Int): Boolean {
        val end = start.toLong() + length
        return start >= 0 && length > 0 && end < tickFrontier && end.toDouble() < layoutPosition
    }
    /** Restored received ink isn't a newly drawn glyph or a new feedback pulse. */
    fun restorePrefix(end: Int) {
        if (position < end) finishSweep()
        tickFrontier = maxOf(tickFrontier, end)
        if (position < end) {
            position = end.toDouble()
            published = position
        }
    }
    // Keep provenance on the retained cursor so a remount can report how it reached its first glyph.
    private var lastAdvanceRoute: String? = null
    val firstGlyphCursor: Double? get() = receipts.firstGlyphCursor
    val firstGlyphRoute: String? get() = receipts.firstGlyphRoute
    val hasPaintedGlyph: Boolean get() = receipts.hasPaintedGlyph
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
    // Only a fully restored projection can omit the per-leaf reveal machinery. A cursor
    // that advanced (even to completion) may still owe a glyph, stop or feedback receipt.
    fun staticBaseline(length: Int, playback: ReplyPlayback?): Boolean =
        length > 0 && baselineEnd == length && !detached &&
            (playback == null || !playback.paused && !playback.control.stopped &&
                (!playback.control.hasObservedLive() || playback.control.finished)) &&
            position == length.toDouble() && layoutPosition == position

    // Called only after the native leaf really drew. Never credit an unmounted table row.
    fun baselineDraw(offset: Int, length: Int) {
        if (length <= 0 || offset < 0 || offset > baselineEnd - length) return
        paintPosition(offset, length, stopped = false)
        recordFirstGlyph(offset, length)
    }

    // Only after this native cell drew, and strictly before both frontiers. The
    // current endpoint, stop position, feedback and partial glyphs still use the
    // ordinary leaf path. Reading the moving suffix must not invalidate this row.
    fun spentCellDraw(offset: Int, length: Int) = Snapshot.withoutReadObservation {
        if (!pastSpentRange(offset, length)) return@withoutReadObservation
        paintPosition(offset, length, stopped = false, cursor = layoutPosition)
        recordFirstGlyph(offset, length)
    }

    private fun recordFirstGlyph(offset: Int, whole: Int) {
        receipts.recordGlyph(offset, whole, lastAdvanceRoute) { position }
        archiveMount?.paintedLeaf(this, offset, whole)
    }
    fun reportDraw(offset: Int, whole: Int, boundaries: MarkdownTextBoundaries) =
        reportDraw(offset, whole) { boundaries }

    internal inline fun reportDraw(offset: Int, whole: Int, boundaries: () -> MarkdownTextBoundaries) {
        recordFirstGlyph(offset, whole)
        val end = offset + whole
        if (end <= tickFrontier) return
        var start = (tickFrontier - offset).coerceAtLeast(0)
        tickFrontier = end
        if (dynamicPlayback && end < linePacing.pulseAt) return
        val notify = onGlyphDrawn ?: run { HapticTrace.mark(HC.INK_NO_LISTENER); return }
        // Repainting already-spent text still records ink, but never needs grapheme lookup.
        val lookup = boundaries()
        var count = 0
        while (start < whole && count < ReplyCharacterTicks.BURST) {
            start = lookup.next(start)
            count++
        }
        if (count > 0) { HapticTrace.mark(HC.INK_DRAW, count); notify(if (dynamicPlayback) 1 else count) }
    }
    val diagnosticDrawCursor: Double get() = lastDrawnProgress
    val diagnosticSourceChars: Int? get() = source?.text?.length
    val diagnosticTargetChars: Int get() = documentEnd

    fun traceForegroundWait(owner: Long, phase: String, elapsedNanos: Long, admitted: Int,
        displayText: String, canStep: Boolean, held: Boolean, paintReady: Boolean) {
        val trace = app.daiyu.android.diagnostics.ChatGeometryTrace
        if (!trace.active) return
        val cursor = position.toInt()
        val nextLeafIndex = leafEnds.binarySearch(cursor).let { if (it >= 0) it + 1 else -it - 1 }
        trace.sample("reply_ink_wait", "owner" to owner, "phase" to phase,
            "elapsed_ms" to elapsedNanos / 1_000_000L, "cursor_chars" to position,
            "last_drawn_chars" to lastDrawnProgress, "admitted_chars" to admitted,
            "text_chars" to displayText.length, "can_step" to canStep,
            "before_cursor_kind" to inkWaitSlotKind(displayText.getOrNull(cursor - 1)),
            "at_cursor_kind" to inkWaitSlotKind(displayText.getOrNull(cursor)),
            "receipt_start_chars" to receipts.lastReceiptStart, "receipt_length_chars" to receipts.lastReceiptLength,
            "previous_leaf_end_chars" to leafEnds.getOrNull(nextLeafIndex - 1),
            "next_leaf_end_chars" to leafEnds.getOrNull(nextLeafIndex),
            "clearance_held" to held, "publication_ready" to paintReady)
    }

    fun canStep(text: String, limit: Int): Boolean = position >= limit ||
        lastDrawnProgress == position || text.getOrNull(position.toInt()) == '\uFFFC'

    // Layout may include the first glyph to bootstrap draw, never an entire unpainted batch.
    fun layoutEnd(admitted: Int, stopped: Boolean): Int {
        val frontier = if (stopped) lastDrawnProgress.coerceAtLeast(0.0) else layoutPosition
        val bootstrap = if (!stopped && frontier == 0.0) 1 else 0
        return maxOf(bootstrap, kotlin.math.ceil(frontier).toInt()).coerceAtMost(admitted)
    }

    override fun visibleHeight(layout: TextLayoutResult, offset: Int, stopped: Boolean): Int {
        val length = layout.layoutInput.text.length
        val local = if (stopped) paintedEnds[offset] ?: 0.0 else position - offset
        if (local < 0.0 || length == 0 || stopped && local == 0.0) return 0
        if (local == 0.0) return kotlin.math.ceil(layout.getLineBottom(0)).toInt()
        if (local >= length) return layout.size.height
        val last = (kotlin.math.ceil(local).toInt() - 1).coerceIn(0, length - 1)
        return kotlin.math.ceil(layout.getLineBottom(layout.getLineForOffset(last))).toInt()
    }

    fun advance(text: String, boundaries: MarkdownTextBoundaries, limit: Int, seconds: Double, handoffEnd: Int = 0) {
        if (detached || !canStep(text, limit)) return
        step(text, boundaries, limit, seconds, "foreground", handoffEnd = handoffEnd)
    }

    // One per retained ink, not per leaf or draw. A draw receives this port,
    // never the source, viewport, clock or feedback bindings themselves.
    val drawing = Drawing()
    internal inner class Drawing {
        val glyphPaint by lazy(LazyThreadSafetyMode.NONE) { Paint() }
        fun belongsTo(source: MarkdownLeafInk) = this@MarkdownInk === source
        fun ruleReady(offset: Int) = position == offset + 1.0
        fun ruleDraw(offset: Int) = receipts.acknowledgeDraw(offset, 1, position)
        val sweep get() = this@MarkdownInk.sweep
        val baselineEnd get() = this@MarkdownInk.baselineEnd
        val layoutPosition get() = this@MarkdownInk.layoutPosition
        val feedbackFrontier get() = this@MarkdownInk.feedbackFrontier
        fun paintCursor(offset: Int, end: Double) = this@MarkdownInk.paintCursor(offset, end)
        fun visiblePosition(offset: Int, length: Int, stopped: Boolean, cursor: Double) =
            receipts.visiblePosition(offset, length, stopped, cursor)
        fun confirmPosition(offset: Int, length: Int, cursor: Double) {
            paintPosition(offset, length, stopped = false, cursor = cursor)
        }
        fun paintedPrefix(offset: Int, whole: Int) = receipts.paintedPrefix(offset, whole)
        fun acknowledgeDraw(offset: Int, length: Int, cursor: Double) = receipts.acknowledgeDraw(offset, length, cursor)
        fun baselineDraw(offset: Int, length: Int) = this@MarkdownInk.baselineDraw(offset, length)
        fun reportDraw(offset: Int, whole: Int, boundaries: MarkdownTextBoundaries) =
            this@MarkdownInk.reportDraw(offset, whole, boundaries)
        inline fun reportDraw(offset: Int, whole: Int, boundaries: () -> MarkdownTextBoundaries) =
            this@MarkdownInk.reportDraw(offset, whole, boundaries)
    }
    // The detached coroutine can outlive an individual parse. An older effect must
    // not revoke a later effect's claim, even if both used the very same lane.
    private var viewportOwner: Any? = null
    fun claimViewport(owner: Any) {
        viewportOwner = owner
        detachedOwner = true
    }
    fun releaseViewport(owner: Any) {
        if (viewportOwner === owner) detached = false
    }
    // An existing leading lane can be borrowed before the unrelated, changing
    // workflow has been parsed. The real frontier, not a turn status or a source
    // length, proves this. Never use this as a paint or terminal receipt.
    fun settledLeading(next: MarkdownTypingSource): Boolean =
        next.window == null && next.text.isNotEmpty() && source == next && documentEnd > 0 &&
            position == documentEnd.toDouble() && layoutPosition == position && feedbackFrontier >= documentEnd

    fun continuesViewport(owner: Any, next: MarkdownTypingSource): Boolean {
        val prior = source ?: return false
        return viewportOwner === owner && detached && prior.window == null && next.window == null &&
            prior.id == next.id && prior.text.isNotEmpty() && (next.text === prior.text || next.text.startsWith(prior.text))
    }
    private var detachedOwner by ReplayFrameProbe.tag(ReplayFrameProbe.Source.INK, mutableStateOf(false))
    override var detached: Boolean
        get() = detachedOwner
        set(value) {
            viewportOwner = null
            detachedOwner = value
            if (!value) bodyBelowViewport(false)
        }
    // This is the same cursor the next on-screen layout will read, not a motor queue.
    fun advanceDetached(text: String, boundaries: MarkdownTextBoundaries, seconds: Double): Boolean =
        advanceDetachedByRoute(text, boundaries, seconds, "offscreen") > 0

    fun advanceDetachedGraphemes(text: String, boundaries: MarkdownTextBoundaries, seconds: Double,
        viewportBody: Boolean = false): Int =
        advanceDetachedByRoute(text, boundaries, seconds, "background", viewportBody && belowViewport)

    private fun advanceDetachedByRoute(text: String, boundaries: MarkdownTextBoundaries, seconds: Double, route: String, batchLayout: Boolean = false): Int {
        if (!detached || position >= text.length) return 0
        step(text, boundaries, text.length, seconds, route, batchLayout)
        val end = boundaries.floor(position.toInt())
        if (end <= tickFrontier) return 0
        var start = boundaries.floor(tickFrontier)
        tickFrontier = end
        if (dynamicPlayback && end < linePacing.pulseAt) return 0
        var count = 0
        while (start < end && count < ReplyCharacterTicks.BURST) {
            val next = boundaries.next(start)
            if ((start until next).any { text[it] != '\uFFFC' }) count++
            start = next
        }
        return if (dynamicPlayback && count > 0) 1 else count
    }

    // A deadline belongs to the retained cursor, not a row, popup or network chunk.
    // Never fake a native draw: spend the skipped feedback frontier before publishing.
    override var dynamicPlayback = false
    val linePacing by lazy(LazyThreadSafetyMode.NONE) { ReplyLinePacing() }
    var sweep: ReplyInkSweep? = null
        private set
    fun finishSweep() {
        sweep?.finish()
        sweep = null
    }

    // Called by the existing foreground clock, including frames waiting for
    // native draw. Never restart a batch as it crosses a Markdown leaf.
    fun sweepFrame(before: Int, delta: Long) {
        if (position > before && before == linePacing.batchStart) {
            finishSweep()
            sweep = ReplyInkSweep.begin(before, linePacing)
            // A late wake may finish an old sweep, not skip the new one.
            sweep?.frame(delta.coerceAtMost(16_000_000L))
        } else if (sweep?.frame(delta) == false) sweep = null
    }

    private var sealedAtNanos: Long? = null
    private var sealedEnd = -1
    private var drainedEnd = -1

    // Only the exact end restored by this deadline, not a scheduled batch,
    // a background restore or a table boundary. This grants no draw credit.
    override fun atDrainedEnd(start: Int, length: Int): Boolean = dynamicPlayback && !detached &&
        start >= 0 && length > 0 && start.toLong() + length == drainedEnd.toLong() &&
        drainedEnd == tickFrontier && layoutPosition == drainedEnd.toDouble()

    // A native candidate can be prepared for this exact scheduled batch only.
    // The viewport can still reject it at placement/draw. No receipt is issued here.
    override fun pendingDrainBatch(end: Int): Boolean = sealedAtNanos != null && dynamicPlayback && !detached &&
        linePacing.mode == ReplyLinePacing.Mode.BATCH && end == linePacing.pulseAt &&
        end > tickFrontier && layoutPosition == end.toDouble()

    fun traceDrainFrame(now: Long, before: Double, filled: Boolean) {
        val start = sealedAtNanos ?: return
        app.daiyu.android.diagnostics.ChatGeometryTrace.sample("reply_drain_frame",
            "age_ms" to (now - start) / 1_000_000L, "from" to before.toInt(), "to" to position.toInt(),
            "drawn" to lastDrawnProgress.toInt(), "spent" to tickFrontier, "filled" to filled)
    }
    fun drain(sealed: Boolean, now: Long, end: Int): Boolean {
        if (!sealed) { sealedAtNanos = null; sealedEnd = -1; drainedEnd = -1; return false }
        if (position >= end) return false
        // A completed tool answer can be extended with the same source ID.
        // A fully drawn earlier revision no longer owns the next suffix's
        // deadline. Never renew an outstanding drain on another chunk,
        // layout-only fill, or a detach/reattach of the same revision.
        if (sealedAtNanos != null && end > sealedEnd && sealedEnd > 0 &&
            position == sealedEnd.toDouble() && lastDrawnProgress == position &&
            hasPaintedGlyph && tickFrontier == sealedEnd) {
            sealedAtNanos = null
            drainedEnd = -1
        }
        sealedEnd = maxOf(sealedEnd, end)
        val start = sealedAtNanos ?: now.also { sealedAtNanos = it }
        if (now - start < REPLY_DRAIN_MS * 1_000_000L) return false
        linePacing.reset()
        drainedEnd = end
        restorePrefix(end)
        return true
    }

    private fun step(text: String, boundaries: MarkdownTextBoundaries, limit: Int, seconds: Double, route: String,
        batchLayout: Boolean = false, handoffEnd: Int = 0) {
        val admittedEnd = boundaries.floor(limit.coerceIn(0, text.length))
        val catchingUp = position < handoffEnd && admittedEnd == text.length &&
            hasPaintedGlyph && lastDrawnProgress == position
        val leafIndex = leafEnds.binarySearch(position.toInt()).let { if (it >= 0) it + 1 else -it - 1 }
        val leafLimit = if (detached) admittedEnd else minOf(admittedEnd, leafEnds.getOrNull(leafIndex) ?: admittedEnd)
        if (dynamicPlayback) {
            val start = boundaries.floor(position.toInt())
            val to = linePacing.next(text, boundaries, start, admittedEnd, leafLimit, leafEnds, seconds, detached)
            if (to > position) {
                lastAdvanceRoute = route
                position = to.toDouble()
                if (!batchLayout || to >= admittedEnd || to - published >= 16) published = position
            }
            return
        }
        val end = if (detached) admittedEnd else minOf(admittedEnd, leafEnds.getOrNull(leafIndex) ?: admittedEnd,
            if (catchingUp) handoffEnd else admittedEnd)
        if (position >= end) return
        var start = boundaries.floor(position.toInt())
        var next = boundaries.next(start)
        val fraction = (position - start) / (next - start)
        // At 48 remaining graphemes the upstream speed already saturates (48 / .2 == 240).
        var scan = start
        var count = 0
        while (scan < admittedEnd && count < 49) { scan = boundaries.next(scan); count++ }
        val normal = ((count - fraction) / .2).coerceIn(36.0, 240.0) * seconds.coerceIn(0.0, .05)
        // Spend at most four normal steps and 24 graphemes per drawn frame. Neither a leaf
        // boundary nor a slow frame can bank unused time for a later draw.
        var budget = (if (catchingUp) minOf(normal * 4, 24.0) else normal) + fraction
        while (budget >= 1.0 && next <= end) {
            start = next
            budget -= 1.0
            if (start == end) break
            next = boundaries.next(start)
        }
        // Adjacent native leaves can form one grapheme in the flattened display string.
        // Even then the fractional step must not spend the next leaf's draw budget.
        val cursor = minOf(end.toDouble(), start + (next - start) * budget)
        val integer = kotlin.math.round(cursor)
        // A few accumulated ULPs must not admit an extra, effectively invisible glyph.
        val normalized = if (kotlin.math.abs(cursor - integer) <= Math.ulp(cursor) * 4) integer else cursor
        if (normalized > position) lastAdvanceRoute = route
        position = normalized
        // Bound the catch-up work on reversal; never hold a final prefix or synthesize a draw.
        if (!batchLayout || normalized >= admittedEnd || normalized - published >= 16.0) published = normalized
    }
}

// Fixed diagnostic labels only: never export the character or its code point.
private fun inkWaitSlotKind(unit: Char?): String = when {
    unit == null -> "outside"
    unit == '\uFFFC' -> "object_placeholder"
    unit == '\n' || unit == '\r' -> "line_break"
    unit.isWhitespace() -> "whitespace"
    else -> "text"
}

// A mount-local hint, not a property of the retained cursor or a completion receipt.
internal val LocalBodyHandoff = compositionLocalOf<MarkdownPresentation?> { null }
internal val LocalMarkdownInk = staticCompositionLocalOf<MarkdownInk?> { null }
internal val LocalInkOffset = staticCompositionLocalOf { -1 }

@Composable
internal fun rememberPartInk(reveal: MarkdownPresentation, id: String, bodyPaintFeedback: Boolean = false): MarkdownInk? {
    // A fixed archive mount starts at the last glyph. It never advances, so no
    // frame loop, feedback handler or live pending owner is needed. Keep the
    // same MarkdownInk and native draw callbacks, including baselineDraw.
    if (reveal is ArchiveProse.Mount) return remember(reveal, id) { reveal.inkFor(id) }
    check(reveal is MarkdownReveal)
    if (!reveal.inkEnabled) return null
    val text = reveal.displayText(id)
    val bounds = remember(text) { MarkdownTextBoundaries(text) }
    val currentText by rememberUpdatedState(text)
    val currentBounds by rememberUpdatedState(bounds)
    val admission = reveal.visibility(id)
    val stopped = LocalReplyPlayback.current?.control?.stopped == true
    val ink = remember(reveal, id, stopped) { reveal.inkFor(id, stopped) }
    val thought = LocalThoughtInk.current
    val sealedBody = !thought && bodyPaintFeedback && reveal.sealedPart(id) && !reveal.renderIsBehindInk(id, ink)
    val currentSealed by rememberUpdatedState(sealedBody)
    SideEffect {
        ink.dynamicPlayback = thought || bodyPaintFeedback
        if (!thought && !ink.detached && !sealedBody) ink.drain(false, 0L, 0)
    }
    val busy by remember(ink, admission) { derivedStateOf { ink.position < admission.value.toDouble() } }
    val playback = LocalReplyPlayback.current
    val control = playback?.control
    // A restored, non-live part has no glyph eligible for a pulse. Don't subscribe it
    // to the cover/resume gates. A live endpoint still owes a draw even when !busy.
    val restored = !busy && ink.staticBaseline(text.length, playback)
    val paused = restored || ink.detached || LocalReplyCursorDetached.current ||
        playback?.let { it.paused || it.control.stopped } == true || !LocalChatPresentationActive.current
    if (paused || !busy || thought || !bodyPaintFeedback || sealedBody) SideEffect { ink.finishSweep() }
    val currentPlayback by rememberUpdatedState(playback)
    // A successor can arrive or disappear without replacing the running frame loop.
    val handoffEnd by rememberUpdatedState(if (bodyPaintFeedback && busy && !paused && LocalBodyHandoff.current === reveal)
        remember(reveal, bounds) { reveal.bodyHandoffEnd(bounds) } else 0)
    val clearance = LocalStreamingTextClearance.current
    val currentClearance by rememberUpdatedState(clearance)
    val latestFeedback by rememberUpdatedState(reveal.onDocumentAdvance)
    val publication = reveal.publication
    if (bodyPaintFeedback) DisposableEffect(ink) { onDispose { ink.finishSweep() } }
    if (bodyPaintFeedback) DisposableEffect(ink, paused, publication, id) {
        publication.bodyInkIds.add(id)
        if (paused) {
            ink.onGlyphDrawn = null
            return@DisposableEffect onDispose { publication.bodyInkIds.remove(id) }
        }
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        val ticks = ReplyCharacterTicks(android.os.SystemClock::uptimeMillis,
            { task, time -> handler.postAtTime(task, time) }, { handler.removeCallbacks(it) },
            inMainDraw = { handler.looper.isCurrentThread }) {
            // Do not subscribe a drawing layer to viewport/lifecycle reads in feedback.
            Snapshot.withoutReadObservation {
                if (!paused && !ink.detached && currentPlayback?.let { it.paused || it.control.stopped } != true) latestFeedback()
                else HapticTrace.mark(HC.INK_CALLBACK_BLOCKED)
            }
        }
        ink.onGlyphDrawn = ticks::offer
        onDispose { ticks.close(); ink.onGlyphDrawn = null; publication.bodyInkIds.remove(id) }
    }
    val following = busy && !paused
    SideEffect { clearance?.setTypingPending(ink, following) }
    DisposableEffect(ink, clearance) { onDispose { clearance?.setTypingPending(ink, false) } }
    SideEffect {
        if (!reveal.renderIsBehindInk(id, ink)) ink.targetLength(text.length)
        publication.inkPending(ink, busy && control?.stopped != true)
        control?.reportPending(ink, busy)
    }
    DisposableEffect(ink, control) { onDispose { publication.inkPending(ink, false); control?.reportPending(ink, false) } }
    // Keep the callback through the last draw, but only launch an actual clock.
    if (busy && !paused) {
        LaunchedEffect(ink, admission, busy, paused) {
            var before = withFrameNanos { it }
            var stationarySince = before
            var stationaryReported = false
            val trace = app.daiyu.android.diagnostics.ChatGeometryTrace
            while (ink.position < admission.value.toDouble() && !ink.detached) {
                withFrameNanos { now ->
                    // advance rejects unpainted ink; blocked frames must not accrue time debt.
                    val allowed = currentPlayback?.let { it.paused || it.control.stopped } != true
                    val cursorBefore = ink.position
                    val cutoff = handoffEnd
                    val appliedCutoff = if (allowed && cursorBefore < cutoff &&
                        currentClearance?.held != true && publication.ready) cutoff else 0
                    // Use the same monotonic sample as the deadline when the UI wakes
                    // late. Consume at most one batch and discard even blocked intervals.
                    val wake = System.nanoTime()
                    val elapsed = if (ink.dynamicPlayback && allowed && !ink.detached && ink.canStep(currentText, admission.value))
                        ink.linePacing.interval((now - before) / 1e9, wake) else 0.0
                    val filled = allowed && !ink.detached && currentSealed && admission.value == currentText.length &&
                        ink.drain(true, wake, currentText.length)
                    if (allowed && !filled) when {
                        ink.dynamicPlayback -> ink.advance(currentText, currentBounds, admission.value, elapsed)
                        appliedCutoff > 0 -> ink.advance(currentText, currentBounds, admission.value, (now - before) / 1e9, appliedCutoff)
                        else -> ink.advance(currentText, currentBounds, admission.value, (now - before) / 1e9)
                    }
                    // The sealed drain must draw each admitted endpoint now. A mask
                    // spanning several frames can consume the entire remaining budget.
                    if (bodyPaintFeedback && !thought && allowed && !currentSealed && !filled && !ink.detached && ink.dynamicPlayback)
                        ink.sweepFrame(cursorBefore.toInt(), now - before)
                    if (trace.active && currentSealed && bodyPaintFeedback) ink.traceDrainFrame(wake, cursorBefore, filled)
                    // Record the frame's actual eligibility, not another clock or a draw receipt.
                    if (bodyPaintFeedback && replayWorkflowSampling) Snapshot.withoutReadObservation {
                        val limit = admission.value
                        val pace = when {
                            !allowed -> BodyPace.PAUSED
                            cutoff == 0 -> BodyPace.NO_CUTOFF
                            cursorBefore >= cutoff -> BodyPace.TAIL
                            appliedCutoff == 0 -> if (currentClearance?.held == true) BodyPace.CLEARANCE_HELD
                                else BodyPace.PUBLICATION_PENDING
                            limit < currentText.length -> BodyPace.PARTIAL_ADMISSION
                            !ink.hasPaintedGlyph -> BodyPace.FIRST_GLYPH
                            ink.diagnosticDrawCursor != cursorBefore -> BodyPace.AWAIT_DRAW
                            else -> BodyPace.CATCH_UP
                        }
                        val advanced = ink.position - cursorBefore
                        val stops = ink.replayLeafStops(cursorBefore, currentText.length)
                        trace.replayWorkflow?.bodyTick(reveal.diagnosticOwner, now - before, advanced, pace,
                            advanced == 0.0 && allowed && !ink.canStep(currentText, limit),
                            (limit - ink.position.toInt()).coerceAtLeast(0), stops,
                            advanced > 0.0 && stops > 0 && ink.replayLeafStops(ink.position, currentText.length) < stops)
                    }
                    if (trace.active) {
                        val phase = when {
                            now - before >= 750_000_000L -> "frame_gap"
                            stationaryReported && cursorBefore != ink.position -> "resumed"
                            allowed && !stationaryReported && cursorBefore == ink.position &&
                                now - stationarySince >= 750_000_000L -> "stationary"
                            else -> null
                        }
                        if (phase != null) {
                            ink.traceForegroundWait(reveal.diagnosticOwner, phase,
                                now - if (phase == "frame_gap") before else stationarySince,
                                admission.value, currentText, ink.canStep(currentText, admission.value),
                                currentClearance?.held == true, reveal.publication.ready)
                            if (phase == "stationary") stationaryReported = true
                        }
                    }
                    if (!allowed || cursorBefore != ink.position || !trace.active) {
                        stationarySince = now
                        stationaryReported = false
                    }
                    before = now
                }
            }
        }
    }
    return ink
}

/** Keep earlier drawing layers independent of subsequent cursor steps. Include both ends
 * of the range so a real draw can acknowledge the exact boundary or hidden final newline. */
internal class MarkdownInkDrawCursor(source: MarkdownInk, private val offset: Int,
    val receipt: ReplayThoughtLeaf? = null) {
    private val ink = source.drawing
    private var end = Double.NaN
    private var cursor: State<Double>? = null
    private var boundsText: String? = null
    private var cachedBounds: MarkdownTextBoundaries? = null

    // The draw cursor and the receipt must belong to the same retained lane
    // and leaf. Never apply an old sample to a replacement document.
    fun drawingFor(source: MarkdownLeafInk, start: Int): MarkdownInk.Drawing {
        check(start == offset && ink.belongsTo(source))
        return ink
    }

    fun boundaries(text: String): MarkdownTextBoundaries {
        cachedBounds?.let { if (text === boundsText || text == boundsText) return it }
        boundsText = text
        return MarkdownTextBoundaries(text).also { cachedBounds = it }
    }

    fun read(length: Int, trailingHiddenChars: Int): Double {
        val upper = offset.toDouble() + length + trailingHiddenChars
        // A restored prefix cannot rewind. A strictly earlier range never participates
        // in boundary acknowledgement; keep the exact endpoint and all live glyphs observed.
        if (upper < ink.baselineEnd) return Double.POSITIVE_INFINITY
        // The same ink only advances; rewrites get a different ink. A later network
        // append or a hidden LF can extend this leaf, so test the current upper bound
        // on every draw. Detached feedback alone may be ahead of published layout.
        if (upper < ink.feedbackFrontier && Snapshot.withoutReadObservation { ink.layoutPosition > upper })
            return Double.POSITIVE_INFINITY
        if (end != upper) {
            end = upper
            cursor = ink.paintCursor(offset, upper)
        }
        return checkNotNull(cursor).value
    }
}

internal fun ContentDrawScope.drawMarkdownInk(layout: TextLayoutResult?, source: MarkdownLeafInk?, offset: Int,
    stopped: Boolean, drawCursor: MarkdownInkDrawCursor?, trailingHiddenChars: Int = 0,
    origin: ScrollTextTiming.Origin? = null) {
    if (source == null) { drawContent(); return }
    if (layout == null) return
    val ink = checkNotNull(drawCursor).drawingFor(source, offset)
    val text = layout.layoutInput.text
    val end = text.length
    val cursor = drawCursor.read(end, trailingHiddenChars)
    val timing = ScrollTextTiming.active?.draws
    val start = if (timing == null) 0L else System.nanoTime()
    val sweep = if (stopped) null else ink.sweep
    val localEnd = if (sweep == null) 0 else (cursor - offset).coerceIn(0.0, end.toDouble()).toInt()
    if (sweep != null && offset < sweep.end && offset + localEnd > sweep.start &&
        offset + localEnd <= sweep.end && sweep.progress(offset + localEnd - 1) < 1f) {
        try {
            val painted = sweep.draw(this, layout, offset, localEnd)
            if (painted < localEnd) ink.paintedPrefix(offset, painted) else {
                ink.confirmPosition(offset, end, cursor)
                if (painted == end && trailingHiddenChars > 0) ink.acknowledgeDraw(offset + end, trailingHiddenChars, cursor)
            }
            if (painted > 0) {
                ink.reportDraw(offset, painted) { drawCursor.boundaries(text.text) }
                if (timing != null && origin != null) ScrollTextTiming.replay?.measureTap?.drawn(origin.kind, offset, painted)
            }
        } finally { timing?.add(ScrollDrawTiming.Kind.PARTIAL_INK, start, System.nanoTime()) }
        return
    }
    val p = ink.visiblePosition(offset, end, stopped, cursor)
    try {
        if (p >= end) {
            drawContent()
            if (!stopped) {
                ink.confirmPosition(offset, end, cursor)
                // A compact code window can omit its final newline without dropping its cursor slot.
                if (trailingHiddenChars > 0) ink.acknowledgeDraw(offset + end, trailingHiddenChars, cursor)
                if (end > 0) {
                    ink.reportDraw(offset, end) { drawCursor.boundaries(text.text) }
                    drawCursor.receipt?.painted(layout, offset, end, density)
                    if (timing != null && origin != null) ScrollTextTiming.replay?.measureTap?.drawn(origin.kind, offset, end)
                }
            }
            return
        }
        val boundaries = drawCursor.boundaries(text.text)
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
        // The zero endpoint also opens the initial draw gate. A stopped pass
        // or a failed native draw may not move either the gate or the prefix.
        if (!stopped) ink.confirmPosition(offset, end, cursor)
        if (!stopped && whole > 0) {
            ink.reportDraw(offset, whole, boundaries)
            drawCursor.receipt?.painted(layout, offset, whole, density)
            if (timing != null && origin != null) ScrollTextTiming.replay?.measureTap?.drawn(origin.kind, offset, whole)
        }
    } finally {
        timing?.add(if (p >= end) ScrollDrawTiming.Kind.COMPLETE_INK else ScrollDrawTiming.Kind.PARTIAL_INK,
            start, System.nanoTime())
    }
}
