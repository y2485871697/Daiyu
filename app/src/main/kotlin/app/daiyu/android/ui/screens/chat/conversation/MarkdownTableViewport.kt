package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.diagnostics.ReplayFrameProbe
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.layout.SubcomposeLayoutState
import androidx.compose.ui.layout.SubcomposeSlotReusePolicy
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFontFamilyResolver
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.daiyu.android.BuildConfig
import app.daiyu.android.MarkdownBlock
import app.daiyu.android.MarkdownInline
import app.daiyu.android.diagnostics.RuntimeDiagnostics
import app.daiyu.android.diagnostics.ScrollTextTiming
import app.daiyu.android.diagnostics.SidebarLandingWork.Detail.Short as ShortEvent

internal class MarkdownTableViewport(val list: () -> LayoutCoordinates?) {
    val paragraphs = MovingParagraphs()
    val returns = ShortReturnBudget()
    val geometry = PinnedTableGeometry()
    val shortGeometry = ShortTableGeometry()
    val shortHeights = ShortTableCellHeights<TableEnvironment>(matches = TableEnvironment::matches)
}
internal val LocalMarkdownTableViewport = staticCompositionLocalOf<MarkdownTableViewport?> { null }
internal val LocalTableHistory = staticCompositionLocalOf { false }

// Earlier sections leave the detached playback loop as soon as they seal. Their own
// ink is no longer detached, even though the tail still owns the detached route.
// Prove the exact finished body independently; a sealed source is not a draw receipt.
internal class SealedTableBody(private val source: MarkdownTypingSource, private val length: Int) {
    fun permits(ink: MarkdownInk, publication: MarkdownPaintPublication, offset: Int, end: Int): Boolean =
        publication.inks[source.id] === ink && !ink.detached && !ink.hasRemaining &&
            offset >= 0 && end > 0 && offset.toLong() + end < length &&
            ink.position == length.toDouble() && ink.layoutPosition == length.toDouble() &&
            ink.covers(source, length) && ink.pastTable(offset, end)
}
internal val LocalTableCursor = androidx.compose.runtime.compositionLocalOf<State<Boolean>?> { null }
internal val LocalSealedTableBody = androidx.compose.runtime.compositionLocalOf<SealedTableBody?> { null }

internal fun plainWindowRows(table: MarkdownBlock.Table): Boolean {
    fun plain(row: List<List<MarkdownInline>>) = row.size == table.header.size && row.all {
        val text = (it.singleOrNull() as? MarkdownInline.Text)?.text
        text != null && text.length in 1..512
    }
    return plain(table.header) && table.rows.all(::plain)
}

internal data class TableCellShape(val width: Int, val style: TextStyle, val text: String)

private fun TextMeasurer.cellLayout(cell: TableCellShape) = ScrollTextTiming.timed(ScrollTextTiming.Part.PREPARE) {
    measure(AnnotatedString(cell.text), cell.style, constraints = Constraints.fixedWidth(cell.width))
}
private fun TextMeasurer.cellHeight(cell: TableCellShape): Int = cellLayout(cell).size.height

/** One bounded working set per viewport, independent of the verified whole-table slots.
 * Each entry observes the actual zero-cache measurement so a font resolving while a
 * table is absent also invalidates the next reader. Never retain a paragraph or row. */
internal class ShortTableCellHeights<E : Any>(
    // At most one full short grid (128 x 32), with a separate UTF-16 limit.
    private val maxCells: Int = 4096,
    private val maxChars: Int = 65536,
    private val matches: (E, E) -> Boolean,
) {
    private inner class Binding(val environment: E, val measure: (TableCellShape) -> Int) : (TableCellShape) -> Int {
        override fun invoke(cell: TableCellShape): Int = lookup(this, cell)?.value ?: measure(cell)
    }

    private var current: Binding? = null
    private val cells = LinkedHashMap<TableCellShape, State<Int>>(64, .75f, true)
    private var chars = 0

    // Bind once per table, not per cell. An older live composition may still
    // measure with its own resolver but cannot read or refill the new generation.
    @Synchronized
    fun bind(input: E, create: () -> (TableCellShape) -> Int): (TableCellShape) -> Int {
        current?.let { if (matches(it.environment, input)) return it }
        val next = Binding(input, create())
        cells.clear()
        chars = 0
        current = next
        return next
    }

    @Synchronized
    private fun lookup(binding: Binding, cell: TableCellShape): State<Int>? {
        if (current !== binding || cell.text.length > maxChars || maxCells <= 0) return null
        cells[cell]?.let { return it }
        while (cells.size >= maxCells || chars + cell.text.length > maxChars) {
            val oldest = cells.keys.iterator()
            chars -= oldest.next().text.length
            oldest.remove()
        }
        // Only the cell and bound measurer enter the snapshot calculation. Read
        // .value outside the lock, including on hits, under the caller's edges state.
        val measure = binding.measure
        val height = derivedStateOf { measure(cell) }
        cells[cell] = height
        chars += cell.text.length
        return height
    }
}

internal inline fun exactEdges(rows: Int, columns: Int, inset: Int, measure: (TableCellShape) -> Int,
    shortTrace: app.daiyu.android.diagnostics.SidebarLandingWork.Detail? = null,
    witnesses: IntArray? = null,
    shape: (Int, Int) -> TableCellShape,
): IntArray {
    val capture = ScrollTextTiming.replay
    val cpu = if (capture != null) android.os.Debug.threadCpuTimeNanos() else 0L
    val wall = if (capture != null || shortTrace?.collecting() == true) System.nanoTime() else 0L
    val heights = HashMap<TableCellShape, Int>()
    val edges = IntArray(rows + 2)
    for (i in 0..rows) {
        var tallest = 0
        for (j in 0 until columns) {
            val cell = shape(i, j)
            val height = heights.getOrPut(cell) { measure(cell) }
            if (witnesses != null && height >= tallest) {
                val bit = 1 shl j
                witnesses[i] = if (height == tallest) witnesses[i] or bit else bit
            }
            tallest = maxOf(tallest, height)
        }
        edges[i + 1] = edges[i] + tallest + inset
    }
    if (rows < 128 && app.daiyu.android.BuildConfig.APPLICATION_ID == "app.daiyu.android.synthetic")
        RuntimeDiagnostics.checkpointPressure?.visitProbe?.shortEdgePass(heights.size)
    // Count distinct shapes in this pass as before; only actual measures enter PREPARE.
    if (wall != 0L) shortTrace?.edges(heights.size, System.nanoTime() - wall)
    capture?.tableEnd(if (rows >= 128) ScrollTextTiming.TablePhase.LONG_EDGES
        else ScrollTextTiming.TablePhase.SHORT_EDGES, heights.size, wall, cpu)
    return edges
}

// Keep the closure separate: the retained state must not capture the source table or viewport.
internal fun frozenTableEdges(cells: List<String>, columns: List<TableCellMetrics>, inset: Int,
    height: (TableCellShape) -> Int, witnesses: IntArray? = null,
): IntArray {
    val width = columns.size
    return exactEdges(cells.size / width - 1, width, inset, height, witnesses = witnesses) { i, j ->
        val spec = columns[j]
        TableCellShape(spec.width, if (i == 0) spec.header else spec.body, cells[i * width + j])
    }
}

private fun pinnedEdges(input: PinnedTableInput, measurer: TextMeasurer) = derivedStateOf {
    frozenTableEdges(input.cells, input.columns, input.inset, measurer::cellHeight)
}

// A static short table can miss the two verified slots on every return. Rebuild
// its own edges, but ask the same viewport cell observer used during live layout.
// Neither the mounted row nor a previous table's offsets can satisfy this read.
private fun pinnedEdges(input: PinnedTableInput, measurer: (TableCellShape) -> Int): State<IntArray> =
    if (input.columns.size in 4..32) ShortNativeEdges(input.cells.size / input.columns.size) { witnesses ->
        frozenTableEdges(input.cells, input.columns, input.inset, measurer, witnesses)
    } else derivedStateOf { frozenTableEdges(input.cells, input.columns, input.inset, measurer) }

// Resolve once on actual window measurement, not on composition, selection or
// lookahead. A changed derived value is a fresh computation, not a cache hit.
private class ShortBoundaries(private val slot: ShortTableGeometry, private val input: PinnedTableInput,
    private val measurer: (TableCellShape) -> Int,
) : State<IntArray> {
    private var active: ShortTableGeometry.Entry? = null
    override val value: IntArray
        get() {
            active?.let { return it.edges.value }
            val old = slot.find(input)
            val entry = old?.entry ?: ShortTableGeometry.Entry(input, pinnedEdges(input, measurer))
            val edges = entry.edges.value
            active = entry
            ScrollTextTiming.replay?.shortGeometryLookup(old?.agrees(edges) == true)
            return edges
        }

    fun witnesses(edges: IntArray) = (active?.edges as? ShortNativeEdges)?.witnesses(edges)

    fun placed(edges: IntArray, mounted: Int, mismatch: Boolean) {
        slot.placed(checkNotNull(active), edges, mounted, mismatch)
    }
}

private class TableBoundaries(val edges: State<IntArray>, val entry: PinnedTableGeometry.Entry? = null,
    val short: ShortBoundaries? = null,
)

@Composable
private fun tableBoundaries(table: MarkdownBlock.Table, columns: List<MarkdownTableColumn>,
    paragraphs: MovingParagraphs, shortHeights: ShortTableCellHeights<TableEnvironment>, slot: PinnedTableGeometry?, shortSlot: ShortTableGeometry?,
): TableBoundaries {
    val density = LocalDensity.current
    val inset = with(density) { 2 * 7.dp.roundToPx() }
    if (slot != null) {
        val measurer = rememberTextMeasurer(cacheSize = 0)
        val resolver = LocalFontFamilyResolver.current
        val direction = LocalLayoutDirection.current
        val config = LocalConfiguration.current
        val result = remember(slot, table, columns, measurer, inset, config, density.density, density.fontScale) {
            val input = PinnedTableInput.freeze(table, columns, inset, TableEnvironment(density, resolver, direction, config))
            if (input == null) {
                ScrollTextTiming.replay?.tableDecision(32)
                null
            } else {
                val old = slot.find(input)
                ScrollTextTiming.replay?.tableDecision(if (old != null) 30 else 31)
                val entry = old ?: PinnedTableGeometry.Entry(input, pinnedEdges(input, measurer))
                TableBoundaries(entry.edges, entry)
            }
        }
        if (result != null) return result
    }
    val height = if (table.rows.size in 3..127) {
        val resolver = LocalFontFamilyResolver.current
        val direction = LocalLayoutDirection.current
        val environment = TableEnvironment(density, resolver, direction, LocalConfiguration.current)
        val bound = shortHeights.bind(environment) {
            val measurer = TextMeasurer(resolver, density, direction, cacheSize = 0)
            val pool = paragraphs.bind(environment)
            val measure: (TableCellShape) -> Int = { cell ->
                // The height observer must still read the resolver on every miss.
                val layout = measurer.cellLayout(cell)
                pool.offer(environment, cell, layout)
                if (app.daiyu.android.BuildConfig.APPLICATION_ID == "app.daiyu.android.synthetic")
                    RuntimeDiagnostics.checkpointPressure?.visitProbe?.shortHeightMeasured()
                layout.size.height
            }
            measure
        }
        if (shortSlot != null) {
            // Binding identity already keys resolver, frozen configuration, density and direction.
            val result = remember(shortSlot, table, columns, bound, inset) {
                val input = ShortTableGeometry.freeze(table, columns, inset, environment)
                if (input == null) null else {
                    val short = ShortBoundaries(shortSlot, input, bound)
                    TableBoundaries(short, short = short)
                }
            }
            if (result != null) return result
        }
        bound
    } else rememberTextMeasurer(cacheSize = 0)::cellHeight
    // Only the non-retained path can capture the selection. Shared geometry never
    // captures a trace from an earlier visit or charges cache hits as shaping.
    val shortTrace = if (app.daiyu.android.BuildConfig.APPLICATION_ID == "app.daiyu.android.synthetic" &&
        table.rows.size < 128) LocalScrollTextOrigin.current?.landing else null
    return remember(table, columns, inset, shortTrace, height) {
        fun measure(witnesses: IntArray?) =
            exactEdges(table.rows.size, columns.size, inset, height, shortTrace, witnesses) { i, j ->
                val row = if (i == 0) table.header else table.rows[i - 1]
                val spec = columns[j]
                TableCellShape(checkNotNull(spec.innerPx), if (i == 0) spec.header else spec.body,
                    (row[j].single() as MarkdownInline.Text).text)
            }
        TableBoundaries(if (table.rows.size in 3..127 && columns.size in 4..32)
            ShortNativeEdges(table.rows.size + 1, ::measure) else derivedStateOf { measure(null) })
    }
}

/** A contiguous native row span plus the mandatory last row, exactly once. */
internal class PinnedWindow(val first: Int, val end: Int, private val count: Int) {
    val size = end - first + if (end == count && first < end) 0 else 1
    fun row(position: Int): Int = if (position < end - first) first + position else count - 1
}

internal fun pinnedWindow(edges: IntArray, top: Float, height: Int, margin: Int): PinnedWindow {
    val count = edges.lastIndex
    if (!top.isFinite() || height <= 0) return PinnedWindow(0, count, count)
    // Use the original float addition order at both open boundaries. Search only
    // strict, positive row boundaries from tableBoundaries.
    var low = 0
    var high = count
    while (low < high) {
        val mid = (low + high) ushr 1
        val h = edges[mid + 1] - edges[mid]
        if (top + edges[mid] + h > -margin.toFloat()) high = mid else low = mid + 1
    }
    val first = low
    high = count
    while (low < high) {
        val mid = (low + high) ushr 1
        if (top + edges[mid] < height.toFloat() + margin) low = mid + 1 else high = mid
    }
    return PinnedWindow(first, low, count)
}

// Cache only the current composable lambda, never a Measurable, Placeable or a
// coordinate. Keep the same slot and row keys when long press expands selection.
private class PinnedBatch(private val content: @Composable (Int) -> Unit) {
    private var previous: PinnedWindow? = null
    private var render: (@Composable () -> Unit)? = null
    fun rows(window: PinnedWindow): @Composable () -> Unit {
        val old = previous
        if (old != null && old.first == window.first && old.end == window.end) return checkNotNull(render)
        val next: @Composable () -> Unit = {
            repeat(window.size) { position ->
                val index = window.row(position)
                key(index) { content(index) }
            }
        }
        previous = window
        render = next
        return next
    }
}

// A fixed band keeps the same subcomposition across vertical moves, selection
// expansion and prefix retraction. Its id must not alias the ordinary row ids.
private const val ROW_BAND = 4
private data class NativeBandKey(val number: Int)
private data class NativeRowKey(val index: Int)

// Only the isolated row experiment uses row-sized subcompositions. The choice
// is independent of scrolling, selection, column mask and playback grants.
// Recycle at most a band's worth of *deactivated* nodes per such grid (32
// cells at full width). No slot is requested just to populate this pool.
internal fun shortRowShells(rows: Int, columns: Int, guarded: Boolean, length: Int): Int =
    if (guarded && rows in 4..128 && columns in 4..32 && length in 1..8192)
        minOf(ROW_BAND, 32 / columns) else 0

// Subcompose compares content identity. Keep one wrapper per requested index of
// the mounted short table. Only the subcomposition owns its native layout;
// never store a Measurable, Placeable or coordinates in a return seat.
private class NativeRowContent(count: Int, private val content: State<@Composable (Int) -> Unit>,
    val seats: Array<ShortRowSeat>? = null, private val plan: MovingTable?,
    private val factory: SpentRowFactory?, private val directStatic: Boolean,
    separateRows: Boolean,
) {
    val rowKeys = if (separateRows) Array(count) { NativeRowKey(it) } else null
    private val slots: Array<(@Composable () -> Unit)?> = arrayOfNulls(count)
    private val masks = IntArray(count) { -1 }
    // slots[] also caches content *after* disposal. Only the last mounted
    // window can supply a return candidate, and the seat must still own it.
    val hadWindow get() = previous != null
    fun current(index: Int) = previous?.get(index)
    private fun row(index: Int, mask: Int): @Composable () -> Unit {
        if (masks[index] == mask) slots[index]?.let {
            ReplayFrameProbe.sink?.event(ReplayFrameProbe.Event.SLOT_REUSED)
            return it
        }
        ReplayFrameProbe.sink?.event(if (slots[index] == null) ReplayFrameProbe.Event.SLOT_NEW else ReplayFrameProbe.Event.SLOT_MASK)
        if (ReplayFrameProbe.sink != null && slots[index] != null) {
            ReplayFrameProbe.point(if (mask == -1) ReplayFrameProbe.Work.COLUMNS_GROWN
                else ReplayFrameProbe.Work.COLUMNS_SHIFTED)
        }
        val seat = seats?.get(index)
        val render: @Composable () -> Unit = {
            ReplayFrameProbe.sink?.event(ReplayFrameProbe.Event.SLOT_EXECUTED)
            // The shared grant proves the entire plain table, including the end
            // of this cell. Keep the fallback for retractions, paused playback,
            // missing measurements and any non-standard row content.
            // The same static grant as MarkdownTableRow, without installing
            // three per-row locals and observing a second visibility state.
            // Keep this call site for all masks, including selection expansion.
            val direct = directStatic || factory != null && seat != null
            val line = if (direct && plan != null && plan.admitted(!directStatic))
                remember(plan, index, mask) { plan.observedLine(index, mask) }.value else null
            if (ReplayFrameProbe.sink != null) ReplayFrameProbe.point(when {
                line != null && plan != null && directStatic -> ReplayFrameProbe.Work.SLOT_PLAIN
                line != null && plan != null && seat != null && factory != null -> ReplayFrameProbe.Work.SLOT_SPENT
                else -> ReplayFrameProbe.Work.SLOT_STANDARD
            })
            if (line != null && plan != null && directStatic) {
                plan.Row(index, line, Modifier, null)
            } else if (line != null && plan != null && seat != null && factory != null) {
                factory.Render(plan, index, mask, seat, line)
            } else androidx.compose.runtime.CompositionLocalProvider(LocalShortRowSeat provides seat,
                LocalNativeColumns provides mask, LocalRowPlan provides plan) { content.value(index) }
        }
        masks[index] = mask
        slots[index] = render
        return render
    }

    // Scratch arrays are private to one placement; the lambdas handed to
    // Compose must never read them. Retained rows are NOT measured.
    private val wanted: Array<(@Composable () -> Unit)?> = arrayOfNulls(count)
    private val positions = IntArray(count)
    // Admissions come first, then disjoint held prefix/suffix picks. Only
    // the first placedRows indices may be measured and placed by the caller.
    val active = IntArray(count)
    private var picked = 0
    var hasAdmissions = false
        private set
    private var sameSlots = false
    private var previous: Array<(@Composable () -> Unit)?>? = null
    var windowSize = 0
        private set
    var firstRow = 0
        private set
    var lastRow = 0
        private set
    val keys = Array((count + ROW_BAND - 1) / ROW_BAND) { NativeBandKey(it) }
    // Only a lambda whose entire set of slots survived by reference may be
    // reused. Removing a whole band doesn't recompose a neighbour.
    private var bands: Array<(@Composable () -> Unit)?>? = null
    private val full = BooleanArray(count)

    // A return or selection can require a wider set than the horizontal clip.
    // Do not immediately tear down those real anchors if the same row continues
    // to be placed. Only widen; never omit a column requested by this pass.
    // full is updated on each pick (false for a parked row). Entries outside
    // the previous window are scratch, never evidence of continuous placement.
    fun cover(index: Int, requested: Int) =
        if (factory != null && full[index] && current(index) != null) -1 else requested

    // Reference identity in this exact table, never a key or a text hash.
    // A slot can be cached after its native composition was disposed.
    // Diagnostic labels only. Do not keep old lambdas, coordinates or composition handles.
    private var bandLabels: Array<ReplayFrameProbe.Work?>? = null
    fun finishBand(index: Int, started: Long) {
        if (started == 0L) return
        val label = if (incomingKinds == -1) ReplayFrameProbe.Work.BAND_KEPT
            else bandLabels?.get(index) ?: ReplayFrameProbe.Work.BAND_UNSEEN
        ReplayFrameProbe.finishSample(label, started)
    }
    private var incomingKinds = 0
    val windowWork get() = when (incomingKinds) {
        -1 -> ReplayFrameProbe.Work.WINDOW_SAME
        0 -> ReplayFrameProbe.Work.WINDOW_TRIM
        1 -> ReplayFrameProbe.Work.WINDOW_FRESH
        2 -> ReplayFrameProbe.Work.WINDOW_REENTER
        4 -> ReplayFrameProbe.Work.WINDOW_REBIND
        else -> ReplayFrameProbe.Work.WINDOW_MIXED
    }
    fun begin() {
        incomingKinds = 0
        picked = 0
        hasAdmissions = false
        sameSlots = previous != null
    }
    private fun pick(index: Int, render: @Composable () -> Unit, wide: Boolean) {
        if (sameSlots && current(index) !== render) sameSlots = false
        active[picked++] = index
        wanted[index] = render
        full[index] = wide
    }
    fun admit(index: Int, mask: Int) {
        if (ReplayFrameProbe.sink != null) {
            incomingKinds = incomingKinds or when {
                slots[index] == null -> 1
                masks[index] != mask -> 4
                previous?.get(index) == null -> 2
                else -> 0
            }
        }
        hasAdmissions = true
        pick(index, row(index, mask), mask == -1)
    }
    fun retain(index: Int, existing: @Composable () -> Unit) {
        ReplayFrameProbe.sink?.event(ReplayFrameProbe.Event.SLOT_KEPT)
        pick(index, existing, false)
    }
    fun position(index: Int) = positions[index]

    // Only the immutable content crosses passes. Flatten native children in
    // ascending row order in the current subcompose pass (including held rows).
    fun window(): Array<(@Composable () -> Unit)?>? {
        val prior = previous
        // A completely absent grid normally stays absent for many placements.
        // Forget the prior window once, then avoid touching any per-row arrays.
        if (picked == 0) {
            if (prior != null) {
                windowSize = 0
                previous = null
                bands = null
            }
            return null
        }
        // Each index is picked at most once. Equal cardinality plus the exact
        // reference at every picked index also rules out any missing old slot.
        // A parked/active transition alone doesn't change child positions.
        val same = sameSlots && picked == windowSize
        ReplayFrameProbe.sink?.event(if (same)
            ReplayFrameProbe.Event.WINDOW_REUSED else ReplayFrameProbe.Event.WINDOW_CHANGED)
        if (same) {
            incomingKinds = -1
            return checkNotNull(bands)
        }
        val frozen = arrayOfNulls<@Composable () -> Unit>(wanted.size)
        firstRow = wanted.size
        lastRow = -1
        repeat(picked) {
            val index = active[it]
            frozen[index] = wanted[index]
            firstRow = minOf(firstRow, index)
            lastRow = maxOf(lastRow, index)
        }
        if (rowKeys != null) {
            // No sibling lambda changes when a single row enters, expires or
            // expands. Keep exact logical order for native selection, including
            // gaps between the admitted interval and earlier unplaced seats.
            var n = 0
            for (i in firstRow..lastRow) if (frozen[i] != null) positions[i] = n++
            windowSize = n
            previous = frozen
            bands = frozen
            return frozen
        }
        val nextBands = arrayOfNulls<@Composable () -> Unit>(keys.size)
        val labels = if (ReplayFrameProbe.sink == null) null else bandLabels
            ?: arrayOfNulls<ReplayFrameProbe.Work>(keys.size).also { bandLabels = it }
        var n = 0
        for (band in firstRow / ROW_BAND..lastRow / ROW_BAND) {
            val start = band * ROW_BAND
            val stop = minOf(start + ROW_BAND, frozen.size)
            val before = n
            var unchanged = prior != null
            for (i in start until stop) {
                val next = frozen[i]
                if (next != null) positions[i] = n++
                if (prior?.get(i) !== frozen[i]) unchanged = false
            }
            val occupied = n != before
            if (!occupied) continue
            if (labels != null) labels[band] = ReplayFrameProbe.band(unchanged, bands?.get(band) != null)
            // Capture this band only, not a chain of retired windows.
            nextBands[band] = if (unchanged) checkNotNull(bands)[band]
                else if (keys.size == 1) rowBand(start, frozen)
                else rowBand(start, frozen.copyOfRange(start, stop))
        }
        windowSize = n
        bands = nextBands
        previous = frozen
        return nextBands
    }
}

private fun rowBand(start: Int, slots: Array<(@Composable () -> Unit)?>): @Composable () -> Unit = {
    val bandStart = ReplayFrameProbe.beginSample()
    for (slot in slots.indices) {
        val row = slots[slot] ?: continue
        key(start + slot) { row() }
    }
    ReplayFrameProbe.finishSample(ReplayFrameProbe.Work.BAND, bandStart)
}

// Keep the original float addition order. One live guard check at the deepest
// eligible bottom proves every preceding bottom; otherwise use per-row checks.
internal inline fun clearedTablePrefix(edges: IntArray, top: Float, height: Int, margin: Int,
    pinEndpoint: Boolean, clears: (Int) -> Boolean,
): Int {
    if (height <= 0 || !top.isFinite()) return 0
    val limit = edges.lastIndex - (if (pinEndpoint) 1 else 0)
    var i = 0
    while (i < limit) {
        val y = top + edges[i]
        val h = edges[i + 1] - edges[i]
        if (h <= 0 || !y.isFinite() || y + h > -margin.toFloat()) break
        i++
    }
    return if (i > 0 && clears(edges[i])) i else 0
}

// Keep one blocker for the omitted suffix, distinct from every real native
// leaf. Detachment is not a draw and cannot discharge outstanding ink.
// The next placement registers returning leaves before retiring the blocker.
internal class DeferredTableRows(private val publication: MarkdownPaintPublication) {
    // Above-viewport tables normally never defer a suffix. Only skip a clear
    // before the first offer. Never cache the current Snapshot map membership:
    // a removal in an abandoned mutable snapshot must not suppress the next one.
    private var offered = false
    fun pending(value: Boolean) {
        if (value) offered = true
        if (offered) publication.setPending(this, value)
    }
}

/** Place the real native rows immediately, including on placement-only scrolling.
 * No previous-frame offset, guessed spacer or synthetic paint receipt. */
@Composable
internal fun WindowedTableRows(table: MarkdownBlock.Table, widths: List<Dp>, columns: List<MarkdownTableColumn>,
    viewport: MarkdownTableViewport, selection: State<Boolean>, visibility: State<Int>,
    offsets: List<List<Int>>, end: Int, guard: StreamingTextClearance?,
    playback: ReplyPlayback?, pinEndpoint: Boolean, stableShort: Boolean, paintOffset: Int = -1,
    horizontal: ShortTableColumns? = null, directInk: MarkdownInk? = null, directStatic: Boolean = false,
    content: @Composable (Int) -> Unit,
) {
    val count = table.rows.size + 1
    val batch = if (pinEndpoint && count >= 129 && guard == null && playback == null)
        remember(count, content) { PinnedBatch(content) } else null
    val shortSlot = if (stableShort && count in 4..128 && guard == null && playback == null) viewport.shortGeometry else null
    val boundaries = tableBoundaries(table, columns, viewport.paragraphs, viewport.shortHeights,
        if (batch != null) viewport.geometry else null, shortSlot)
    val shortTrace = if (app.daiyu.android.BuildConfig.APPLICATION_ID == "app.daiyu.android.synthetic" &&
        count <= 128) LocalScrollTextOrigin.current?.landing else null
    if (boundaries.short != null) shortTrace?.short(ShortEvent.STATIC_SLOT)
    val publication = if (count in 4..128 && !pinEndpoint && guard != null)
        LocalMarkdownPaintPublication.current else null
    val deferred = if (publication != null) remember(publication, guard) { DeferredTableRows(publication) } else null
    if (deferred != null) DisposableEffect(deferred) { onDispose { deferred.pending(false) } }
    // Both the route and the actual cursor must be detached. Merely turning
    // off follow, losing coordinates, or a gap during handoff is not enough.
    val detachedInk = if (deferred != null && playback != null && paintOffset >= 0) LocalMarkdownInk.current else null
    // Subscribe in placement rather than restarting every table on a route edge.
    val cursor = if (detachedInk == null) null else LocalTableCursor.current ?:
        androidx.compose.runtime.rememberUpdatedState(LocalReplyCursorDetached.current)
    val sealedBody = if (detachedInk != null) LocalSealedTableBody.current else null
    // Bind seats before detachment. Switching lanes must not remount all visible cells.
    val seats = if (deferred != null && playback != null && columns.size in 1..32 && paintOffset >= 0 &&
        count in 4..128 && end in 1..8192)
        remember(viewport, boundaries, offsets, end, paintOffset, playback, deferred) {
            ReplayFrameProbe.point(ReplayFrameProbe.Work.ROW_SEATS_CREATED)
            Array(count) { i ->
                val next = if (i + 1 == count) end else offsets[i + 1][0]
                ShortRowSeat(viewport.returns, columns.size, next - offsets[i][0])
            }
        } else null
    val spent = if (detachedInk != null && cursor != null) remember(detachedInk, cursor, paintOffset, end) {
        derivedStateOf(androidx.compose.runtime.structuralEqualityPolicy()) {
            cursor.value && detachedInk.detached && detachedInk.pastTable(paintOffset, end)
        }
    } else null
    val clock = if (app.daiyu.android.BuildConfig.APPLICATION_ID == "app.daiyu.android.synthetic")
        ScrollTextTiming.replay?.rowClock else null
    val visits = if (clock != null && count <= 32768) remember(clock, boundaries) {
        ScrollTextTiming.RowVisits(count)
    } else null
    val density = LocalDensity.current
    val pixels = if (horizontal != null && batch == null && count in 4..128) remember(widths, density.density) {
        with(density) { IntArray(widths.size) { widths[it].roundToPx() } }
    } else null
    val moving = if (horizontal != null && pixels != null && paintOffset >= 0 &&
        end in 1..8192 && (guard == null || deferred != null))
        rememberMovingTable(viewport, table, columns, pixels, offsets, paintOffset, end, visibility,
            selection, guard, playback, horizontal.paint) else null
    val painted = if (directInk != null && directInk === detachedInk && seats != null && moving != null)
        LocalMarkdownPaintedText.current else null
    val factory = if (directInk != null && painted != null && guard != null && playback != null && publication != null)
        remember(directInk, guard, publication, playback, NavigationInput(painted), density.density, columns.size) {
            ReplayFrameProbe.point(ReplayFrameProbe.Work.ROW_FACTORY_CREATED)
            SpentRowFactory(directInk, guard, publication, playback, painted,
                with(density) { 7.dp.roundToPx() }, columns.size)
        } else null
    // Use the original groups in all ordinary builds and on unselected visits.
    val eligible = if (BuildConfig.PERF_TABLE_AB)
        shortRowShells(count, columns.size, guard != null && !pinEndpoint, end) else 0
    val trial = if (eligible > 0) ShortTableTrial.current else null
    val shells = if (BuildConfig.PERF_TABLE_AB) trialRowShells(trial, eligible) else 0
    val rowLayout = remember(shells) {
        if (shells == 0) SubcomposeLayoutState()
        else SubcomposeLayoutState(SubcomposeSlotReusePolicy(shells))
    }
    val nativeRows = if (batch == null && count in 4..128) {
        // Only fallback rows consume this lambda. A new wrapper around the
        // same grid must not recreate all the complete row slots on resume.
        val fallback = androidx.compose.runtime.rememberUpdatedState(content)
        val plain = directStatic && stableShort && guard == null && playback == null
        remember(count, seats, moving, factory, plain, shells) {
            ReplayFrameProbe.point(ReplayFrameProbe.Work.ROW_SLOTS_CREATED)
            NativeRowContent(count, fallback, seats, moving, factory, plain, shells > 0)
        }
    } else null
    val mismatch = remember(boundaries) { mutableStateOf(false) }
    ReplayFrameProbe.sink?.let { tap ->
        tap.event(ReplayFrameProbe.Event.TABLE_BODY)
        tap.source(ReplayFrameProbe.Source.SELECTION, selection)
        tap.source(ReplayFrameProbe.Source.TABLE, visibility)
        tap.source(ReplayFrameProbe.Source.TABLE, mismatch)
        if (spent != null) tap.source(ReplayFrameProbe.Source.TABLE, spent)
    }
    // Never move a live endpoint, a partial table or a parked seat into the
    // translation-only path. Keep this boundary stable through selection.
    val placement = if (nativeRows != null && !pinEndpoint) remember { ShortTablePlacement() } else null
    // The row layer stays under the horizontal clip, border and parent clearance.
    val layer = if (moving != null) Modifier.graphicsLayer() else Modifier
    val display = if (placement == null) layer else layer.then(placement.link)
    TablePlacementHost(placement, viewport, guard, deferred, allowed = {
        visibility.value >= end && !selection.value && !mismatch.value &&
            playback?.paused != true && playback?.control?.stopped != true &&
            (guard == null || deferred != null && playback != null && !playback.control.finished &&
                (spent?.value == true || cursor?.value == true && sealedBody != null && detachedInk != null &&
                    publication != null && sealedBody.permits(detachedInk, publication, paintOffset, end)))
    }) {
    SubcomposeLayout(state = rowLayout, modifier = display) { incoming ->
        val width = pixels?.sum() ?: widths.sumOf { it.roundToPx() }
        val margin = 96.dp.roundToPx()
        fun returning(index: Int) {
            val gap = seats?.get(index)?.returning() ?: 0
            if (gap > 0) {
                clock?.warmReturn(gap)
                ReplayFrameProbe.sink?.event(ReplayFrameProbe.Event.RETURN_WARM)
            }
        }
        fun composeWindow(): List<Measurable> {
            val bands = nativeRows?.window() ?: return emptyList()
            return ReplayFrameProbe.classified(ReplayFrameProbe.Area.ROW_COMPOSE, nativeRows.windowWork) {
                val rowKeys = nativeRows.rowKeys
                if (BuildConfig.PERF_TABLE_AB && trial != null && nativeRows.hasAdmissions)
                    trial.window(rowKeys != null)
                if (rowKeys != null) {
                    // SubcomposeLayout owns deactivation. A retired SpentRow's
                    // effects are disposed; a reused node must run the incoming
                    // row's own composition, placement, registration and draw.
                    val rows = if (nativeRows.hasAdmissions) ArrayList<Measurable>(nativeRows.windowSize) else null
                    for (i in nativeRows.firstRow..nativeRows.lastRow) {
                        val render = bands[i] ?: continue
                        val child = subcompose(rowKeys[i], render).single()
                        rows?.add(child)
                    }
                    return@classified rows ?: emptyList()
                }
                // A single occupied band is already in native order. Consume
                // its current children directly; never save them across passes.
                val firstBand = nativeRows.firstRow / ROW_BAND
                if (firstBand == nativeRows.lastRow / ROW_BAND) {
                    val started = ReplayFrameProbe.beginSample()
                    val group = subcompose(nativeRows.keys[firstBand], checkNotNull(bands[firstBand]))
                    nativeRows.finishBand(firstBand, started)
                    return@classified group
                }
                // Held-only bands still require subcompose for their leases,
                // but no consumer will index or measure their children.
                val children = if (nativeRows.hasAdmissions) ArrayList<Measurable>(nativeRows.windowSize) else null
                for (band in firstBand..nativeRows.lastRow / ROW_BAND) {
                    val render = bands[band] ?: continue
                    val started = ReplayFrameProbe.beginSample()
                    val group = subcompose(nativeRows.keys[band], render)
                    nativeRows.finishBand(band, started)
                    if (children != null) for (i in group.indices) children.add(group[i])
                }
                children ?: emptyList()
            }
        }
        fun native(index: Int, group: List<Measurable>): androidx.compose.ui.layout.Placeable {
            val child = if (nativeRows == null) ReplayFrameProbe.timed(ReplayFrameProbe.Area.ROW_COMPOSE) {
                subcompose(index) { content(index) }.single()
            } else group[nativeRows.position(index)]
            val row = ReplayFrameProbe.timed(ReplayFrameProbe.Area.ROW_MEASURE) { child.measure(incoming) }
            shortTrace?.short(ShortEvent.MEASURED)
            return row
        }
        // Selection, prefix retraction and ordinary scrolling share exactly the same keyed nodes.
        fun eager(length: Int): List<androidx.compose.ui.layout.Placeable> {
            if (nativeRows != null) {
                nativeRows.begin()
                repeat(length) { returning(it); nativeRows.admit(it, -1) }
            }
            val group = composeWindow()
            return List(length) { native(it, group) }
        }
        // A stop can retract layoutEnd to the last real draw before the parent
        // recomposes. Anchor correction can synchronously remeasure this old tree.
        // Use MarkdownTableRow's strict start test, including a partial last row.
        // A revoked endpoint must not be pinned or publish full-table geometry.
        fun prefix(limit: Int): List<androidx.compose.ui.layout.Placeable> {
            val hidden = offsets.indexOfFirst { limit <= it[0] }
            return eager(if (hidden < 0) count else hidden)
        }
        if (!isLookingAhead) placement?.reset()
        val admitted = visibility.value
        if (admitted < end || isLookingAhead || incoming.hasBoundedHeight || incoming.hasBoundedWidth ||
            width < incoming.minWidth || incoming.minHeight != 0 || mismatch.value || selection.value ||
            playback?.paused == true || playback?.control?.stopped == true) {
            ScrollTextTiming.replay?.let { replay ->
                val reason = when {
                    isLookingAhead -> 3
                    incoming.hasBoundedHeight || incoming.hasBoundedWidth || width < incoming.minWidth || incoming.minHeight != 0 -> 4
                    mismatch.value -> 5
                    selection.value -> 6
                    playback?.paused == true -> 7
                    else -> 8
                }
                replay.tableDecision(reason, count)
            }
            shortTrace?.short(when {
                admitted < end -> ShortEvent.PREFIX
                isLookingAhead -> ShortEvent.LOOKAHEAD
                incoming.hasBoundedHeight || incoming.hasBoundedWidth || width < incoming.minWidth || incoming.minHeight != 0 -> ShortEvent.BOUNDS
                mismatch.value -> ShortEvent.MISMATCH
                selection.value -> ShortEvent.SELECTION
                playback?.paused == true -> ShortEvent.PAUSED
                else -> ShortEvent.STOPPED
            })
            if (!isLookingAhead) visits?.reset()
            val lookaheadPass = isLookingAhead
            val all = if (admitted < end) prefix(admitted) else if (batch == null) eager(count) else {
                val rows = subcompose(PinnedBatch::class, batch.rows(PinnedWindow(0, count, count)))
                check(rows.size == count)
                rows.map { it.measure(incoming) }
            }
            layout(incoming.constrainWidth(all.maxOfOrNull { it.width } ?: 0),
                incoming.constrainHeight(all.sumOf { it.height })) {
                var y = 0
                all.forEach { it.placeRelative(0, y); y += it.height }
                if (!lookaheadPass) deferred?.pending(false)
            }
        } else {
            val edges = boundaries.edges.value
            val witnesses = if (pixels != null) boundaries.short?.witnesses(edges)
                ?: (boundaries.edges as? ShortNativeEdges)?.witnesses(edges) else null
            layout(width, edges.last()) {
                val frameProbe = ReplayFrameProbe.sink
                val frameStart = if (frameProbe == null) 0L else
                    placement?.takeStart()?.takeIf { it != 0L } ?: System.nanoTime()
                var path = ReplayFrameProbe.Work.TABLE_OTHER
                try {
                // A placement-only scroll may see the retraction first. The measure
                // read above also invalidates the old extent; don't place stale ink.
                placement?.reset()
                val current = visibility.value
                if (current < end) {
                    visits?.reset()
                    var y = 0
                    prefix(current).forEach { it.placeRelative(0, y); y += it.height }
                    deferred?.pending(false)
                    return@layout
                }
                visits?.next()
                val origin = placement?.borrow()
                val here = origin ?: coordinates
                val list = placement?.host ?: viewport.list()
                val attached = origin != null || here != null && list != null && here.isAttached && list.isAttached &&
                    list.size.height > 0 && (guard?.tableRoot(list) ?: list.findRootCoordinates()) === here.findRootCoordinates()
                val top = if (origin != null) checkNotNull(placement).top else if (attached)
                    checkNotNull(list).localPositionOf(checkNotNull(here), Offset.Zero).y else Float.NaN
                val height = if (attached) checkNotNull(list).size.height else 0
                // Never use the return band to admit a new row. It only retains
                // existing, unplaced native slots. No measurement, placement,
                // height publication or RowVisits.admit for an omitted row.
                // Only share proofs inside this placement. The owner, source,
                // viewport and both frontiers are rechecked on the next pass.
                var prefixGrant: Boolean? = null
                var cursorPresent = false
                fun ownsPrefix(): Boolean = prefixGrant ?: (spent?.value == true ||
                    (cursor?.value == true).also { cursorPresent = it } && sealedBody != null && detachedInk != null && publication != null &&
                    sealedBody.permits(detachedInk, publication, paintOffset, end)).also { prefixGrant = it }
                fun keepOmitted(prefixEnd: Int, suffixStart: Int) {
                    if (seats == null || nativeRows == null || !nativeRows.hadWindow || !attached || !top.isFinite() ||
                        playback == null || guard == null) return
                    // Only indices in the last native window can own a seat.
                    val prefix = minOf(prefixEnd, nativeRows.lastRow + 1)
                    val suffix = maxOf(suffixStart, nativeRows.firstRow)
                    if (prefix <= nativeRows.firstRow && suffix > nativeRows.lastRow) return
                    val reach = height.toFloat() + margin
                    if (top >= height + reach || top + edges.last() <= -reach) return
                    if (playback.paused || playback.control.stopped || playback.control.finished ||
                        selection.value || !guard.detachedList(checkNotNull(list))) return
                    // Sealed earlier parts leave the detached clock. They may retain *existing*
                    // slots only under the same exact-source proof as their deferred suffix.
                    if (!ownsPrefix()) return
                    val start = if (clock != null) System.nanoTime() else 0L
                    var held = 0
                    // Active rows already called returning(). Only previously
                    // parked siblings may leave together when one lease expires.
                    // Freeze this decision before incrementing ages in this pass;
                    // the prefix and suffix can share the same band.
                    var checkedBands = 0
                    var expiringBands = 0
                    fun keep(i: Int) {
                        val existing = nativeRows.current(i) ?: return
                        val band = i / ROW_BAND
                        val bit = 1 shl band // <= 128 rows, so at most 32 bands
                        // A row-sized slot never has to expire with a sibling.
                        if (nativeRows.rowKeys == null && checkedBands and bit == 0) {
                            checkedBands = checkedBands or bit
                            val startRow = band * ROW_BAND
                            for (j in startRow until minOf(startRow + ROW_BAND, count)) {
                                if (seats[j].expires) { expiringBands = expiringBands or bit; break }
                            }
                        }
                        if (expiringBands and bit != 0 && seats[i].held) return
                        if (seats[i].keep()) {
                            nativeRows.retain(i, existing)
                            held++
                        }
                    }
                    for (i in prefix - 1 downTo nativeRows.firstRow) {
                        if (top + edges[i + 1] <= -reach) break
                        keep(i)
                    }
                    for (i in suffix..nativeRows.lastRow) {
                        if (top + edges[i] >= height + reach) break
                        keep(i)
                    }
                    if (clock != null) {
                        // This is seat bookkeeping only. Shared composition is charged once.
                        val until = System.nanoTime()
                        clock.kept(held, until - start)
                        ReplayFrameProbe.sink?.region(ReplayFrameProbe.Area.TABLE_KEEP, start, until)
                    }
                }
                // Test the last edge once in the same placement pass. Edges are
                // strictly increasing, so every preceding row also clears both
                // cutoffs. A partial table still takes the exact per-row path.
                if (!pinEndpoint && attached && top.isFinite() && top + edges.last() < -margin - 1f &&
                    (guard == null || guard.whollyAboveViewport(here, edges.last(), list, top))) {
                    path = ReplayFrameProbe.Work.TABLE_ABOVE
                    // Retire or age a real previous window once per pass. An
                    // already empty table has no slot bookkeeping to repeat.
                    if (nativeRows?.hadWindow == true) {
                        nativeRows.begin()
                        keepOmitted(count, count)
                        composeWindow()
                    }
                    deferred?.pending(false)
                    if (nativeRows?.hadWindow == false) placement?.placed(edges, count, count, margin, false)
                    ScrollTextTiming.replay?.tablePlacement(count, 0, false, guard != null)
                    return@layout
                }
                // Avoid subscribing a wholly hidden table to horizontal scroll,
                // fling/drag switches and every returning native slot. Inspect the
                // physical clip and the real owners afresh on each placement. A
                // protected cut is valid only if even row zero has no room.
                if (!pinEndpoint && attached && top.isFinite() && top >= height.toFloat() + margin) {
                    val host = checkNotNull(list)
                    val fenced = guard != null && deferred != null && guard.protectsBelow(host, checkNotNull(here), 0, top)
                    val away = !fenced && guard != null && deferred != null &&
                        playback != null && !playback.paused && !playback.control.stopped &&
                        !playback.control.finished && !selection.value && guard.detachedList(host) && ownsPrefix()
                    if (guard == null || fenced || away) {
                        path = ReplayFrameProbe.Work.TABLE_BELOW
                        if (guard != null) {
                            checkNotNull(deferred).pending(true)
                            shortTrace?.short(ShortEvent.DEFERRED, count)
                            if (away && clock != null) {
                                if (spent?.value == true) clock.detachedSuffix(count)
                                else RuntimeDiagnostics.checkpointPressure?.visitProbe?.sealedTableSuffix(count)
                            }
                        }
                        // A fenced or static disappearance must retire the
                        // window too. No row may be admitted by this branch.
                        if (nativeRows?.hadWindow == true) {
                            nativeRows.begin()
                            if (away) keepOmitted(0, 0)
                            composeWindow()
                        }
                        if (nativeRows?.hadWindow == false) placement?.placed(edges, 0, 0, margin, guard != null)
                        ScrollTextTiming.replay?.tablePlacement(count, 0, false, guard != null)
                        return@layout
                    }
                }
                if (batch != null) {
                    val span = pinnedWindow(edges, top, height, margin)
                    val capture = ScrollTextTiming.replay
                    val composeCpu = if (capture != null) android.os.Debug.threadCpuTimeNanos() else 0L
                    val composeWall = if (capture != null) System.nanoTime() else 0L
                    val rows = subcompose(PinnedBatch::class, batch.rows(span))
                    check(rows.size == span.size)
                    capture?.tableEnd(ScrollTextTiming.TablePhase.BATCH_COMPOSE, span.size, composeWall, composeCpu)
                    val layoutCpu = if (capture != null) android.os.Debug.threadCpuTimeNanos() else 0L
                    val layoutWall = if (capture != null) System.nanoTime() else 0L
                    var changed = false
                    for (position in rows.indices) {
                        val i = span.row(position)
                        if (visits != null) clock?.begin(visits.admit(i),
                            ScrollTextTiming.rowBand(top + edges[i], edges[i + 1] - edges[i], height, margin))
                        val rowStart = if (visits != null) System.nanoTime() else 0L
                        val row = rows[position].measure(incoming)
                        if (visits != null) clock?.finishRow(rowStart)
                        if (row.height != edges[i + 1] - edges[i] || row.width != width) changed = true
                        ReplayFrameProbe.timed(ReplayFrameProbe.Area.ROW_PLACE) { row.placeRelative(0, edges[i]) }
                    }
                    capture?.tableEnd(ScrollTextTiming.TablePhase.BATCH_MEASURE_PLACE, span.size, layoutWall, layoutCpu)
                    boundaries.entry?.let { viewport.geometry.placed(it, changed) }
                    if (changed) mismatch.value = true
                    ScrollTextTiming.replay?.let { timing ->
                        timing.tablePlacement(count, span.size, changed, false)
                        timing.tableDecision(28)
                        timing.tableDecision(29, span.size)
                    }
                    return@layout
                }
                // A real horizontal scroll invalidates this placement, not composition
                // of the entire reply. Only static baselines or strictly spent cells
                // with BOTH detached owners may omit fully clipped siblings.
                path = ReplayFrameProbe.Work.TABLE_ROWS
                nativeRows?.begin()
                var listRejected = false
                val canClip = witnesses != null && pixels != null && horizontal != null &&
                    attached && top.isFinite() && !selection.value &&
                    (stableShort && guard == null && playback == null ||
                        guard == null && moving?.allowed() == true ||
                        deferred != null && guard != null && playback != null &&
                        !playback.paused && !playback.control.stopped && !playback.control.finished &&
                        guard.detachedList(checkNotNull(list)).also { listRejected = !it } && ownsPrefix())
                val visible = if (canClip && horizontal != null && pixels != null)
                    visibleTableColumns(pixels, horizontal.scroll.value, horizontal.outerWidth) else -1
                // Only outcomes of existing short-circuited reads. No extra
                // subscriptions, cursor samples, masks or coordinates on the wire.
                if (frameProbe != null && horizontal != null && columns.size >= 4) {
                    ReplayFrameProbe.point(when {
                        visible != -1 -> ReplayFrameProbe.Work.COLUMNS_CLIPPED
                        canClip -> ReplayFrameProbe.Work.COLUMNS_VISIBLE_ALL
                        listRejected -> ReplayFrameProbe.Work.COLUMNS_NO_LIST
                        prefixGrant == false && !cursorPresent -> ReplayFrameProbe.Work.COLUMNS_NO_ROUTE
                        prefixGrant == false -> ReplayFrameProbe.Work.COLUMNS_NO_PREFIX
                        else -> ReplayFrameProbe.Work.COLUMNS_OTHER
                    })
                }
                // No scroll-state branch. A stopped fling and a slow horizontal drag
                // use the same keyed row display lists and native selection anchors.
                var heldBelow = false
                var clipped = false
                var detachedFrom = count
                var placedRows = 0
                var mounted = 0
                var changed = false
                val first = clearedTablePrefix(edges, top, height, margin, pinEndpoint) { bottom ->
                    guard == null || guard.whollyAboveViewport(here, bottom, list, top)
                }
                fun placeNative(i: Int, group: List<Measurable>) {
                    val h = edges[i + 1] - edges[i]
                    val y = top + edges[i]
                    if (visits != null) clock?.begin(visits.admit(i), ScrollTextTiming.rowBand(y, h, height, margin))
                    val rowStart = if (visits != null) System.nanoTime() else 0L
                    val row = native(i, group)
                    if (visits != null) clock?.finishRow(rowStart)
                    if (row.height != h || row.width != width) changed = true
                    ReplayFrameProbe.timed(ReplayFrameProbe.Area.ROW_PLACE) { row.placeRelative(0, edges[i]) }
                    seats?.get(i)?.placed()
                }
                var nextRow = first
                while (nextRow < count) {
                    val i = nextRow++
                    val h = edges[i + 1] - edges[i]
                    val y = top + edges[i]
                    // Only the unguarded path already excluded the entire suffix.
                    // Exact edges are increasing. Preserve the mandatory real endpoint
                    // even if there are hundreds of clipped rows before it.
                    if (guard == null && attached && y.isFinite() && y >= height.toFloat() + margin &&
                        i < count - 1) {
                        if (!pinEndpoint) break
                        nextRow = count - 1
                        continue
                    }
                    // Preserve the final leaf even outside the clip; its original
                    // native call still owns acknowledgement, never this layout.
                    if (!(pinEndpoint && i == count - 1) && !segmentNearViewport(y, h, height, margin) &&
                        (guard == null || y + h <= -margin && guard.whollyAboveViewport(here, edges[i + 1], list, top))) continue
                    // Same physical cutoff for both routes. Keep the original
                    // zero-available-height proof for the protected route. With
                    // no fence, only the detached owner of a strictly earlier
                    // prefix can defer; the live endpoint must remain native.
                    if (deferred != null && guard != null && attached && y.isFinite() &&
                        y >= height.toFloat() + margin) {
                        val host = checkNotNull(list)
                        val fenced = guard.protectsBelow(host, checkNotNull(here), edges[i], top)
                        val detached = !fenced && spent?.value == true && playback != null &&
                            !playback.paused && !playback.control.stopped && !playback.control.finished &&
                            !selection.value && guard.detachedList(host)
                        if (fenced || detached) {
                            deferred.pending(true)
                            heldBelow = true
                            shortTrace?.short(ShortEvent.DEFERRED, count - i)
                            if (detached) {
                                detachedFrom = i
                                clock?.detachedSuffix(count - i)
                            }
                            break
                        }
                        // The live cut above still needs both detached owners. A finished
                        // earlier body has no advancing cursor. Never apply this alternative
                        // to a handoff gap, an open part, the last glyph or a different ink.
                        if (playback != null && !playback.paused && !playback.control.stopped &&
                            !playback.control.finished && !selection.value && guard.detachedList(host) && ownsPrefix()) {
                            deferred.pending(true)
                            heldBelow = true
                            shortTrace?.short(ShortEvent.DEFERRED, count - i)
                            detachedFrom = i
                            if (clock != null) RuntimeDiagnostics.checkpointPressure?.visitProbe?.sealedTableSuffix(count - i)
                            break
                        }
                    }
                    // Preserve the last row of a static table (including a possible
                    // baseline endpoint). A live clipped row keeps a publication
                    // blocker until full native rows have mounted again.
                    val requested = if (visible == -1 || (stableShort || pinEndpoint || moving?.nativeEndpoint == true) && i == count - 1) -1
                        else nativeTableColumns(visible, checkNotNull(witnesses)[i], columns.size)
                    val mask = nativeRows?.cover(i, requested) ?: requested
                    if (mask != -1 && !clipped) {
                        clipped = true
                        deferred?.pending(true)
                    }
                    if (nativeRows != null) {
                        returning(i)
                        nativeRows.admit(i, mask)
                    } else placeNative(i, emptyList())
                    if (shortTrace != null && shortTrace.collecting()) {
                        val area = when {
                            !attached || !y.isFinite() -> ShortEvent.UNKNOWN
                            segmentNearViewport(y, h, height, margin) -> ShortEvent.NEAR
                            y < 0 -> ShortEvent.ABOVE
                            else -> ShortEvent.BELOW
                        }
                        shortTrace.short(area)
                        if (guard != null && !pinEndpoint) {
                            if (area == ShortEvent.BELOW) shortTrace.short(ShortEvent.GUARD_BELOW)
                            if (area == ShortEvent.ABOVE) shortTrace.short(ShortEvent.GUARD_ABOVE)
                        }
                    }
                    placedRows++
                    if (mask == -1) mounted++
                }
                if (nativeRows != null) {
                    keepOmitted(first, detachedFrom)
                    val group = composeWindow()
                    repeat(placedRows) { placeNative(nativeRows.active[it], group) }
                }
                if (!heldBelow && !clipped) deferred?.pending(false)
                boundaries.short?.placed(edges, mounted, changed)
                if (changed) mismatch.value = true
                // Retained rows must still age once per placement. Don't reuse
                // a sparse window, or a window without a native size match.
                if (!changed && nativeRows != null && nativeRows.windowSize == placedRows &&
                    (placedRows == 0 || nativeRows.firstRow == first && nativeRows.lastRow == first + placedRows - 1))
                    placement?.placed(edges, first, first + placedRows, margin, heldBelow || clipped)
                ScrollTextTiming.replay?.tablePlacement(count, placedRows, changed, guard != null)
                } finally {
                    if (frameProbe != null && frameProbe === ReplayFrameProbe.sink)
                        frameProbe.region(ReplayFrameProbe.Area.TABLE_PASS, frameStart, System.nanoTime(), path)
                }
            }
        }
    }
    }
}
