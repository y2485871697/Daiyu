@file:Suppress("INVISIBLE_REFERENCE", "INVISIBLE_MEMBER")

package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.diagnostics.ReplayFrameProbe
import androidx.compose.foundation.text.modifiers.SelectionController
import androidx.compose.foundation.text.selection.LocalSelectionRegistrar
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.hasSelection
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.LocalPinnableContainer
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.GlobalPositionAwareModifierNode
import androidx.compose.ui.node.SemanticsModifierNode
import androidx.compose.ui.node.LayoutAwareModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.UnplacedAwareModifierNode
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.semantics.getTextLayoutResult
import androidx.compose.ui.semantics.SemanticsPropertyReceiver
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.TextLayoutResult

// Foundation 1.12.1 has no public registrar adapter for pre-shaped text. Isolate the
// compile-time integration here (no reflection). Test first press, cross-row handles,
// scroll return and selection disposal when updating Foundation. The container, toolbar,
// gesture recognizer, range sorting and copy are the same ones used by BasicText.
@Composable
internal fun rememberRichAnchor(): RichAnchor {
    val registrar = LocalSelectionRegistrar.current ?: return remember { RichAnchor(null) }
    val color = LocalTextSelectionColors.current.backgroundColor
    val pin = LocalPinnableContainer.current
    val id = rememberSaveable(registrar, saver = Saver<Long, Long>(
        save = { if (registrar.hasSelection(it)) it else null }, restore = { it })) {
        registrar.nextSelectableId()
    }
    return remember(registrar, color, id, pin) {
        RichAnchor(SelectionController(id, registrar, color).apply { updatePinnableContainer(pin) })
    }
}

// One save provider per mounted row, not per cell. Keep the individual
// selectable ids, controllers, pin, text semantics and gestures. Save only
// selected ids; an unmounted row keeps no layout or registrar in its seat.
@Composable
internal fun rememberRowAnchors(count: Int): (Int) -> RichAnchor {
    val registrar = LocalSelectionRegistrar.current ?: return remember { { _: Int -> RichAnchor(null) } }
    val color = LocalTextSelectionColors.current.backgroundColor
    val pin = LocalPinnableContainer.current
    val ids = rememberSaveable(registrar, count, saver = Saver<LongArray, LongArray>(
        save = { current ->
            val saved = LongArray(current.size) { i ->
                current[i].takeIf { it != 0L && registrar.hasSelection(it) } ?: 0L
            }
            saved.takeIf { it.any { id -> id != 0L } }
        }, restore = { it.takeIf { row -> row.size == count } })) { LongArray(count) }
    return remember(registrar, color, pin, ids) {
        { column: Int ->
            val id = ids[column].takeUnless { it == 0L } ?: registrar.nextSelectableId().also { ids[column] = it }
            RichAnchor(SelectionController(id, registrar, color).apply { updatePinnableContainer(pin) })
        }
    }
}

internal class RichAnchor(private val controller: SelectionController?) {
    // Native table leaves own their paint in the row. Do not create and
    // immediately mutate another observable for every new selectable. The
    // first reader (including semantics BEFORE measure) installs the state;
    // every later result still invalidates it by reference. UI thread only.
    private var observed: MutableState<TextLayoutResult?>? = null
    val layout: TextLayoutResult?
        get() = (observed ?: mutableStateOf(measured, referentialEqualityPolicy()).also { observed = it }).value
    // Measuring must not subscribe the measure scope to its own result. A miss
    // (e.g. a deliberately uncached span-heavy paragraph) creates a new result.
    private var measured: TextLayoutResult? = null
    fun update(result: TextLayoutResult) {
        if (measured === result) return
        measured = result
        observed?.value = result
        controller?.updateTextLayout(result)
    }
    // Keep the Foundation gesture chain outside the leaf. One node owns the
    // same selectable's geometry, semantics and background under the glyphs.
    val modifier = (controller?.modifier ?: Modifier).then(AnchorElement(this))
    private fun drawSelection(scope: ContentDrawScope) { controller?.draw(scope) }
    private fun register(work: ReplayFrameProbe.Work) {
        ReplayFrameProbe.sink?.event(ReplayFrameProbe.Event.REGISTER)
        ReplayFrameProbe.classified(ReplayFrameProbe.Area.SELECT_BIND, work) { controller?.onPlaced() }
    }
    private fun unregister() {
        ReplayFrameProbe.sink?.event(ReplayFrameProbe.Event.UNREGISTER)
        ReplayFrameProbe.timed(ReplayFrameProbe.Area.SELECT_UNBIND) { controller?.onUnplaced() }
    }
    private fun positioned(here: LayoutCoordinates) {
        ReplayFrameProbe.timed(ReplayFrameProbe.Area.SELECT_POSITION) { controller?.updateLayoutCoordinates(here) }
    }

    // Only the installed modifier node can bind, position or retire a selectable.
    // The paragraph owner publishes layout; it cannot drive registration or draw selection.
    private data class AnchorElement(val anchor: RichAnchor) : ModifierNodeElement<AnchorNode>() {
        override fun create() = AnchorNode(anchor)
        override fun update(node: AnchorNode) = node.replace(anchor)
        override fun InspectorInfo.inspectableProperties() { name = "richSelection" }
    }

    // A retained but unplaced lazy item must not be in the selectable range.
    private class AnchorNode(private var anchor: RichAnchor) : Modifier.Node(), LayoutAwareModifierNode,
        GlobalPositionAwareModifierNode, UnplacedAwareModifierNode, SemanticsModifierNode, DrawModifierNode {
        override fun SemanticsPropertyReceiver.applySemantics() {
            anchor.layout?.let { text = it.layoutInput.text }
            getTextLayoutResult { out -> anchor.layout?.let { out.add(it) } ?: false }
        }
        override fun ContentDrawScope.draw() {
            anchor.drawSelection(this)
            drawContent()
        }
        private var placed = false
        private var seen = false
        private var here: LayoutCoordinates? = null
        fun replace(next: RichAnchor) {
            if (anchor === next) return
            if (placed) anchor.unregister()
            anchor = next
            seen = placed
            if (placed) {
                anchor.register(ReplayFrameProbe.Work.ANCHOR_REPLACE)
                here?.takeIf { it.isAttached }?.let(anchor::positioned)
            }
        }
        override fun onPlaced(coordinates: LayoutCoordinates) {
            if (!placed) {
                anchor.register(if (seen) ReplayFrameProbe.Work.ANCHOR_AGAIN else ReplayFrameProbe.Work.ANCHOR_FIRST)
                seen = true
                placed = true
            }
        }
        override fun onGloballyPositioned(coordinates: LayoutCoordinates) {
            here = coordinates
            anchor.positioned(coordinates)
        }
        override fun onUnplaced() {
            here = null
            if (placed) { placed = false; anchor.unregister() }
        }
        // The layout node can outlive a retired subcomposition. It must stop
        // owning selection before another row can bind it, even on immediate reuse.
        override fun onReset() {
            onUnplaced()
            seen = false
        }
        override fun onDetach() = onUnplaced()
    }
}
