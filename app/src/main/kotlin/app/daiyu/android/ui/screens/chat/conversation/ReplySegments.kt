package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.MutableState
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFontFamilyResolver
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.lang.ref.WeakReference

// No layout nodes, reply objects, link callbacks or text layouts survive disposal. A block
// is reusable only while its original immutable projection still exists in the parser cache.
internal sealed interface ReplySegment {
    data class Tool(val title: String, val label: String, val terminal: Boolean) : ReplySegment
    data class WorkflowHeader(val title: String, val progress: String) : ReplySegment
    data class RestoredBody(val blocks: Prose) : ReplySegment
    data class Thought(val millis: Long?, val summary: Boolean) : ReplySegment
    // A horizontally scrolling table measures its rows with unbounded width. The outer
    // table width, not just the row constraints, determines the cell widths and wrapping.
    data class TableRow(val table: Prose, val index: Int, val outerWidth: Int) : ReplySegment
    // The prepared archive owns the immutable reply. Sizes never keep it alive.
    data class Section(val reply: Prose, val index: Int, val identity: Boolean, val actions: Boolean) : ReplySegment
    class Prose(block: Any) : ReplySegment {
        private val ref = WeakReference(block)
        private val hash = System.identityHashCode(block)
        override fun hashCode() = hash
        override fun equals(other: Any?): Boolean = this === other ||
            other is Prose && ref.get()?.let { it === other.ref.get() } == true
    }
}

internal class SegmentSizes(private val capacity: Int = 512) {
    private data class Key(val segment: ReplySegment, val constraints: Constraints)
    private val measured = LinkedHashMap<Key, IntSize>()
    fun lookup(segment: ReplySegment, constraints: Constraints) = measured[Key(segment, constraints)]
    // Once per table mount, not per row. A hit only enables the normal exact lookup;
    // even a partial eviction must never let one row borrow another row's size.
    fun hasTableRows(table: ReplySegment.Prose, outerWidth: Int): Boolean = measured.keys.any {
        val row = it.segment
        row is ReplySegment.TableRow && row.outerWidth == outerWidth && row.table == table
    }
    fun record(segment: ReplySegment, constraints: Constraints, size: IntSize) {
        if (size.width <= 0 || size.height <= 0 || capacity <= 0) return
        val key = Key(segment, constraints)
        if (measured[key] == size) return
        measured[key] = size
        if (measured.size > capacity) measured.remove(measured.keys.first())
    }
}

internal class ReplySegments(val viewport: () -> LayoutCoordinates?) {
    val sizes = SegmentSizes()
}
internal val LocalReplySegments = staticCompositionLocalOf<ReplySegments?> { null }
// Zero for live, reconnect, unprepared or accessibility rows. Only bundled archives
// or replies with multiple workflow sections benefit from an extra boundary.
internal val LocalArchiveTurnCount = staticCompositionLocalOf { 0 }
// Unlike indexed history, an earlier row still owes projection, admission and
// read receipts. Defer only the visual leaves below their respective owners.
internal val LocalEarlierHistory = staticCompositionLocalOf { false }
internal val LocalSectionInteraction = staticCompositionLocalOf<MutableState<Boolean>?> { null }
internal val LocalSegmentedTimeline = staticCompositionLocalOf { false }

@Composable
internal fun rememberReplySegments(owner: Any, exposeSemantics: Boolean, viewport: () -> LayoutCoordinates?): ReplySegments? {
    // A screen reader needs the entire subtree, including items outside the clip.
    if (exposeSemantics) return null
    val styles = MiuixTheme.textStyles
    return remember(owner, LocalConfiguration.current, LocalDensity.current, LocalLayoutDirection.current,
        LocalFontFamilyResolver.current, styles.body1, styles.body2, styles.footnote1) { ReplySegments(viewport) }
}

internal fun segmentNearViewport(top: Float, height: Int, viewport: Int, margin: Int): Boolean =
    !top.isFinite() || viewport <= 0 || height <= 0 ||
        (top < viewport.toFloat() + margin && top + height > -margin.toFloat())

private class SegmentMount {
    var built = false
    var resized by mutableStateOf(false)
}

/**
 * Use actual placement, not the previous frame's lazy index/offset: the latter is stale on
 * a reversal or a large jump. Reading coordinates during placement follows ancestor movement
 * even on a placement-only scroll. Build in that same placement pass, not in an effect.
 * Once built, leave the slot alone until the parent is disposed (selection, disclosure, focus).
 */
@Composable
internal fun ReplySegmentSlot(segment: ReplySegment?, force: Boolean = false, content: @Composable () -> Unit) {
    val session = LocalReplySegments.current
    // Never change the slot boundary when a header is expanded or a live step completes.
    val eligible = remember(session) { segment != null }
    if (session == null || !eligible) {
        content()
        return
    }
    val mount = remember(session) { SegmentMount() }
    SubcomposeLayout(Modifier) { constraints ->
        fun build() = subcompose(Unit, content).single().measure(constraints).also { child ->
            mount.built = true
            if (segment != null && !isLookingAhead && !(force && segment is ReplySegment.Section)) session.sizes.record(segment, constraints, IntSize(child.width, child.height))
        }
        val known = if (segment == null || force || mount.resized || mount.built || isLookingAhead) null
            else session.sizes.lookup(segment, constraints)
        if (known == null) {
            val child = build()
            layout(child.width, child.height) { child.placeRelative(0, 0) }
        } else {
            val margin = 96.dp.roundToPx()
            layout(known.width, known.height) {
                val here = coordinates
                val list = session.viewport()
                if (mount.built || here == null || !here.isAttached || list == null || !list.isAttached ||
                    segmentNearViewport(list.localPositionOf(here, Offset.Zero).y, known.height, list.size.height, margin)) {
                    val child = build()
                    if (child.width != known.width || child.height != known.height) mount.resized = true
                    child.placeRelative(0, 0)
                }
            }
        }
    }
}

// A long press may lead to Select All. Mount the remaining selectable text before that
// gesture, without consuming events or doing the work for ordinary drags and flings.
internal fun Modifier.prepareSegmentSelection(all: MutableState<Boolean>?): Modifier =
    if (all == null || all.value) this else pointerInput(all) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            if (down.type != PointerType.Touch) {
                all.value = true
                return@awaitEachGesture
            }
            val slop = viewConfiguration.touchSlop
            val ended = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis * 2 / 3) {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val finger = event.changes.singleOrNull() ?: break
                    if (finger.id != down.id || !finger.pressed || (finger.position - down.position).getDistance() > slop) break
                }
                true
            }
            if (ended == null) all.value = true
        }
    }

// Keep the saveable guard outside the deferred subtree. A manually opened section
// must recover its own height, never publish the expanded size as a collapsed one.
@Composable
internal fun ArchiveSectionSlot(segment: ReplySegment.Section?, force: Boolean, content: @Composable (Modifier) -> Unit) {
    if (segment == null) {
        content(Modifier)
        return
    }
    val touched = rememberSaveable { mutableStateOf(false) }
    ReplySegmentSlot(segment, force = force || touched.value) {
        CompositionLocalProvider(LocalSectionInteraction provides touched) {
            content(Modifier.keepSectionAfterInteraction(touched))
        }
    }
}

// Observe without consuming. A vertical drag must not progressively disable
// segmentation on every section the user happens to start a fling on.
private fun Modifier.keepSectionAfterInteraction(touched: MutableState<Boolean>): Modifier =
    pointerInput(touched) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            if (touched.value) return@awaitEachGesture
            val slop = viewConfiguration.touchSlop
            val drag = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                var moved = false
                while (true) {
                    val finger = awaitPointerEvent(PointerEventPass.Initial).changes.singleOrNull() ?: break
                    val distance = finger.position - down.position
                    if (distance.getDistance() > slop) {
                        moved = kotlin.math.abs(distance.y) > kotlin.math.abs(distance.x)
                        break
                    }
                    if (!finger.pressed) break
                }
                moved
            }
            if (drag != true) touched.value = true
        }
    }
