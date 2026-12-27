package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.MutableState
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.areAnyPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.findRootCoordinates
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
    // Only a negative hint for the first mount. Multiple widths or identity-hash
    // collisions share a count; a positive hint still requires the exact key below.
    private val proseCounts = HashMap<Int, Int>()
    fun coldProse(segment: ReplySegment?) = segment is ReplySegment.Prose && segment.hashCode() !in proseCounts
    // A body or archive section with no measured width must compose anyway. Do not
    // create a subcomposition just to discover that fact. Keep this index separate
    // from paragraphs; it holds no blocks and never supplies geometry.
    private val groupCounts = HashMap<Int, Int>()
    fun coldGroup(segment: ReplySegment?) = (segment is ReplySegment.RestoredBody || segment is ReplySegment.Section) &&
        segment.hashCode() !in groupCounts
    // Settled, folded leaves and rows of a partially evicted table have the same
    // cold path. Hash collisions can only cost an extra exact lookup, never a skip.
    private val leafCounts = HashMap<Int, Int>()
    fun coldLeaf(segment: ReplySegment?) = segment != null && counts(segment) === leafCounts &&
        segment.hashCode() !in leafCounts
    private fun counts(segment: ReplySegment) = when (segment) {
        is ReplySegment.Prose -> proseCounts
        is ReplySegment.RestoredBody, is ReplySegment.Section -> groupCounts
        else -> leafCounts
    }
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
        val previous = measured[key]
        if (previous == size) return
        measured[key] = size
        if (previous == null) counts(segment).let { index ->
            val hash = segment.hashCode()
            index[hash] = (index[hash] ?: 0) + 1
        }
        if (measured.size > capacity) {
            val oldest = measured.keys.first()
            measured.remove(oldest)
            counts(oldest.segment).let { index ->
                val hash = oldest.segment.hashCode()
                val count = index.getValue(hash)
                if (count == 1) index.remove(hash) else index[hash] = count - 1
            }
        }
    }
}

internal class ReplySegments(
    // The unfiltered control is used only by the synthetic cold-mount comparison.
    val deferFirstArchivePlacement: Boolean = true,
    // Reuse the exact title + progress + constraints in dense static archives only.
    // Keep the existing per-visit SegmentSizes budget; tests can opt into the eager control.
    val shareFoldedHeaders: Boolean = true,
    // Tests can select the original eager sealed path with the same data and size budget.
    val reuseSealedSections: Boolean = true,
    val viewport: () -> LayoutCoordinates?,
) {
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
        LocalFontFamilyResolver.current, styles.body1, styles.body2, styles.footnote1) { ReplySegments(viewport = viewport) }
}

internal fun segmentNearViewport(top: Float, height: Int, viewport: Int, margin: Int): Boolean =
    !top.isFinite() || viewport <= 0 || height <= 0 ||
        (top < viewport.toFloat() + margin && top + height > -margin.toFloat())

private fun inPlacementRange(session: ReplySegments, here: LayoutCoordinates?, height: Int, margin: Int): Boolean {
    val list = session.viewport()
    // A dialog can inherit the cache while both windows are attached. Unknown
    // geometry or different roots always require the real child immediately.
    return here == null || !here.isAttached || list == null || !list.isAttached ||
        list.findRootCoordinates() !== here.findRootCoordinates() ||
        segmentNearViewport(list.localPositionOf(here, Offset.Zero).y, height, list.size.height, margin)
}

// A placement decision only, never a composition, layout size or draw receipt.
private class FirstSectionPlacement { var placed = false }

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
internal fun ReplySegmentSlot(segment: ReplySegment?, force: Boolean = false,
    sectionDirect: Boolean? = null, content: @Composable () -> Unit) {
    val session = LocalReplySegments.current
    // Never change the slot boundary when a header is expanded or a live step completes.
    val eligible = remember(session) { segment != null }
    if (session == null || !eligible) {
        content()
        return
    }
    // A cold static subtree needs a complete measurement anyway. Keep this
    // choice for the whole mount: selection, disclosure and resize cannot move
    // an active child between a parent composition and a deferred slot.
    val direct = remember(session) {
        sectionDirect ?: (session.sizes.coldProse(segment) || session.sizes.coldGroup(segment) ||
            session.sizes.coldLeaf(segment))
    }
    // On the cold path the row needs every real measurement, but not every
    // descendant's placement, position callbacks and display list. Limit this to
    // the same static archive sections already eligible for deferred remounts.
    // Read coordinates in placement itself so a placement-only jump wakes the
    // child in that pass. Never unplace it again (focus/selection/disclosure).
    val first = if (direct && segment is ReplySegment.Section && session.deferFirstArchivePlacement)
        remember(session) { FirstSectionPlacement() } else null
    if (direct) {
        Layout(content = content) { children, constraints ->
            val child = children.single().measure(constraints)
            if (segment != null && !isLookingAhead && !(force && segment is ReplySegment.Section)) {
                session.sizes.record(segment, constraints, IntSize(child.width, child.height))
            }
            val ahead = isLookingAhead
            val margin = if (first != null) 96.dp.roundToPx() else 0
            layout(child.width, child.height) {
                if (first == null || first.placed || force || ahead ||
                    inPlacementRange(session, coordinates, child.height, margin)) {
                    if (first != null && !ahead) first.placed = true
                    child.placeRelative(0, 0)
                }
            }
        }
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
                if (mount.built || inPlacementRange(session, coordinates, known.height, margin)) {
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
    // Removing an ancestor pointer node mid-press cancels the hit path down to BasicText.
    // Keep it attached after mounting the rest, and skip the timer on subsequent presses.
    if (all == null) this else pointerInput(all) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            if (all.value) return@awaitEachGesture
            // A buttonless contact may arrive without a tool type. It can be an
            // ordinary fling: use the same hold/slop detection as for a finger.
            // Preserve immediate range selection for pens, mice and button drags.
            val holdForSelection = down.type == PointerType.Touch ||
                (down.type == PointerType.Unknown && !currentEvent.buttons.areAnyPressed)
            if (!holdForSelection) {
                app.daiyu.android.diagnostics.ScrollTextTiming.replay?.tableDecision(
                    if (down.type == PointerType.Unknown) 0 else 1)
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
            if (ended == null) {
                app.daiyu.android.diagnostics.ScrollTextTiming.replay?.tableDecision(2)
                all.value = true
            }
        }
    }

// A saved disclosure lives *inside* the section. When interaction occurred,
// restore the same composition boundary as well as bypassing deferred placement;
// otherwise a cold -> warm remount changes the descendant saveable keys. An
// untouched row carries no such constraint and can use the now-warm size.
private class SectionVisit(val direct: Boolean, interacted: Boolean = false) {
    val touched = mutableStateOf(interacted)
    companion object {
        val saver = Saver<SectionVisit, Any>(
            save = { if (!it.touched.value) null else if (it.direct) 1 else 2 },
            restore = { when (it) {
                1 -> SectionVisit(true, true)
                2, true -> SectionVisit(false, true) // old boolean guards used a subcomposition
                else -> null
            } },
        )
    }
}

// Keep the saveable guard outside the deferred subtree. A manually opened section
// must recover its own height, never publish the expanded size as a collapsed one.
@Composable
internal fun ArchiveSectionSlot(segment: ReplySegment.Section?, force: Boolean, content: @Composable (Modifier) -> Unit) {
    val probe = LocalScrollTextOrigin.current?.indexed?.takeIf { it.lookupNs != null }
    if (segment == null) {
        if (probe != null) androidx.compose.runtime.DisposableEffect(probe) {
            probe.bypassed++
            onDispose { }
        }
        content(Modifier)
        return
    }
    val session = LocalReplySegments.current
    val visit = rememberSaveable(saver = SectionVisit.saver) {
        SectionVisit(session?.sizes?.coldGroup(segment) != false)
    }
    val touched = visit.touched
    if (probe != null) androidx.compose.runtime.DisposableEffect(probe) {
        if (visit.direct) probe.direct++ else probe.slotted++
        if (force || touched.value) probe.forced++
        onDispose { }
    }
    ReplySegmentSlot(segment, force = force || touched.value, sectionDirect = visit.direct) {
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
