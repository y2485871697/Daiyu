package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Matrix
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.node.LayoutModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.ParentDataModifierNode
import androidx.compose.ui.node.invalidatePlacement
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.dp
import app.daiyu.android.diagnostics.ReplayFrameProbe

// Direct, unweighted children of the unbounded streaming body only. Quotes,
// lists, constrained bodies and independent placements keep their own origin.
// No per-scroll remeasurement: the positions are the ones used by placeRelative.
@Composable
internal fun MarkdownBodyColumn(unbounded: Boolean, content: @Composable () -> Unit) {
    if (!unbounded) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { content() }
        return
    }
    Layout(content = content) { items, bounds ->
        val loose = bounds.copy(minWidth = 0, minHeight = 0)
        val gap = 8.dp.roundToPx()
        val children = Array(items.size) { items[it].measure(loose) }
        val gates = Array(items.size) { items[it].parentData as? BodyTableNode }
        val firstGate = gates.firstOrNull { it != null }
        val ahead = isLookingAhead
        val matrix = if (firstGate != null && !ahead) Matrix() else null
        val width = bounds.constrainWidth(children.maxOfOrNull { it.width } ?: 0)
        val height = children.sumOf { it.height } + gap * maxOf(0, children.size - 1)
        layout(width, maxOf(height, bounds.minHeight)) {
            val owner = firstGate?.input
            val here = if (matrix != null) coordinates else null
            val list = if (here != null) owner?.viewport?.list() else null
            val top = if (matrix != null && list != null && here != null && owner != null &&
                here.isAttached && list.isAttached && owner.guard.tableRoot(list) === here.findRootCoordinates()) {
                bodyTranslation(list, here, matrix)
            } else Float.NaN
            // Observe only decisions already made by the real placement. Never
            // read child coordinates or subscribe to more state for a counter.
            if (ReplayFrameProbe.sink != null && !ahead && !top.isFinite()) {
                ReplayFrameProbe.point(if (firstGate == null || here == null || list == null)
                    ReplayFrameProbe.Work.COLUMN_UNLINKED else ReplayFrameProbe.Work.COLUMN_TRANSFORM)
            }
            var y = 0
            for (i in children.indices) {
                val child = children[i]
                val gate = gates[i]
                if (gate == null || ahead) child.placeRelative(0, y) else try {
                    gate.enter(owner, here, list, top, y, child.height)
                    child.placeRelative(0, y)
                } finally { gate.leave() }
                y += child.height + gap
            }
        }
    }
}

// A transform, fractional origin or an unsupported coordinate implementation
// is not proof of a vertical pixel translation. Never keep this matrix live.
private fun bodyTranslation(list: LayoutCoordinates, here: LayoutCoordinates, matrix: Matrix): Float {
    matrix.reset()
    try {
        list.transformFrom(here, matrix)
        val top = list.localPositionOf(here, Offset.Zero).y
        if (!top.isFinite() || top != top.toInt().toFloat() || matrix[3, 1] != top) return Float.NaN
        for (r in 0..3) for (c in 0..3) {
            if (r == 3 && c < 2) continue
            if (matrix[r, c] != (if (r == c) 1f else 0f)) return Float.NaN
        }
        return top
    } catch (_: UnsupportedOperationException) {
        return Float.NaN
    } finally { matrix.reset() }
}

// This modifier is installed inside the original horizontal scroll frame.
// Only its immediate parent can offer a cut. An independent invalidation of
// either layout always takes the real path, even in a stationary body.
internal data class BodyTableCut(
    val placement: ShortTablePlacement, val viewport: MarkdownTableViewport,
    val guard: TableViewportBounds, val deferred: DeferredTableRows,
    val inset: Int, val allowed: () -> Boolean,
) : ModifierNodeElement<BodyTableNode>() {
    override fun create() = BodyTableNode(this)
    override fun update(node: BodyTableNode) { node.input = this }
    override fun InspectorInfo.inspectableProperties() { name = "bodyTableCut" }
}

internal class BodyTableNode(var input: BodyTableCut) : Modifier.Node(), LayoutModifierNode, ParentDataModifierNode {
    override fun Density.modifyParentData(parentData: Any?): Any = parentData ?: this@BodyTableNode
    override fun MeasureScope.measure(measurable: Measurable, constraints: Constraints): MeasureResult {
        val child = measurable.measure(constraints)
        return layout(child.width, child.height) { child.place(0, 0) }
    }

    private var asleep = false
    override fun onDetach() { asleep = false }
    override fun onReset() { asleep = false }
    fun enter(owner: BodyTableCut?, body: LayoutCoordinates?, list: LayoutCoordinates?, top: Float,
        y: Int, height: Int,
    ) {
        val cut = input
        val started = ReplayFrameProbe.beginSample()
        val empty = owner != null && owner.viewport === cut.viewport && owner.guard === cut.guard &&
            body != null && list != null && top.isFinite() && isAttached &&
            cut.placement.keepEmpty(cut, body, list, top, y, height)
        if (started != 0L && empty) ReplayFrameProbe.sink?.region(ReplayFrameProbe.Area.TABLE_PASS,
            started, System.nanoTime(), ReplayFrameProbe.Work.COLUMN_EMPTY)
        if (!empty && asleep && isAttached) invalidatePlacement()
        asleep = empty
    }
    fun leave() { input.placement.inEmptyCut = false }
}
