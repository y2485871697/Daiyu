package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.foundation.layout.Spacer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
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
import java.lang.ref.WeakReference

// During a vertical stroke, spend one layout node on the visible strip, not a
// SelectionContainer child, an admission observer and a layer for every cell.
// Eligibility is rechecked on placement. The inactive path remains selectable.
internal data class TablePaint(val stroke: Int, val grid: Color, val header: Color)

// All calls are on the UI thread. Opportunistic borrowing only: no paragraph,
// style, text key, message or previous generation is held strongly by the pool.
internal class MovingParagraphs {
    private val slots = arrayOfNulls<WeakReference<TextLayoutResult>>(128)
    private var bound: TableEnvironment? = null
    fun bind(environment: TableEnvironment): MovingParagraphs {
        if (bound?.matches(environment) != true) {
            slots.fill(null)
            bound = environment
        }
        return this
    }
    // A real zero-cache edge measurement has already shaped the same text.
    // Offer its paragraph weakly; never use this pool to compute native edges.
    fun offer(env: TableEnvironment, shape: TableCellShape, layout: TextLayoutResult) {
        if (bound === env || bound?.matches(env) == true)
            slots[shape.hashCode() and slots.lastIndex] = WeakReference(layout)
    }
    fun layout(env: TableEnvironment, measurer: TextMeasurer, shape: TableCellShape): TextLayoutResult {
        val slot = shape.hashCode() and slots.lastIndex
        val width = Constraints.fixedWidth(shape.width)
        val current = bound?.matches(env) == true
        if (current) slots[slot]?.get()?.let { layout ->
            val input = layout.layoutInput
            if (input.constraints == width && input.style == shape.style && input.text.text == shape.text &&
                !layout.multiParagraph.intrinsics.hasStaleResolvedFonts) return layout
        }
        val layout = ScrollTextTiming.timed(ScrollTextTiming.Part.PREPARE) {
            measurer.measure(AnnotatedString(shape.text), shape.style, constraints = width)
        }
        if (current) slots[slot] = WeakReference(layout)
        return layout
    }
}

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

internal class MovingCell(val layout: TextLayoutResult, val offset: Int, val origin: Offset)
// Cell and grid coordinates are relative to the row, not the viewport. A
// partially overlapping strip can borrow a row without retaining its siblings.
internal class MovingLine(val height: Int, val cells: List<MovingCell>,
    val grid: List<MarkdownTableGridRect>, val offset: Int) {
    fun current() = cells.none { it.layout.multiParagraph.intrinsics.hasStaleResolvedFonts }
}

// Only the placed subcomposition owns this strongly. No View, coordinates,
// round-trip bitmap, recycled draw receipt, measured child or previous frame.
internal class MovingStrip(val edges: IntArray, val first: Int, val end: Int, val mask: Int,
    val lines: List<MovingLine>,
) {
    val height = edges[end] - edges[first]
}

// A completed reply can retain its Playback/control after clearance was
// removed. Never interpret the presence (or absence) of that object alone as
// live ink. No geometry publication and no shortcut at the last glyph.
internal fun MarkdownInk.staticStrip(offset: Int, length: Int, playback: ReplyPlayback?): Boolean =
    offset >= 0 && length > 0 && offset.toLong() + length < baselineEnd &&
        playback?.control?.stopped != true && playback?.paused != true &&
        staticBaseline(baselineEnd, playback) && !hasRemaining && pastTable(offset, length)

internal class MovingTable(
    private val viewport: MarkdownTableViewport, private val table: MarkdownBlock.Table,
    private val columns: List<MarkdownTableColumn>, private val widths: IntArray,
    private val offsets: List<List<Int>>, private val paintOffset: Int, private val limit: Int,
    private val visibility: State<Int>, private val selection: State<Boolean>,
    private val env: TableEnvironment, private val measurer: TextMeasurer,
    private val ink: MarkdownInk, private val guard: StreamingTextClearance?,
    private val playback: ReplyPlayback?, private val routeDetached: Boolean,
    private val painted: MutableMap<Int, TextLayoutResult>?, private val paint: TablePaint,
    private val sealedBody: SealedTableBody?, private val publication: MarkdownPaintPublication?,
) {
    private val rtl = env.direction == LayoutDirection.Rtl
    private val width = widths.sum()
    private val dx = with(env.density) { 10.dp.roundToPx() }
    private val dy = with(env.density) { 7.dp.roundToPx() }
    private val pixels = widths.toList()
    private val pool = viewport.paragraphs.bind(env)
    // A row crossing the clip changes the draw input, not the composition.
    // The one placed slot owns the strip; disposing it releases all its layouts.
    private val placed = mutableStateOf<MovingStrip?>(null)
    val content: @Composable () -> Unit = {
        DisposableEffect(this@MovingTable) { onDispose { placed.value = null } }
        Spacer(Modifier.drawBehind { placed.value?.let { draw(this, it) } })
    }
    fun place(strip: MovingStrip) { placed.value = strip }
    private var last: WeakReference<MovingStrip>? = null
    private val past = derivedStateOf(structuralEqualityPolicy()) {
        ink.detached && ink.pastTable(paintOffset, limit)
    }

    // A fully restored table can end exactly on the baseline. Its last row
    // stays native; the grant only covers the strict prefix before that row.
    val nativeEndpoint = guard == null && paintOffset.toLong() + limit == ink.baselineEnd.toLong()
    private val prefix = if (nativeEndpoint) offsets.last().first() else limit

    // Recheck both ownership and the exact publication on placement AND draw.
    // A sealed earlier part has left the detached loop; its own ink must not
    // pretend to be the live cursor. Neither permission issues a draw receipt.
    fun allowed(): Boolean {
        if (selection.value || visibility.value < limit || paintOffset < 0 || limit !in 1..8192) return false
        if (guard == null) return ink.staticStrip(paintOffset, prefix, playback)
        if (!routeDetached || playback == null || playback.paused || playback.control.stopped ||
            playback.control.finished || painted == null || publication == null) return false
        if (!past.value && sealedBody?.permits(ink, publication, paintOffset, limit) != true) return false
        val list = viewport.list() ?: return false
        return guard.detachedList(list)
    }

    fun prepare(edges: IntArray, span: MotionRows, mask: Int, witnesses: IntArray?): MovingStrip? {
        if (nativeEndpoint && span.end >= edges.lastIndex) return null
        if (width !in 1..32766 || edges[span.end] - edges[span.first] !in 1..8190) return null
        val old = last?.get()?.takeIf { it.edges === edges && it.mask == mask }
        if (old != null && old.first == span.first && old.end == span.end && old.lines.all { it.current() }) return old
        val lines = ArrayList<MovingLine>(span.end - span.first)
        for (i in span.first until span.end) {
            // Same table instance, edge generation and column mask. Do not rely
            // on hash slots surviving collisions as rows enter and leave the clip.
            if (old != null && i >= old.first && i < old.end) {
                val retained = old.lines[i - old.first]
                if (retained.current()) {
                    lines.add(retained)
                    continue
                }
            }
            val row = if (i == 0) table.header else table.rows[i - 1]
            val h = edges[i + 1] - edges[i]
            val cells = ArrayList<MovingCell>(minOf(mask.countOneBits(), widths.size))
            var x = 0
            var tallest = 0
            // Validate actual native line heights, including one off-clip
            // witness if necessary. Do not paint or credit that witness.
            val needed = nativeTableColumns(mask, witnesses?.get(i) ?: 0, columns.size)
            for (j in widths.indices) {
                val w = widths[j]
                if (needed and (1 shl j) != 0) {
                    val column = columns[j]
                    val text = (row[j].single() as MarkdownInline.Text).text
                    if (column.innerPx != w - 2 * dx) return null
                    val layout = pool.layout(env, measurer, TableCellShape(w - 2 * dx,
                        if (i == 0) column.header else column.body, text))
                    tallest = maxOf(tallest, layout.size.height)
                    if (mask and (1 shl j) != 0) {
                        val left = if (rtl) width - x - w else x
                        cells.add(MovingCell(layout, paintOffset + offsets[i][j], Offset((left + dx).toFloat(), dy.toFloat())))
                    }
                }
                x += w
            }
            if (tallest + 2 * dy != h || cells.isEmpty()) return null
            lines.add(MovingLine(h, cells, markdownTableGridRects(pixels, h, paint.stroke, i != 0, rtl),
                paintOffset + offsets[i][0]))
        }
        return MovingStrip(edges, span.first, span.end, mask, lines).also { last = WeakReference(it) }
    }

    fun draw(scope: DrawScope, strip: MovingStrip) = with(scope) {
        // A pause, stop or return to follow can land between placement and draw.
        if (!allowed()) return@with
        ScrollTextTiming.replay?.noteMotion(if (guard == null) ScrollTextTiming.Motion.STATIC
            else ScrollTextTiming.Motion.LIVE, strip.lines.size)
        for (index in strip.lines.indices) {
            val line = strip.lines[index]
            val y = strip.edges[strip.first + index] - strip.edges[strip.first]
            if (strip.first == 0 && index == 0) drawRect(paint.header, size = Size(width.toFloat(), line.height.toFloat()))
            for (rect in line.grid) drawRect(paint.grid, Offset(rect.left.toFloat(), (rect.top + y).toFloat()),
                Size((rect.right - rect.left).toFloat(), (rect.bottom - rect.top).toFloat()))
            ScrollTextTiming.replay?.measureTap?.tableGridDrawn(line.offset)
            for (cell in line.cells) {
                val result = cell.layout
                val length = result.layoutInput.text.length
                ScrollDrawTiming.timed(ScrollDrawTiming.Kind.COMPLETE_INK) {
                    drawText(result, topLeft = Offset(cell.origin.x, cell.origin.y + y))
                    if (guard == null) ink.baselineDraw(cell.offset, length) else {
                        ink.spentCellDraw(cell.offset, length)
                        painted?.set(cell.offset, result)
                    }
                }
            }
        }
    }
}

@Composable
internal fun rememberMovingTable(viewport: MarkdownTableViewport, table: MarkdownBlock.Table,
    columns: List<MarkdownTableColumn>, pixels: IntArray, offsets: List<List<Int>>, paintOffset: Int, end: Int,
    visibility: State<Int>, selection: State<Boolean>, guard: StreamingTextClearance?, playback: ReplyPlayback?,
    paint: TablePaint,
): MovingTable? {
    val ink = LocalMarkdownInk.current ?: return null
    val detached = LocalReplyCursorDetached.current
    val painted = LocalMarkdownPaintedText.current
    val sealedBody = if (guard == null) null else LocalSealedTableBody.current
    val publication = if (guard == null) null else LocalMarkdownPaintPublication.current
    val direction = LocalLayoutDirection.current
    val resolver = LocalFontFamilyResolver.current
    val density = LocalDensity.current
    val config = LocalConfiguration.current
    val measurer = rememberTextMeasurer(cacheSize = 0)
    return remember(viewport, NavigationInput(table), columns, pixels, offsets, paintOffset, end, visibility, selection,
        resolver, density, density.density, density.fontScale, direction, config, measurer,
        ink, guard, playback, detached, painted, paint, sealedBody, publication) {
        MovingTable(viewport, table, columns, pixels, offsets, paintOffset, end, visibility, selection,
            TableEnvironment(density, resolver, direction, config), measurer, ink, guard, playback, detached, painted, paint, sealedBody, publication)
    }
}
