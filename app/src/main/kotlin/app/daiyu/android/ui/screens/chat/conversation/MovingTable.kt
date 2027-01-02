package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.diagnostics.ReplayFrameProbe
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.key
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFontFamilyResolver
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import app.daiyu.android.MarkdownBlock
import app.daiyu.android.MarkdownInline
import app.daiyu.android.diagnostics.ScrollDrawTiming
import app.daiyu.android.diagnostics.ScrollTextTiming


internal data class TablePaint(val stroke: Int, val grid: Color, val header: Color)
internal val LocalRowPlan = compositionLocalOf<MovingTable?> { null }

internal class MotionRows(val first: Int, val end: Int)

// Only intersecting rows. Don't turn a speculative margin or a pinned endpoint
// into a paint. Unknown geometry means use the normal placement path.
internal fun movingRows(edges: IntArray, top: Float, height: Int): MotionRows? {
    if (!top.isFinite() || height <= 0 || edges.size !in 5..129 || edges[0] != 0) return null
    var first = 0
    while (first < edges.lastIndex && top + edges[first + 1] <= 0f) first++
    var end = first
    while (end < edges.lastIndex && top + edges[end] < height.toFloat()) end++
    return MotionRows(first, end)
}

internal class MovingCell(val layout: TextLayoutResult, val offset: Int, val origin: Offset, val column: Int) {
    // A line can be measured many times or return under another mask. Only
    // freeze the native paragraph's exact size, never a Placeable or an anchor.
    val bounds = Constraints.fixed(layout.size.width, layout.size.height)
    // An immutable element, not the installed node. A new press, selectable,
    // pointer target and semantics node still belong to each real mount.
    val trace = Modifier.traceSelectionLeaf(layout.layoutInput.text, offset, "row")
}
// A line is an immutable display list. Neither the layout cache nor the command list
// contains coordinates of a mounted widget, selection state or a draw acknowledgement.
internal class MovingLine(val height: Int, val cells: List<MovingCell>,
    val grid: List<MarkdownTableGridRect>, val offset: Int, val mask: Int)

// A completed reply can retain its Playback/control after clearance was
// removed. Never interpret the presence (or absence) of that object alone as
// live ink. No geometry publication and no shortcut at the last glyph.
internal fun MarkdownInk.staticStrip(offset: Int, length: Int, playback: ReplyPlayback?): Boolean =
    offset >= 0 && length > 0 && offset.toLong() + length < baselineEnd &&
        playback?.control?.stopped != true && playback?.paused != true &&
        staticBaseline(baselineEnd, playback) && !hasRemaining && pastTable(offset, length)

// Layout can register the actual native result, never acknowledge a draw.
internal interface TableRowBinding {
    fun bind(column: Int, result: TextLayoutResult)
}

internal interface TableRowPainter {
    fun paint(scope: androidx.compose.ui.graphics.drawscope.DrawScope, column: Int, input: AnnotatedString,
        offset: Int, origin: ScrollTextTiming.Origin?, originX: Float = 0f, originY: Float = 0f,
        drawContent: () -> Unit)
}

// One existing owner supplies both capabilities. Narrow them at the phase
// boundary without allocating wrappers or adding another modifier or observer.
internal interface RowAdmission : TableRowBinding, TableRowPainter {
    @Composable fun admission(): Modifier
}

internal class MovingTable(
    viewport: MarkdownTableViewport, private val table: MarkdownBlock.Table,
    private val columns: List<MarkdownTableColumn>, private val widths: IntArray,
    private val offsets: List<List<Int>>, private val paintOffset: Int, private val limit: Int,
    private val visibility: State<Int>, private val selection: State<Boolean>,
    private val env: TableEnvironment, private val measurer: TextMeasurer,
    private val ink: MarkdownInk, private val guard: TableViewportBounds?,
    private val playback: ReplyPlayback?, private val paint: TablePaint,
) {
    private val rtl = env.direction == LayoutDirection.Rtl
    private val width = widths.sum()
    private val dx = with(env.density) { 10.dp.roundToPx() }
    private val dy = with(env.density) { 7.dp.roundToPx() }
    private val pixels = widths.toList()
    // Immutable, table-local pixel geometry only. No retained row or draw
    // receipt. Header and body have different top strokes; only share bodies.
    private class BodyGrid(val height: Int, val rects: List<MarkdownTableGridRect>)
    private var lastBodyGrid: BodyGrid? = null
    private fun grid(header: Boolean, height: Int): List<MarkdownTableGridRect> {
        if (!header) lastBodyGrid?.let { if (it.height == height) return it.rects }
        val rects = markdownTableGridRects(pixels, height, paint.stroke, !header, rtl)
        if (!header) lastBodyGrid = BodyGrid(height, rects)
        return rects
    }
    private val pool = viewport.paragraphs.bind(env)
    // A fully restored table can end exactly on the baseline. Its last row
    // stays native; the grant only covers the strict prefix before that row.
    val nativeEndpoint = guard == null && paintOffset.toLong() + limit == ink.baselineEnd.toLong()
    private val prefix = if (nativeEndpoint) offsets.last().first() else limit

    // Geometry and hit targets must not depend on the background/viewport
    // transfer. Only placement may omit a live sibling (checked by the
    // viewport), and only the mounted SpentRow may acknowledge its draw.
    fun allowed(): Boolean = guard == null && !selection.value && complete.value

    // The guard for a mounted spent row is SpentRow.admission(), including while
    // following. Unlike a skipped suffix, drawing this row needs no detachment grant.
    private val complete = derivedStateOf(structuralEqualityPolicy()) {
        visibility.value >= limit && if (guard == null) ink.staticStrip(paintOffset, prefix, playback)
        else playback?.paused != true && playback?.control?.stopped != true && ink.pastTable(paintOffset, limit)
    }

    fun admitted(guarded: Boolean) = guarded == (guard != null) && complete.value

    // One grid owns these observations. A row may leave the keyed window and
    // come back under exactly the same mask. Keep its observed immutable plan,
    // NOT the anchor, admission, constraints result of a child, or draw receipt.
    // The derived state continues to observe resolver changes even on pool hits.
    // Bound retained work by both row count and the number of shaped cells.
    private val outlines = LayoutWindow<Long, State<MovingLine?>>(8, 32)
    // A change of horizontal coverage is not a change of the text, origin or
    // constraints of the intersection. A hint never pins an evicted outline.
    // Each plan owns exactly one immutable grid and shaping environment.
    private val recent = if (widths.size in 4..32)
        arrayOfNulls<java.lang.ref.WeakReference<MovingLine>>(table.rows.size + 1) else null
    fun observedLine(i: Int, mask: Int): State<MovingLine?> {
        val key = (i.toLong() shl 32) or (mask.toLong() and 0xffffffffL)
        outlines[key]?.let { return it }
        val next = derivedStateOf { line(i, mask) }
        outlines.put(key, next, minOf(mask.countOneBits(), widths.size))
        return next
    }

    fun line(i: Int, mask: Int): MovingLine? =
        ReplayFrameProbe.timed(ReplayFrameProbe.Area.ROW_BUILD) { buildLine(i, mask) }

    private fun buildLine(i: Int, mask: Int): MovingLine? {
        if (width !in 1..32766 ||
            i == table.rows.size && nativeEndpoint) return null
        val row = if (i == 0) table.header else table.rows[i - 1]
        // An outline may have fallen out of the eight-entry window while
        // this exact row's immutable line is still alive. Do not pin it or
        // promote a cell subset. Re-read font dependencies in this observer.
        val priorLine = recent?.get(i)?.get()
        if (priorLine != null && priorLine.mask == mask &&
            priorLine.cells.all { !it.layout.multiParagraph.intrinsics.hasStaleResolvedFonts }) {
            ReplayFrameProbe.sink?.let { tap ->
                repeat(priorLine.cells.size) { tap.event(ReplayFrameProbe.Event.CELL_CARRIED) }
            }
            return priorLine
        }
        val cells = ArrayList<MovingCell>(minOf(mask.countOneBits(), widths.size))
        val previous = priorLine?.cells
        var next = 0
        var x = 0
        var tallest = 0
        // The viewport includes the real tallest column in the mask. Its native
        // measured height, not a cached row estimate, sizes the line. The outer
        // layout still compares width and height against the exact edge generation.
        for (j in widths.indices) {
            val w = widths[j]
            if (mask and (1 shl j) != 0) {
                // Merge in logical column order (also RTL). Read font validity
                // INSIDE this outline's observer, even on a direct hit. Never
                // borrow another line's height, mask, approval or draw receipt.
                if (previous != null) while (next < previous.size && previous[next].column < j) next++
                val prior = previous?.getOrNull(next)
                val cell = if (prior != null && prior.column == j &&
                    !prior.layout.multiParagraph.intrinsics.hasStaleResolvedFonts) {
                    ReplayFrameProbe.sink?.event(ReplayFrameProbe.Event.CELL_CARRIED)
                    prior
                } else {
                    val column = columns[j]
                    val text = (row[j].single() as MarkdownInline.Text).text
                    if (w <= 2 * dx || column.innerPx != w - 2 * dx) return null
                    val result = pool.layout(env, measurer, AnnotatedString(text),
                        if (i == 0) column.header else column.body, Constraints.fixedWidth(w - 2 * dx))
                    // A huge wrapped cell must still fall back before packing fixed
                    // constraints. It could never pass the native line height bound.
                    if (result.size.height > 8190) return null
                    val left = if (rtl) width - x - w else x
                    MovingCell(result, paintOffset + offsets[i][j],
                        Offset((left + dx).toFloat(), dy.toFloat()), j)
                }
                tallest = maxOf(tallest, cell.layout.size.height)
                cells.add(cell)
            }
            x += w
        }
        val h = tallest + 2 * dy
        if (h !in 1..8190 || cells.isEmpty()) return null
        return MovingLine(h, cells, grid(i == 0, h),
            paintOffset + offsets[i][0], mask).also { line ->
            if (recent != null) recent[i] = java.lang.ref.WeakReference(line)
        }
    }

    // One draw owner per row in every phase, including a stationary table. A cell
    // has a lightweight range/gesture anchor but no text measurement or draw node.
    // Expansion on hold keeps all existing hit targets in the same keyed slots.
    @Composable
    fun Row(i: Int, line: MovingLine, modifier: Modifier, spent: RowAdmission?) {
        val layer = if (spent == null) Modifier.graphicsLayer() else spent.admission()
        val origin = LocalScrollTextOrigin.current
        val painter: TableRowPainter? = spent
        val binding: TableRowBinding? = spent
        val rowWidth = width
        Layout(modifier = modifier.then(layer).drawWithContent {
            paintLine(i, line, painter, origin)
        }, content = {
            val epoch = LocalSelectionSignal.current?.recovery?.epoch
            // Recovery replaces the whole set of controllers together. Within an
            // epoch only the logical column moves, including RTL and expansion.
            key(epoch) {
                val anchors = rememberRowAnchors(widths.size)
                for (cell in line.cells) key(cell.column) {
                    val anchor = remember(anchors) { anchors(cell.column) }
                    MovingCellAnchor(anchor, cell)
                }
            }
        }) { children, _ ->
            measureLine(rowWidth, line, children, binding)
        }
    }

    private fun ContentDrawScope.paintLine(i: Int, line: MovingLine, spent: TableRowPainter?,
        origin: ScrollTextTiming.Origin?,
    ) {
        val frameProbe = ReplayFrameProbe.sink
        val frameStart = if (frameProbe == null) 0L else System.nanoTime()
        if (i == 0) drawRect(paint.header, size = size)
        for (rect in line.grid) drawRect(paint.grid, Offset(rect.left.toFloat(), rect.top.toFloat()),
            Size((rect.right - rect.left).toFloat(), (rect.bottom - rect.top).toFloat()))
        ScrollTextTiming.replay?.measureTap?.tableGridDrawn(line.offset)
        drawContent() // native selection backgrounds, under the glyphs
        ScrollTextTiming.replay?.noteMotion(if (guard == null) ScrollTextTiming.Motion.STATIC
            else ScrollTextTiming.Motion.LIVE, 1)
        for (cell in line.cells) {
            val result = cell.layout
            val length = result.layoutInput.text.length
            if (spent != null) {
                spent.paint(this, cell.column, result.layoutInput.text, cell.offset, origin, cell.origin.x, cell.origin.y) {
                    drawText(result, topLeft = cell.origin)
                }
            } else ScrollDrawTiming.timed(ScrollDrawTiming.Kind.COMPLETE_INK) {
                drawText(result, topLeft = cell.origin)
                ink.baselineDraw(cell.offset, length)
            }
        }
        if (frameProbe != null && frameProbe === ReplayFrameProbe.sink)
            frameProbe.region(ReplayFrameProbe.Area.ROW_DRAW, frameStart, System.nanoTime())
    }
}

// No access to MovingTable, ink, playback, or the live row's paint capability.
private fun MeasureScope.measureLine(width: Int, line: MovingLine, children: List<Measurable>,
    binding: TableRowBinding?,
): MeasureResult {
    val placed = Array(children.size) { j ->
        val cell = line.cells[j]
        binding?.bind(cell.column, cell.layout)
        children[j].measure(cell.bounds)
    }
    return layout(width, line.height) {
        for (j in placed.indices) {
            val point = line.cells[j].origin
            placed[j].place(point.x.toInt(), point.y.toInt())
        }
    }
}

// A horizontal expansion can replace the line and all its cell wrappers
// without replacing a single already shaped paragraph. Key and register each
// selectable as before, but restart its layout only on its own native inputs.
@Composable
private fun MovingCellAnchor(anchor: RichAnchor, cell: MovingCell) {
    // Use the leaf overload: the row owns all glyphs and this selectable has no children.
    Layout(modifier = cell.trace.then(anchor.modifier)) { _, bounds ->
        anchor.update(cell.layout)
        layout(bounds.maxWidth, bounds.maxHeight) {}
    }
}

@Composable
internal fun rememberMovingTable(viewport: MarkdownTableViewport, table: MarkdownBlock.Table,
    columns: List<MarkdownTableColumn>, pixels: IntArray, offsets: List<List<Int>>, paintOffset: Int, end: Int,
    visibility: State<Int>, selection: State<Boolean>, guard: TableViewportBounds?, playback: ReplyPlayback?,
    paint: TablePaint,
): MovingTable? {
    val ink = LocalMarkdownInk.current ?: return null
    val direction = LocalLayoutDirection.current
    val resolver = LocalFontFamilyResolver.current
    val density = LocalDensity.current
    val config = LocalConfiguration.current
    val measurer = rememberTextMeasurer(cacheSize = 0)
    // A fresh parse of an unchanged, already admitted grid is not a new row plan.
    // Compare the full table, never just its key, range, or dimensions.
    val grid = rememberEqualNavigationInput(NavigationInput(table))
    // A new reveal publication may replace the visibility state without
    // changing any cell of this grid. Track the live owner, not its current
    // value in composition; retain no old admission decision on a retraction.
    val latestVisibility = androidx.compose.runtime.rememberUpdatedState(visibility)
    val visible = remember { derivedStateOf(structuralEqualityPolicy()) { latestVisibility.value.value } }
    return remember(viewport, NavigationInput(grid), columns, pixels, offsets, paintOffset, end, visible, selection,
        resolver, density, density.density, density.fontScale, direction, config, measurer,
        ink, guard, playback, paint) {
        ReplayFrameProbe.point(ReplayFrameProbe.Work.ROW_PLAN_CREATED)
        MovingTable(viewport, grid, columns, pixels, offsets, paintOffset, end, visible, selection,
            TableEnvironment(density, resolver, direction, config), measurer, ink, guard, playback, paint)
    }
}
