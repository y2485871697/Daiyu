// Use the same unplacement notification as RichSelectionAnchor for lazy retirement.
@file:Suppress("INVISIBLE_REFERENCE", "INVISIBLE_MEMBER")

package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.node.LayoutModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.UnplacedAwareModifierNode
import androidx.compose.ui.node.invalidatePlacement
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import app.daiyu.android.diagnostics.ReplayFrameProbe
import app.daiyu.android.diagnostics.ScrollTextTiming

// Exact, half-open interval of native rows, not a scroll delta. With increasing edges,
// testing the two rows on either side of each cut suffices, including empty windows.
// Keep the same Float addition order as segmentNearViewport at the upper cut.
internal fun sameTableInterval(edges: IntArray, first: Int, end: Int, top: Float, height: Int, margin: Int): Boolean {
    if (!top.isFinite() || height <= 0 || first < 0 || first > end || end > edges.lastIndex) return false
    fun bottom(i: Int) = top + edges[i] + (edges[i + 1] - edges[i])
    val upper = -margin.toFloat()
    val lower = height.toFloat() + margin
    return (first == 0 || bottom(first - 1) <= upper) &&
        (first == edges.lastIndex || bottom(first) > upper) &&
        (end == 0 || top + edges[end - 1] < lower) &&
        (end == edges.lastIndex || top + edges[end] >= lower)
}

// Only the outer Layout follows ancestor translation. Its child is always placed in
// the same call; invalidate its placement BEFORE placing it when a cut changes.
// Child remeasure/relayout requests (fonts, columns, selection etc.) remain Compose's.
internal class ShortTablePlacement(private val rows: ShortRowWindow<*>, private val clock: ScrollTextTiming.RowClock?,
    private val layered: Boolean,
) {
    private var parked = false
    private var node: Link? = null
    private var borrowed = false
    private var edges: IntArray? = null
    private var first = 0
    private var end = 0
    private var margin = 0
    private var pending = false

    // Only an empty container survives a pass. Detach it before subcompose so a
    // nested pass or a failed subcompose cannot expose any in-flight children.
    private class Joined(size: Int) : ArrayList<Measurable>(size)
    private var empty: Joined? = null
    fun takeJoined(size: Int): ArrayList<Measurable> = empty?.also { empty = null } ?: Joined(size)
    fun releaseJoined(rows: List<Measurable>) {
        if (rows !is Joined) return // Never clear a list owned by SubcomposeLayout.
        rows.clear()
        empty = rows
    }

    // Borrow the equal-sized parent's origin only during its synchronous descent.
    // An independent layout pass must project its own coordinates as usual.
    private var origin: LayoutCoordinates? = null
    var host: LayoutCoordinates? = null
        private set
    var top = Float.NaN
        private set

    // One TABLE_PASS per placement. If the child runs it consumes the start of
    // the projection and reports its own actual path, not a second region.
    private var started = 0L
    fun takeStart(): Long = started.also { started = 0L }

    private fun forgetInterval() {
        edges = null
        if (parked) rows.cancelHeldTranslation()
        parked = false
    }

    fun reset() { forgetInterval(); borrowed = false }

    fun borrow(): LayoutCoordinates? {
        borrowed = origin != null
        return origin
    }

    fun placed(edges: IntArray, first: Int, end: Int, margin: Int, pending: Boolean) {
        if (origin == null) return
        parked = rows.windowSize > rows.admittedCount
        if (!parked && !rows.contiguousFrom(first)) return
        this.edges = edges
        this.first = first
        this.end = end
        this.margin = margin
        this.pending = pending
    }

    private class Link(private var owner: ShortTablePlacement) : Modifier.Node(),
        LayoutModifierNode, UnplacedAwareModifierNode {
        fun bind(next: ShortTablePlacement) {
            if (owner === next) return
            owner.node = null
            owner = next
            if (isAttached) owner.node = this
            owner.reset()
        }
        override fun onAttach() { owner.node = this; owner.reset() }
        override fun onDetach() { owner.node = null; owner.reset() }
        override fun onUnplaced() { owner.forgetInterval() }
        override fun MeasureScope.measure(measurable: Measurable, constraints: Constraints): MeasureResult {
            val child = measurable.measure(constraints)
            // The link and the former graphicsLayer were both zero-offset, exact-size
            // layouts. Keep the very same isolation boundary on the real child instead
            // of traversing a second coordinator above this one on every translation.
            val isolate = owner.layered
            return layout(child.width, child.height) {
                if (isolate) child.placeWithLayer(0, 0) else child.place(0, 0)
            }
        }
    }
    private data class Element(val owner: ShortTablePlacement) : ModifierNodeElement<Link>() {
        override fun create() = Link(owner)
        override fun update(node: Link) = node.bind(owner)
        override fun InspectorInfo.inspectableProperties() { name = "tablePlacement" }
    }
    val link: Modifier = Element(this)

    // This is only set across the direct parent's actual placeRelative() below.
    // An empty frame cannot have a parked slot to age, a visible child to
    // remeasure or an admission to lend. Reassert debt even on the fast path.
    var inEmptyCut = false
    fun keepEmpty(cut: BodyTableCut, body: LayoutCoordinates, list: LayoutCoordinates,
        bodyTop: Float, y: Int, height: Int,
    ): Boolean {
        if (ReplayFrameProbe.sink != null && (edges == null || !borrowed))
            ReplayFrameProbe.point(ReplayFrameProbe.Work.COLUMN_UNPROVEN)
        val current = edges ?: return false
        if (parked || rows.hadWindow || !borrowed || first != end) return false
        // Time the same checks once. This is inclusive detail inside COLUMN_EMPTY,
        // not an additional region, and does not read a second set of inputs.
        val checkStart = ReplayFrameProbe.beginSample()
        val rejected = first != 0 && first != current.lastIndex || pending != (first == 0) ||
            node?.isAttached != true || !body.isAttached || !list.isAttached ||
            height != current.last() + 2 * cut.inset || !cut.guard.detachedList(list) || !cut.allowed()
        ReplayFrameProbe.finishSample(ReplayFrameProbe.Work.COLUMN_RECHECK, checkStart)
        if (rejected) return false
        // A direct child in this unbounded Column has no vertical shift other
        // than its measured offset and symmetric padding. Reject large offsets
        // instead of relying on cancellation beyond exact Float integer pixels.
        if (bodyTop !in -4194304f..4194304f || y !in 0..4194304 || height !in 1..4194304) return false
        val projected = bodyTop + y + cut.inset
        if (!sameTableInterval(current, first, end, projected, list.size.height, margin)) return false
        // Project the *body* with its actual measured distance to the last
        // edge. Never present it as the coordinates of the table or any row.
        if (first != 0 && !cut.guard.whollyAboveViewport(body, y + height - cut.inset, list, bodyTop)) return false
        cut.deferred.pending(pending)
        inEmptyCut = true
        return true
    }

    fun enter(here: LayoutCoordinates?, list: LayoutCoordinates?, guard: TableViewportBounds?,
        deferred: DeferredTableRows?, allowed: () -> Boolean,
    ) {
        started = ReplayFrameProbe.beginSample()
        val current = edges
        if (here != null && list != null && here.isAttached && list.isAttached) {
            val height = list.size.height
            if (height > 0 &&
                (guard == null || guard.detachedList(list)) && allowed() &&
                (guard?.tableRoot(list) ?: list.findRootCoordinates()) === here.findRootCoordinates()) {
                top = list.localPositionOf(here, Offset.Zero).y
                if (top.isFinite()) {
                    origin = here
                    host = list
                }
                if (current != null && sameTableInterval(current, first, end, top, height, margin) &&
                    (guard == null || first == 0 || guard.whollyAboveViewport(here, current[first], list, top)) &&
                    (!parked || rows.prepareHeldTranslation(first, end, current, top, height, margin))) {
                    // Reassert the blocker in this snapshot, even on a translation-only pass.
                    deferred?.pending(pending)
                    return
                }
            }
        }
        // The eager and independent paths have their own Compose dependencies.
        // Only a child that borrowed our projection needs us to invalidate it.
        if (borrowed) node?.invalidatePlacement()
    }

    // A child pass resets the projection before picking any rows. Only a real
    // translation with no such pass still has a renewal to commit here.
    fun placedChild() { if (parked) rows.finishHeldTranslation(clock) }

    fun leave() {
        if (parked) rows.cancelHeldTranslation()
        origin = null
        host = null
        top = Float.NaN
        val from = takeStart()
        if (from != 0L && borrowed) {
            val path = when {
                first == edges?.lastIndex -> ReplayFrameProbe.Work.TABLE_ABOVE
                end == 0 -> ReplayFrameProbe.Work.TABLE_BELOW
                else -> ReplayFrameProbe.Work.TABLE_ROWS
            }
            ReplayFrameProbe.sink?.region(ReplayFrameProbe.Area.TABLE_PASS, from, System.nanoTime(), path)
        }
    }
}

@Composable
internal fun TablePlacementHost(placement: ShortTablePlacement?, viewport: MarkdownTableViewport,
    guard: TableViewportBounds?, deferred: DeferredTableRows?, frame: Modifier?, directInset: Int,
    allowed: () -> Boolean,
    content: @Composable () -> Unit,
) {
    if (placement == null) {
        if (frame == null) content() else Column(frame) { content() }
        return
    }
    // A windowed grid is the only child of its scroll frame. Its placement
    // host doubles as that unweighted Column: identical max bounds, zero child
    // minima and start alignment. Frameless callers retain their exact input.
    val direct = if (guard != null && deferred != null && directInset >= 0 && frame != null)
        BodyTableCut(placement, viewport, guard, deferred, directInset, allowed) else Modifier
    Layout(content = content, modifier = (frame ?: Modifier).then(direct)) { children, constraints ->
        val inner = if (frame == null) constraints else constraints.copy(minWidth = 0, minHeight = 0)
        val child = children.single().measure(inner)
        val width = constraints.constrainWidth(child.width)
        val height = constraints.constrainHeight(child.height)
        val aligned = child.width == width && child.height == height
        val ahead = isLookingAhead
        layout(width, height) {
            if (ahead) child.placeRelative(0, 0)
            else if (aligned && placement.inEmptyCut) child.place(0, 0)
            else try {
                // A wider RTL parent can shift the child's origin. Invalidate
                // any old loan and let the actual child project its own clip.
                placement.enter(if (aligned) coordinates else null, viewport.list(), guard, deferred, allowed)
                if (aligned) child.place(0, 0) else child.placeRelative(0, 0)
                placement.placedChild()
            } finally { placement.leave() }
        }
    }
}
