package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.semantics.getTextLayoutResult
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import app.daiyu.android.MarkdownBlock
import kotlin.math.ceil

/** Code is already non-selectable. Keep interactive Markdown on its visible-prefix text path. */
@Composable
internal fun MarkdownCodeText(block: MarkdownBlock.Code, visibleCharacters: Int, modifier: Modifier, style: TextStyle) {
    val end = if (visibleCharacters >= block.text.length) block.text.length else {
        val boundaries = remember(block.text) { MarkdownTextBoundaries(block.text) }
        boundaries.end(visibleCharacters)
    }
    val visible = remember(block.text, end) { block.text.substring(0, end) }
    val usesInk = LocalMarkdownInk.current != null && LocalInkOffset.current >= 0
    // The clip-only Canvas does not acknowledge fractional ink draws. For live ink use
    // the native text draw path inside the same viewport gate, just as for other text leaves.
    val useClip = if (usesInk || end >= block.text.length || LocalStreamingTextClearance.current != null) false
        else remember(block.text) { block.text.all { it.code < 128 } }
    if (!useClip) {
        val display = markdownCodeDisplayText(block, visible)
        ClearanceText(AnnotatedString(display), null, modifier, style, softWrap = false,
            trailingHiddenChars = visible.length - display.length)
        return
    }
    val measurer = rememberTextMeasurer(cacheSize = 1)
    val complete = remember(block.text) { AnnotatedString(block.text) }
    // The measurer's one-entry cache also invalidates when resolved fonts or environment change.
    val layout = measurer.measure(complete, style, softWrap = false)
    val reveal = remember(layout.multiParagraph) { MarkdownCodeClip(layout) }
    reveal.advance(end)
    val semanticText = remember(visible) { AnnotatedString(visible) }
    val clearance = LocalStreamingTextClearance.current
    val painted = remember(clearance) { MarkdownCodePaintFrame() }
    Canvas(modifier.onPlaced { painted.coordinates = it }.semantics {
        text = semanticText
        getTextLayoutResult { results ->
            // Accessibility/test queries get the visible text's layout, never the hidden suffix.
            results += measurer.measure(semanticText, style, softWrap = false, skipCache = true)
            true
        }
    }.layout { measurable, constraints ->
        val width = constraints.constrainWidth(reveal.width)
        val height = constraints.constrainHeight(reveal.height)
        val placeable = measurable.measure(Constraints.fixed(width, height))
        layout(width, height) { placeable.place(0, 0) }
    }) {
        if (clearance?.fits(painted.coordinates, reveal.height) != false) {
            if (painted.layout !== layout) {
                painted.layout = layout
                painted.clip = MarkdownCodeClip(layout)
            }
            painted.clip?.advance(end)
        }
        val previous = painted.layout
        val clip = painted.clip
        if (previous != null && clip != null && previous.canPaintPrefixOf(layout) &&
            clearance?.fits(painted.coordinates, clip.height) != false) {
            clipPath(clip.path) { drawText(previous) }
        }
    }
}

private class MarkdownCodePaintFrame {
    var coordinates: LayoutCoordinates? = null
    var layout: TextLayoutResult? = null
    var clip: MarkdownCodeClip? = null
}

internal class MarkdownCodeClip(private val layout: TextLayoutResult) {
    val path = Path()
    private var end = 0
    private val precedingWidths = FloatArray(layout.lineCount + 1).also { widths ->
        for (line in 0 until layout.lineCount) widths[line + 1] = maxOf(widths[line], layout.getLineRight(line))
    }
    var width: Int = 0
        private set
    var height: Int = 0
        private set

    fun advance(visibleEnd: Int) {
        if (visibleEnd < end) { path.reset(); end = 0 }
        if (visibleEnd > end) path.addPath(layout.getPathForRange(end, visibleEnd))
        end = visibleEnd
        val line = layout.getLineForOffset(end)
        width = ceil(maxOf(precedingWidths[line], layout.getHorizontalPosition(end, usePrimaryDirection = true))).toInt()
        height = ceil(layout.getLineBottom(line)).toInt()
    }
}

private class MarkdownCodeViewportFrame(val diagnosticOwner: Long) {
    var coordinates: LayoutCoordinates? = null
    var availableHeight by mutableStateOf(0f)
    var paintedToken: Any? = null
    var lastDrawAllowed: Boolean? = null
}

@Composable
internal fun Modifier.markdownCodeViewportClearance(block: MarkdownBlock.Code, visibleCharacters: Int,
    diagnosticOwner: Long): Modifier {
    val clearance = LocalStreamingTextClearance.current ?: return this
    val publication = LocalMarkdownPaintPublication.current
    val frame = remember(clearance, diagnosticOwner) { MarkdownCodeViewportFrame(diagnosticOwner) }
    val token = remember(block.text, block.windowEnd, visibleCharacters) { Any() }
    fun admitted(): Boolean = frame.coordinates?.takeIf { it.isAttached }?.let {
        clearance.fits(it, it.size.height)
    } == true
    fun pending(): Boolean = frame.paintedToken !== token || !admitted()
    fun positioned(coordinates: LayoutCoordinates) {
        frame.coordinates = coordinates
        frame.availableHeight = clearance.availableHeight(coordinates)
        publication?.setPending(frame, pending())
    }
    SideEffect { publication?.setPending(frame, pending()) }
    DisposableEffect(publication, frame) { onDispose { publication?.setPending(frame, false) } }
    return onPlaced(::positioned).onGloballyPositioned(::positioned).drawWithContent {
        val allowed = size.height <= frame.availableHeight + .01f &&
            clearance.fits(frame.coordinates, kotlin.math.ceil(size.height).toInt())
        if (allowed) {
            drawContent()
            frame.paintedToken = token
        }
        val waiting = pending()
        val trace = app.daiyu.android.diagnostics.ChatGeometryTrace
        if (trace.active && frame.lastDrawAllowed != allowed) {
            frame.lastDrawAllowed = allowed
            trace.record("reply_code_draw_gate", "owner" to frame.diagnosticOwner,
                "reveal_owner" to (publication?.diagnosticOwner ?: 0L),
                "allowed" to allowed, "height" to size.height,
                "placed_available_height" to frame.availableHeight,
                "current_available_height" to clearance.availableHeight(frame.coordinates),
                "visible_chars" to visibleCharacters, "source_chars" to block.text.length,
                "pending" to waiting, "held" to clearance.held)
        } else if (!trace.active) frame.lastDrawAllowed = null
        publication?.setPending(frame, waiting)
    }
}
