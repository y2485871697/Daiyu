package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.diagnostics.NavigationWork
import app.daiyu.android.diagnostics.navigationDetail
import app.daiyu.android.diagnostics.NavigationWork.Stage as NavigationStage
import app.daiyu.android.diagnostics.ChatGeometryTrace
import app.daiyu.android.diagnostics.ChatScrollFrameContext
import app.daiyu.android.diagnostics.chatScrollTrace
import app.daiyu.android.diagnostics.ReplayFrameProbe
import app.daiyu.android.diagnostics.ChatPresentationPhase
import app.daiyu.android.diagnostics.ChatPresentationSnapshot
import app.daiyu.android.diagnostics.ChatPresentationTrace
import app.daiyu.android.diagnostics.HapticTrace
import app.daiyu.android.diagnostics.RuntimeDiagnostics
import app.daiyu.android.diagnostics.ScrollTextTiming
import app.daiyu.android.diagnostics.SidebarLandingWork
import app.daiyu.android.diagnostics.SidebarLandingWork.Position as LandingPosition
import app.daiyu.android.diagnostics.ScrollDrawTiming
import app.daiyu.android.diagnostics.RuntimeDiagnostics.Code as HC


import app.daiyu.android.diagnostics.synchronousTrace
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.ScrollableState
import androidx.compose.foundation.gestures.rememberScrollableState
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.foundation.gestures.stopScroll
import androidx.compose.foundation.MutatePriority
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.TransformOrigin
import kotlin.math.abs
import androidx.compose.ui.semantics.ScrollAxisRange
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.semantics.verticalScrollAxisRange
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Velocity
import kotlin.math.roundToInt
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListItemInfo
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.State
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.neverEqualPolicy
import androidx.compose.runtime.produceState
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import app.daiyu.android.ui.components.AssistantAvatar
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Remeasurement
import androidx.compose.ui.layout.RemeasurementModifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.daiyu.android.data.model.AppearanceMessageNavigationSide
import app.daiyu.android.ui.app.LocalAppearanceSettings
import app.daiyu.android.domain.RunStatus
import app.daiyu.android.timeline.ChatTimelineEntry
import app.daiyu.android.domain.BottomFollowMotion
import app.daiyu.android.domain.BottomFollowViewport
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical

// Both limits start on the same visit. A slow Markdown projection must not consume
// the allowance for filling a measured hole above the bottom-aligned recent rows.
private const val SidebarProjectionBudgetMs = 420L
private const val SidebarHistoryGapBudgetMs = 900L

private val DefaultChatBottomFollowIntent: State<Boolean> = mutableStateOf(true)
// Scroll changes the value, not the provider identity of the whole assistant row.
internal val LocalChatBottomFollowIntent = compositionLocalOf { DefaultChatBottomFollowIntent }

internal val ChatTailClearance = 8.dp
internal val ChatTurnSpacing = 26.dp
internal val ArchiveTurnSpacing = 10.dp

// A LazyColumn has only one spacing value. Inside a split owner use the
// original 10dp. At every other boundary supply exactly the missing pixels,
// including at fractional density. Never trim an interactive child's bounds.
internal fun androidx.compose.ui.unit.Density.archiveExtraPx() =
    ChatTurnSpacing.roundToPx() - ArchiveTurnSpacing.roundToPx()

@Composable
internal fun ArchiveBoundaryGap() {
    val extra = with(androidx.compose.ui.platform.LocalDensity.current) {
        archiveExtraPx().toDp()
    }
    androidx.compose.foundation.layout.Spacer(Modifier.height(extra))
}

// A cold historical row may grow a second time without any change to the item count.
// Keep only the measured leading row's geometry, never the list or its message content.
private class SidebarHistoryAnchor {
    private var key: Any? = null
    private var index = -1
    private var height = 0
    private var bottom = 0
    private var viewportBottom = 0

    fun clear() { key = null }

    // A new list can be measured during Compose draw, after Android pre-draw.
    // Seed the new index from that actual aligned frame, not the previous prefix.
    fun recordAligned(state: androidx.compose.foundation.lazy.LazyListState, tailIndex: Int, tailKey: String) {
        val layout = state.layoutInfo
        val last = layout.visibleItemsInfo.lastOrNull() ?: return
        val end = layout.viewportEndOffset - layout.afterContentPadding
        if (layout.totalItemsCount != tailIndex + 1 || last.index != tailIndex || last.key != tailKey ||
            last.offset + last.size != end) return
        val first = layout.visibleItemsInfo.firstOrNull { it.index == state.firstVisibleItemIndex } ?: return
        if (first.index >= tailIndex) return clear()
        key = first.key
        index = first.index
        height = first.size
        bottom = first.offset + first.size
        viewportBottom = end
    }

    fun correctBeforeDraw(state: androidx.compose.foundation.lazy.LazyListState, tailIndex: Int, tailKey: String,
        measure: Remeasurement?) {
        val layout = state.layoutInfo
        val first = layout.visibleItemsInfo.firstOrNull { it.index == state.firstVisibleItemIndex }
        if (first == null || first.index >= tailIndex || layout.totalItemsCount != tailIndex + 1) {
            clear()
            return
        }
        val end = layout.viewportEndOffset - layout.afterContentPadding
        val last = layout.visibleItemsInfo.lastOrNull()
        val aligned = last != null && last.index == tailIndex && last.key == tailKey && last.offset + last.size == end
        if (aligned) {
            recordAligned(state, tailIndex, tailKey)
            return
        }
        // The old anchor can now fill the entire viewport. Compensate only its remaining
        // growth, even if the tail is no longer measurable. Never fast-forward live text.
        val sameRow = key == first.key && index == first.index && viewportBottom == end
        clear()
        if (!sameRow || first.size <= height || !state.canScrollForward) return
        val drift = minOf(first.size - height, first.offset + first.size - bottom)
        if (drift > 0) {
            // The raw scroll can update list offsets without placing children yet.
            if (state.dispatchRawDelta(drift.toFloat()) > 0f) measure?.forceRemeasure()
            // A second section may finish in the very next frame. Re-arm only on a
            // confirmed alignment; never reuse the pre-scroll offset or retry a delta.
            val corrected = state.layoutInfo
            val tail = corrected.visibleItemsInfo.lastOrNull()
            if (tail != null && tail.index == tailIndex && tail.key == tailKey && tail.offset + tail.size == end) {
                val row = corrected.visibleItemsInfo.firstOrNull { it.index == index && it.key == first.key } ?: return
                key = row.key
                height = row.size
                bottom = row.offset + row.size
            }
        }
    }
}

// On a cold mount, LazyColumn holds the leading item's TOP while its prose
// arrives. The reader is crossing its bottom edge. Pay just the measured growth,
// never the drag/fling displacement, and never seek or cancel the ongoing scroll.
private class SealedReadingEdge {
    private var key: Any? = null
    private var index = -1
    private var height = 0
    private var gesture = -1L
    private var size = androidx.compose.ui.unit.IntSize.Zero
    private var count = -1

    fun clear() { key = null }

    fun beforeDraw(state: androidx.compose.foundation.lazy.LazyListState, epoch: Long,
        measure: Remeasurement, candidates: Map<String, ChatTurnUi.Assistant>,
        ready: (ChatTurnUi.Assistant) -> Boolean) {
        val layout = state.layoutInfo
        val row = layout.visibleItemsInfo.firstOrNull { it.index == state.firstVisibleItemIndex } ?: return clear()
        if (row.offset >= 0 || row.index + 1 >= layout.totalItemsCount) return clear()
        val turn = candidates[row.key as? String ?: return clear()] ?: return clear()
        if (!turn.workflowPrefixSealed || turn.isStreaming || turn.stopRequested) return clear()
        val same = key == row.key && row.index == index && epoch == gesture &&
            size == layout.viewportSize && count == layout.totalItemsCount
        clear()
        val complete = ready(turn)
        if (same && complete) measure.forceRemeasure()
        val current = state.layoutInfo.visibleItemsInfo.firstOrNull { it.index == row.index && it.key == row.key } ?: return
        val growth = current.size - height
        if (same && growth > 0 && state.canScrollForward) {
            val consumed = state.dispatchRawDelta(growth.toFloat())
            if (consumed > 0f) measure.forceRemeasure()
            if (ChatGeometryTrace.active) ChatGeometryTrace.sample("sealed_edge_growth",
                "gesture" to epoch, "growth_px" to growth, "consumed_px" to consumed)
        }
        if (complete || current.offset + current.size >= layout.viewportEndOffset) return
        key = current.key
        index = current.index
        height = current.size
        gesture = epoch
        size = layout.viewportSize
        count = layout.totalItemsCount
    }
}

// A standalone notice has a regular LazyColumn gap before it. Use only that guaranteed
// blank space; report the shorter height so the bottom edge and normal rows stay aligned.
private fun Modifier.reclaimCompressionLeadGap(remainingGap: Dp): Modifier = layout { measurable, constraints ->
    val placeable = measurable.measure(constraints)
    val reclaimed = (ChatTurnSpacing.roundToPx() - remainingGap.roundToPx())
        .coerceIn(0, placeable.height - constraints.minHeight)
    layout(placeable.width, placeable.height - reclaimed) { placeable.placeRelative(0, -reclaimed) }
}
private data class ReplyAdmissionFrame(val revision: Long, val turns: List<ChatTurnUi.Assistant>, val hidden: Boolean)


// A prepared archive slot and a live row can occupy the same numeric position.
// Use only scalar destination identity across suspensions, never a row or its list.
private data class ScrollSlot(val index: Int, val key: String, val owner: String, val live: Boolean,
    val assistant: Boolean, val offset: Int)

private fun scrollSlot(index: Int, history: IndexedChatHistory?, prefix: Int, turns: List<ChatTurnUi>,
    offset: Int = 0): ScrollSlot? {
    if (index < 0) return null
    if (index < prefix) return history?.slotKey(index)?.let {
        ScrollSlot(index, it, history.slotOwner(index) ?: return null, live = false, assistant = false, offset = offset)
    }
    return turns.getOrNull(index - prefix)?.let {
        ScrollSlot(index, it.listKey, it.ownerMessageId, live = true, assistant = it is ChatTurnUi.Assistant, offset = offset)
    }
}

// Kept by the visit, never by a lazy item. Only the applied structure may lend
// viewports and scopes to a later publication. Nothing here keeps the turns list.
private class AppliedChatRows {
    var basis: ChatWindowRows.Basis? = null
        private set
    var admissions: WorkflowVisualAdmissions? = null
        private set
    private var viewports: Map<String, StreamingTailViewport> = emptyMap()

    fun prepareViewports(rows: ChatWindowRows, create: (ChatTurnUi.Assistant) -> StreamingTailViewport) =
        buildMap<String, StreamingTailViewport>(rows.structure.positions.size) {
            rows.forEachAssistant { turn ->
                put(turn.listKey, viewports[turn.listKey] ?: create(turn))
            }
        }

    fun commit(order: ChatWindowRows.Basis, members: Map<String, StreamingTailViewport>,
        scopes: WorkflowVisualAdmissions) {
        basis = order
        viewports = members
        admissions = scopes
    }
}

// Plain, list-local state. A short trace survives the preview -> saved row handoff.
// Read only from existing callbacks; no new draw subscriptions, timers or scroll jobs.
private class SendScrollTrace {
    private var entrance = -1L
    private var started = 0L
    private var lastDraw = -1
    private var remaining = 0

    fun begin(request: UserMessageEntrance?) {
        if (request == null || request.editReplacement || !ChatGeometryTrace.active ||
            request.diagnosticId == entrance) return
        entrance = request.diagnosticId
        started = android.os.SystemClock.uptimeMillis()
        lastDraw = -1
        remaining = 96
    }

    fun active() = remaining > 0 && ChatGeometryTrace.active &&
        android.os.SystemClock.uptimeMillis() - started < 10_000L

    fun changedDraw(follow: Boolean, forward: Boolean, measured: Boolean, innerAway: Boolean,
        pending: Boolean, scrolling: Boolean): Boolean {
        val flags = (if (follow) 1 else 0) or (if (forward) 2 else 0) or
            (if (measured) 4 else 0) or (if (innerAway) 8 else 0) or
            (if (pending) 16 else 0) or (if (scrolling) 32 else 0)
        if (lastDraw == flags) return false
        lastDraw = flags
        return true
    }

    fun emit(phase: String, vararg fields: Pair<String, Any?>) {
        remaining--
        ChatGeometryTrace.sample("chat_send_scroll", "entrance" to entrance,
            "elapsed_ms" to (android.os.SystemClock.uptimeMillis() - started), "phase" to phase, *fields)
    }
}

private class RegenerationPositionTrace {
    val id = app.daiyu.android.diagnostics.ChatGeometryTrace.newId()
    var drawState: List<Any?>? = null
}

// Main-thread only. A first mount is not a return; a pause while covered is not a second exit.
private class FollowResumeGate {
    private var suspended = false
    fun open(ready: Boolean): Boolean {
        val returned = suspended && ready
        suspended = !ready
        return returned
    }
}

// PageRetainedContent can resume the child at commit, after composition selected
// the old visit. Bind only the layout to the epoch at commit. Never move a
// motion, gesture, row or text snapshot into the next collector.
private class FollowHandoff {
    private var epoch = -1L
    private var layout: WorkflowVisualScope.ReopenedLayout? = null
    fun install(committedEpoch: Long, received: WorkflowVisualScope.ReopenedLayout?) {
        epoch = committedEpoch
        layout = received
    }
    fun receivedFor(visit: Long) = if (visit == epoch) layout else null
    fun finish(visit: Long) { if (visit == epoch) layout = null }
}

private class FollowVisit(val epoch: Long, val gesture: Long, private val handoff: FollowHandoff) {
    val receivedLayout get() = handoff.receivedFor(epoch)
    fun finish() = handoff.finish(epoch)
}

private class FollowClearanceLayout : RemeasurementModifier {
    var remeasurement: Remeasurement? = null
    var correcting = false
    var correctionPosted = false
    // Plain counters: sampling them must never invalidate composition, measure or draw.
    var tracedRestorePx = 0f
    var tracedFollowPx = 0f
    var active = false
    var coordinates: LayoutCoordinates? = null
    var followViewport: Triple<androidx.compose.ui.unit.IntSize, Int, Int>? = null
    var viewportVisit: FollowVisit? = null
    val viewportLoss = BottomFollowViewport()

    override fun onRemeasurementAvailable(remeasurement: Remeasurement) {
        this.remeasurement = remeasurement
    }
}

// The lazy item keeps the full content extent H. Only its interactive viewport is
// bounded (V), and placed at q inside that extent. Content has an ordinary scroll
// offset a, so its *unclipped* origin is itemOrigin + q - a, not itemOrigin.
// Leaving and resuming the page changes initialContent, not every row in the tail.
internal val LocalQuestionCardArrival = compositionLocalOf<(String) -> Unit> { {} }

internal val LocalStreamingTextClearance = compositionLocalOf<StreamingTextClearance?> { null }

internal class StreamingTextClearance {
    private data class Geometry(val list: LayoutCoordinates?, val viewport: LayoutCoordinates?, val offset: Int,
        val clearance: Int, val height: Int, val clampToViewport: Boolean,
        val listHeight: Int, val viewportTop: Float, val viewportHeight: Int)
    private var geometry by ReplayFrameProbe.tag(ReplayFrameProbe.Source.VIEWPORT, mutableStateOf<Geometry?>(null))
    private var viewportGeometry by ReplayFrameProbe.tag(ReplayFrameProbe.Source.VIEWPORT, mutableStateOf<Geometry?>(null))
    private var positioned by ReplayFrameProbe.tag(ReplayFrameProbe.Source.VIEWPORT, mutableStateOf(false))
    private data class ViewportMembership(val list: LayoutCoordinates, val viewport: LayoutCoordinates, val listHeight: Int)
    // A table projects its own origin during placement. Tail scroll, content
    // height and the editor inset are not evidence that its host has changed.
    // A pixel of scroll changes the projection but not the identity of the clip.
    // Publish membership separately at the sole geometry writer. Read it directly
    // during placement, without revalidating a derived dependency for each table.
    private var membership by ReplayFrameProbe.tag(ReplayFrameProbe.Source.VIEWPORT,
        mutableStateOf<ViewportMembership?>(null))
    private var hasFence by ReplayFrameProbe.tag(ReplayFrameProbe.Source.VIEWPORT, mutableStateOf(false))
    // A single synchronous descent of this body has one list clip. Don't carry the
    // clip through another placement, a draw, a global callback or an anchor repair.
    private var projecting: LayoutCoordinates? = null
    private var projectedClip = Float.NaN
    private var projectedRoot: LayoutCoordinates? = null

    // Only the host side is common. Each table still verifies its own root and
    // projects its actual current position, including placement-only scrolling.
    fun tableRoot(host: LayoutCoordinates): LayoutCoordinates {
        if (host !== projecting) return host.findRootCoordinates()
        return projectedRoot ?: host.findRootCoordinates().also { projectedRoot = it }
    }
    fun placeBody(host: LayoutCoordinates?, block: () -> Unit) {
        val previous = projecting
        val previousClip = projectedClip
        val previousRoot = projectedRoot
        projectedRoot = null
        projecting = host
        projectedClip = Float.NaN
        try { block() } finally {
            projecting = previous
            projectedClip = previousClip
            projectedRoot = previousRoot
        }
    }
    private fun listClip(list: LayoutCoordinates): Float {
        if (projecting === list && projectedClip.isFinite()) return projectedClip
        val top = list.boundsInWindow().top - list.positionInWindow().y
        if (projecting === list) projectedClip = top
        return top
    }
    private val typingOwners = mutableStateMapOf<Any, Unit>()
    private val lineSpace = mutableStateMapOf<Any, Int>()

    // Completed leaves have never offered future line space. Their measure,
    // placement and draw can skip the shared snapshot map entirely.
    class LineReservation(private val clearance: StreamingTextClearance) {
        private var offered = false

        fun update(extraHeight: Int) {
            // This is only a monotonic hint. The map, not this hint, determines
            // the current reservation (including after an abandoned snapshot).
            if (extraHeight > 0) offered = true
            if (offered) clearance.prepareLine(this, extraHeight)
        }
    }

    fun prepareLine(owner: Any, extraHeight: Int) {
        Snapshot.withoutReadObservation {
            val next = extraHeight.takeIf { it > 0 }
            if (lineSpace[owner] == next) return@withoutReadObservation
            if (next != null) lineSpace[owner] = next else lineSpace.remove(owner)
        }
    }

    fun reservedHeight(contentHeight: Int, viewportHeight: Int, following: Boolean): Int {
        if (!following) return 0
        val extra = lineSpace.values.maxOrNull() ?: return 0
        return extra.takeIf { contentHeight <= viewportHeight - it } ?: 0
    }
    val typingPending: Boolean get() = typingOwners.isNotEmpty()
    var pacedFollowing by ReplayFrameProbe.tag(ReplayFrameProbe.Source.VIEWPORT, mutableStateOf(false))
        private set

    fun setTypingPending(owner: Any, pending: Boolean) {
        if (pending) {
            typingOwners[owner] = Unit
            pacedFollowing = true
        } else typingOwners.remove(owner)
    }
    fun finishPacedFollow() {
        if (!typingPending) pacedFollowing = false
    }
    val held: Boolean get() = !positioned || geometry?.let {
        it.height > availableHeight(it.viewport) + it.offset + .01f
    } == true

    fun update(list: LayoutCoordinates?, viewport: LayoutCoordinates?, offset: Int, clearance: Int,
        height: Int, protect: Boolean, clampToViewport: Boolean) {
        val attached = list?.isAttached == true && viewport?.isAttached == true
        val placed = Geometry(list, viewport, offset, clearance, height, clampToViewport,
            if (attached) list!!.size.height else 0,
            if (attached) list!!.localPositionOf(viewport!!, Offset.Zero).y else 0f,
            if (attached) viewport!!.size.height else 0)
        viewportGeometry = placed.takeIf { attached }
        Snapshot.withoutReadObservation {
            val old = membership
            if (!attached) membership = null
            else if (old == null || old.list !== list || old.viewport !== viewport || old.listHeight != placed.listHeight)
                membership = ViewportMembership(checkNotNull(list), checkNotNull(viewport), placed.listHeight)
            hasFence = protect
        }
        geometry = if (protect) placed else null
        positioned = true
    }

    fun availableHeight(coordinates: LayoutCoordinates?): Float = availableHeight(coordinates, Float.NaN)

    private fun availableHeight(coordinates: LayoutCoordinates?, projectedTop: Float): Float {
        if (!positioned) return 0f
        val current = geometry ?: return Float.POSITIVE_INFINITY
        val list = current.list?.takeIf { it.isAttached } ?: return 0f
        val viewport = current.viewport?.takeIf { it.isAttached } ?: return 0f
        val leaf = coordinates?.takeIf { it.isAttached } ?: return 0f
        val safeBottom = list.size.height - current.clearance.toFloat()
        val bottom = if (current.clampToViewport)
            minOf(safeBottom, list.localPositionOf(viewport, Offset.Zero).y + viewport.size.height) else safeBottom
        // Only protectsBelow can lend a top, from the same live list and table.
        if (projectedTop.isFinite()) return (bottom - projectedTop).coerceAtLeast(0f)
        return (bottom - list.localPositionOf(leaf, Offset.Zero).y).coerceAtLeast(0f)
    }

    fun bodyEndInLeaf(coordinates: LayoutCoordinates?): Float? {
        val current = viewportGeometry ?: return null
        val list = current.list?.takeIf { it.isAttached } ?: return null
        val viewport = current.viewport?.takeIf { it.isAttached } ?: return null
        val leaf = coordinates?.takeIf { it.isAttached } ?: return null
        return list.localPositionOf(viewport, Offset.Zero).y - current.offset + current.height -
            list.localPositionOf(leaf, Offset.Zero).y
    }

    // The editor can be translucent. Use the physical list edge and keep a return buffer.
    fun bodyBelowViewport(body: LayoutCoordinates): Boolean {
        val current = viewportGeometry ?: return false
        val list = current.list?.takeIf { it.isAttached } ?: return false
        if (geometry != null || !body.isAttached || current.viewport?.isAttached != true || body.size.height <= 0) return false
        val bottom = list.localPositionOf(body, Offset.Zero).y + body.size.height
        return list.size.height > 0 && bottom > list.size.height * 1.25f
    }

    // A deferred native row must have zero available height. Never infer
    // protection from the mere presence of the clearance object: it also
    // survives a detached scroll, when there is no lower admission fence.
    fun protectsBelow(list: LayoutCoordinates, table: LayoutCoordinates, rowTop: Int,
        projectedTop: Float = Float.NaN,
    ): Boolean {
        val current = geometry ?: return false
        if (!positioned || current.list !== list || !list.isAttached || !table.isAttached ||
            current.viewport?.isAttached != true || list.size.height <= 0) return false
        return availableHeight(table, projectedTop) <= rowTop.toFloat()
    }

    // Detachment removes the editor fence, not the physical list clip. This
    // is NOT an admission test. Only a fully spent, detached prefix can use
    // this extent, and it must still hold its publication until remounted.
    fun detachedList(list: LayoutCoordinates): Boolean {
        val placed = membership ?: return false
        return positioned && !hasFence && placed.list === list && list.isAttached &&
            placed.viewport.isAttached && list.size.height > 0 && placed.listHeight == list.size.height
    }

    // The table has just projected its own origin into host, in this same
    // placement pass. Do not retain it or reuse it for a different list.
    fun whollyAboveViewport(coordinates: LayoutCoordinates?, height: Int,
        host: LayoutCoordinates? = null, projectedTop: Float = Float.NaN,
    ): Boolean {
        if (!positioned || height <= 0) return false
        val leaf = coordinates?.takeIf { it.isAttached } ?: return false
        // Only tables pass the live host and a same-pass projection. Other observers
        // must independently read their full geometry dependencies, even in this pass.
        if (host != null && projectedTop.isFinite()) {
            val placed = membership ?: return false
            if (placed.list === host && host.isAttached && placed.viewport.isAttached) {
                return projectedTop + height <= listClip(host)
            }
        }
        val current = viewportGeometry ?: return false
        val list = current.list?.takeIf { it.isAttached } ?: return false
        if (current.viewport?.isAttached != true) return false
        val visibleTop = list.boundsInWindow().top - list.positionInWindow().y
        return list.localPositionOf(leaf, Offset.Zero).y + height <= visibleTop
    }

    fun fits(coordinates: LayoutCoordinates?, height: Int): Boolean =
        height <= availableHeight(coordinates) + .01f
}

internal class StreamingTailViewport(initiallyBounded: Boolean) : RemeasurementModifier {
    // A source tool can precede dispatch and the last prose draw. Keep the previous
    // bottom until measured growth has replaced the disappearing list padding.
    private var proseBottom = 0
    private var proseWidth = 0
    fun handoffReserve(phase: ProseHandoff, width: Int, height: Int, gap: Int): Int {
        if (phase == ProseHandoff.PROSE) {
            proseBottom = height + gap
            proseWidth = width
            return 0
        }
        if (phase == ProseHandoff.WORKFLOW && width == proseWidth && height + gap < proseBottom) {
            return proseBottom - height - gap
        }
        proseBottom = 0
        return 0
    }

    var remeasurement: Remeasurement? = null
        private set
    override fun onRemeasurementAvailable(remeasurement: Remeasurement) {
        this.remeasurement = remeasurement
    }
    val textClearance = StreamingTextClearance()
    val receipt = ReplyRowReceipt()
    var bounded by ReplayFrameProbe.tag(ReplayFrameProbe.Source.VIEWPORT, mutableStateOf(initiallyBounded))
    var relayToList by ReplayFrameProbe.tag(ReplayFrameProbe.Source.VIEWPORT, mutableStateOf(false))
    var migrating by mutableStateOf(false)
    var scrollOffset by ReplayFrameProbe.tag(ReplayFrameProbe.Source.TAIL_SCROLL, mutableStateOf(0f))
    var maxOffset by ReplayFrameProbe.tag(ReplayFrameProbe.Source.VIEWPORT, mutableStateOf(0))
    var contentHeight by ReplayFrameProbe.tag(ReplayFrameProbe.Source.VIEWPORT, androidx.compose.runtime.mutableIntStateOf(0))
    var paintHeight by ReplayFrameProbe.tag(ReplayFrameProbe.Source.VIEWPORT, mutableIntStateOf(0))
    var boundaryDelta by ReplayFrameProbe.tag(ReplayFrameProbe.Source.VIEWPORT, mutableStateOf(0f))
    var followCatchup by ReplayFrameProbe.tag(ReplayFrameProbe.Source.VIEWPORT, mutableStateOf(false))
    var viewportOffset by ReplayFrameProbe.tag(ReplayFrameProbe.Source.VIEWPORT, mutableIntStateOf(0))
    var itemOrigin by ReplayFrameProbe.tag(ReplayFrameProbe.Source.VIEWPORT, mutableStateOf<Float?>(null))
    val diagnosticOwner = app.daiyu.android.diagnostics.ChatGeometryTrace.newId()
    // Diagnostic only: compare actual draws with signed nested-scroll input after handoff.
    var edgeHandoffDrawUntilNs = 0L
    var edgeHandoffDrawCount = 0
    var edgeHandoffScrollSamples = 0
    var edgeHandoffConsumedY = 0f
    var edgeHandoffTouchEpoch = -1L
    var edgeHandoffPointerSequence = 0
    var edgeHandoffPointerTotalY = 0f
    var edgeHandoffExpectedOrigin: Int? = null
    // Coordinates are reused in place; publish only changes to the draw clip's geometry.
    var viewportCoordinates by ReplayFrameProbe.tag(ReplayFrameProbe.Source.VIEWPORT, mutableStateOf<LayoutCoordinates?>(null, neverEqualPolicy()))
    private data class Placement(val viewportSize: androidx.compose.ui.unit.IntSize,
        val listSize: androidx.compose.ui.unit.IntSize?, val top: Float?)
    private var placedCoordinates: LayoutCoordinates? = null
    private var placedList: LayoutCoordinates? = null
    private var viewportPlacement: Placement? = null

    fun placedViewport(coordinates: LayoutCoordinates, list: LayoutCoordinates?) {
        val attachedList = list?.takeIf { it.isAttached }
        val top = if (coordinates.isAttached && attachedList != null)
            attachedList.localPositionOf(coordinates, Offset.Zero).y else null
        val placement = Placement(coordinates.size, attachedList?.size, top)
        if (placedCoordinates !== coordinates || placedList !== attachedList || viewportPlacement != placement) {
            placedCoordinates = coordinates
            placedList = attachedList
            viewportPlacement = placement
            viewportCoordinates = coordinates
        }
    }
    var anchorCorrection = ""
    var followDiagnostic = ""
    var clearanceDiagnostic = ""
    var scroller by mutableStateOf<ScrollableState?>(null)
    private val presentedQuestions = mutableSetOf<String>()
    private var questionBaseline: java.lang.ref.WeakReference<ChatTurnUi.Assistant>? = null

    fun seedQuestions(turn: ChatTurnUi.Assistant, seed: () -> Unit) {
        if (questionBaseline?.get() === turn) return
        seed()
        questionBaseline = java.lang.ref.WeakReference(turn)
    }

    fun registerExistingQuestion(step: WorkStepUi) {
        if (step.toolName == "ask_user") step.dedicatedKey?.let { presentedQuestions.add(it) }
    }

    fun onQuestionPresented(key: String, baseline: Boolean) {
        if (presentedQuestions.add(key) && bounded && !baseline) followCatchup = true
    }
}

internal enum class ProseHandoff { NONE, PROSE, WORKFLOW }

@Composable
internal fun StreamingTailContainer(
    state: StreamingTailViewport,
    listCoordinates: () -> LayoutCoordinates?,
    itemKey: String,
    userScrollEnabled: Boolean,
    follows: () -> Boolean,
    clearance: () -> Int,
    viewportHeight: () -> Int,
    onViewportMeasure: (() -> Unit)? = null,
    protectClearance: () -> Boolean = follows,
    listViewportHeight: () -> Int = {
        listCoordinates()?.size?.height ?: (viewportHeight() + clearance())
    },
    initialContent: Boolean = false,
    followIntent: () -> Boolean = follows,
    drawClearance: () -> Int = clearance,
    preserveTextClearance: Boolean = false,
    documentFollow: Boolean = false,
    paceDocumentFollow: Boolean = false,
    reserveNextLine: Boolean = true,
    proseHandoff: ProseHandoff = ProseHandoff.NONE,
    tailGap: Dp = 0.dp,
    trackViewport: Boolean = true,
    onContentPositioned: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    rowStartVisible: () -> Boolean = { false },
    relayTopEdge: (Float) -> Boolean = { false },
    switchMeasure: SidebarLandingWork.Counter? = null,
    bodyModifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val questionArrival = remember(state, initialContent) {
        { key: String -> state.onQuestionPresented(key, initialContent) }
    }
    val innerScroll = rememberScrollableState { delta ->
        if (!state.bounded) return@rememberScrollableState 0f
        val old = state.scrollOffset
        // A reply partway down the list has less room above the composer, not
        // an independent scroll range. When its body is aligned with the row,
        // leave the delta to the parent, including reversals and fling frames.
        // Do not stop the gesture, move the clip, or reset a detached reading anchor.
        if (old.roundToInt() == state.viewportOffset && !followIntent() &&
            !state.migrating && state.boundaryDelta == 0f && rowStartVisible()) {
            return@rememberScrollableState 0f
        }
        state.scrollOffset = (old - delta).coerceIn(0f, state.maxOffset.toFloat())
        val consumed = old - state.scrollOffset
        val remaining = delta - consumed
        val atEdge = abs(remaining) > 0.5f
        val handoff = atEdge && !follows()
        val relay = handoff && remaining > 0f && relayTopEdge(remaining)
        if (atEdge && ChatGeometryTrace.active) {
            app.daiyu.android.diagnostics.ChatGeometryTrace.record("chat_tail_inner_edge",
                "owner" to state.diagnosticOwner, "edge" to if (remaining < 0f) "bottom" else "top",
                "remaining_y_px" to remaining.roundToInt(), "inner_offset_px" to state.scrollOffset.roundToInt(),
                "inner_max_px" to state.maxOffset, "outer_can_receive" to (!handoff || relay),
                "viewport_offset_px" to state.viewportOffset)
        }
        if (handoff && !relay) {
            state.boundaryDelta += remaining
            delta // Keep the outer list out of the empty extent until the same-anchor unwrap.
        } else consumed
    }
    SideEffect { state.scroller = innerScroll }
    // Cancel the inner fling too when navigation/bottom restoration takes ownership.
    LaunchedEffect(follows(), state.bounded, state.relayToList) {
        if (follows() || (!state.bounded && !state.relayToList)) innerScroll.stopScroll(MutatePriority.PreventUserInput)
    }
    // Release the relay only after Compose has propagated this gesture's final fling.
    val relayLifetime = remember(state) {
        object : NestedScrollConnection {
            override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
                state.relayToList = false
                return Velocity.Zero
            }
        }
    }
    Layout(modifier = modifier.then(state).then(if (!trackViewport) Modifier else Modifier.onPlaced { coordinates ->
        val list = listCoordinates()
        if (list != null && list.isAttached && coordinates.isAttached) {
            state.itemOrigin = list.localPositionOf(coordinates, Offset.Zero).y
        }
    }), content = {
        Layout(content = {
            CompositionLocalProvider(LocalQuestionCardArrival provides questionArrival,
                LocalStreamingTextClearance provides state.textClearance.takeIf { preserveTextClearance }) {
                // Once the viewport is capped, new lines grow only this content: neither the viewport nor the
                // row changes size, so no row-level positioning callback runs before draw. Report it here.
                Column(if (!trackViewport || onContentPositioned == null) bodyModifier else bodyModifier.onGloballyPositioned {
                    if (it.isAttached) onContentPositioned()
                }, content = { content() })
            }
        }, modifier = Modifier
            .testTag("chat-stream-viewport:$itemKey")
            .then(if (!trackViewport) Modifier else Modifier
            .onPlaced { viewport ->
                state.placedViewport(viewport, listCoordinates())
                val followingCatchup = state.bounded && state.followCatchup && followIntent()
                state.textClearance.update(listCoordinates(), viewport, state.scrollOffset.roundToInt(), drawClearance(),
                    state.paintHeight, preserveTextClearance && protectClearance() && followIntent(), !followingCatchup)
            }
            .onGloballyPositioned { viewport ->
                state.placedViewport(viewport, listCoordinates())
                val followingCatchup = state.bounded && state.followCatchup && followIntent()
                state.textClearance.update(listCoordinates(), viewport, state.scrollOffset.roundToInt(), drawClearance(),
                    state.paintHeight, preserveTextClearance && protectClearance() && followIntent(), !followingCatchup)
            }
            .drawWithContent {
                // Following content stops at the safe edge; detached reading retains the editor backdrop.
                val protect = protectClearance()
                val bounded = state.bounded
                val tracing = ChatGeometryTrace.active
                // The ordinary item clip is local. Do not observe the moving
                // viewport coordinates if they cannot change this draw's clip.
                val needsCoordinates = bounded || protect || tracing
                val list = if (needsCoordinates) listCoordinates()?.takeIf { it.isAttached } else null
                val viewport = if (needsCoordinates) state.viewportCoordinates?.takeIf { it.isAttached } else null
                val bottom = if ((bounded || protect) && list != null && viewport != null) {
                    val actualTop = list.localPositionOf(viewport, Offset.Zero).y
                    (list.size.height - actualTop - if (protect) drawClearance() else 0).coerceAtLeast(0f)
                } else size.height
                // A temporary follow gate must not shrink the physical safe edge during catchup.
                val followingCatchup = bounded && state.followCatchup && followIntent()
                val clipBottom = if (protect && !followingCatchup) minOf(size.height, bottom) else bottom
                // The pinned viewport is shorter than the list by its content padding. Clip
                // overflow at the list edge, not at that inset a second time; placement stays unchanged.
                // In viewport coordinates the row starts at -q. The inset above a pinned
                // viewport is ours, but the previous message above that row never is.
                val clipTop = if (bounded && list != null && viewport != null) {
                    val listTop = list.boundsInWindow().top - viewport.positionInWindow().y
                    listTop.coerceIn(-state.viewportOffset.toFloat(), 0f)
                } else 0f
                if (tracing)
                    ChatGeometryTrace.sample("tail_clip_draw",
                        "owner" to state.diagnosticOwner, "bounded" to bounded, "protect" to protect,
                        "viewport_top_px" to viewport?.positionInWindow()?.y,
                        "viewport_height_px" to size.height, "clip_top_px" to clipTop,
                        "clip_bottom_px" to clipBottom, "list_visible_top_px" to list?.boundsInWindow()?.top,
                        "list_visible_bottom_px" to list?.boundsInWindow()?.bottom,
                        "viewport_offset_px" to state.viewportOffset, "inner_scroll_px" to state.scrollOffset)
                chatScrollTrace("daiyu.chat.tail.draw") {
                    clipRect(top = clipTop, bottom = clipBottom) { this@drawWithContent.drawContent() }
                }
            }
            )
            .then(if (!trackViewport) Modifier else Modifier
                .nestedScroll(relayLifetime)
                .scrollable(innerScroll, Orientation.Vertical, enabled = userScrollEnabled && (state.bounded || state.relayToList))
                .semantics {
                    verticalScrollAxisRange = ScrollAxisRange(
                        value = { state.scrollOffset }, maxValue = { state.maxOffset.toFloat() })
                })) { measurables, constraints ->
            onViewportMeasure?.invoke()
            val currentViewportHeight = viewportHeight().coerceAtLeast(1)
            val measureStart = switchMeasure?.begin() ?: 0L
            val body = chatScrollTrace("daiyu.chat.tail.measure") {
                measurables.single().measure(constraints.copy(minHeight = 0, maxHeight = Constraints.Infinity))
            }
            switchMeasure?.end(measureStart, body.height)
            // Publish H without querying alignment lines: prefetch must measure, not place this subtree.
            state.paintHeight = body.height
            // A trailing blank line lets the ordinary follower prepare space before its first glyph.
            val reserve = if (!reserveNextLine) 0 else state.textClearance.reservedHeight(body.height, currentViewportHeight,
                state.bounded && preserveTextClearance && follows() && protectClearance() && followIntent())
            val handoff = state.handoffReserve(proseHandoff, body.width, body.height + reserve, tailGap.roundToPx())
            val previousHeight = androidx.compose.runtime.snapshots.Snapshot.withoutReadObservation { state.contentHeight }
            // The outer extent still observes every height change. Its producer
            // uses the value just measured instead of subscribing to its own write.
            val extent = body.height + reserve + handoff
            state.contentHeight = extent
            // A capped viewport keeps its size, so the outer extent only re-reads H in the next frame and its
            // placement would still show the old end: the new line lands under the edge for one frame. Advance
            // the pinned end here, in the measure that saw the growth; the outer pass recomputes the same value.
            androidx.compose.runtime.snapshots.Snapshot.withoutReadObservation {
                val growth = extent - previousHeight
                // Only an already capped extent: short content must never use its partial height as an offset.
                if (state.bounded && growth != 0 && previousHeight >= currentViewportHeight && state.maxOffset > 0 &&
                    !paceDocumentFollow && follows() && !state.followCatchup && state.scrollOffset >= state.maxOffset - 1f) {
                    state.maxOffset = (state.maxOffset + growth).coerceAtLeast(0)
                    state.scrollOffset = state.maxOffset.toFloat()
                } else if (state.bounded && growth < 0 && state.maxOffset > 0) {
                    // Shrinking content (a collapsing card) is clamped to its smaller end by the outer pass one
                    // frame late, so the end first rises off the edge. Apply that same clamp here.
                    state.maxOffset = (state.maxOffset + growth).coerceAtLeast(0)
                    state.scrollOffset = state.scrollOffset.coerceAtMost(state.maxOffset.toFloat())
                }
            }
            if (app.daiyu.android.diagnostics.ChatGeometryTrace.active) app.daiyu.android.diagnostics.ChatGeometryTrace.record("tail",
                "row" to ChatGeometryTrace.replayOwnerId(itemKey), "handoff" to handoff,
                "body" to body.height, "reserve" to reserve, "bounded" to state.bounded, "catchup" to state.followCatchup)
            // Position-dependent clipping is resolved after this item's current origin is placed.
            val height = if (state.bounded) minOf(extent, currentViewportHeight) else body.height
            // Per measure, not per message: an identical y does not imply an
            // unchanged descendant. Do not store any coordinates or placement.
            val lastSampleOffset = if (ReplayFrameProbe.sink != null) intArrayOf(Int.MIN_VALUE) else null
            layout(body.width, height) {
                val y = -state.scrollOffset.roundToInt()
                // Move a real child layer, not a translation in draw: coordinates,
                // hit tests, selection and placement-only windows follow this pass.
                // The list/editor clip remains above it. No bitmap, alpha or layer
                // clipping; descendants still invalidate their own display lists.
                // A waiting turn or workflow still needs a real body draw on resume.
                val moveLayer = documentFollow && trackViewport && state.bounded && body.height > height
                val placement = when (lastSampleOffset?.get(0)) {
                    null, Int.MIN_VALUE -> ReplayFrameProbe.Work.BODY_FIRST
                    y -> ReplayFrameProbe.Work.BODY_REPEAT
                    else -> ReplayFrameProbe.Work.BODY_MOVE
                }
                if (lastSampleOffset != null) lastSampleOffset[0] = y
                ReplayFrameProbe.classified(ReplayFrameProbe.Area.BODY_PLACE, placement) {
                    if (trackViewport && preserveTextClearance) {
                        state.textClearance.placeBody(listCoordinates()) {
                            if (moveLayer) body.placeRelativeWithLayer(0, y) else body.placeRelative(0, y)
                        }
                    } else if (moveLayer) body.placeRelativeWithLayer(0, y) else body.placeRelative(0, y)
                }
            }
        }
    }) { measurables, constraints ->
        val currentListHeight = listViewportHeight()
        val viewport = measurables.single().measure(constraints.copy(minHeight = 0))
        // This snapshot read remeasures the full extent even when the bounded viewport stays fixed.
        val contentHeight = state.contentHeight
        layout(viewport.width, contentHeight) {
            // onPlaced runs after this item's parent placement, before its child
            // placement. No assumption about LazyListState publishing a measure.
            val following = follows()
            // Read the item's position here, not the onPlaced copy: that copy predates a same-frame list scroll, so
            // the viewport rode up with the item for one frame and the card border landed a line high. Reading
            // coordinates during placement also re-runs this block whenever the list moves the item.
            val origin = if (!state.bounded) null else {
                val list = listCoordinates()?.takeIf { it.isAttached }
                val placed = coordinates?.takeIf { it.isAttached }
                if (list != null && placed != null) list.localPositionOf(placed, Offset.Zero).y else state.itemOrigin
            }
            val safeBottom = currentListHeight - clearance()
            val visibleHeight = if (state.bounded) {
                minOf(viewport.height, (safeBottom - (origin?.roundToInt() ?: 0).coerceAtLeast(0)).coerceAtLeast(1))
            } else viewport.height
            val maximum = if (state.bounded) (state.contentHeight - visibleHeight).coerceAtLeast(0) else 0
            state.maxOffset = maximum
            val protect = protectClearance()
            if (!protect) state.followCatchup = false
            else if (!following) state.followCatchup = true
            val q = if (!state.bounded) {
                state.scrollOffset = 0f
                0
            } else if (documentFollow && following && origin != null) {
                // Keep the viewport at the safe bottom. For paced body text, move its clip and scroll
                // offset together: the outer follower, not a newly measured line, moves the visible ink.
                val placed = (safeBottom - viewport.height - origin.roundToInt()).coerceIn(0, maximum)
                // Only a capped extent pins its end. Short content is moved by the list; its maximum comes from an
                // origin placed before that scroll, so pinning it here would lift the row a second line for a frame.
                val pinnedOffset = if (paceDocumentFollow) placed else maximum
                state.scrollOffset = if (state.contentHeight > viewport.height) pinnedOffset.toFloat() else 0f
                state.followCatchup = false
                placed
            } else {
                if (following && state.followCatchup && origin?.let {
                        it + state.contentHeight <= currentListHeight - clearance() + 1f
                    } == true) state.followCatchup = false
                val followOffset = if (state.contentHeight > viewport.height) maximum else 0
                state.scrollOffset = if (state.bounded && following && !state.followCatchup) followOffset.toFloat()
                    else state.scrollOffset.coerceIn(0f, state.maxOffset.toFloat())
                if (following && origin != null) {
                    val desired = (currentListHeight - clearance() - origin.roundToInt() - visibleHeight).coerceIn(0, state.maxOffset)
                    // Retire the outer hidden extent before handing its offset to the inner follower.
                    if (state.followCatchup) desired.coerceIn(
                        state.viewportOffset.coerceAtMost(state.scrollOffset.roundToInt()), state.scrollOffset.roundToInt())
                    else desired
                } else state.viewportOffset.coerceIn(0, state.maxOffset)
            }
            state.viewportOffset = q
            chatScrollTrace("daiyu.chat.tail.place") { viewport.placeRelative(0, q) }
        }
    }
}

internal data class ChatListReadingPosition(val index: Int, val offset: Int, val tailVisible: Boolean) {
    fun follows(other: ChatListReadingPosition) = index > other.index || index == other.index && offset > other.offset
}

internal val ChatListMeasurePosition = SemanticsPropertyKey<() -> ChatListReadingPosition>("ChatListMeasurePosition")

// Diagnostic, read on demand after a controlled draw. No row IDs, history or
// mutable layout references leave the list, and no observation drives scrolling.
internal val ArchiveFullyVisible = SemanticsPropertyKey<() -> List<Int>>("ArchiveFullyVisible")

private const val MEDIA_LOOKAHEAD_ROWS = 20

// A small prepend keeps the measured key inside the lazy list's nearby key map.
// A distant key needs explicit relocation, which also ends a running fling.
private const val ArchiveKeyStep = 64

/** Applied list state, local to this visit. Never part of the stored history or the scroll request. */
private class ArchiveMotionWindow {
    var list: LazyListState? = null
    var pointer: ChatHandoffPointer? = null
    var shown = 0
    var preview: IndexedChatHistory? = null

    // No subscription to scroll offsets. Only inspect the already applied layout
    // while a new prefix is being installed. Never defer filling a measured gap.
    fun coversRecent(count: Int, tail: String): Boolean = Snapshot.withoutReadObservation {
        val layout = list?.layoutInfo ?: return@withoutReadObservation false
        val first = layout.visibleItemsInfo.firstOrNull() ?: return@withoutReadObservation false
        val last = layout.visibleItemsInfo.last()
        layout.viewportSize.height > 0 && layout.totalItemsCount == count &&
            last.index == count - 1 && last.key == tail && (first.index > 0 || first.offset <= 1)
    }

    // A distant prepend can remount the same prepared item. If its first measure is
    // shorter, LazyColumn clamps the scroll offset. Restoring its height during
    // Compose draw then moves the whole suffix *after* the Android pre-draw check.
    fun promotedRow(history: IndexedChatHistory, count: Int, tailKey: String?, boundaryPx: Int): ArchiveRowFloor? {
        val near = preview ?: return null
        val state = list ?: return null
        if (tailKey == null || state.isScrollInProgress || pointer?.pressed != false) return null
        val layout = state.layoutInfo
        val last = layout.visibleItemsInfo.lastOrNull() ?: return null
        if (last.index != layout.totalItemsCount - 1 || last.key != tailKey ||
            last.offset + last.size != layout.viewportEndOffset - layout.afterContentPadding) return null
        val first = layout.visibleItemsInfo.firstOrNull { it.index == state.firstVisibleItemIndex } ?: return null
        val target = relocatedArchiveIndex(shown, count, first.index, first.key, history)
        if (target < 0 || first.size <= 0) return null
        if (!near.sameSlot(first.index, history, target)) return null
        // LazyListItemInfo includes all children of the slot, the floor applies to the body only.
        val gap = if (near.separateTurns && !near.continuedAfter(first.index) && first.index < last.index)
            boundaryPx else 0
        return ArchiveRowFloor(target, (first.size - gap).coerceAtLeast(0))
    }
}

// Preserve only the missing extent, not the old pixels or an input target. Measure
// naturally on every pass and retire the floor as soon as the row catches up.
private class ArchiveRowFloor(val index: Int, private var height: Int) {
    fun applyTo(modifier: Modifier, alignBottom: Boolean = false): Modifier = modifier.layout { measurable, constraints ->
        val child = measurable.measure(constraints)
        if (child.height >= height) height = 0
        val extent = maxOf(child.height, height.coerceAtMost(constraints.maxHeight))
        layout(child.width, extent) {
            child.placeRelative(0, if (alignBottom) extent - child.height else 0)
        }
    }
}

@Composable
private fun ArchiveMotionWindow.hiddenPrefix(history: IndexedChatHistory?, count: Int): Int {
    val state = list
    val pending = remember(this, history, count) {
        // A held finger owns UserInput priority. A released fling does not: a
        // long-distance requestScrollToItem would cancel it, so present a suffix first.
        if (history != null && count - shown > ArchiveKeyStep && pointer?.pressed == false &&
            Snapshot.withoutReadObservation { state?.isScrollInProgress == true }) {
            mutableIntStateOf(count - shown - ArchiveKeyStep)
        } else null
    } ?: return 0
    val hidden = pending.intValue
    if (hidden > 0 && state != null) LaunchedEffect(pending, hidden, state) {
        // A missed frame at high velocity can consume far more than 16 rows.
        // Feed another key-safe step as soon as this one is measured, not
        // after the reader has already reached its last screen of runway.
        snapshotFlow { !state.isScrollInProgress || state.layoutInfo.totalItemsCount >= count - hidden + 1 }.first { it }
        // A measured stable key is sufficient. A second frame can lose a whole fling step.
        pending.intValue = if (state.isScrollInProgress) (hidden - ArchiveKeyStep).coerceAtLeast(0) else 0
    }
    return hidden
}

// Compose can compare a List parameter before the first line of a restartable body.
// Only forward arguments here. Keep reads and the restart scope in the snapshot consumer.
@androidx.compose.runtime.NonRestartableComposable
@Composable
internal fun ChatMessageList(
    turns: List<ChatTurnUi>,
    actions: ChatScreenActions,
    modifier: Modifier = Modifier,
    scrollRequest: ChatScrollRequest? = null,
    turnExtras: @Composable (ReplySnapshotKey) -> Unit = {},
    imageLoader: MessageImageLoader? = null,
    dedicatedTool: @Composable (WorkStepUi) -> Boolean = { false },
    toolContent: @Composable (WorkStepUi) -> Unit = {},
    composerBottomInset: Dp = 0.dp,
    timeline: List<app.daiyu.android.timeline.ChatTimelineEntry> = emptyList(),
    compressionActivity: app.daiyu.android.timeline.CompressionActivity? = null,
    speechMessageId: String? = null,
    compressionActivities: List<app.daiyu.android.timeline.CompressionActivity> = emptyList(),
    speechPreparingMessageId: String? = null,
    onViewportReady: (Boolean) -> Unit = {},
    onPresentationReady: (Boolean) -> Unit = {},
    onHistoryHitDraw: (Long) -> Unit = {},
    historyReady: Boolean = true,
    indexedHistory: IndexedChatHistory? = null,
    indexedPrefixSize: Int = 0,
    retainUnconfirmedRows: Boolean = false,
    onTurnComposed: ((String) -> Unit)? = null,
    userMessageEntrance: UserMessageEntranceMotion? = null,
    hasTurnExtras: (ChatTurnUi.Assistant) -> Boolean = { true },
    replyPlayback: ReplyPlayback? = null,
    submissionPreview: ChatSubmissionPreview? = null,
    revisionExit: MessageRevisionExit? = null,
    regeneration: MessageRevisionExit? = null,
    reopenedRunningReply: ChatTurnUi.Assistant? = null,
    localSendFailure: LocalSendFailure? = null,
    onViewportCheckpoint: ((ChatViewportAnchor?) -> Unit)? = null,
    headerTopInset: Dp = 0.dp,
    messageBackdrop: ChatMessageBackdrop? = null,
    awaitingActivityPage: (() -> Boolean)? = null,
    alignActivityReturn: Boolean = false,
) {
    ChatMessageListContent(
        TurnSnapshotKey(turns), actions, modifier, scrollRequest, turnExtras, imageLoader, dedicatedTool,
        toolContent, composerBottomInset, timeline, compressionActivity, speechMessageId, compressionActivities,
        speechPreparingMessageId, onViewportReady, onPresentationReady, onHistoryHitDraw, historyReady,
        indexedHistory, indexedPrefixSize, retainUnconfirmedRows, onTurnComposed, userMessageEntrance,
        hasTurnExtras, replyPlayback, submissionPreview, revisionExit, regeneration, reopenedRunningReply,
        localSendFailure, onViewportCheckpoint, headerTopInset, messageBackdrop, awaitingActivityPage, alignActivityReturn,
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ChatMessageListContent(
    publication: TurnSnapshotKey,
    actions: ChatScreenActions,
    modifier: Modifier,
    scrollRequest: ChatScrollRequest?,
    turnExtras: @Composable (ReplySnapshotKey) -> Unit,
    imageLoader: MessageImageLoader?,
    dedicatedTool: @Composable (WorkStepUi) -> Boolean,
    toolContent: @Composable (WorkStepUi) -> Unit,
    composerBottomInset: Dp,
    timeline: List<app.daiyu.android.timeline.ChatTimelineEntry>,
    compressionActivity: app.daiyu.android.timeline.CompressionActivity?,
    speechMessageId: String?,
    compressionActivities: List<app.daiyu.android.timeline.CompressionActivity>,
    speechPreparingMessageId: String?,
    onViewportReady: (Boolean) -> Unit,
    onPresentationReady: (Boolean) -> Unit,
    onHistoryHitDraw: (Long) -> Unit,
    historyReady: Boolean,
    physicalHistory: IndexedChatHistory?,
    physicalPrefix: Int,
    retainUnconfirmedRows: Boolean,
    onTurnComposed: ((String) -> Unit)?,
    userMessageEntrance: UserMessageEntranceMotion?,
    hasTurnExtras: (ChatTurnUi.Assistant) -> Boolean,
    replyPlayback: ReplyPlayback?,
    submissionPreview: ChatSubmissionPreview?,
    revisionExit: MessageRevisionExit?,
    regeneration: MessageRevisionExit?,
    reopenedRunningReply: ChatTurnUi.Assistant?,
    localSendFailure: LocalSendFailure?,
    onViewportCheckpoint: ((ChatViewportAnchor?) -> Unit)?,
    headerTopInset: Dp,
    messageBackdrop: ChatMessageBackdrop?,
    awaitingActivityPage: (() -> Boolean)?,
    alignActivityReturn: Boolean,
) {
    val reader = remember { ReasoningReader() }
    reader.Window()
    val listWork = app.daiyu.android.diagnostics.WindowFramePerformance.forContext(LocalView.current.context)?.navigationWork?.begin(NavigationStage.LIST)
    val listInputs = remember { NavigationWork.Inputs() }
    val inputFlags = if (listWork == null) 0 else listInputs.changes(listWork.capture, publication.turns, actions, turnExtras)
    val currentReadAction by rememberUpdatedState(actions.onVisibleCompleted)
    val actions = rememberStableChatActions(actions)
    val stableFlags = if (listWork == null) 0 else listInputs.stableChange(actions)
    val incomingTurns = remember(publication, physicalHistory, physicalPrefix) {
        physicalHistory?.recentTurns(physicalPrefix, publication.turns) ?: publication.turns
    }
    val exploration = rememberChatTouchExploration()
    val publishedHistory = remember(physicalHistory, exploration) {
        physicalHistory?.listView(exploration)
    }
    val publishedPrefix = publishedHistory?.listCount(physicalPrefix) ?: physicalPrefix
    val joinedSupplement = incomingTurns !== publication.turns
    var retainedTurns by remember { mutableStateOf(incomingTurns, androidx.compose.runtime.referentialEqualityPolicy()) }
    val retainingRows = retainUnconfirmedRows && !joinedSupplement && incomingTurns.isEmpty() && retainedTurns.isNotEmpty()
    val turns = if (retainingRows) retainedTurns else incomingTurns
    val turnSnapshot = TurnSnapshotKey(turns)
    val currentTurns by remember { mutableStateOf(turns, androidx.compose.runtime.referentialEqualityPolicy()) }
        .apply { value = turns }
    val currentRetainingRows by rememberUpdatedState(retainingRows)
    SideEffect { if (incomingTurns.isNotEmpty() || !retainUnconfirmedRows) retainedTurns = incomingTurns }
    val reconnects = remember(timeline) {
        timeline.filterIsInstance<app.daiyu.android.timeline.ChatTimelineEntry.Reconnect>()
    }
    // A durable stop, compression receipt or reconnect elsewhere in the chat
    // must not rebuild the entire historical placement index on every live token.
    // The fixed result never retains the stream list or its previous live reply.
    val noReconnect = remember { ReconnectParts(emptyList(), emptySet()) }
    val stream = turns as? StreamingTurns
    val timelineSplit = if (stream == null || timeline.isEmpty()) null else remember(stream.stamp, timeline) {
        TimelinePlacement.split(stream, timeline)
    }
    val runReconnects = timelineSplit?.reconnects ?: reconnects
    val reconnectProjection = if (runReconnects.isEmpty()) null else remember { ReconnectProjection() }
    val placement = when {
        timeline.isEmpty() || timelineSplit?.current?.isEmpty() == true -> TimelinePlacement.Empty
        timelineSplit != null && runReconnects.isEmpty() -> {
            val run = checkNotNull(stream).runRows
            val keys = remember(turnSnapshot) { TimelinePlacement.footerKeys(run) }
            remember(timelineSplit, keys) {
                TimelinePlacement.project(run, timelineSplit.current, emptyList())
            }
        }
        else -> remember(turnSnapshot, timeline, timelineSplit) {
            val rows = if (timelineSplit == null) turns else checkNotNull(stream).runRows
            TimelinePlacement.project(rows, timelineSplit?.current ?: timeline, runReconnects, reconnectProjection)
        }
    }
    // A page rebind alone does not replace the lookups captured by the lazy rows.
    // Both keys have reference identity; never compare or flatten their maps.
    val reconnectPartsByKey = remember(timelineSplit, placement) {
        TimelinePlacement.Lookup(timelineSplit?.earlier?.parts, placement.parts)
    }
    val sealedBodies = rememberSealedBodies(turnSnapshot, reconnectPartsByKey)
    val fallbackAfter = remember(timelineSplit, placement) {
        TimelinePlacement.Lookup(timelineSplit?.earlier?.after, placement.after)
    }
    val followIntentState = rememberSaveable { mutableStateOf(true) }
    var followBottom by followIntentState
    var wasDragged by remember { mutableStateOf(false) }
    var touchEpoch by remember { mutableStateOf(0L) }
    var consumedScrollSerial by rememberSaveable { mutableStateOf<Long?>(null) }
    // No request yet is also a first visit, not live output. Keep this pending
    // through an empty snapshot; otherwise cold Markdown growth is animated.
    var initialPositionPending by remember {
        mutableStateOf(initialChatPositionPending(scrollRequest, consumedScrollSerial, followBottom))
    }
    val archiveMotion = if (scrollRequest?.bottomAlignRecentWindow == true && scrollRequest.messageId == null &&
        scrollRequest.listKey == null) remember(scrollRequest.serial) { ArchiveMotionWindow() } else null
    // Keep the just-measured destination stable across a concurrent, *offscreen*
    // prepend. The host already has the full index; only the lazy prefix waits for
    // this bottom seek. Release on placement, not on draw, a timeout or the drawer.
    val placingRecent = archiveMotion != null && publishedPrefix > 0 && publishedHistory?.preview == false &&
        initialPositionPending && followBottom && !retainingRows && scrollRequest?.allowPendingProjection == true &&
        scrollRequest.followBottom && !scrollRequest.snapToTarget && scrollRequest.viewportOffsetPx == null &&
        archiveMotion.shown == 0 && turns.isNotEmpty() && archiveMotion.coversRecent(turns.size, turns.last().listKey)
    val hidden = when {
        // The prefix now owns a recent row. Publish both changes in the same frame.
        joinedSupplement -> 0
        placingRecent -> publishedPrefix
        archiveMotion != null -> archiveMotion.hiddenPrefix(publishedHistory, publishedPrefix)
        else -> 0
    }
    val indexedPrefixSize = publishedPrefix - hidden
    val indexedHistory = if (hidden == 0) publishedHistory else remember(publishedHistory, hidden) {
        publishedHistory?.visibleSuffix(hidden)
    }
    val allCompressions = if (compressionActivity == null) compressionActivities
        else compressionActivities + compressionActivity
    val compressionAfter = if (allCompressions.isEmpty()) emptyMap() else remember(turnSnapshot, allCompressions, timeline) {
        compressionNoticesForTurns(turns, allCompressions, timeline)
    }
    val tailCompressions = compressionAfter[null].orEmpty()
    val compressionTrace = app.daiyu.android.diagnostics.ChatGeometryTrace
    if (compressionTrace.active && allCompressions.isNotEmpty()) {
        val activeNotices = remember(allCompressions, timeline) {
            app.daiyu.android.timeline.compressionActivitiesByAnchor(allCompressions, timeline).values.sumOf { it.size }
        }
        val placedNotices = compressionAfter.values.sumOf { it.size }
        SideEffect { compressionTrace.record("compression_progress_projection",
            "active" to activeNotices, "placed" to placedNotices, "tail" to tailCompressions.size,
            "turns" to turns.size, "indexed_prefix" to indexedPrefixSize) }
    }
    // Accepted adds an empty reply item and its spacing. Reserve that same gap before it exists.
    val lastUser = turns.lastOrNull() as? ChatTurnUi.User
    val pendingRegeneration = revisionExit == null && regeneration != null && submissionPreview?.key == regeneration.key
    val pendingReplyGap = if (tailCompressions.isEmpty() && lastUser != null &&
        (pendingRegeneration || lastUser.pending || userMessageEntrance?.request?.let {
            lastUser.matchesKey(it.key) || lastUser.matchesKey(it.messageId)
        } == true)) ChatTurnSpacing else 0.dp
    val visibleLocalSendFailure = localSendFailure.takeIf { submissionPreview == null && revisionExit == null }
    val localSendFailureKey = visibleLocalSendFailure?.let { "local-send-failure:${it.id}" }
    val tailIndex = indexedPrefixSize + turns.lastIndex + tailCompressions.size + if (localSendFailureKey != null) 1 else 0
    val currentTailIndex by rememberUpdatedState(tailIndex)
    val currentTailKey by rememberUpdatedState(
        localSendFailureKey ?: tailCompressions.lastOrNull()?.let { "chat-context-compressing:${it.id}" }
            ?: turns.lastOrNull()?.listKey ?: indexedHistory?.slotKey(tailIndex))
    // Seed the first measure at the destination, not at the oldest loaded message.
    // LazyListState's saver still owns an existing reader position on restoration.
    val archiveTarget = remember(indexedHistory, indexedPrefixSize, scrollRequest) {
        indexedHistory?.target(scrollRequest, indexedPrefixSize) ?: -1
    }
    // A request for a prepared archive row also has to rule out a live
    // occurrence. Cache the first hit (including a miss) only on the proven
    // immutable prefix. Joined aliases in the current run may still change.
    val earlierTarget = if (stream == null || scrollRequest == null) -1 else remember(stream.stamp, scrollRequest) {
        scrollRequest.targetIndex(stream.earlierRows)
    }
    val liveTarget = remember(turnSnapshot, scrollRequest, indexedPrefixSize, earlierTarget) {
        val index = when {
            scrollRequest == null -> -1
            stream == null -> scrollRequest.targetIndex(turns)
            earlierTarget >= 0 -> earlierTarget
            else -> scrollRequest.targetIndex(stream.runRows).let { if (it < 0) -1 else stream.stamp.size + it }
        }
        if (index < 0) -1 else indexedPrefixSize + index
    }
    val requestedIndex = if (liveTarget >= 0) liveTarget else archiveTarget
    val initialIndex = synchronousTrace("daiyu.chat.position-seed") {
        initialChatListIndex(scrollRequest, requestedIndex, tailIndex)
    }
    val tailAssistant = presentationReply(turns)
    val tailSnapshot = tailAssistant?.let(::ReplySnapshotKey)
    val liveReply by remember(tailSnapshot, replyPlayback?.control) {
        derivedStateOf {
            tailAssistant?.let { tail ->
                tail.status == RunStatus.RUNNING || replyPlayback?.control?.pending(tail) == true
            } == true
        }
    }
    val rowPrefetch = remember { ChatRowPrefetchStrategy() }
    SideEffect { rowPrefetch.setLiveReply(liveReply) }
    val viewportRestore = scrollRequest?.viewportOffsetPx
    // A live segment can have joined an archived row since the bookmark was written.
    // Keep the owner in view in that case, but do not apply an offset from a different slot.
    val restoreOffset = if (requestedIndex >= 0 && (liveTarget >= 0 ||
        indexedHistory?.slotKey(archiveTarget) == scrollRequest?.listKey)) viewportRestore ?: 0 else 0
    val requestSlot = scrollSlot(requestedIndex, indexedHistory, indexedPrefixSize, turns, restoreOffset)
    val currentRequestSlot by rememberUpdatedState(requestSlot)
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = initialIndex,
        initialFirstVisibleItemScrollOffset = restoreOffset, prefetchStrategy = rowPrefetch)
    val dragging by ReplayFrameProbe.tag(ReplayFrameProbe.Source.DRAG, listState.interactionSource.collectIsDraggedAsState())
    val handoffPointer = remember(listState) { ChatHandoffPointer() }
    if (archiveMotion != null) SideEffect {
        archiveMotion.list = listState
        archiveMotion.pointer = handoffPointer
        archiveMotion.shown = indexedPrefixSize
        archiveMotion.preview = indexedHistory?.takeIf { it.preview }
    }
    val listPageActive = app.daiyu.android.ui.navigation.LocalPageContentActive.current
    val pageActive by rememberUpdatedState(listPageActive)
    val pageInputOwned by rememberUpdatedState(app.daiyu.android.ui.navigation.LocalPageInputOwned.current)
    val presentationActive by rememberUpdatedState(LocalChatPresentationActive.current)
    val currentHistoryReady by rememberUpdatedState(historyReady)
    val currentHistoryPrefix by rememberUpdatedState(indexedPrefixSize)
    val currentIndexedHistory by rememberUpdatedState(indexedHistory)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var scrollResumed by remember(lifecycle) { mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) }
    var resumeFollowPending by remember { mutableStateOf(false) }
    val revealResetEpoch = 0L
    var resumeFollowEpoch by remember { mutableStateOf(0L) }
    // A covered page loses two gates in either order. Geometry may remain pending for the
    // entire time the user reads history, so it cannot double as a one-shot resume signal.
    val resumeGate = remember { FollowResumeGate() }
    fun updateFollowGate() {
        if (resumeGate.open(pageActive && scrollResumed)) resumeFollowEpoch++
    }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            synchronousTrace("daiyu.chat.restore-lifecycle") {
                when (event) {
                    Lifecycle.Event.ON_PAUSE -> {
                        scrollResumed = false
                        updateFollowGate()
                        resumeFollowPending = true
                        wasDragged = false
                    }
                    Lifecycle.Event.ON_RESUME -> {
                        scrollResumed = true
                        updateFollowGate()
                    }
                    else -> Unit
                }
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    DisposableEffect(pageActive, lifecycle) {
        updateFollowGate()
        if (!pageActive) {
            resumeFollowPending = true
            wasDragged = false
        }
        onDispose { }
    }
    val density = LocalDensity.current
    val headerInsetPx = with(density) { headerTopInset.roundToPx() }
    val currentHeaderInsetPx by rememberUpdatedState(headerInsetPx)
    // Rows behind the title supply its backdrop but do not count as readable messages.
    fun visibleTop(layout: LazyListLayoutInfo): Int = layout.viewportStartOffset + currentHeaderInsetPx
    val turnHeights = remember { mutableStateMapOf<String, Int>() }
    val replacementSpace = remember { RegenerationTailSpace() }
    val bottomRegeneration = submissionPreview?.takeIf { it.replaceFromKey != null && it.text == null }
    // A foreground edit is a new send, not a passive replacement of the reader's viewport.
    // Text can commit before the old suffix fades; media edits have no entrance motion.
    val editPreview = submissionPreview?.takeIf { it.isEdit }
    val editRequest = userMessageEntrance?.request?.takeIf { it.editReplacement }
    val editKey = editPreview?.key ?: editRequest?.key
    val editOrigin = remember(editKey) {
        if (editKey != null && (editPreview != null || editRequest?.claimed == false) &&
            pageActive && scrollResumed && presentationActive) touchEpoch to scrollRequest?.serial else null
    }
    val anchoredReplacement = submissionPreview.takeUnless {
        it === bottomRegeneration || (it === editPreview && editOrigin != null)
    }
    val replacementViewportHeight by remember(listState, anchoredReplacement?.replaceFromKey) {
        derivedStateOf {
            if (anchoredReplacement?.replaceFromKey == null) 0
            else (listState.layoutInfo.viewportSize.height - currentHeaderInsetPx).coerceAtLeast(0)
        }
    }
    val replacementAnchor = remember(anchoredReplacement?.key) {
        if (anchoredReplacement?.replaceFromKey == null) null else {
            val retained = replacementSpace.retainedBefore(anchoredReplacement.replaceFromKey)
            val layout = listState.layoutInfo
            val visible = layout.visibleItemsInfo.firstOrNull { row ->
                retained.any { it.listKey == row.key } && row.offset + row.size > visibleTop(layout)
            }
            visible?.let { it.key.toString() to it.offset }
                ?: retained.lastOrNull()?.let { it.listKey to visibleTop(layout) }
        }
    }
    if (anchoredReplacement?.replaceFromKey != null && replacementSpace.anchorKey == null &&
        !replacementSpace.editReleased(anchoredReplacement.key))
        replacementSpace.captureAnchor(replacementAnchor?.first, replacementAnchor?.second)
    LaunchedEffect(anchoredReplacement?.key, revisionExit, replacementAnchor) {
        if (revisionExit != null || replacementAnchor == null || !scrollResumed || !pageActive) return@LaunchedEffect
        val gesture = touchEpoch
        withFrameNanos { }
        if (touchEpoch != gesture || !scrollResumed || !pageActive || listState.isScrollInProgress) return@LaunchedEffect
        val (key, offset) = replacementAnchor
        val anchor = currentTurns.indexOfFirst { it.listKey == key }
        if (anchor >= 0 && replacementSpace.anchorKey == key && listState.layoutInfo.visibleItemsInfo.none { it.key == key })
            listState.scrollToItem(anchor + currentHistoryPrefix, -offset)
    }
    val replacementClearancePx = replacementSpace.clearance(turns, anchoredReplacement, turnHeights,
        with(density) { ChatTurnSpacing.roundToPx() }, with(density) { pendingReplyGap.roundToPx() },
        replacementViewportHeight, touchEpoch, scrollRequest?.serial)
    val replacementClearance = with(density) { replacementClearancePx.toDp() }
    val holdingReplacement by rememberUpdatedState(replacementSpace.holding)
    val replacementPlaceholder by rememberUpdatedState(replacementSpace.placeholderKey)
    SideEffect { replacementSpace.record(turns) }
    val occlusionPx = with(density) { composerBottomInset.roundToPx() }
    val currentDensity by rememberUpdatedState(density.density)
    val currentOcclusionPx by rememberUpdatedState(occlusionPx)
    // Transport pauses do not change the displayed document's bottom clearance.
    val bodyDocumentOwner = tailAssistant?.takeIf { tail ->
        tailCompressions.isEmpty() && tail.status == RunStatus.RUNNING && !tail.stopRequested && !tail.reasoningStopped &&
            tail.workProcess?.running != true && tail.hasBodyTextActions() && replyPlayback?.control?.stopped != true
    }?.listKey
    val liveDocumentOwner = bodyDocumentOwner?.takeIf {
        tailAssistant?.isStreaming == true
    }
    // Streaming thoughts inside a running workflow grow like body text. Move the viewport with the item in the
    // same frame; otherwise a new line is admitted at the edge and the frame follower lifts it afterwards.
    val documentFollowOwner = liveDocumentOwner ?: tailAssistant?.takeIf { tail ->
        tailCompressions.isEmpty() && tail.isStreaming && !tail.stopRequested && !tail.reasoningStopped &&
            tail.hasLiveWorkflowReasoning() && replyPlayback?.control?.stopped != true
    }?.listKey
    // A blank reserve sits below the whole turn. Thinking inside a card fills it with its new line, so the card
    // padding and border drop one line and are lifted again when the next reserve appears. Without the reserve,
    // the measured growth is cleared by a same-frame list correction instead, and the border never moves.
    val reasoningDocumentOwner = documentFollowOwner?.takeIf { it != liveDocumentOwner }
    val currentReasoningDocumentOwner by rememberUpdatedState(reasoningDocumentOwner)
    val tailHasWork = remember(tailSnapshot) { tailAssistant?.hasSourceWork() == true }
    val pacedDocumentOwner = liveDocumentOwner?.takeUnless { tailHasWork }
    val currentPacedDocumentOwner by rememberUpdatedState(pacedDocumentOwner)
    val tailHasCompressionProgress = tailCompressions.isNotEmpty() ||
        (replacementSpace.placeholderKey == null && compressionAfter[turns.lastOrNull()?.listKey].orEmpty().isNotEmpty())
    val tailClearance = when {
        bodyDocumentOwner != null -> 28.dp
        tailHasCompressionProgress -> 4.dp
        else -> ChatTailClearance
    }
    val composerVisualGap = tailClearance + pendingReplyGap +
        (if (composerBottomInset > 0.dp) ChatComposerVisualTopInset else 0.dp)
    // Appending a send error must not resize any earlier notice interval.
    val standaloneGap = TimelineNoticeGap
    fun gapAfterTurn(last: Boolean): Dp = when {
        !last || replacementSpace.placeholderKey != null -> ChatTurnSpacing
        tailCompressions.isNotEmpty() || localSendFailureKey != null -> standaloneGap
        else -> composerVisualGap
    }
    val currentFollowClearancePx by rememberUpdatedState(with(density) { tailClearance.roundToPx() })
    val currentDragging by rememberUpdatedState(dragging)
    val appliedRows = remember(revealResetEpoch) { AppliedChatRows() }
    val windowRows = remember(turnSnapshot, appliedRows) { ChatWindowRows(turns, appliedRows.basis) }
    val rowBasis = windowRows.basis
    val rowStructure = rowBasis.structure
    val assistantTurns = windowRows.assistants
    val assistantKeys = rowStructure.positions.keys
    val observed = remember(rowStructure) { ChatWindowRows.Observed(rowStructure) }
    val publishedRows = remember(turnSnapshot, observed) {
        ReplayFrameProbe.timed(ReplayFrameProbe.Area.ROW_PUBLISH) { observed.publish(windowRows) }
    }
    val currentRows by remember { mutableStateOf(publishedRows, androidx.compose.runtime.referentialEqualityPolicy()) }
        .apply { value = publishedRows }
    val currentAssistants by remember { mutableStateOf(publishedRows.assistants, androidx.compose.runtime.referentialEqualityPolicy()) }
        .apply { value = publishedRows.assistants }
    val sentReplyKey = (turns.lastOrNull() as? ChatTurnUi.Assistant)?.takeIf { tail ->
        val request = userMessageEntrance?.request
        val user = turns.getOrNull(turns.lastIndex - 1) as? ChatTurnUi.User
        val accepted = submissionPreview?.settledAssistantId == tail.id || request != null && user != null &&
            (user.matchesKey(request.messageId) || user.matchesKey(request.key))
        accepted && (tail.status == RunStatus.RUNNING || replyPlayback?.control?.pending(tail) == true)
    }?.listKey
    // A control may start observing the live tail without publishing any new rows.
    // Attach it before seeding. A later attach must not inherit the old scope's paint.
    val liveScope = replyPlayback?.control?.takeIf { control ->
        tailAssistant != null && control.matches(tailAssistant) && control.hasObservedLive()
    }?.workflowScope
    val tailOwner = tailAssistant?.listKey
    val workflowAdmissions = remember(appliedRows, rowStructure, liveScope, tailOwner) {
        val visitAdmissions = appliedRows.admissions?.forWindow(assistantKeys)
            ?: WorkflowVisualAdmissions(assistantTurns.keys, sentReplyKey)
        if (liveScope != null && tailOwner != null) visitAdmissions.attach(tailOwner, liveScope)
        windowRows.forEachAssistant { turn ->
            val initialScope = visitAdmissions.scope(turn.listKey, initialPositionPending && turn.listKey != sentReplyKey,
                live = turn.listKey == tailAssistant?.listKey &&
                    (turn.status == RunStatus.RUNNING || replyPlayback?.control?.pending(turn) == true))
            initialScope.seedToolPaint { buildList {
                turn.forEachSourceTool { step ->
                    if (step.deliveredFiles.isNotEmpty()) initialScope.claimDelivery(step.renderKey)
                    add(step.renderKey)
                }
            } }
        }
        visitAdmissions
    }
    replyPlayback?.let { playback ->
        tailAssistant?.takeIf(playback.control::matches)?.let { turn ->
            // This composition already supplies playback directly. Only a committed
            // attachment may be used after that control leaves the active tail.
            val scope = workflowAdmissions.scope(turn.listKey, initialPositionPending)
            SideEffect { scope.retainReplyControl(playback.control) }
        }
    }
    val rowViewports = remember(rowStructure) {
        appliedRows.prepareViewports(windowRows) { turn ->
            // A restored reader has one saved list anchor, not a second inner scroll position.
            val restoringAnchor = viewportRestore != null && scrollRequest?.serial != consumedScrollSerial
            StreamingTailViewport(turn.status == RunStatus.RUNNING && followBottom && !restoringAnchor)
        }
    }
    val unboundedTail = remember { StreamingTailViewport(false) }
    val nestedTail = rowViewports[tailOwner] ?: unboundedTail
    // The outer tail may be a notice or pending user while playback still owns
    // an earlier reply. A prepend changes the index but not this motion phase.
    val followHandoff = remember(currentTailKey, tailOwner, nestedTail,
        turns.lastOrNull()?.ownerMessageId, scrollRequest?.serial, touchEpoch) { FollowHandoff() }
    val currentFollowVisit by rememberUpdatedState(remember(followHandoff, resumeFollowEpoch) {
        FollowVisit(resumeFollowEpoch, touchEpoch, followHandoff)
    })
    val reopenedSnapshot = reopenedRunningReply?.takeIf { historyReady && it.listKey == tailAssistant?.listKey }
    val reopenedControl = replyPlayback?.control
    val restoreOnEntry = reopenedSnapshot != null && reopenedControl != null && reopenedControl.matches(reopenedSnapshot) &&
        !reopenedControl.pauseRequested && !reopenedControl.stopped && !reopenedControl.finished
    var interlude by remember(reopenedControl, reopenedSnapshot) { mutableStateOf<ReopenedInterlude?>(null) }
    var reopenBaselineApplied by remember(reopenedControl, reopenedSnapshot) { mutableStateOf(false) }
    // Check the one-shot latch at commit, not in list composition. Setting it
    // must wake the waiting reply, not traverse the list a second time on UP.
    if (restoreOnEntry && reopenedSnapshot != null && reopenedControl != null) {
        val control = reopenedControl
        SideEffect {
            if (!reopenBaselineApplied) {
                // Older reconnect parts already have historical scopes. Only seed the part
                // that shares the live reply's scope, using the snapshot captured on entry.
                val part = if (reconnects.isEmpty()) null else reconnectTailPart(reopenedSnapshot, reconnects)
                val row = part?.turn?.listKey ?: reopenedSnapshot.listKey
                val snapshot = part?.workflow ?: reopenedSnapshot.workflowContent()
                control.workflowScope.restoreWorkflowSnapshot(row, snapshot)
                // A retained child can miss both lifecycle edges. Arm only the
                // existing follower, never reclaim a reader or start a second visit.
                if (alignActivityReturn && followBottom && !currentDragging && !initialPositionPending) {
                    followHandoff.install(resumeFollowEpoch, control.workflowScope.reopenedLayout(row))
                    resumeFollowPending = true
                }
                interlude = ReopenedInterlude.capture(row, snapshot)
                reopenBaselineApplied = true
                val trace = app.daiyu.android.diagnostics.ChatGeometryTrace
                if (trace.active) {
                    val sections = snapshot.presentationSections()
                    trace.sample("workflow_reopen_snapshot",
                        "row" to trace.replayOwnerId(row), "reply" to control.diagnosticId,
                        "scope" to control.workflowScope.diagnosticId, "sections" to sections.size,
                        "visit_epoch" to currentFollowVisit.epoch, "commit_epoch" to resumeFollowEpoch,
                        "layout_armed" to (followHandoff.receivedFor(resumeFollowEpoch) != null),
                        "steps" to snapshot.steps.size, "interlude_candidate" to (interlude != null),
                        "current_tail_content_count" to tailAssistant?.content?.size)
                    sections.forEachIndexed { index, section ->
                        val steps = section.withResolvedTerminalCards().steps
                        val key = workflowSectionKey(row, index)
                        val tools = steps.filterIsInstance<MessageContentUi.Tool>()
                        val reasoning = steps.filterIsInstance<MessageContentUi.Reasoning>()
                        trace.sample("workflow_reopen_section", "row" to trace.replayOwnerId(key),
                            "scope" to control.workflowScope.diagnosticId, "section" to index,
                            "admitted_entries" to control.workflowScope.admittedWorkflowSteps(key, steps),
                            "tools" to tools.size, "completed_tools" to tools.count { it.step.state == WorkStepState.OK },
                            "reasoning" to reasoning.size,
                            "ended_reasoning" to reasoning.count { it.reported.activeSinceNanos == null },
                            "received_body_chars" to control.workflowScope.reopenedBody(key).sumOf { it.text.length })
                    }
                }
            }
        }
    }
    // Long-lived follow and readiness collectors must see the epoch belonging to
    // the current request, not the one in force when the collector was launched.
    val requestTouchEpoch by rememberUpdatedState(remember(scrollRequest?.serial) { touchEpoch })
    val exactNavigationOwnsScroll by rememberUpdatedState(
        (scrollRequest?.messageId != null || scrollRequest?.listKey != null) && touchEpoch == requestTouchEpoch)
    val currentScrollSerial by rememberUpdatedState(scrollRequest?.serial)
    val sendScroll = remember(listState) { SendScrollTrace() }
    SideEffect { sendScroll.begin(userMessageEntrance?.request) }
    val appliedArchivePrefix = remember(listState) { intArrayOf(indexedPrefixSize) }
    SideEffect {
        val previousPrefix = appliedArchivePrefix[0]
        appliedArchivePrefix[0] = indexedPrefixSize
        if (indexedPrefixSize > previousPrefix && !initialPositionPending && !currentRetainingRows &&
            (currentScrollSerial == null || currentScrollSerial == consumedScrollSerial)) {
            val firstIndex = listState.firstVisibleItemIndex
            val anchor = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.index == firstIndex }
            val archived = relocatedArchiveIndex(previousPrefix, indexedPrefixSize, firstIndex, anchor?.key, indexedHistory)
            val target = if (archived >= 0) archived else anchor?.let { row ->
                turns.indexOfFirst { it.listKey == row.key }.takeIf { it >= 0 }?.plus(indexedPrefixSize)
            } ?: -1
            // Explicit relocation stops a fling. Keep ordinary prepends within LazyColumn's
            // local stable-key lookup; the measured row keeps both its offset and velocity.
            val movingByKey = archiveMotion != null && listState.isScrollInProgress &&
                target - firstIndex in 1..ArchiveKeyStep
            if (target >= 0 && target != firstIndex && !movingByKey) {
                // A large prefix can move the existing key beyond the lazy list's local lookup.
                // Relocate that measured row before the next measure can interpret its old index as archive history.
                if (sendScroll.active()) sendScroll.emit("history_attach", "gesture" to touchEpoch,
                    "first_index" to firstIndex, "target_index" to target,
                    "first_offset_px" to listState.firstVisibleItemScrollOffset, "follow" to followBottom)
                listState.requestScrollToItem(target, listState.firstVisibleItemScrollOffset)
            }
        }
    }
    val allowPendingProjection by rememberUpdatedState(scrollRequest?.allowPendingProjection == true)
    var sidebarLandingPending by remember(listState) { mutableStateOf(allowPendingProjection && initialPositionPending) }
    fun sidebarLandingOwnsFollow(): Boolean = sidebarLandingPending && allowPendingProjection &&
        followBottom && touchEpoch == requestTouchEpoch
    fun sidebarLandingAligned(layout: LazyListLayoutInfo): Boolean {
        val tail = layout.visibleItemsInfo.lastOrNull { it.index == currentTailIndex && it.key == currentTailKey }
            ?: return false
        val bottom = layout.viewportEndOffset - maxOf(layout.afterContentPadding, currentOcclusionPx + currentFollowClearancePx)
        return tail.offset.toLong() + tail.size <= bottom + 1L || !listState.canScrollForward
    }
    val workflowTailOwner = if (tailHasWork) tailAssistant?.listKey else null
    val currentWorkflowTailOwner by rememberUpdatedState(workflowTailOwner)
    // Long-lived callbacks read the current membership, not the map from their
    // launch frame. A discarded composition cannot insert into the applied map.
    val nestedStates by remember { mutableStateOf(rowViewports, androidx.compose.runtime.referentialEqualityPolicy()) }
        .apply { value = rowViewports }
    fun projectionReady(turn: ChatTurnUi.Assistant) = nestedStates[turn.listKey]?.receipt?.readyFor(turn) == true
    // The collector outlives a return. Read the live suffix and its layout token
    // at decision time: restoreWorkflowSnapshot installs it in a SideEffect.
    val currentLiveScope by rememberUpdatedState(liveScope)
    val currentLivePart by rememberUpdatedState(tailOwner?.let { reconnectPartsByKey[it]?.parts?.lastOrNull()?.turn?.listKey })
    fun resumeSectionsLaidOut(turn: ChatTurnUi.Assistant): Boolean {
        if (nestedStates[turn.listKey]?.receipt?.laidOutFor(turn) != true) return false
        return currentLiveScope?.reopenedLayout(currentLivePart ?: turn.listKey)?.placementPending != true
    }
    // Between tool calls a live workflow can have no open text stream. Its next
    // section may need viewport space before it can publish a full projection.
    // Use the measured background prefix for placement only, never as a draw receipt.
    val currentActivityWait by rememberUpdatedState(awaitingActivityPage)
    fun resumePlacementReady(tail: ChatTurnUi.Assistant): Boolean {
        if (currentActivityWait?.invoke() == true) return false
        val runningWorkflow = tail.status == RunStatus.RUNNING && !tail.stopRequested &&
            !tail.workflowPrefixSealed && tail.listKey == currentWorkflowTailOwner && tail.workProcess?.running != false
        return if (tail.isStreaming || runningWorkflow) resumeSectionsLaidOut(tail) else projectionReady(tail)
    }
    val currentPlayback by rememberUpdatedState(replyPlayback)
    fun ownsReceivedLayout(visit: FollowVisit, tail: ChatTurnUi.Assistant?): Boolean {
        val received = visit.receivedLayout ?: return false
        val playback = currentPlayback ?: return false
        return resumeFollowPending && tail != null && tail.listKey == currentTailKey &&
            tail.status == RunStatus.RUNNING && !tail.stopRequested && !tail.reasoningStopped &&
            !playback.paused && !playback.control.stopped && !playback.control.finished &&
            currentLiveScope?.reopenedLayout(currentLivePart ?: tail.listKey) === received
    }
    fun revealSettled(turn: ChatTurnUi.Assistant) = nestedStates[turn.listKey]?.receipt?.revealedFor(turn) == true
    val initialQuestionContent = initialPositionPending || resumeFollowPending || !pageActive || !scrollResumed ||
        !presentationActive || retainingRows
    val questionsSeeded = remember(turnSnapshot) { booleanArrayOf(false) }
    // Only a committed seed for these exact viewports AND fixed rows can
    // skip the prefix. Merely publishing while visible is not a seed.
    val prefixSeeded = remember(rowBasis) { booleanArrayOf(false) }
    if (initialQuestionContent) DisposableEffect(turnSnapshot, rowStructure) {
        // Presented question ids only grow within the same viewport. Covering or
        // resuming the same rows again cannot contribute a new question.
        if (!questionsSeeded[0]) {
            val from = if (prefixSeeded[0]) rowBasis.prefix?.size ?: 0 else 0
            windowRows.forEachAssistant(from) { turn ->
                val state = rowViewports.getValue(turn.listKey)
                state.seedQuestions(turn) {
                    turn.forEachSourceTool { step -> state.registerExistingQuestion(step) }
                }
            }
            prefixSeeded[0] = true
            questionsSeeded[0] = true
        }
        onDispose { }
    }
    DisposableEffect(rowBasis, workflowAdmissions) {
        appliedRows.commit(rowBasis, rowViewports, workflowAdmissions)
        onDispose { }
    }
    var historyGestureObserved by remember { mutableStateOf(false) }
    val currentNestedTail by rememberUpdatedState(nestedTail)
    val detachedBody = remember(listState, tailOwner, nestedTail, lifecycle) { derivedStateOf(androidx.compose.runtime.structuralEqualityPolicy()) {
        if (followBottom || !presentationActive || !pageActive || !scrollResumed || initialPositionPending || currentRetainingRows) false
        else {
            val layout = listState.layoutInfo
            val row = layout.visibleItemsInfo.firstOrNull { it.key == tailOwner }
            val bottom = layout.viewportEndOffset - currentOcclusionPx
            layout.visibleItemsInfo.isNotEmpty() && (row == null || row.offset >= bottom ||
                row.offset + row.size > bottom + 1 || nestedTail.bounded && nestedTail.scrollOffset + 1 < nestedTail.maxOffset)
        }
    } }
    SideEffect {
        if (app.daiyu.android.diagnostics.ChatGeometryTrace.active)
            app.daiyu.android.diagnostics.ChatGeometryTrace.record("reply_detached_state",
                "detached" to detachedBody.value, "follow" to followBottom,
                "page_active" to pageActive, "presentation_active" to presentationActive,
                "resumed" to scrollResumed, "initial" to initialPositionPending, "retained" to retainingRows,
                "matched" to (tailAssistant != null && replyPlayback?.control?.matches(tailAssistant) == true),
                "pending" to (tailAssistant != null && replyPlayback?.control?.pending(tailAssistant) == true),
                "paused" to replyPlayback?.paused, "finished" to replyPlayback?.control?.finished,
                "bounded" to nestedTail.bounded)
    }
    // A stationary live reply may never draw again until a touch changes cursor ownership.
    // Read the latest publication on a wall-time delay, not a frame or a per-chunk effect.
    val runningReply = tailAssistant?.takeIf { it.status == RunStatus.RUNNING && pageActive &&
        scrollResumed && presentationActive && !retainingRows && ChatGeometryTrace.active }
    val runningProbe by rememberUpdatedState<(String) -> Unit> { phase ->
        if (runningReply != null && ChatGeometryTrace.active) androidx.compose.runtime.snapshots.Snapshot.withoutReadObservation {
            val layout = listState.layoutInfo
            val item = layout.visibleItemsInfo.firstOrNull { it.key == runningReply.listKey }
            val bottom = layout.viewportEndOffset - currentOcclusionPx
            val control = replyPlayback?.control?.takeIf { it.matches(runningReply) }
            ChatGeometryTrace.sample("reply_running_viewport", "reply" to control?.diagnosticId,
                "row" to ChatGeometryTrace.replayOwnerId(runningReply.listKey), "phase" to phase,
                "gesture" to touchEpoch, "resume_epoch" to resumeFollowEpoch,
                "ui_text_chars" to runningReply.diagnosticTextLength(), "streaming" to runningReply.isStreaming,
                "work_running" to runningReply.workProcess?.running, "paused" to replyPlayback?.paused,
                "finished" to control?.finished, "stopped" to control?.stopped, "pending" to control?.pending(runningReply),
                "initial_pending" to initialPositionPending, "resume_pending" to resumeFollowPending,
                "follow" to followBottom, "detached" to detachedBody.value, "dragging" to currentDragging,
                "scrolling" to listState.isScrollInProgress, "can_scroll" to listState.canScrollForward,
                "projected" to projectionReady(runningReply), "settled" to revealSettled(runningReply),
                "typing_pending" to nestedTail.textClearance.typingPending, "clearance_held" to nestedTail.textClearance.held,
                "item_height_px" to item?.size, "below_edge_px" to item?.let { it.offset + it.size - bottom },
                "clearance_px" to currentFollowClearancePx, "inner_remaining_px" to (nestedTail.maxOffset - nestedTail.scrollOffset))
            control?.traceBodyProgress(phase, touchEpoch, running = true)
        }
    }
    if (runningReply != null) LaunchedEffect(replyPlayback?.control, runningReply.listKey, resumeFollowEpoch) {
        while (ChatGeometryTrace.active) {
            kotlinx.coroutines.delay(1_000L)
            runningProbe("timer")
        }
    }
    // Native recovery frames end quickly on high-refresh displays. Sample even if no new draw
    // arrives, and capture the last state before a touch can change cursor ownership.
    val terminalProbe by rememberUpdatedState<(String) -> Unit> { phase ->
        if (ChatGeometryTrace.active && pageActive && scrollResumed && presentationActive && !currentRetainingRows &&
            tailAssistant?.status == RunStatus.COMPLETED && replyPlayback != null &&
            replyPlayback.control.needsComposerControls(tailAssistant)) {
            val control = replyPlayback.control
            val layout = listState.layoutInfo
            val item = layout.visibleItemsInfo.firstOrNull { it.key == tailAssistant.listKey }
            val bottom = layout.viewportEndOffset - currentOcclusionPx
            ChatGeometryTrace.sample("reply_terminal_viewport", "reply" to control.diagnosticId,
                "row" to ChatGeometryTrace.replayOwnerId(tailAssistant.listKey), "phase" to phase,
                "gesture" to touchEpoch, "resume_epoch" to resumeFollowEpoch, "resume_pending" to resumeFollowPending,
                "ui_text_chars" to tailAssistant.diagnosticTextLength(),
                "follow" to followBottom, "detached" to detachedBody.value, "paused" to replyPlayback.paused,
                "projected" to projectionReady(tailAssistant), "settled" to revealSettled(tailAssistant),
                "typing_pending" to nestedTail.textClearance.typingPending, "clearance_held" to nestedTail.textClearance.held,
                "item_height_px" to item?.size, "below_edge_px" to item?.let { it.offset + it.size - bottom },
                "inner_remaining_px" to (nestedTail.maxOffset - nestedTail.scrollOffset))
            control.traceTerminalBody(phase, touchEpoch)
        }
    }
    if (tailAssistant?.status == RunStatus.COMPLETED && tailOwner != null && replyPlayback != null &&
        pageActive && scrollResumed && presentationActive && !retainingRows) {
        LaunchedEffect(replyPlayback.control, tailOwner, resumeFollowEpoch) {
            fun pending() = ChatGeometryTrace.active && currentAssistants[tailOwner]?.let { row ->
                row.status == RunStatus.COMPLETED && replyPlayback.control.needsComposerControls(row)
            } == true
            if (!pending()) return@LaunchedEffect
            for (interval in listOf(200L, 600L, 1200L, 2000L)) {
                kotlinx.coroutines.delay(interval)
                if (!pending()) break
                terminalProbe("timer")
            }
        }
    }
    // The retained foreground row can still recompose while the Activity is paused.
    // Give the same tail cursor to exactly one owner in either detached mode.
    // Local function references compare equal across row changes even when they
    // capture different derived states. Keep layout out of the Activity callback.
    val activityBackground = {
        (!scrollResumed || !pageInputOwned || !pageActive || !presentationActive) && !currentRetainingRows &&
            tailOwner?.let { actions.readBackgroundReply(it) } != null
    }
    // While covered, the reader tracks each selected stream revision. Only the
    // background collector needs those revisions; rows need the ownership edge.
    val backgroundForRow by rememberUpdatedState(activityBackground)
    val rowDetached by remember(detachedBody) {
        derivedStateOf(androidx.compose.runtime.structuralEqualityPolicy()) {
            detachedBody.value || backgroundForRow()
        }
    }
    fun detachedReplyOwnsCursor() = rowDetached
    if (tailAssistant != null && replyPlayback != null && replyPlayback.control.matches(tailAssistant)) {
        // Do not hold the visible frontier. Require an actual vertical gesture
        // plus a viewport of unread space in a mounted tail, or a whole item
        // between the clip and the unmounted reply. !follow alone is not enough.
        val reading = rememberHistoryReading(tailAssistant) {
            if (exploration || !pageInputOwned || !historyGestureObserved || !detachedBody.value ||
                revisionExit != null || regeneration != null || submissionPreview != null ||
                replyPlayback.paused || replyPlayback.control.stopped ||
                replyPlayback.control.finished || tailAssistant.status != RunStatus.RUNNING ||
                !(listState.isScrollInProgress || currentNestedTail.scroller?.isScrollInProgress == true)) false
            else {
                val layout = listState.layoutInfo
                val height = layout.viewportSize.height
                val row = layout.visibleItemsInfo.firstOrNull { it.key == tailAssistant.listKey }
                height > 0 && layout.totalItemsCount == tailIndex + 1 && currentTailKey == tailAssistant.listKey &&
                    (if (row != null) {
                        row.offset.toLong() + row.size - layout.viewportEndOffset >= height ||
                            currentNestedTail.bounded && currentNestedTail.maxOffset - currentNestedTail.scrollOffset >= height
                    } else (layout.visibleItemsInfo.lastOrNull()?.index ?: Int.MAX_VALUE) < tailIndex - 1)
            }
        }
        // A lazy row can disappear while the Activity is still resumed. The same retained
        // lane must advance the entire workflow, not just visible answer/reasoning glyphs.
        BackgroundReplyBody(tailAssistant.listKey, replyPlayback, workflowAdmissions.scope(tailAssistant.listKey, false),
            revealResetEpoch, background = activityBackground,
            read = { key ->
                if (activityBackground()) actions.readBackgroundReply(key)
                else if (detachedBody.value) currentAssistants[key]?.takeIf { !it.stopRequested &&
                    (it.status == RunStatus.RUNNING || it.status == RunStatus.COMPLETED) }?.let { shown ->
                    if (reading != null && reading.tail === shown) reading.latest ?: shown else shown
                }
                else null
            },
            onAdvance = { key, reasoning ->
                if (activityBackground()) actions.onBackgroundTextAdvance(key, reasoning)
                else if (detachedBody.value) {
                    HapticTrace.mark(HC.DETACHED_ADVANCE)
                    if (tailAssistant.status == RunStatus.RUNNING) actions.onVisibleTextAdvance(key)
                    else if (replyPlayback.control.permitsTerminalFeedback(tailAssistant)) actions.onTerminalTextAdvance(key)
                    else HapticTrace.mark(HC.TERMINAL_GATE)
                }
            },
            viewportDetached = { detachedBody.value },
            requestComplete = tailAssistant.listKey in actions.replyAdmissionKeys,
            readInterlude = { interlude },
            livePart = { current ->
                if (reconnects.isEmpty()) null
                else if (assistantTurns[current.listKey] == current) reconnectPartsByKey[current.listKey]?.parts?.lastOrNull()
                else reconnectTailPart(current, reconnects)
            })
    }
    val assistantOwnerKey by rememberUpdatedState(tailOwner)
    val turnKeys = windowRows.keys
    val clearanceLayout = remember(listState) { FollowClearanceLayout() }
    fun traceSendScroll(phase: String, velocity: Float? = null, consumed: Float? = null) {
        if (!sendScroll.active()) return
        androidx.compose.runtime.snapshots.Snapshot.withoutReadObservation {
            val inner = currentNestedTail
            val layout = listState.layoutInfo
            val last = layout.visibleItemsInfo.lastOrNull { it.key == currentTailKey }
            val pending = currentScrollSerial != null && currentScrollSerial != consumedScrollSerial
            if (phase == "draw" && !sendScroll.changedDraw(followBottom, listState.canScrollForward,
                    last != null, inner.bounded && inner.scrollOffset + 1f < inner.maxOffset,
                    pending, listState.isScrollInProgress)) return@withoutReadObservation
            sendScroll.emit(phase, "gesture" to touchEpoch, "serial" to currentScrollSerial,
                "request_pending" to pending, "initial" to initialPositionPending,
                "follow" to followBottom, "dragging" to currentDragging, "scrolling" to listState.isScrollInProgress,
                "pointer_dy_px" to handoffPointer.totalY.takeIf { handoffPointer.epoch == touchEpoch },
                "velocity_y_px_s" to velocity, "consumed_velocity_y_px_s" to consumed,
                "first_index" to listState.firstVisibleItemIndex, "first_offset_px" to listState.firstVisibleItemScrollOffset,
                "first_owner" to ChatGeometryTrace.replayOwnerId(layout.visibleItemsInfo.firstOrNull()?.key as? String),
                "tail_owner" to ChatGeometryTrace.replayOwnerId(currentTailKey), "tail_index" to currentTailIndex,
                "tail_overflow_px" to last?.let { it.offset + it.size + layout.afterContentPadding - layout.viewportEndOffset },
                "can_forward" to listState.canScrollForward, "can_backward" to listState.canScrollBackward,
                "inner_bounded" to inner.bounded, "inner_remaining_px" to (inner.maxOffset - inner.scrollOffset),
                "inner_scrolling" to inner.scroller?.isScrollInProgress, "migrating" to inner.migrating,
                "bottom_padding_px" to layout.afterContentPadding, "occlusion_px" to currentOcclusionPx,
                "follow_sum_px" to clearanceLayout.tracedFollowPx, "restore_sum_px" to clearanceLayout.tracedRestorePx)
        }
    }
    DisposableEffect(clearanceLayout) {
        clearanceLayout.active = true
        onDispose {
            clearanceLayout.active = false
            clearanceLayout.remeasurement = null
        }
    }
    val topEdge = remember(listState) {
        ChatTopEdgeTrace(listState, handoffPointer, { clearanceLayout.coordinates }, { currentNestedTail })
    }
    val chatView = LocalView.current
    val currentRevisionExit by rememberUpdatedState(revisionExit)
    DisposableEffect(chatView, listState, replacementSpace) {
        val observer = chatView.viewTreeObserver
        val listener = android.view.ViewTreeObserver.OnPreDrawListener {
            if (replacementSpace.anchorKey != null && !listState.isScrollInProgress && currentRevisionExit == null) {
                val currentKey = currentTurns.firstOrNull { it.id == replacementSpace.anchorMessageId }?.listKey
                    ?: replacementSpace.anchorKey
                val anchor = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == currentKey }
                val offset = replacementSpace.anchorOffset
                if (anchor != null && offset != null && abs(anchor.offset - offset) > 1)
                    listState.dispatchRawDelta((anchor.offset - offset).toFloat())
            }
            if (!replacementSpace.holding && currentRevisionExit == null) replacementSpace.clearAnchor()
            true
        }
        observer.addOnPreDrawListener(listener)
        onDispose { if (observer.isAlive) observer.removeOnPreDrawListener(listener) }
    }
    val disclosureViewport = remember(listState) {
        WorkflowDisclosureViewport(
            follows = { followBottom && !currentDragging },
            bounds = {
                clearanceLayout.coordinates?.takeIf { it.isAttached }?.let {
                    val origin = it.positionInWindow()
                    androidx.compose.ui.geometry.Rect(origin.x, origin.y,
                        origin.x + it.size.width, origin.y + (it.size.height - currentOcclusionPx - currentFollowClearancePx).coerceAtLeast(0))
                }
            },
            resumeFollow = { if (pageActive && scrollResumed && !currentDragging) {
                followBottom = true
                traceSendScroll("disclosure_resume")
            } },
            canAnchor = { pageActive && scrollResumed && !currentDragging && !initialPositionPending && !currentRetainingRows && !currentNestedTail.migrating &&
                (currentScrollSerial == null || currentScrollSerial == consumedScrollSerial) && !exactNavigationOwnsScroll },
            anchorClearance = { itemKey, terminalHandoff ->
                val viewport = nestedStates[itemKey]
                val list = clearanceLayout.coordinates?.takeIf { it.isAttached }
                val placed = viewport?.viewportCoordinates?.takeIf { it.isAttached }
                val nominalHeight = (list?.size?.height ?: 0) - currentOcclusionPx -
                    currentFollowClearancePx - (11f * currentDensity).roundToInt()
                if (itemKey != assistantOwnerKey || itemKey != currentTailKey || !followBottom || currentDragging ||
                    !pageActive || !scrollResumed || initialPositionPending || currentRetainingRows ||
                    exactNavigationOwnsScroll || currentOcclusionPx <= 0 || viewport == null || !viewport.bounded ||
                    viewport.migrating || nominalHeight <= 0 || viewport.contentHeight <= 0 || list == null || placed == null ||
                    viewport.contentHeight > nominalHeight && !terminalHandoff ||
                    currentScrollSerial != consumedScrollSerial && currentScrollSerial != null) null
                else {
                    val overflow = list.localPositionOf(placed, Offset.Zero).y + viewport.contentHeight -
                        viewport.scrollOffset.roundToInt() - (list.size.height - currentOcclusionPx - currentFollowClearancePx)
                    overflow.takeIf { viewport.contentHeight <= nominalHeight || it > 0f }
                }
            },
            output = { itemKey ->
                currentAssistants[itemKey]?.let { turn ->
                    listOf(currentTailKey, turn.status, turn.finalText,
                        turn.content.filterIsInstance<MessageContentUi.Text>(), turn.finalContent, turn.leadingContent,
                        turn.workflowDisclosureToolOutput())
                }
            },
            outputPending = { itemKey -> nestedStates[itemKey]?.textClearance?.typingPending == true },
            protectsTerminalReveal = { itemKey ->
                val turn = currentAssistants[itemKey]
                itemKey == currentTailKey && followBottom && turn != null &&
                    turn.status != RunStatus.RUNNING && !turn.isStreaming && projectionReady(turn) &&
                    !revealSettled(turn) && nestedStates[itemKey]?.textClearance?.typingPending == true
            },
            awaitsTerminalPaint = { itemKey ->
                val turn = currentAssistants[itemKey]
                val playback = currentPlayback
                itemKey == currentTailKey && followBottom && !resumeFollowPending && !holdingReplacement &&
                    currentRevisionExit == null && turn != null && turn.status == RunStatus.COMPLETED && !turn.isStreaming &&
                    !turn.stopRequested && !turn.reasoningStopped && !turn.workflowPrefixSealed &&
                    playback?.paused != true && playback?.control?.stopped != true && turn.hasBodyTextActions() &&
                    projectionReady(turn) && !revealSettled(turn)
            },
            protectsLiveHandoff = { itemKey ->
                val turn = currentAssistants[itemKey]
                val playback = currentPlayback
                itemKey == currentTailKey && itemKey == currentWorkflowTailOwner && followBottom &&
                    !resumeFollowPending && !holdingReplacement && currentRevisionExit == null &&
                    turn != null && turn.status == RunStatus.RUNNING && turn.isStreaming &&
                    !turn.stopRequested && !turn.reasoningStopped && !turn.workflowPrefixSealed &&
                    playback?.paused != true && playback?.control?.stopped != true &&
                    turn.hasBodyTextActions() && !revealSettled(turn)
            },
            atSettledTailEnd = { itemKey, automatic ->
                val tail = currentAssistants[itemKey]
                val inner = nestedStates[itemKey]
                val layout = listState.layoutInfo
                val last = layout.visibleItemsInfo.lastOrNull()
                itemKey == currentTailKey && followBottom && !currentDragging &&
                    tail != null && tail.status != RunStatus.RUNNING && !tail.isStreaming &&
                    inner != null && !inner.migrating && !inner.textClearance.typingPending &&
                    !listState.canScrollForward && last != null && last.key == itemKey &&
                    last.index == currentTailIndex && last.index == layout.totalItemsCount - 1 &&
                    last.size > 0 && last.size == inner.contentHeight &&
                    (!inner.bounded || inner.scrollOffset >= inner.maxOffset - .5f ||
                        automatic && inner.followCatchup && !resumeFollowPending && !holdingReplacement &&
                        currentRevisionExit == null && !exactNavigationOwnsScroll && currentOcclusionPx > 0 &&
                        tail.status == RunStatus.COMPLETED && tail.hasBodyTextActions() &&
                        !tail.stopRequested && !tail.reasoningStopped && !tail.workflowPrefixSealed &&
                        currentPlayback?.paused != true && currentPlayback?.control?.stopped != true &&
                        projectionReady(tail) && revealSettled(tail) && run {
                            val list = clearanceLayout.coordinates
                            val placed = inner.viewportCoordinates
                            list != null && list.isAttached && placed != null && placed.isAttached &&
                                closedBodyAtPhysicalEnd(automatic, inner.followCatchup, inner.contentHeight,
                                    placed.size.height, inner.viewportOffset, inner.scrollOffset.roundToInt(),
                                    list.localPositionOf(placed, Offset.Zero).y,
                                    list.size.height - currentOcclusionPx - currentFollowClearancePx)
                        })
            },
            detachFollow = { followBottom = false; wasDragged = false },
            correctAnchor = { itemKey, remaining ->
                var consumed = 0f
                val trace = app.daiyu.android.diagnostics.ChatGeometryTrace.active
                val nestedBefore = if (trace) nestedStates[itemKey] else null
                val correctionId = if (trace) app.daiyu.android.diagnostics.ChatGeometryTrace.newId() else 0L
                val correctionStarted = if (trace) System.nanoTime() else 0L
                val eligible = clearanceLayout.active && !clearanceLayout.correcting && nestedStates[itemKey]?.migrating != true
                if (trace) app.daiyu.android.diagnostics.ChatGeometryTrace.sample("list_anchor_correction",
                    "phase" to "begin", "correction" to correctionId, "eligible" to eligible,
                    "list_active" to clearanceLayout.active, "already_correcting" to clearanceLayout.correcting,
                    "migrating" to (nestedBefore?.migrating == true),
                    "scroll_serial_current" to (currentScrollSerial == null || currentScrollSerial == consumedScrollSerial),
                    "follow_bottom" to followBottom, "dragging" to currentDragging, "page_active" to pageActive,
                    "scroll_resumed" to scrollResumed, "safe_occlusion_px" to currentOcclusionPx,
                    "follow_clearance_px" to currentFollowClearancePx,
                    "nested_scroll_offset_px" to nestedBefore?.scrollOffset,
                    "nested_viewport_offset_px" to nestedBefore?.viewportOffset,
                    "nested_content_height_px" to nestedBefore?.contentHeight,
                    "nested_max_offset_px" to nestedBefore?.maxOffset,
                    "nested_bounded" to nestedBefore?.bounded,
                    "nested_catchup" to nestedBefore?.followCatchup)
                if (eligible) {
                    clearanceLayout.correcting = true
                    try {
                        val viewport = nestedStates[itemKey]
                        val beforeMeasureStarted = if (trace) System.nanoTime() else 0L
                        // Finish pending item measurement before sampling its physical anchor.
                        clearanceLayout.remeasurement?.forceRemeasure()
                        val measuredItem = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == itemKey }
                        if (viewport != null && measuredItem != null && measuredItem.size != viewport.contentHeight) {
                            androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
                            viewport.remeasurement?.forceRemeasure()
                            listState.requestScrollToItem(listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset)
                            androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
                            clearanceLayout.remeasurement?.forceRemeasure()
                        }
                        val beforeMeasureNs = if (trace) System.nanoTime() - beforeMeasureStarted else 0L

                        val remainingStarted = if (trace) System.nanoTime() else 0L
                        val delta = remaining()
                        val remainingNs = if (trace) System.nanoTime() - remainingStarted else 0L
                        // Move the reading window with its content; an inner offset would clip the headers at its old top.
                        val beforeLayout = listState.layoutInfo
                        val before = beforeLayout.visibleItemsInfo.firstOrNull { it.key == itemKey }
                        val canScrollForwardBefore = if (trace) listState.canScrollForward else false
                        val canScrollBackwardBefore = if (trace) listState.canScrollBackward else false

                        val dispatchStarted = if (trace) System.nanoTime() else 0L
                        if (abs(delta) > .5f) consumed = listState.dispatchRawDelta(delta)
                        val dispatchNs = if (trace) System.nanoTime() - dispatchStarted else 0L
                        // Snapshot immediately after dispatch: the next forced remeasure may change these values.
                        val canScrollForwardAfterDispatch = if (trace) listState.canScrollForward else false
                        val canScrollBackwardAfterDispatch = if (trace) listState.canScrollBackward else false

                        val afterMeasureStarted = if (trace) System.nanoTime() else 0L
                        if (abs(consumed) > .5f) clearanceLayout.remeasurement?.forceRemeasure()
                        val afterMeasureNs = if (trace) System.nanoTime() - afterMeasureStarted else 0L
                        val afterLayout = listState.layoutInfo
                        val after = afterLayout.visibleItemsInfo.firstOrNull { it.key == itemKey }
                        val canScrollForwardAfterMeasure = if (trace) listState.canScrollForward else false
                        val canScrollBackwardAfterMeasure = if (trace) listState.canScrollBackward else false
                        viewport?.anchorCorrection = "delta=$delta consumed=$consumed before=${before?.offset}/${before?.size} after=${after?.offset}/${after?.size}"
                        if (trace) app.daiyu.android.diagnostics.ChatGeometryTrace.sample("list_anchor_correction",
                            "phase" to "complete", "correction" to correctionId,
                            "elapsed_ns" to (System.nanoTime() - correctionStarted),
                            "force_remeasure_before_ns" to beforeMeasureNs, "remaining_geometry_ns" to remainingNs,
                            "dispatch_raw_delta_ns" to dispatchNs, "force_remeasure_after_ns" to afterMeasureNs,
                            "requested_delta_px" to delta, "consumed_delta_px" to consumed,
                            "unconsumed_delta_px" to (delta - consumed),
                            "before_item_offset_px" to before?.offset, "before_item_size_px" to before?.size,
                            "after_item_offset_px" to after?.offset, "after_item_size_px" to after?.size,
                            "item_offset_change_px" to if (before != null && after != null) after.offset - before.offset else null,
                            "item_size_change_px" to if (before != null && after != null) after.size - before.size else null,
                            "before_viewport_start_px" to beforeLayout.viewportStartOffset,
                            "before_viewport_end_px" to beforeLayout.viewportEndOffset,
                            "after_viewport_start_px" to afterLayout.viewportStartOffset,
                            "after_viewport_end_px" to afterLayout.viewportEndOffset,
                            "before_can_scroll_forward" to canScrollForwardBefore,
                            "before_can_scroll_backward" to canScrollBackwardBefore,
                            "after_dispatch_can_scroll_forward" to canScrollForwardAfterDispatch,
                            "after_dispatch_can_scroll_backward" to canScrollBackwardAfterDispatch,
                            "after_measure_can_scroll_forward" to canScrollForwardAfterMeasure,
                            "after_measure_can_scroll_backward" to canScrollBackwardAfterMeasure,
                            "nested_scroll_offset_px" to viewport?.scrollOffset,
                            "nested_viewport_offset_px" to viewport?.viewportOffset,
                            "nested_content_height_px" to viewport?.contentHeight,
                            "nested_max_offset_px" to viewport?.maxOffset)
                    } finally {
                        clearanceLayout.correcting = false

                    }
                } else if (trace) app.daiyu.android.diagnostics.ChatGeometryTrace.sample("list_anchor_correction",
                    "phase" to "skipped", "correction" to correctionId,
                    "list_active" to clearanceLayout.active, "already_correcting" to clearanceLayout.correcting,
                    "migrating" to (nestedBefore?.migrating == true),
                    "elapsed_ns" to (System.nanoTime() - correctionStarted))
                consumed
            },
        )
    }
    val compressionBounds = remember(listState) { mutableSetOf<CompressionBoundaryTrace>() }
    DisposableEffect(chatView, disclosureViewport) {
        // Run outside positioned callbacks; correction may synchronously remeasure the list.
        val observer = chatView.viewTreeObserver
        val sealedEdge = SealedReadingEdge()
        var lastPrefix = -1
        var lastTotal = -1
        val listener = android.view.ViewTreeObserver.OnPreDrawListener {
            disclosureViewport.correctBeforeDraw()
            val edgeMeasure = clearanceLayout.remeasurement
            if (edgeMeasure != null && !followBottom && touchEpoch > 0 && pageActive && scrollResumed &&
                presentationActive && !initialPositionPending && !currentRetainingRows && !exactNavigationOwnsScroll &&
                !currentNestedTail.migrating && !clearanceLayout.correcting && disclosureViewport.active == null &&
                currentRevisionExit == null && (currentScrollSerial == null || currentScrollSerial == consumedScrollSerial)) {
                sealedEdge.beforeDraw(listState, touchEpoch, edgeMeasure, currentAssistants, ::projectionReady)
            } else sealedEdge.clear()
            if (pageActive && presentationActive) {
                // A wider live tail can replace already painted archive rows in place.
                // Give newly live, completed replies one layout pass before that draw.
                // No scroll mutation, delay, or repeated work on ordinary fling frames.
                val prefix = currentHistoryPrefix
                val layout = listState.layoutInfo
                val prior = lastPrefix
                val swapped = prior > prefix && lastTotal == layout.totalItemsCount
                lastPrefix = prefix
                lastTotal = layout.totalItemsCount
                if (swapped && currentIndexedHistory?.preview == false && layout.visibleItemsInfo.any { item ->
                        item.index in prefix until prior && currentAssistants[item.key]?.let { row ->
                            !row.isStreaming && row.status == RunStatus.COMPLETED && !projectionReady(row)
                        } == true
                    }) {
                    clearanceLayout.remeasurement?.forceRemeasure()
                }
                topEdge.beforeDraw()
                ChatPageHostProbe.sampleList?.invoke(listState, currentHistoryPrefix, currentIndexedHistory,
                    currentTurns, visibleTop(listState.layoutInfo), listState.layoutInfo.viewportEndOffset - currentOcclusionPx, -1, false)
            }
            if (compressionBounds.isNotEmpty() && ChatGeometryTrace.active && pageActive && presentationActive) {
                val list = clearanceLayout.coordinates?.takeIf { it.isAttached }
                if (list != null) compressionBounds.forEach { boundary ->
                    boundary.sample(list, listState.layoutInfo, nestedStates, disclosureViewport.traceTraversal,
                        disclosureViewport.gesture, followBottom)
                }
            }
            true
        }
        observer.addOnPreDrawListener(listener)
        onDispose {
            if (observer.isAlive) observer.removeOnPreDrawListener(listener)
            else chatView.viewTreeObserver.removeOnPreDrawListener(listener)
        }
    }
    LaunchedEffect(disclosureViewport) {
        snapshotFlow { disclosureViewport.active?.let { it to it.outputChanged() } }
            .collect { state -> if (state?.second == true) state.first.releaseForOutput() }
    }
    fun canFollowBottom(): Boolean =
        currentRevisionExit == null && !currentRetainingRows && !holdingReplacement && !initialPositionPending && pageActive && scrollResumed && followBottom && !currentDragging && currentTailIndex >= 0 &&
            (currentScrollSerial == null || currentScrollSerial == consumedScrollSerial) && !currentNestedTail.migrating && disclosureViewport.active == null

    fun ownsFollowVisit(visit: FollowVisit) = currentFollowVisit === visit && visit.epoch == resumeFollowEpoch &&
        visit.gesture == touchEpoch && canFollowBottom()

    // Run after layout, outside placement callbacks, but before a displaced frame is drawn.
    val historyAnchor = if (scrollRequest?.bottomAlignRecentWindow == true && scrollRequest.followBottom &&
        touchEpoch == requestTouchEpoch && !exactNavigationOwnsScroll) {
        val anchor = remember(listState, scrollRequest.serial, currentTailKey, currentTailIndex) { SidebarHistoryAnchor() }
        DisposableEffect(chatView, anchor) {
            val observer = chatView.viewTreeObserver
            val listener = android.view.ViewTreeObserver.OnPreDrawListener {
                val tail = currentTailKey
                if (tail != null && tail == currentTurns.lastOrNull()?.listKey && presentationActive &&
                    touchEpoch == requestTouchEpoch && !exactNavigationOwnsScroll && canFollowBottom() &&
                    !listState.isScrollInProgress) {
                    val measure = clearanceLayout.remeasurement
                    val first = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.index == listState.firstVisibleItemIndex }
                    val earlier = first?.let { currentAssistants[it.key] }
                    // Resolve pending historical layout before sampling the old row height.
                    // Never force a pass for typing, or an already settled history row.
                    if (earlier != null && earlier.listKey != tail && earlier.status != RunStatus.RUNNING &&
                        !earlier.isStreaming && !projectionReady(earlier)) measure?.forceRemeasure()
                    anchor.correctBeforeDraw(listState, currentTailIndex, tail, measure)
                } else anchor.clear()
                true
            }
            observer.addOnPreDrawListener(listener)
            onDispose {
                if (observer.isAlive) observer.removeOnPreDrawListener(listener)
                else chatView.viewTreeObserver.removeOnPreDrawListener(listener)
            }
        }
        anchor
    } else null

    // Read the last applied preview once, before SideEffect publishes the full index.
    // The existing sidebar gate drops this immediately on touch or explicit navigation.
    val promotedFloor = if (historyAnchor != null && archiveMotion != null && indexedHistory != null &&
        !indexedHistory.preview && followBottom) {
        val tail = currentTailKey
        remember(archiveMotion, indexedHistory, indexedPrefixSize, tail, density) {
            Snapshot.withoutReadObservation {
                if (canFollowBottom()) archiveMotion.promotedRow(indexedHistory, indexedPrefixSize, tail, density.archiveExtraPx()) else null
            }
        }
    } else null

    // A direct prepend can also remount the *live* tail without a preview. Its sections
    // may be incomplete for one measure. Preserve the aligned body inside the viewport:
    // padding only the lazy item would still clamp the inner scroll and move the ink.
    val liveBodyModifier = if (historyAnchor != null && archiveMotion != null && followBottom &&
        tailAssistant != null && tailAssistant.status == RunStatus.RUNNING && tailAssistant.listKey == currentTailKey) {
        remember(archiveMotion, indexedPrefixSize, tailSnapshot, density, currentTailIndex) {
            Snapshot.withoutReadObservation {
                val layout = listState.layoutInfo
                val last = layout.visibleItemsInfo.lastOrNull()
                val shift = indexedPrefixSize - archiveMotion.shown
                if (shift > 0 && canFollowBottom() && !handoffPointer.pressed && !listState.isScrollInProgress &&
                    last != null && last.index == layout.totalItemsCount - 1 && last.index + shift == tailIndex &&
                    last.key == tailAssistant.listKey && last.offset + last.size == layout.viewportEndOffset - layout.afterContentPadding &&
                    nestedTail.bounded && nestedTail.paintHeight == last.size && projectionReady(tailAssistant)) {
                    ArchiveRowFloor(tailIndex, last.size).applyTo(Modifier, alignBottom = true)
                } else Modifier
            }
        }
    } else Modifier

    // Expanding the recent window can split a single indexed item into several live rows.
    // Its first key may survive, but its old pixel offset is no longer a stable anchor. Use
    // the already aligned last row for this measure, not a correction after the next draw.
    if (scrollRequest?.bottomAlignRecentWindow == true && scrollRequest.followBottom) {
        val appliedTurnCount = remember(listState, scrollRequest.serial) { intArrayOf(turns.size) }
        SideEffect {
            val expanded = turns.size > appliedTurnCount[0]
            appliedTurnCount[0] = turns.size
            if (expanded && touchEpoch == requestTouchEpoch && !exactNavigationOwnsScroll &&
                canFollowBottom() && !listState.isScrollInProgress && currentTailKey == turns.lastOrNull()?.listKey) {
                val layout = listState.layoutInfo
                val last = layout.visibleItemsInfo.lastOrNull()
                if (last != null && last.index == layout.totalItemsCount - 1 && last.key == currentTailKey &&
                    last.offset + last.size + layout.afterContentPadding == layout.viewportEndOffset) {
                    traceSendScroll("history_expand")
                    listState.requestScrollToItem(tailIndex, Int.MAX_VALUE / 4)
                }
            }
        }
    }

    SideEffect {
        disclosureViewport.diagnostics = {
            val layout = listState.layoutInfo
            val state = currentNestedTail
            val item = layout.visibleItemsInfo.firstOrNull { it.key == currentTailKey }
            val viewport = state.viewportCoordinates?.takeIf { it.isAttached }
            val list = clearanceLayout.coordinates?.takeIf { it.isAttached }
            val actual = if (viewport != null && list != null) list.localPositionOf(viewport, Offset.Zero).y else null
            val tail = currentTurns.lastOrNull() as? ChatTurnUi.Assistant
            "follow=$followBottom canFollow=${canFollowBottom()} dragging=$currentDragging initial=$initialPositionPending" +
                " retained=$currentRetainingRows resumed=$scrollResumed page=$pageActive exact=$exactNavigationOwnsScroll" +
                " replacement=$holdingReplacement scrollPending=${currentScrollSerial != null && currentScrollSerial != consumedScrollSerial}" +
                " disclosureAnchored=${disclosureViewport.active != null} tailPresent=${currentTailIndex >= 0}" +
                " bounded=${state.bounded} migrating=${state.migrating} catchup=${state.followCatchup}" +
                " a=${state.scrollOffset} q=${state.viewportOffset} H=${state.contentHeight} max=${state.maxOffset}" +
                " item=${item?.offset}/${item?.size} origin=${state.itemOrigin} actual=$actual viewport=${viewport?.size?.height}" +
                " list=${layout.viewportStartOffset}/${layout.viewportEndOffset} size=${layout.viewportSize.height} padding=${layout.afterContentPadding}" +
                " occlusion=$currentOcclusionPx clearance=$currentFollowClearancePx ready=${tail == null || projectionReady(tail)}" +
                " revealed=${tail == null || revealSettled(tail)} resumePending=$resumeFollowPending" +
                " motion=${state.followDiagnostic} sync=${state.clearanceDiagnostic} correction=${state.anchorCorrection}"
        }
    }
    fun finishResumeFollow(reason: String) {
        if (resumeFollowPending && app.daiyu.android.diagnostics.ChatGeometryTrace.active) {
            androidx.compose.runtime.snapshots.Snapshot.withoutReadObservation {
                val layout = listState.layoutInfo
                val measured = layout.visibleItemsInfo.lastOrNull { it.key == currentTailKey }
                app.daiyu.android.diagnostics.ChatGeometryTrace.sample("resume_follow_end",
                    "reason" to reason, "epoch" to resumeFollowEpoch, "first_index" to listState.firstVisibleItemIndex,
                    "row" to ChatGeometryTrace.replayOwnerId(measured?.key as? String),
                    "tail_measured_px" to measured?.size, "tail_content_px" to currentNestedTail.contentHeight,
                    "received_layout" to ownsReceivedLayout(currentFollowVisit, currentTurns.lastOrNull() as? ChatTurnUi.Assistant),
                    "paced_following" to currentNestedTail.textClearance.pacedFollowing,
                    "resume_sections_laid_out" to currentTurns.lastOrNull()?.let { it as? ChatTurnUi.Assistant }?.let(::resumeSectionsLaidOut),
                    "reopen_waiting_baseline" to (restoreOnEntry && !reopenBaselineApplied))
            }
        }
        currentFollowVisit.finish()
        resumeFollowPending = false
    }
    fun observeFollowViewport(layout: LazyListLayoutInfo) {
        val visit = currentFollowVisit
        if (clearanceLayout.viewportVisit !== visit) {
            clearanceLayout.viewportLoss.reset()
            clearanceLayout.followViewport = null
            clearanceLayout.viewportVisit = visit
        }
        val viewport = Triple(layout.viewportSize, layout.beforeContentPadding,
            currentOcclusionPx + currentFollowClearancePx)
        // Enabling the document's output spacer is follow debt, not a physical viewport resize.
        clearanceLayout.viewportLoss.observe(currentTailKey,
            viewport.first.height - viewport.second - currentOcclusionPx, following = canFollowBottom())
        clearanceLayout.followViewport = viewport
    }
    fun correctFollowClearance() {
        synchronousTrace("daiyu.chat.restore-clearance") {
            val nestedTail = currentNestedTail
            val activeTail = currentTurns.lastOrNull() as? ChatTurnUi.Assistant
            if (nestedTail.migrating || !clearanceLayout.active || clearanceLayout.correcting ||
                !canFollowBottom()) {
                if (!canFollowBottom()) {
                    clearanceLayout.viewportLoss.reset()
                    clearanceLayout.followViewport = null
                }
                return
            }
            val visit = currentFollowVisit
            if (!ownsFollowVisit(visit)) return
            val remeasurement = clearanceLayout.remeasurement ?: return
            var layout = listState.layoutInfo
            if (layout.viewportSize.height <= 0) return
            observeFollowViewport(layout)
            if (currentOcclusionPx <= 0) {
                clearanceLayout.viewportLoss.correction(0f)
                return
            }
            val viewportCorrection = clearanceLayout.viewportLoss.pendingPx > 0f
            // Don't spend the return on an intermediate section. Physical viewport loss is separate.
            if (!viewportCorrection && ownsReceivedLayout(visit, activeTail)) return
            val sameFrameReasoning = currentTailKey == assistantOwnerKey && currentReasoningDocumentOwner == currentTailKey
            if (sameFrameReasoning && nestedTail.followCatchup) return
            // Body text follows the frame budget even when its extent crosses the viewport.
            // Only physical viewport loss or an existing workflow anchor is paid before draw.
            val pacedLiveBody = currentPacedDocumentOwner != null && currentPacedDocumentOwner == currentTailKey
            val workflowTextGrowth = currentWorkflowTailOwner != null && currentWorkflowTailOwner == currentTailKey &&
                nestedTail.textClearance.pacedFollowing
            if (!viewportCorrection && !sameFrameReasoning && !workflowTextGrowth &&
                (pacedLiveBody || nestedTail.textClearance.pacedFollowing)) return
            val shortBoundedTail = nestedTail.bounded && currentTailKey == assistantOwnerKey &&
                nestedTail.contentHeight > 0 && nestedTail.contentHeight <= layout.viewportSize.height - currentHeaderInsetPx -
                currentOcclusionPx - with(density) { 11.dp.roundToPx() + currentFollowClearancePx }
            val boundedTerminalReveal = nestedTail.bounded && currentTailKey == assistantOwnerKey &&
                activeTail != null && activeTail.status != RunStatus.RUNNING && !activeTail.isStreaming &&
                projectionReady(activeTail) &&
                !revealSettled(activeTail)
            val protectMeasuredTail = shortBoundedTail || boundedTerminalReveal || viewportCorrection || sameFrameReasoning ||
                workflowTextGrowth
            if (nestedTail.followCatchup && !viewportCorrection && !boundedTerminalReveal) return
            if (!protectMeasuredTail && (activeTail?.status == RunStatus.RUNNING || nestedTail.bounded)) return
            var last = layout.visibleItemsInfo.lastOrNull {
                it.index == currentTailIndex && it.key == currentTailKey
            } ?: return
            val tail = currentTurns.lastOrNull() as? ChatTurnUi.Assistant
            if (!protectMeasuredTail && resumeFollowPending && tail != null && !tail.isStreaming &&
                layout.visibleItemsInfo.any { it.key == tail.listKey } &&
                (!projectionReady(tail) || !revealSettled(tail))) return
            clearanceLayout.correcting = true
            try {
                if (protectMeasuredTail && last.size != nestedTail.contentHeight) {
                    remeasurement.forceRemeasure()
                    if (!ownsFollowVisit(visit)) return
                    layout = listState.layoutInfo
                    last = layout.visibleItemsInfo.lastOrNull {
                        it.index == currentTailIndex && it.key == currentTailKey
                    } ?: return
                }
                // Ordinary live text uses the frame follower, not a line-sized layout correction.
                // Only a short, already-following tail can take this exit. During
                // resume or viewport repair don't walk the reply's text and steps
                // just to discard the classification. Extras remain a live read.
                if (shortBoundedTail && !resumeFollowPending && !nestedTail.followCatchup && !viewportCorrection) {
                    val liveTextTail = activeTail?.let {
                        it.status == RunStatus.RUNNING &&
                            (it.isStreaming && it.hasBodyTextActions() && !it.hasSourceWork() ||
                                it.hasPlainTextBody(allowEmpty = true) && !hasTurnExtras(it) &&
                                    reconnectPartsByKey[it.listKey]?.placedIds.isNullOrEmpty() &&
                                    fallbackAfter[it.listKey].isNullOrEmpty() && compressionAfter[it.listKey].isNullOrEmpty())
                    } == true
                    if (liveTextTail && clearanceLayout.followViewport == Triple(layout.viewportSize,
                            layout.beforeContentPadding, currentOcclusionPx + currentFollowClearancePx)) return
                }
                if (!listState.canScrollForward) {
                    clearanceLayout.viewportLoss.correction(0f)
                    return
                }
                // Keep measured text above the editor while terminal reveal is still advancing.
                // Move the outer list, not a header-clipping inner offset.
                val tailClearance = currentFollowClearancePx
                val visibleBottom = layout.viewportEndOffset - currentOcclusionPx - tailClearance
                val obscured = (last.offset + last.size - visibleBottom).coerceAtLeast(0)
                // A viewport change pays only its lost safe height, never queued text growth.
                val correction = if (viewportCorrection) clearanceLayout.viewportLoss.correction(obscured.toFloat())
                    else obscured.toFloat()
                if (correction == 0f) return
                val consumed = listState.dispatchRawDelta(correction)
                if (ChatGeometryTrace.active) clearanceLayout.tracedRestorePx += consumed
                if (!ownsFollowVisit(visit) || clearanceLayout.viewportVisit !== visit) return
                clearanceLayout.viewportLoss.consume(consumed)
                nestedTail.clearanceDiagnostic = "delta=$correction,consumed=$consumed"
                app.daiyu.android.diagnostics.ChatGeometryTrace.record("restore", "delta" to correction, "consumed" to consumed,
                    "obscured" to obscured, "item" to (last.offset + last.size), "visible" to visibleBottom)
                if (consumed > 0f && clearanceLayout.active) {
                    // Raw delta may defer placement; finish it after the previous layout pass.
                    remeasurement.forceRemeasure()
                }
            } finally {
                clearanceLayout.correcting = false
            }
        }
    }
    val latestCorrection by rememberUpdatedState { correctFollowClearance() }
    val followCorrection = remember(clearanceLayout, chatView) { Runnable {
        clearanceLayout.correctionPosted = false
        if (clearanceLayout.active && chatView.isAttachedToWindow) latestCorrection()
    } }
    DisposableEffect(chatView, followCorrection) {
        onDispose {
            chatView.removeCallbacks(followCorrection)
            clearanceLayout.correctionPosted = false
        }
    }
    fun scheduleFollowClearance() {
        // Force remeasure and scroll only after Compose's positioned hierarchy traversal has returned.
        if (clearanceLayout.active && !clearanceLayout.correcting && !clearanceLayout.correctionPosted) {
            clearanceLayout.correctionPosted = chatView.post(followCorrection)
        }
    }
    // A non-following viewport keeps its reader anchor while visible. Once off-screen,
    // its full-height row must be ordinary content before the reader re-enters it.
    LaunchedEffect(listState, rowStructure, assistantOwnerKey) {
        val cleanupCandidates = derivedStateOf {
            nestedStates.filter { (key, viewport) ->
                !(key == assistantOwnerKey && followBottom) && viewport.bounded && !viewport.migrating
            }
        }
        snapshotFlow {
            val candidates = cleanupCandidates.value
            if (candidates.isEmpty()) return@snapshotFlow emptyList()
            val layout = listState.layoutInfo
            if (layout.totalItemsCount == 0) emptyList() else candidates.mapNotNull { (key, viewport) ->
                val item = layout.visibleItemsInfo.firstOrNull { it.key == key }
                if (item == null) key else {
                    val top = item.offset + viewport.viewportOffset
                    val bottom = top + viewport.contentHeight - viewport.maxOffset
                    key.takeIf { bottom <= visibleTop(layout) || top >= layout.viewportEndOffset }
                }
            }
        }.collect { offscreen ->
            offscreen.forEach { key ->
                val viewport = nestedStates[key] ?: return@forEach
                if ((key != assistantOwnerKey || !followBottom) && viewport.bounded && !viewport.migrating) {
                    viewport.bounded = false
                    viewport.scrollOffset = 0f
                    viewport.viewportOffset = 0
                    viewport.boundaryDelta = 0f
                }
            }
        }
    }
    fun traceTailScrollTransfer(stage: String, viewport: StreamingTailViewport, key: String?,
        availableY: Float? = null, consumedY: Float? = null) {
        if (!ChatGeometryTrace.active) return
        val layout = listState.layoutInfo
        val row = layout.visibleItemsInfo.firstOrNull { it.key == key }
        if (row == null && !viewport.bounded && availableY != null) return
        ChatGeometryTrace.record("chat_tail_scroll_transfer",
            "stage" to stage, "owner" to viewport.diagnosticOwner, "touch_epoch" to touchEpoch,
            "available_velocity_y_px_s" to availableY, "consumed_velocity_y_px_s" to consumedY,
            "pointer_pressed" to (handoffPointer.epoch == touchEpoch && handoffPointer.pressed),
            "inner_scrolling" to viewport.scroller?.isScrollInProgress,
            "outer_scrolling" to listState.isScrollInProgress, "follow_bottom" to followBottom,
            "bounded" to viewport.bounded, "inner_offset_px" to viewport.scrollOffset,
            "inner_max_px" to viewport.maxOffset, "boundary_delta_px" to viewport.boundaryDelta,
            "outer_can_scroll_forward" to listState.canScrollForward,
            "outer_can_scroll_backward" to listState.canScrollBackward,
            "first_index" to listState.firstVisibleItemIndex, "first_offset_px" to listState.firstVisibleItemScrollOffset,
            "row_origin_px" to row?.let { it.offset + viewport.viewportOffset - viewport.scrollOffset },
            "row_height_px" to row?.size, "viewport_top_px" to visibleTop(layout))
    }
    fun relayTailTopEdge(key: String, viewport: StreamingTailViewport, remainder: Float): Boolean {
        if (!pageActive || !scrollResumed || !presentationActive || currentRetainingRows || followBottom ||
            currentScrollSerial != consumedScrollSerial || viewport.migrating || viewport.boundaryDelta != 0f ||
            key != assistantOwnerKey || nestedStates[key] !== viewport || listState.isScrollInProgress) return false
        val measure = clearanceLayout.remeasurement ?: return false
        val row = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == key } ?: return false
        // The outer item already measures the full reply. Pay only its hidden viewport offset,
        // then let Compose's nested scroll pass the unconsumed delta and every subsequent fling step.
        val anchorCorrection = -viewport.viewportOffset
        val trace = ChatGeometryTrace.active
        if (trace) traceTailScrollTransfer("edge_relay_before", viewport, key)
        viewport.relayToList = true
        viewport.bounded = false
        viewport.viewportOffset = 0
        if (anchorCorrection != 0) listState.dispatchRawDelta(anchorCorrection.toFloat())
        measure.forceRemeasure()
        if (trace) {
            val placed = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == key }
            ChatGeometryTrace.record("chat_tail_edge_handoff",
                "mode" to "relay", "owner" to viewport.diagnosticOwner, "touch_epoch" to touchEpoch,
                "remaining_y_px" to remainder.roundToInt(), "requested_anchor_delta_px" to anchorCorrection,
                "pointer_pressed" to (handoffPointer.epoch == touchEpoch && handoffPointer.pressed),
                "row_origin_before_px" to row.offset - anchorCorrection,
                "row_origin_after_px" to placed?.offset)
        }
        return true
    }
    val boundaryRequests by remember(rowStructure) {
        derivedStateOf {
            rowViewports.mapNotNull { (key, state) ->
                state.boundaryDelta.takeIf { it != 0f }?.let { key to it }
            }
        }
    }
    LaunchedEffect(boundaryRequests, rowStructure, touchEpoch, pageActive, scrollResumed, retainingRows, scrollRequest?.serial) {
        if (!pageActive || !scrollResumed || currentRetainingRows || followBottom || currentScrollSerial != consumedScrollSerial) return@LaunchedEffect
        val epoch = touchEpoch
        val serial = currentScrollSerial
        for ((key, _) in boundaryRequests) {
            val viewport = nestedStates[key] ?: continue
            fun current() = pageActive && scrollResumed && !currentRetainingRows && !followBottom && touchEpoch == epoch &&
                currentScrollSerial == serial && currentScrollSerial == consumedScrollSerial && nestedStates[key] === viewport
            if (!viewport.bounded || viewport.migrating || !current()) continue
            viewport.migrating = true
            var unwrapped = false
            var committed = false
            try {
                traceTailScrollTransfer("edge_stop", viewport, key)
                viewport.scroller?.stopScroll(MutatePriority.PreventUserInput)
                if (!current()) return@LaunchedEffect
                listState.stopScroll(MutatePriority.PreventUserInput)
                if (!current()) return@LaunchedEffect
                val remainder = viewport.boundaryDelta.roundToInt()
                val innerOffset = viewport.scrollOffset.roundToInt()
                val viewportOffset = viewport.viewportOffset
                val delta = innerOffset - viewportOffset - remainder
                val index = listState.firstVisibleItemIndex
                val offset = listState.firstVisibleItemScrollOffset
                val trace = app.daiyu.android.diagnostics.ChatGeometryTrace.active
                val originBefore = if (trace) listState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == key }
                    ?.let { it.offset + viewportOffset - innerOffset } else null
                viewport.bounded = false
                unwrapped = true
                listState.scrollToItem(index, offset + delta)
                if (current() && currentNestedTail === viewport) handoffPointer.arm(epoch)
                if (trace) {
                    val layout = listState.layoutInfo
                    viewport.edgeHandoffExpectedOrigin = originBefore?.plus(remainder)
                    viewport.edgeHandoffDrawCount = 0
                    viewport.edgeHandoffScrollSamples = 0
                    viewport.edgeHandoffConsumedY = 0f
                    val samePointer = handoffPointer.epoch == epoch
                    viewport.edgeHandoffTouchEpoch = if (samePointer) epoch else -1L
                    viewport.edgeHandoffPointerSequence = if (samePointer) handoffPointer.sequence else 0
                    viewport.edgeHandoffPointerTotalY = if (samePointer) handoffPointer.totalY else 0f
                    viewport.edgeHandoffDrawUntilNs = System.nanoTime() + 200_000_000L
                    app.daiyu.android.diagnostics.ChatGeometryTrace.record("chat_tail_edge_handoff",
                        "owner" to viewport.diagnosticOwner, "touch_epoch" to epoch,
                        "remaining_y_px" to remainder, "requested_anchor_delta_px" to delta,
                        "pointer_seq" to handoffPointer.sequence.takeIf { samePointer },
                        "pointer_total_y_px" to handoffPointer.totalY.takeIf { samePointer },
                        "pointer_pressed" to handoffPointer.pressed.takeIf { samePointer },
                        "row_origin_before_px" to originBefore,
                        "row_origin_after_px" to layout.visibleItemsInfo.firstOrNull { it.key == key }?.offset,
                        "first_index_before" to index, "first_offset_before_px" to offset,
                        "first_index_after" to listState.firstVisibleItemIndex,
                        "first_offset_after_px" to listState.firstVisibleItemScrollOffset,
                        "can_scroll_forward_after" to listState.canScrollForward)
                }
                viewport.boundaryDelta = 0f
                committed = true
            } finally {
                if (unwrapped && !committed) viewport.bounded = true
                viewport.migrating = false
            }
        }
    }
    // Unwrap only after terminal formatting/reveal has settled. Capture the live
    // offset AFTER stopping a possible fling, never an earlier touch-up offset.
    // No migration job per live token. The effect owns a viewport, never a reply
    // object. Re-read the current row and its own receipt after *every* suspension,
    // including a same-key replacement while stopping the inner or outer fling.
    val terminalOwner = tailOwner?.takeIf { tailAssistant?.status != RunStatus.RUNNING }
    LaunchedEffect(nestedTail, currentTailKey, rowStructure, terminalOwner, scrollRequest?.serial,
        consumedScrollSerial, touchEpoch, pageActive, scrollResumed, retainingRows) {
        val key = terminalOwner ?: return@LaunchedEffect
        val requestSerial = currentScrollSerial
        val migrationTouchEpoch = touchEpoch
        fun ownsMigration() = currentNestedTail === nestedTail && currentTailKey == key &&
            assistantOwnerKey == key && nestedStates[key] === nestedTail && nestedTail.bounded &&
            currentScrollSerial == requestSerial && currentScrollSerial == consumedScrollSerial &&
            touchEpoch == migrationTouchEpoch && pageActive && scrollResumed && !currentRetainingRows &&
            !exactNavigationOwnsScroll
        suspend fun awaitSettled(): Boolean {
            while (ownsMigration()) {
                val ready = currentAssistants[key]?.let { row ->
                    if (row.status == RunStatus.RUNNING) return false
                    projectionReady(row) && revealSettled(row)
                } ?: return false
                // A follower must catch the virtual origin before it unwraps. Waiting
                // here must not turn an older projection into the next row's receipt.
                if (ready && (!followBottom || disclosureViewport.active == null &&
                        abs(nestedTail.scrollOffset - nestedTail.viewportOffset) <= 1f)) return true
                withFrameNanos { }
            }
            return false
        }
        if (!awaitSettled()) return@LaunchedEffect
        traceTailScrollTransfer("settled_stop", nestedTail, key)
        nestedTail.scroller?.stopScroll(MutatePriority.PreventUserInput)
        if (!ownsMigration()) return@LaunchedEffect
        listState.stopScroll(MutatePriority.PreventUserInput)
        if (!ownsMigration()) return@LaunchedEffect
        withFrameNanos { }
        if (!awaitSettled()) return@LaunchedEffect
        nestedTail.migrating = true
        var unwrapped = false
        var committed = false
        try {
            // Before: y + q - a. After: y - delta. Thus delta = a - q.
            val delta = nestedTail.scrollOffset.roundToInt() - nestedTail.viewportOffset
            val index = listState.firstVisibleItemIndex
            val offset = listState.firstVisibleItemScrollOffset
            nestedTail.bounded = false
            unwrapped = true
            // scrollToItem forces the expanded measure in the same transaction;
            // waiting another frame here would expose a one-frame anchor jump.
            listState.scrollToItem(index, offset + delta)
            committed = true
            traceTailScrollTransfer("settled_placed", nestedTail, key)
        } finally {
            if (unwrapped && !committed) nestedTail.bounded = true
            nestedTail.migrating = false
        }
    }
    // Request the real tail in the cut's measure, before the entrance can be revealed.
    // LazyColumn clamps to its scroll range: a short conversation stays at the top.
    // Once placed, normal following owns IME changes and the preview-to-reply handoff.
    var editPlaced by remember(editKey) { mutableStateOf(false) }
    if (editOrigin != null && !editPlaced && revisionExit == null && !retainingRows &&
        pageActive && scrollResumed && presentationActive && !dragging && tailIndex >= 0 &&
        touchEpoch == editOrigin.first && scrollRequest?.serial == editOrigin.second) {
        val user = lastUser ?: turns.getOrNull(turns.lastIndex - 1) as? ChatTurnUi.User
        val settledId = editPreview?.settledUserId ?: editRequest?.takeIf { it.key == editKey }?.messageId
        if (user != null && (user.listKey == editKey || user.id == editKey ||
                (settledId != null && user.id == settledId && user.listKey != editPreview?.replaceFromKey))) {
            SideEffect {
                disclosureViewport.cancelAnchor()
                listState.requestScrollToItem(tailIndex, Int.MAX_VALUE / 4)
                followBottom = true
                wasDragged = false
                editPlaced = true
            }
        }
    }
    var placedRegeneration by remember(regeneration?.key) { mutableStateOf<Boolean?>(null) }
    val regenerationGesture = remember(regeneration?.key) { touchEpoch }
    val regenerationNavigation = remember(regeneration?.key) { scrollRequest?.serial }
    val landedReply = tailAssistant != null &&
        (tailAssistant.id == submissionPreview?.settledAssistantId ||
            submissionPreview == null && regeneration?.original?.none { it.listKey == tailAssistant.listKey } == true)
    val regenerationTraceKey = regeneration?.key ?: bottomRegeneration?.key
    val regenerationTrace = remember(regenerationTraceKey) {
        regenerationTraceKey?.let { RegenerationPositionTrace() }
    }
    SideEffect {
        val regenerationCanPlace = regeneration != null && revisionExit == null && placedRegeneration != landedReply &&
            touchEpoch == regenerationGesture && scrollRequest?.serial == regenerationNavigation && !currentDragging &&
            scrollResumed && pageActive && presentationActive && !currentRetainingRows && tailIndex >= 0
        if (regenerationTrace != null && app.daiyu.android.diagnostics.ChatGeometryTrace.active)
            app.daiyu.android.diagnostics.ChatGeometryTrace.record("regeneration_position_gate",
                "trace" to regenerationTrace.id, "has_preview" to (bottomRegeneration != null),
                "has_revision" to (regeneration != null), "fading_original" to (revisionExit != null),
                "tail_index" to tailIndex, "accepted_reply" to landedReply, "placed" to placedRegeneration,
                "touch_changed" to (touchEpoch != regenerationGesture),
                "navigation_changed" to (scrollRequest?.serial != regenerationNavigation),
                "dragging" to currentDragging, "resumed" to scrollResumed, "page_active" to pageActive,
                "presentation_active" to presentationActive, "retaining_rows" to currentRetainingRows,
                "can_place" to regenerationCanPlace)
        if (regenerationCanPlace) {
            replacementSpace.clearAnchor()
            disclosureViewport.cancelAnchor()
            // Apply the cut and its final bottom alignment in the same list measure.
            // The overshoot is clamped to the end, including the composer inset and tail gap.
            traceSendScroll("regeneration_bottom")
            listState.requestScrollToItem(tailIndex, Int.MAX_VALUE / 4)
            followBottom = true
            wasDragged = false
            placedRegeneration = landedReply
            if (app.daiyu.android.diagnostics.ChatGeometryTrace.active)
                app.daiyu.android.diagnostics.ChatGeometryTrace.record("regeneration_position",
                    "accepted_reply" to landedReply, "tail_index" to tailIndex, "touch_epoch" to touchEpoch,
                    "trace" to regenerationTrace?.id)
        }
    }
    if (scrollRequest?.snapToTarget == true) {
        // Observe only gate transitions, not every frame. Bits: page, resume, retained rows, presentation, initial position.
        LaunchedEffect(scrollRequest.serial) {
            if (RuntimeDiagnostics.enabled) snapshotFlow {
                (if (pageActive) 1L else 0L) or (if (scrollResumed) 2L else 0L) or
                    (if (currentRetainingRows) 4L else 0L) or (if (presentationActive) 8L else 0L) or
                    (if (initialPositionPending) 16L else 0L)
            }.collect { RuntimeDiagnostics.historySearchJump(HC.HISTORY_HIT_VIEWPORT_GATE, scrollRequest.serial, it) }
        }
    }
    LaunchedEffect(localSendFailureKey, scrollResumed, pageActive, presentationActive, retainingRows) {
        if (localSendFailureKey == null || !scrollResumed || !pageActive || !presentationActive || currentRetainingRows) return@LaunchedEffect
        withFrameNanos { }
        if (followBottom && !currentDragging && currentTailIndex >= 0 && currentTailKey == localSendFailureKey) {
            traceSendScroll("failure_bottom")
            listState.requestScrollToItem(currentTailIndex, Int.MAX_VALUE / 4)
        }
    }
    val presentationProgress = LocalChatPresentationProgress.current
    val landingWork = (presentationProgress as? SidebarLandingWork.Progress)?.work
    // Exact placement is bound to a slot. A bottom request has no such slot: bind
    // it to the actual last item and the viewport it may release/bound instead.
    val placementTail = if (requestSlot == null) currentTailKey else null
    val placementViewport = if (requestSlot == null) nestedTail else null
    val currentEntrance by rememberUpdatedState(userMessageEntrance)
    LaunchedEffect(scrollRequest, requestedIndex, requestSlot, turns.size, tailIndex, placementTail, placementViewport,
        touchEpoch, scrollResumed, pageActive, retainingRows, viewportRestore == null || historyReady) {
        if (!scrollResumed || !pageActive || currentRetainingRows) return@LaunchedEffect
        val gesture = touchEpoch
        fun ownsPlacement() = scrollResumed && pageActive && !currentRetainingRows && touchEpoch == gesture &&
            currentScrollSerial == scrollRequest?.serial && (scrollRequest == null || consumedScrollSerial != scrollRequest.serial) &&
            currentRequestSlot == requestSlot && (if (requestedIndex >= 0) requestSlot != null else
                currentTailIndex == tailIndex && currentTailKey == placementTail && currentNestedTail === placementViewport)
        var request = scrollRequest?.takeIf { it.serial != consumedScrollSerial }
        val passive = request?.takeIf { it.viewportOffsetPx != null }
        if (passive != null) {
            if (!currentHistoryReady) return@LaunchedEffect
            if (requestedIndex >= 0) {
                followBottom = false
                withFrameNanos { }
                if (!scrollResumed || !pageActive || currentRetainingRows) return@LaunchedEffect
                if (!currentHistoryReady || !ownsPlacement()) return@LaunchedEffect
                // The bookmark can arrive after the short live window has already pinned
                // its end. Release that offset in the same placement as the outer restore.
                val restoredTail = currentNestedTail
                if (restoredTail.bounded) {
                    restoredTail.bounded = false
                    restoredTail.boundaryDelta = 0f
                    restoredTail.viewportOffset = 0
                    restoredTail.scrollOffset = 0f
                }
                listState.scrollToItem(requestedIndex, restoreOffset)
                if (!currentHistoryReady || !ownsPlacement()) return@LaunchedEffect
                consumedScrollSerial = passive.serial
                initialPositionPending = false
                return@LaunchedEffect
            }
            // Removed or replaced anchor. Reuse ordinary bottom landing, never jump to a different owner.
            request = passive.copy(listKey = null, ownerMessageId = null, viewportOffsetPx = null, followBottom = true)
        }
        if (request != null || initialPositionPending && scrollRequest == null) {
            if (request != null) {
                followBottom = request.followBottom && request.messageId == null && request.listKey == null
                traceSendScroll("request_intent")
            }
            initialPositionPending = retainInitialChatPosition(initialPositionPending, followBottom)
            wasDragged = false
            val probe = landingWork?.takeIf { followBottom && tailIndex >= 0 &&
                request?.messageId == null && request?.listKey == null }
            probe?.position(LandingPosition.START)
            var aligned = false
            try {
                // Subcomposition can start here during measurement. Only the paired replay
                // can sample the end of that traversal instead of the next clock tick.
                // A posted callback alone is NOT a placement, a draw, or a handoff.
                val replay = ChatPageHostProbe.observer
                val existing = replay?.inspectExisting?.invoke() == true
                val inspectPlaced = (existing || replay?.afterTraversal?.invoke() == true) && initialPositionPending &&
                    sidebarLandingOwnsFollow() && tailIndex >= 0 &&
                    request != null && request.messageId == null && request.listKey == null && passive == null &&
                    !request.snapToTarget && !request.bottomAlignRecentWindow && currentHistoryReady &&
                    currentHistoryPrefix == 0 && currentIndexedHistory?.preview != true && chatView.isAttachedToWindow
                // Never scroll reentrantly from a measure pass. A missing/stale measurement
                // still falls back to the original clock; don't count it as a hit.
                val inspected = if (existing) inspectPlaced && !chatView.isInLayout && !chatView.isLayoutRequested
                else inspectPlaced && kotlinx.coroutines.suspendCancellableCoroutine<Boolean> { resume ->
                    val task = Runnable { resume.resumeWith(Result.success(true)) }
                    if (chatView.post(task)) resume.invokeOnCancellation { chatView.removeCallbacks(task) }
                    else resume.resumeWith(Result.success(false))
                }
                val afterLayout = inspected && clearanceLayout.active && clearanceLayout.coordinates?.isAttached == true &&
                    chatView.isAttachedToWindow && currentHistoryReady && currentHistoryPrefix == 0 &&
                    currentIndexedHistory?.preview != true && sidebarLandingOwnsFollow() && ownsPlacement() &&
                    listState.layoutInfo.let { info ->
                        val end = info.visibleItemsInfo.lastOrNull()
                        info.viewportSize.width > 0 && info.viewportSize.height > 0 &&
                            info.totalItemsCount == tailIndex + 1 && end != null && end.index == tailIndex &&
                            end.key == currentTailKey && end.size > 0
                    }
                if (inspectPlaced) replay?.onTraversal?.invoke(afterLayout)
                if (!afterLayout) withFrameNanos { }
                if (!scrollResumed || !pageActive || currentRetainingRows) return@LaunchedEffect
                if (!ownsPlacement()) return@LaunchedEffect
                if (request != null && (request.messageId != null || request.listKey != null)) {
                    if (request.snapToTarget) RuntimeDiagnostics.historySearchJump(when {
                        liveTarget >= 0 -> HC.HISTORY_HIT_TARGET_LIVE
                        archiveTarget >= 0 -> HC.HISTORY_HIT_TARGET_INDEXED
                        else -> HC.HISTORY_HIT_TARGET_MISSING
                    }, request.serial, requestedIndex.toLong())
                    if (liveTarget < 0 && archiveTarget >= 0) {
                        // Mount the exact owner's slot rather than animate through unrelated rows.
                        listState.scrollToItem(archiveTarget)
                        return@LaunchedEffect
                    }
                    if (liveTarget >= 0) {
                        val key = currentTurns.getOrNull(liveTarget - currentHistoryPrefix)?.listKey ?: return@LaunchedEffect
                        if (key != requestSlot?.key) return@LaunchedEffect
                        nestedStates[key]?.let { nestedTail ->
                            nestedTail.scroller?.stopScroll(MutatePriority.PreventUserInput)
                            if (!ownsPlacement() || nestedStates[key] !== nestedTail) return@LaunchedEffect
                            // Only the explicit destination relinquishes its inner
                            // position. Other retained viewports keep their live anchor.
                            nestedTail.bounded = false
                            nestedTail.boundaryDelta = 0f
                            nestedTail.viewportOffset = 0
                            nestedTail.scrollOffset = 0f
                        }
                        if (request.snapToTarget) listState.scrollToItem(liveTarget)
                        else listState.animateScrollToItem(liveTarget)
                        if (!ownsPlacement()) return@LaunchedEffect
                        consumedScrollSerial = request.serial
                        if (request.snapToTarget) RuntimeDiagnostics.historySearchJump(HC.HISTORY_HIT_POSITIONED, request.serial)
                    }
                } else if (followBottom && tailIndex >= 0) {
                    val runningTail = presentationReply(currentTurns)?.status == RunStatus.RUNNING
                    val changedBounds = runningTail && (!currentNestedTail.bounded || currentNestedTail.boundaryDelta != 0f)
                    if (runningTail) {
                        currentNestedTail.boundaryDelta = 0f
                        currentNestedTail.bounded = true
                    }
                    traceSendScroll("request_bottom")
                    // The first frame has already measured the seed at the destination. Only
                    // reuse an exact, stationary end of a complete sidebar window. Never infer
                    // placement from the seed index, or from a previously saved viewport.
                    // A full index may already have arrived even for a two-message chat.
                    // With no prefix it contributes neither lazy items nor supplements.
                    // Never treat a preview or a partial recent window as a complete list.
                    // Separate paired probe. Only an attached, complete index
                    // and its exact, already measured final item can participate.
                    // No production observer, no change to the deferred-window path.
                    val indexedSeed = if (replay == null || currentHistoryPrefix <= 0 ||
                        scrollRequest?.bottomAlignRecentWindow != true || !scrollRequest.followBottom ||
                        scrollRequest.segmentIndex != null || scrollRequest.ownerMessageId != null ||
                        runningTail || currentIndexedHistory?.preview != false) false
                    else replay.indexedSeedOwner() == currentIndexedHistory?.index?.conversation?.value &&
                        currentIndexedHistory != null && currentTurns.lastOrNull().let { tail ->
                            tail is ChatTurnUi.Assistant && tail.status == RunStatus.COMPLETED &&
                                !tail.isStreaming && tail.error == null && !tail.stopRequested &&
                                !tail.cleanupUnconfirmed && tail.workProcess?.running != true && tail.reconnectSource == null
                        }
                    var measuredOverflow = 0
                    val blocked = when {
                        !initialPositionPending || !sidebarLandingOwnsFollow() -> "ownership"
                        !currentHistoryReady || (currentHistoryPrefix != 0 && !indexedSeed) || currentIndexedHistory?.preview == true -> "history"
                        changedBounds || currentNestedTail.migrating || currentDragging || listState.isScrollInProgress -> "motion"
                        currentEntrance?.request != null || currentRevisionExit != null || passive != null -> "anchor"
                        scrollRequest == null || scrollRequest.snapToTarget || (scrollRequest.bottomAlignRecentWindow && !indexedSeed) -> "window"
                        currentTailIndex != currentHistoryPrefix + currentTurns.lastIndex -> "not_tail"
                        else -> {
                            val measured = listState.layoutInfo
                            val end = measured.visibleItemsInfo.lastOrNull()
                            when {
                                measured.viewportSize.width <= 0 || measured.viewportSize.height <= 0 -> "viewport"
                                measured.totalItemsCount != tailIndex + 1 || end == null || end.index != tailIndex ||
                                    end.key != currentTailKey -> "identity"
                                end.size <= 0 || end.offset >= measured.viewportEndOffset -> "size"
                                indexedSeed && (listState.canScrollForward || end.offset.toLong() + end.size +
                                    measured.afterContentPadding != measured.viewportEndOffset.toLong()) -> "indexed_alignment"
                                listState.canScrollForward -> {
                                    // A tall running item initially exposes its start. Use its *measured*
                                    // remaining extent instead of seeking the same start a second time.
                                    val excess = end.offset.toLong() + end.size + measured.afterContentPadding -
                                        measured.viewportEndOffset
                                    if (!runningTail || excess !in 1L..16_777_216L ||
                                        currentNestedTail.scroller?.isScrollInProgress == true) "not_end"
                                    else {
                                        measuredOverflow = excess.toInt() // exactly representable as Float
                                        null
                                    }
                                }
                                end.offset.toLong() + end.size + measured.afterContentPadding > measured.viewportEndOffset ||
                                    !sidebarLandingAligned(measured) -> "alignment"
                                else -> null
                            }
                        }
                    }
                    val observer = ChatPageHostProbe.observer
                    val reuse = blocked == null && observer?.repeatAlignedSeek?.invoke() != true
                    observer?.onSeedDecision?.invoke(blocked, currentIndexedHistory != null, reuse, measuredOverflow)
                    if (reuse && measuredOverflow > 0) {
                        // This is only a correction, not ALIGNED. Keep the first-draw mask
                        // through the next frame, and recheck identity, growth and projection.
                        probe?.position(LandingPosition.OVERFLOW)
                        val consumed = listState.scrollBy(measuredOverflow.toFloat())
                        if (!ownsPlacement()) return@LaunchedEffect
                        observer?.onSeedScroll?.invoke(consumed)
                    } else if (reuse) {
                        // This only finishes positioning. The history, projection, late-growth
                        // alignment and authorized page handoff gates below are still mandatory.
                        initialPositionPending = retainInitialChatPosition(initialPositionPending, followBottom, aligned = true)
                    } else {
                        probe?.position(LandingPosition.SEEK)
                        listState.scrollToItem(tailIndex)
                        if (!ownsPlacement()) return@LaunchedEffect
                    }
                    if (initialPositionPending || currentEntrance?.request?.claimed == false) {
                        // Restore and place a new send before revealing it; live output keeps its follower.
                        while (true) {
                            probe?.position(LandingPosition.FRAME)
                            withFrameNanos { }
                            if (!ownsPlacement()) return@LaunchedEffect
                            val index = currentTailIndex
                            val layout = listState.layoutInfo
                            if (index < 0 || layout.viewportSize.height <= 0) {
                                probe?.position(LandingPosition.EMPTY)
                                continue
                            }
                            val last = layout.visibleItemsInfo.lastOrNull { it.index == index && it.key == currentTailKey }
                            if (last == null) {
                                traceSendScroll("request_retry")
                                probe?.position(LandingPosition.RETRY)
                                listState.scrollToItem(index)
                                continue
                            }
                            val overflow = last.offset + last.size + layout.afterContentPadding - layout.viewportEndOffset
                            if (overflow > 0 && listState.canScrollForward) {
                                traceSendScroll("request_overflow")
                                probe?.position(LandingPosition.OVERFLOW)
                                listState.scrollBy(overflow.toFloat())
                                continue
                            }
                            // Finish placement independently of the sidebar's bounded presentation
                            // check so the follower can realign late content before handoff.
                            if (!allowPendingProjection) {
                                val replies = currentAssistants
                                if (layout.visibleItemsInfo.any { item ->
                                    val row = replies[item.key] ?: return@any false
                                    row.status != RunStatus.RUNNING && !projectionReady(row)
                                }) {
                                    probe?.position(LandingPosition.PROJECTION)
                                    continue
                                }
                            }
                            initialPositionPending = retainInitialChatPosition(initialPositionPending, followBottom, aligned = true)
                            break
                        }
                    }
                    if (!ownsPlacement()) return@LaunchedEffect
                    if (request != null) consumedScrollSerial = request.serial
                    traceSendScroll("request_complete")
                    aligned = true
                }
            } finally {
                probe?.position(if (aligned) LandingPosition.ALIGNED else LandingPosition.ABORT)
            }
        }
    }
    app.daiyu.android.diagnostics.ObserveDiagnosticInteraction("chat-scroll", readChatScrollContext = {
        val tail = tailAssistant
        val reply = when {
            tail == null -> ChatScrollFrameContext.Reply.NONE
            tail.isStreaming -> ChatScrollFrameContext.Reply.RECEIVING
            tail.status == RunStatus.RUNNING -> ChatScrollFrameContext.Reply.RUNNING
            liveReply -> ChatScrollFrameContext.Reply.PRESENTATION_PENDING
            else -> ChatScrollFrameContext.Reply.SETTLED
        }
        ChatScrollFrameContext(reply, bounded = currentNestedTail.bounded, following = followBottom)
    }) {
        when {
            !pageActive || !scrollResumed -> "idle"
            currentNestedTail.bounded && currentNestedTail.scroller?.isScrollInProgress == true -> "inner-scroll"
            !listState.isScrollInProgress -> "idle"
            currentDragging -> "drag"
            else -> "scroll"
        }
    }
    LaunchedEffect(listState) {
        snapshotFlow { Triple(scrollResumed, currentDragging, listState.isScrollInProgress) }
            .collect { (resumed, dragged, scrolling) ->
                if (!resumed) wasDragged = false
                else if (dragged) { disclosureViewport.cancelAnchor(); followBottom = false; wasDragged = true }
                else if (!scrolling && wasDragged) {
                    wasDragged = false
                    followBottom = !listState.canScrollForward
                    traceSendScroll("drag_settled")
                }
            }
    }
    var historyScrollForward by remember { mutableStateOf<Boolean?>(null) }
    val appearance = LocalAppearanceSettings.current
    val navigationAvailable by rememberUpdatedState(appearance.messageNavigationEnabled && historyReady &&
        pageActive && pageInputOwned && presentationActive && scrollResumed && !initialPositionPending &&
        !retainingRows && revisionExit == null && !holdingReplacement && indexedPrefixSize + turns.size > 0)
    var navigationInteraction by remember { mutableLongStateOf(0L) }
    var navigationAnchor by remember { mutableStateOf<ScrollSlot?>(null) }
    val navigationScope = rememberCoroutineScope()
    var navigationStepJob by remember(listState) { mutableStateOf<Job?>(null) }
    fun cancelNavigationStep() {
        val step = navigationStepJob
        navigationStepJob = null
        step?.cancel()
    }
    LaunchedEffect(navigationAvailable, scrollRequest?.serial) {
        cancelNavigationStep()
        navigationAnchor = null
        if (!navigationAvailable) navigationInteraction = 0L
    }
    fun noteNavigationScroll() {
        if (navigationAvailable) navigationInteraction = android.os.SystemClock.uptimeMillis()
    }
    val tailScrollTransferTrace by rememberUpdatedState(::traceTailScrollTransfer)
    val nativeFling = androidx.compose.foundation.gestures.ScrollableDefaults.flingBehavior()
    val pendingArchive by rememberUpdatedState(hidden > 0 || indexedHistory == null || indexedHistory.let {
        it.preview && !it.index.nearExhausted
    } == true)
    val physicalPage by rememberUpdatedState(physicalHistory)
    val archiveFling = remember(listState, nativeFling, archiveMotion, density) {
        ArchiveFling(nativeFling, listState, density, visit = {
            currentScrollSerial.takeIf { archiveMotion != null && pageActive && presentationActive &&
                scrollResumed && !currentRetainingRows }
        }, gesture = { touchEpoch }, more = { pendingArchive },
            hasPrefix = { currentHistoryPrefix > 0 },
            replacing = { physicalPage?.replacedOnMain == true ||
                currentHistoryPrefix > listState.layoutInfo.totalItemsCount - currentTurns.size })
    }
    val historyGestures = remember(listState) {
        object : NestedScrollConnection {
            private fun traceBottomEdge(stage: String, available: Offset, source: NestedScrollSource, consumedY: Float?) {
                if (!app.daiyu.android.diagnostics.ChatGeometryTrace.active || available.y >= -0.5f ||
                    abs(available.y) <= abs(available.x) || listState.canScrollForward) return
                // A nested-scroll remainder is evidence of reaching the list edge, not of a rendered stretch.
                val layout = listState.layoutInfo
                val tail = currentNestedTail
                app.daiyu.android.diagnostics.ChatGeometryTrace.record("chat_bottom_edge_scroll",
                    "stage" to stage, "user_input" to (source == NestedScrollSource.UserInput),
                    "available_y_px" to available.y.roundToInt(), "consumed_y_px" to consumedY?.roundToInt(),
                    "first_index" to listState.firstVisibleItemIndex,
                    "first_offset_px" to listState.firstVisibleItemScrollOffset,
                    "bottom_padding_px" to layout.afterContentPadding, "follow_bottom" to followBottom,
                    "touch_epoch" to touchEpoch, "dragging" to currentDragging,
                    "tail_bounded" to tail.bounded, "tail_inner_scroll_px" to tail.scrollOffset,
                    "tail_max_offset_px" to tail.maxOffset)
            }

            private fun traceHandoffScroll(stage: String, available: Offset, source: NestedScrollSource,
                consumedY: Float?, replayY: Float = 0f) {
                if (!app.daiyu.android.diagnostics.ChatGeometryTrace.active ||
                    (available.y == 0f && (consumedY == null || consumedY == 0f))) return
                val handoff = currentNestedTail
                if (handoff.edgeHandoffDrawUntilNs == 0L || System.nanoTime() > handoff.edgeHandoffDrawUntilNs) return
                if (consumedY != null) handoff.edgeHandoffConsumedY += consumedY
                if (handoff.edgeHandoffScrollSamples >= 24) return
                handoff.edgeHandoffScrollSamples++
                val layout = listState.layoutInfo
                val row = layout.visibleItemsInfo.firstOrNull { it.key == assistantOwnerKey }
                val samePointer = handoffPointer.epoch == touchEpoch && handoff.edgeHandoffTouchEpoch == touchEpoch
                app.daiyu.android.diagnostics.ChatGeometryTrace.sample("chat_tail_edge_handoff_scroll",
                    "owner" to handoff.diagnosticOwner, "stage" to stage, "touch_epoch" to touchEpoch,
                    "user_input" to (source == NestedScrollSource.UserInput), "available_y_px" to available.y,
                    "consumed_y_px" to consumedY, "total_consumed_y_px" to handoff.edgeHandoffConsumedY,
                    "pointer_replay_y_px" to replayY,
                    "pointer_events_since_handoff" to (handoffPointer.sequence - handoff.edgeHandoffPointerSequence).takeIf { samePointer },
                    "pointer_y_since_handoff_px" to (handoffPointer.totalY - handoff.edgeHandoffPointerTotalY).takeIf { samePointer },
                    "pointer_last_dy_px" to handoffPointer.deltaY.takeIf { samePointer },
                    "pointer_last_uptime_ms" to handoffPointer.uptimeMs.takeIf { samePointer },
                    "pointer_pressed" to handoffPointer.pressed.takeIf { samePointer },
                    "anchor_index" to listState.firstVisibleItemIndex, "anchor_offset_px" to listState.firstVisibleItemScrollOffset,
                    "row_offset_px" to row?.offset)
            }

            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                val replayY = if (source == NestedScrollSource.UserInput)
                    handoffPointer.takeReplay(touchEpoch, available.y) else 0f
                traceHandoffScroll("pre", available, source, consumedY = null, replayY = replayY)
                traceBottomEdge("pre", available, source, consumedY = null)
                // Even a swipe that the list cannot consume at its edge has a direction.
                if (source == NestedScrollSource.UserInput && abs(available.y) > abs(available.x)) {
                    historyScrollForward = available.y < 0f
                    historyGestureObserved = true
                    cancelNavigationStep()
                    navigationAnchor = null
                    noteNavigationScroll()
                }
                topEdge.preScroll(replayY)
                return Offset(0f, replayY)
            }

            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                topEdge.postScroll(consumed.y, available.y, source == NestedScrollSource.UserInput)
                ChatPageHostProbe.sampleMotion?.invoke(if (source == NestedScrollSource.UserInput) "drag" else "coast", consumed.y, available.y, listState)
                ChatGeometryTrace.replayScroll?.invoke(consumed.y, source == NestedScrollSource.UserInput)
                traceHandoffScroll("post", available, source, consumedY = consumed.y)
                traceBottomEdge("post", available, source, consumedY = consumed.y)
                return Offset.Zero
            }

            override suspend fun onPreFling(available: Velocity): Velocity {
                topEdge.phase("pre_fling", available.y)
                ChatPageHostProbe.sampleMotion?.invoke("release", available.y, 0f, listState)
                traceSendScroll("pre_fling", available.y)
                if (ChatGeometryTrace.active && available.y != 0f)
                    tailScrollTransferTrace("pre_fling", currentNestedTail, assistantOwnerKey, available.y, null)
                return Velocity.Zero
            }

            override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
                topEdge.phase("post_fling", available.y, consumed.y)
                ChatPageHostProbe.sampleMotion?.invoke("end", consumed.y, available.y, listState)
                traceSendScroll("post_fling", available.y, consumed.y)
                if (ChatGeometryTrace.active && (consumed.y != 0f || available.y != 0f))
                    tailScrollTransferTrace("post_fling", currentNestedTail, assistantOwnerKey, available.y, consumed.y)
                return Velocity.Zero
            }
        }
    }
    // Use a coarse timer only for opted-in scrolls; don't subscribe to viewport changes per frame.
    LaunchedEffect(listState) {
        snapshotFlow { pageActive && scrollResumed && listState.isScrollInProgress }.collectLatest { scrolling ->
            if (!scrolling) return@collectLatest
            while (app.daiyu.android.diagnostics.ChatGeometryTrace.active) {
                val layout = listState.layoutInfo
                val bottom = layout.viewportEndOffset - currentOcclusionPx
                val window = currentTurns
                var visible = 0
                var images = 0
                var videos = 0
                var workflow = 0
                var reasoning = 0
                var plain = 0
                for (item in layout.visibleItemsInfo) {
                    if (visible == 24) break
                    if (item.size <= 0 || item.offset >= bottom || item.offset + item.size <= visibleTop(layout)) continue
                    val prefix = currentHistoryPrefix
                    val history = currentIndexedHistory
                    val turn = if (item.index < prefix) {
                        if (history?.slotKey(item.index) != item.key) continue
                        history?.content(item.index)?.turns?.firstOrNull()
                    } else window.getOrNull(item.index - prefix)?.takeIf { it.listKey == item.key }
                    if (turn == null) continue
                    visible++
                    val content = when (turn) {
                        is ChatTurnUi.User -> turn.content
                        is ChatTurnUi.Assistant -> {
                            if (turn.workProcess != null) workflow++
                            if (turn.reportedReasoning.isNotEmpty()) reasoning++
                            turn.content
                        }
                    }
                    val image = content.any { it is MessageContentUi.Image }
                    val video = content.any { it is MessageContentUi.Video }
                    if (image) images++
                    if (video) videos++
                    if (!image && !video && (turn !is ChatTurnUi.Assistant ||
                            (turn.workProcess == null && turn.reportedReasoning.isEmpty()))) plain++
                }
                app.daiyu.android.diagnostics.ChatGeometryTrace.sample("history_scroll_viewport",
                    "dragging" to currentDragging, "visible_rows" to visible,
                    "image_rows" to images, "video_rows" to videos, "workflow_rows" to workflow,
                    "reasoning_rows" to reasoning, "plain_rows" to plain)
                kotlinx.coroutines.delay(250)
            }
        }
    }
    // Keep a single motion across target-height updates instead of snapping each new line.
    val collectorEpoch = resumeFollowEpoch
    LaunchedEffect(listState, resumeFollowEpoch) {
        if (collectorEpoch != resumeFollowEpoch) return@LaunchedEffect
        if (ChatGeometryTrace.active) ChatGeometryTrace.sample("chat_follow_collector_start",
            "epoch" to resumeFollowEpoch, "following" to followBottom,
            "resumed" to scrollResumed, "active" to pageActive)
        clearanceLayout.followViewport = null
        clearanceLayout.viewportLoss.reset()
        val motion = BottomFollowMotion()
        var motionOwner: String? = null
        var motionVisit: FollowVisit? = null
        // Process each measured target update through a frame; collectLatest would cancel a
        // pending motion step whenever the streaming item's size changes again.
        snapshotFlow {
            if (!canFollowBottom()) return@snapshotFlow null
            val layout = listState.layoutInfo
            val index = currentTailIndex
            val last = layout.visibleItemsInfo.lastOrNull { it.index == index && it.key == currentTailKey }
            val tail = currentTurns.lastOrNull() as? ChatTurnUi.Assistant
            val resumeReady = !resumeFollowPending || tail == null ||
                layout.visibleItemsInfo.none { it.key == tail.listKey } ||
                resumePlacementReady(tail)
            Triple(canFollowBottom(), Triple(index, last?.offset ?: Int.MIN_VALUE, last?.size ?: 0),
                Triple(layout.viewportSize, Triple(layout.beforeContentPadding, layout.afterContentPadding,
                    currentOcclusionPx + currentFollowClearancePx),
                    Triple(resumeReady to sidebarLandingOwnsFollow(), currentNestedTail.contentHeight,
                        Triple(currentTailKey, currentNestedTail, currentNestedTail.textClearance.typingPending)))) to
                Triple(listState.canScrollForward, tail?.let(::revealSettled) == true, currentFollowVisit)
        }.collect { target ->
            if (collectorEpoch != resumeFollowEpoch) return@collect
            if (target == null) {
                motion.reset()
                clearanceLayout.viewportLoss.reset()
                clearanceLayout.followViewport = null
                return@collect
            }
            while (canFollowBottom()) {
                val visit = currentFollowVisit
                if (visit.epoch != collectorEpoch || !ownsFollowVisit(visit)) return@collect
                if (motionVisit !== visit) {
                    motion.reset()
                    motionOwner = currentTailKey
                    motionVisit = visit
                }
                currentNestedTail.followDiagnostic = "target"
                val index = currentTailIndex
                // Re-read after every suspension. A numerical index is valid for
                // one measured step only, even within an unchanged visit.
                fun ownsFrame() = ownsFollowVisit(visit) && currentTailIndex == index
                if (index < 0) { motion.reset(); return@collect }
                var layout = listState.layoutInfo
                var last = layout.visibleItemsInfo.lastOrNull {
                    it.index == index && it.key == currentTailKey
                }
                if (last == null) {
                    traceSendScroll("follow_missing_tail")
                    listState.scrollToItem(index)
                    if (!ownsFrame()) continue
                    layout = listState.layoutInfo
                    last = layout.visibleItemsInfo.lastOrNull {
                        it.index == index && it.key == currentTailKey
                    }
                    motion.reset()
                    if (last == null) {
                        withFrameNanos { }
                        continue
                    }
                }
                // Body growth can publish before LazyColumn's cached item measure.
                // Reconcile only that stale bounded tail, then use actual list geometry.
                if (currentNestedTail.bounded && currentTailKey == assistantOwnerKey &&
                    currentNestedTail.contentHeight > 0 && last.size != currentNestedTail.contentHeight) {
                    clearanceLayout.remeasurement?.forceRemeasure()
                    if (!ownsFrame()) continue
                    layout = listState.layoutInfo
                    last = layout.visibleItemsInfo.lastOrNull {
                        it.index == index && it.key == currentTailKey
                    } ?: return@collect
                }
                observeFollowViewport(layout)
                if (clearanceLayout.viewportLoss.pendingPx > 0f) {
                    // The callback owns the current notices, reconnect cuts and
                    // extras; don't retain the launch composition's maps here.
                    latestCorrection()
                    if (!ownsFrame()) continue
                    layout = listState.layoutInfo
                    last = layout.visibleItemsInfo.lastOrNull {
                        it.index == index && it.key == currentTailKey
                    } ?: return@collect
                }
                val tail = currentTurns.lastOrNull() as? ChatTurnUi.Assistant
                if (resumeFollowPending && tail != null && layout.visibleItemsInfo.any { it.key == tail.listKey } &&
                    !resumePlacementReady(tail)) {
                    currentNestedTail.followDiagnostic = "wait-resume-format"
                    motion.reset()
                    return@collect
                }
                val overflow = last.offset + last.size + layout.afterContentPadding - layout.viewportEndOffset
                val visibleBottom = layout.viewportEndOffset - currentOcclusionPx - currentFollowClearancePx
                val obscuredTail = (last.offset + last.size - visibleBottom).coerceAtLeast(0)
                val followDistance = maxOf(overflow.toFloat(), obscuredTail.toFloat())
                currentNestedTail.followDiagnostic = "distance=$followDistance"
                if (followDistance <= 0f) {
                    if (currentNestedTail.followCatchup) {
                        clearanceLayout.remeasurement?.forceRemeasure()
                        if (!ownsFrame()) continue
                        val settledLayout = listState.layoutInfo
                        val settledTail = settledLayout.visibleItemsInfo.lastOrNull {
                            it.index == index && it.key == currentTailKey
                        }
                        if (settledTail != null && (currentTailKey != assistantOwnerKey ||
                                settledTail.size == currentNestedTail.contentHeight) &&
                            settledTail.offset + settledTail.size + settledLayout.afterContentPadding <= settledLayout.viewportEndOffset &&
                            settledTail.offset + settledTail.size <= settledLayout.viewportEndOffset - currentOcclusionPx - currentFollowClearancePx) {
                            currentNestedTail.followCatchup = false
                        }
                        if (currentNestedTail.followCatchup) {
                            withFrameNanos { }
                            continue
                        }
                    }
                    finishResumeFollow("aligned")
                    if (currentNestedTail.textClearance.typingPending) {
                        // There is no measured scroll debt; geometry or typing completion will wake us.
                        motion.pauseFrameClock()
                        return@collect
                    }
                    currentNestedTail.textClearance.finishPacedFollow()
                    motion.reset()
                    return@collect
                }
                // Reveal may be waiting for this very movement to clear its next line.
                // A typing owner can straddle the stop. The matching, measured return belongs to
                // placement once; don't clear typing or change the speed of the next live step.
                val alignment = sidebarLandingOwnsFollow() ||
                    resumeFollowPending && !currentNestedTail.textClearance.pacedFollowing ||
                    ownsReceivedLayout(visit, tail) && visit.receivedLayout?.placementPending == false
                val documentOverflow = tail?.listKey == currentTailKey && tail?.isStreaming == true &&
                    currentPacedDocumentOwner != currentTailKey &&
                    (tail.hasBodyTextActions() && tail.workProcess?.running != true || tail.hasLiveWorkflowReasoning()) &&
                    last.size >= layout.viewportSize.height - currentHeaderInsetPx - currentOcclusionPx
                // At the physical end, settled output has no further scroll to pay. A viewport
                // or reveal change will wake the follower; repeatedly scrolling here cannot help.
                if (!listState.canScrollForward && (documentOverflow ||
                        tail != null && tail.status != RunStatus.RUNNING && revealSettled(tail) &&
                        !currentNestedTail.textClearance.typingPending)) {
                    finishResumeFollow("physical_end")
                    currentNestedTail.textClearance.finishPacedFollow()
                    motion.reset()
                    return@collect
                }
                var delta = if (alignment || documentOverflow) followDistance else 0f
                if (!alignment && !documentOverflow) {
                    // Keep one cancellable frame loop alive while measured overflow remains.
                    // A settled LazyColumn may not emit another layout snapshot after the first
                    // zero-velocity sample, so the next frame must be sampled here directly.
                    withFrameNanos { frameTimeNanos ->
                        if (motionOwner != currentTailKey) {
                            motion.reset()
                            return@withFrameNanos
                        }
                        if (ownsFrame()) {
                            val frameLayout = listState.layoutInfo
                            val frameLast = frameLayout.visibleItemsInfo.lastOrNull {
                                it.index == index && it.key == currentTailKey
                            }
                            if (frameLast != null) {
                                val frameOverflow = frameLast.offset + frameLast.size +
                                    frameLayout.afterContentPadding - frameLayout.viewportEndOffset
                                val frameVisibleBottom = frameLayout.viewportEndOffset - currentOcclusionPx - currentFollowClearancePx
                                val frameObscuredTail = (frameLast.offset + frameLast.size - frameVisibleBottom).coerceAtLeast(0)
                                val frameFollowDistance = maxOf(frameOverflow.toFloat(), frameObscuredTail.toFloat())
                                if (frameFollowDistance > 0f) {
                                    delta = motion.step(frameFollowDistance, frameTimeNanos, currentDensity,
                                        continuous = currentNestedTail.textClearance.typingPending)
                                } else {
                                    motion.step(0f, frameTimeNanos, currentDensity,
                                        continuous = currentNestedTail.textClearance.typingPending)
                                }
                            }
                        }
                    }
                }
                if (!ownsFrame()) continue
                if (delta > 0f && canFollowBottom()) {
                    val scrollOwner = currentTailKey
                    val consumed = listState.scrollBy(delta)
                    if (ChatGeometryTrace.active) clearanceLayout.tracedFollowPx += consumed
                    if (!ownsFrame() || clearanceLayout.viewportVisit !== visit) continue
                    if (clearanceLayout.viewportLoss.owner == scrollOwner) clearanceLayout.viewportLoss.consume(consumed)
                    currentNestedTail.followDiagnostic = "distance=$followDistance,delta=$delta,consumed=$consumed"
                    app.daiyu.android.diagnostics.ChatGeometryTrace.record("follow", "distance" to followDistance,
                        "delta" to delta, "consumed" to consumed, "overflow" to documentOverflow, "alignment" to alignment)
                    if (documentOverflow && !alignment) {
                        motion.reset()
                        return@collect
                    }
                    if (consumed <= 0f) {
                        // A fractional step or pending item measure is not a settled boundary.
                        withFrameNanos { }
                        continue
                    }
                    if (alignment) {
                        finishResumeFollow("alignment_scroll")
                        motion.reset()
                    }
                } else if (!canFollowBottom()) {
                    motion.reset()
                    return@collect
                }
            }
            if (collectorEpoch != resumeFollowEpoch) return@collect
            clearanceLayout.viewportLoss.reset()
            clearanceLayout.followViewport = null
            motion.reset()
        }
    }
    app.daiyu.android.diagnostics.ObserveChatRecovery(pageActive && scrollResumed) {
        val layout = listState.layoutInfo
        val coordinates = clearanceLayout.coordinates?.takeIf { it.isAttached }
        val origin = coordinates?.let { it.positionInWindow() }
        val reply = (currentTurns.lastOrNull() as? ChatTurnUi.Assistant)?.let { turn ->
            val control = replyPlayback?.control?.takeIf { it.matches(turn) }
            val body = control?.diagnosticBodyProgress()
            val replyIndex = currentHistoryPrefix + currentTurns.lastIndex
            val item = layout.visibleItemsInfo.firstOrNull { it.index == replyIndex && it.key == turn.listKey }
            val visiblePixels = item?.let {
                (minOf(it.offset + it.size, layout.viewportEndOffset - currentOcclusionPx) -
                    maxOf(it.offset, visibleTop(layout))).coerceAtLeast(0)
            } ?: 0
            app.daiyu.android.diagnostics.ChatRecoveryGeometry.Reply(
                app.daiyu.android.diagnostics.ChatGeometryTrace.replayOwnerId(turn.listKey),
                turn.status == RunStatus.COMPLETED, control?.hasTerminalDrawReceipt(turn) == true,
                projectionReady(turn), revealSettled(turn),
                item?.let { app.daiyu.android.diagnostics.ChatRecoveryGeometry.Item(it.index, it.offset, it.size) },
                visiblePixels, body?.first, body?.second)
        }
        app.daiyu.android.diagnostics.ChatRecoveryGeometry(
            layout.viewportSize.width, layout.viewportSize.height,
            origin?.x?.roundToInt() ?: Int.MIN_VALUE, origin?.y?.roundToInt() ?: Int.MIN_VALUE,
            coordinates != null, listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset,
            layout.totalItemsCount, resumeFollowEpoch, initialPositionPending, resumeFollowPending,
            followBottom, listState.isScrollInProgress,
            currentNestedTail.viewportOffset, currentNestedTail.scrollOffset.roundToInt(), currentNestedTail.contentHeight,
            layout.visibleItemsInfo.take(app.daiyu.android.diagnostics.ChatRecoveryRecorder.MAX_ITEMS).map {
                app.daiyu.android.diagnostics.ChatRecoveryGeometry.Item(it.index, it.offset, it.size)
            }, reply = reply)
    }
    val archivePages = rememberArchivePages(indexedHistory, indexedPrefixSize, listState, rowPrefetch.motion) {
        presentationActive && pageActive && scrollResumed && !initialPositionPending && !currentRetainingRows && !liveReply
    }
    LaunchedEffect(listState, imageLoader, pageActive, scrollResumed) {
        if (!pageActive || !scrollResumed) return@LaunchedEffect
        val loader = imageLoader ?: return@LaunchedEffect
        val prefetch = MessageThumbnailPrefetch<MessageContentUi>(this) { block ->
            withContext(Dispatchers.IO) {
                when (block) {
                    is MessageContentUi.Image -> if (loader.cached(block.image.expectedOwner, block.image.reference, CHAT_INLINE_IMAGE_EDGE) == null) {
                        loadMessageImage(block.image, loader, CHAT_INLINE_IMAGE_EDGE)
                    } else Unit
                    is MessageContentUi.Video -> if (loader.cachedVideo(block.video.expectedOwner, block.video.reference, CHAT_INLINE_VIDEO_EDGE) == null) {
                        loadMessageVideo(block.video, loader, CHAT_INLINE_VIDEO_EDGE)
                    } else Unit
                    else -> Unit
                }
            }
        }
        val window by derivedStateOf(androidx.compose.runtime.structuralEqualityPolicy<IntRange>()) {
            val layout = listState.layoutInfo
            val current = currentRows
            var first = -1
            var last = -1
            if (presentationActive && pageActive && scrollResumed && !initialPositionPending && !currentRetainingRows) {
                val bottom = layout.viewportEndOffset - currentOcclusionPx
                for (item in layout.visibleItemsInfo) {
                    if (item.size <= 0 || item.offset >= bottom || item.offset + item.size <= visibleTop(layout) ||
                        current.keyAt(item.index - currentHistoryPrefix) != item.key) continue
                    if (first == -1) first = item.index - currentHistoryPrefix
                    last = item.index - currentHistoryPrefix
                }
            }
            if (first == -1) IntRange.EMPTY else first..last
        }
        snapshotFlow {
            val visible = window
            val rows = currentRows
            fun mediaAt(index: Int) = when (val turn = rows.getOrNull(index)) {
                is ChatTurnUi.User -> turn.content
                is ChatTurnUi.Assistant -> turn.content
                null -> emptyList()
            }
            val entering = buildSet<MessageContentUi> {
                for (index in visible) for (block in mediaAt(index)) if (block.isInlineMedia()) add(block)
            }
            val nearby = buildList<MessageContentUi> {
                if (!visible.isEmpty()) {
                    // Favor the next screen along the fling, retaining a smaller buffer behind.
                    val newer = historyScrollForward ?: listState.lastScrolledForward
                    fun at(distance: Int, forward: Boolean) =
                        if (forward) visible.last + distance else visible.first - distance
                    for (distance in 1..MEDIA_LOOKAHEAD_ROWS) {
                        for (block in mediaAt(at(distance, newer))) if (block.isInlineMedia()) add(block)
                        if (distance <= MEDIA_LOOKAHEAD_ROWS / 2) {
                            for (block in mediaAt(at(distance, !newer))) if (block.isInlineMedia()) add(block)
                        }
                    }
                }
            }
            entering to nearby
        }.collect { (visible, nearby) ->
            fun lacksThumbnail(block: MessageContentUi): Boolean = when (block) {
                is MessageContentUi.Image -> loader.cached(block.image.expectedOwner, block.image.reference, CHAT_INLINE_IMAGE_EDGE) == null
                is MessageContentUi.Video -> loader.cachedVideo(block.video.expectedOwner, block.video.reference, CHAT_INLINE_VIDEO_EDGE) == null
                else -> false
            }
            val missing = nearby.asSequence().distinct().filter(::lacksThumbnail)
                .take(MessageThumbnailPrefetch.MAX_PENDING).toList()
            if (app.daiyu.android.diagnostics.ChatGeometryTrace.active && (visible.isNotEmpty() || nearby.isNotEmpty())) {
                app.daiyu.android.diagnostics.ChatGeometryTrace.sample("inline_media_window",
                    "visible_media" to visible.size, "visible_cache_miss" to visible.count(::lacksThumbnail),
                    "lookahead_requested" to missing.size, "scrolling" to listState.isScrollInProgress)
            }
            prefetch.update(missing, visible)
        }
    }
    // One pass per actual layout sample, never cache geometry across frames. Admission
    // needs intersection; completion also needs the end of the row above the occlusion.
    fun measuredReplyKeys(layout: LazyListLayoutInfo, requireEnd: Boolean): Set<Any>? {
        val top = visibleTop(layout)
        val bottom = layout.viewportEndOffset - currentOcclusionPx
        // No readable band is not evidence that all admission targets are off-screen.
        if (bottom <= top) return null
        val keys = linkedSetOf<Any>()
        for (item in layout.visibleItemsInfo) {
            if (item.size <= 0 || item.offset >= bottom) continue
            val end = item.offset.toLong() + item.size
            if (end > top && (!requireEnd || end <= bottom)) keys.add(item.key)
        }
        return keys
    }
    // The runner may also wait for this exact frame before starting a tool batch.
    val replyDraw = remember { mutableStateOf<ReplyAdmissionFrame?>(null) }
    fun admissionFrame(): ReplyAdmissionFrame? {
        val revision = actions.replyAdmissionRevision ?: return null
        val keys = actions.replyAdmissionKeys
        if (keys.isEmpty() || !presentationActive || !scrollResumed || !pageActive ||
            initialPositionPending || currentRetainingRows) {
            if (app.daiyu.android.diagnostics.ChatGeometryTrace.active)
                app.daiyu.android.diagnostics.ChatGeometryTrace.record("reply_admission_viewport",
                    "revision" to revision, "keys" to keys.size, "presentation" to presentationActive,
                    "resumed" to scrollResumed, "page_active" to pageActive, "position_pending" to initialPositionPending,
                    "retaining" to currentRetainingRows)
            return null
        }
        val layout = listState.layoutInfo
        if (layout.visibleItemsInfo.isEmpty()) return null
        val visible = measuredReplyKeys(layout, requireEnd = false) ?: return null
        val targets = keys.map { currentAssistants[it] ?: return null }
        if (app.daiyu.android.diagnostics.ChatGeometryTrace.active) {
            val visibleTargets = targets.filter { it.listKey in visible }
            app.daiyu.android.diagnostics.ChatGeometryTrace.record("reply_admission_row",
                "revision" to revision, "targets" to targets.size, "visible" to visibleTargets.size,
                "projection_ready" to visibleTargets.count { projectionReady(it) },
                "reveal_settled" to visibleTargets.count { revealSettled(it) },
                "exact_revision" to visibleTargets.count { nestedStates[it.listKey]?.receipt?.admissionRevision == revision })
        }
        if (targets.any { it.listKey in visible &&
            (!projectionReady(it) || !revealSettled(it) ||
                nestedStates[it.listKey]?.receipt?.admissionRevision != revision) }) return null
        return ReplyAdmissionFrame(revision, targets, targets.none { it.listKey in visible })
    }
    LaunchedEffect(listState, actions.replyAdmissionRevision, actions.replyAdmissionKeys) {
        snapshotFlow { admissionFrame() }.collect { frame ->
            replyDraw.value = frame
            if (frame != null) chatView.invalidate()
        }
    }
    // Read confirmation observes existing measured layout only; it never changes follow/scroll.
    // A raw callback change wakes the observer, but is not itself a new receipt.
    // Restart only for a host-bound observation or a new page visit. Ordinary
    // callback churn must not starve an unchanged, already measured answer.
    val readOwner = currentReadAction as? CompletionReadAction
    val readVisit = resumeFollowEpoch
    LaunchedEffect(listState, actions.hasCompletionToRead, readOwner, readVisit) {
        if (!actions.hasCompletionToRead) return@LaunchedEffect
        snapshotFlow {
            val layout = listState.layoutInfo
            val completed = if (!presentationActive || !scrollResumed || initialPositionPending || !pageActive || currentRetainingRows) emptyList() else {
                val visibleKeys = measuredReplyKeys(layout, requireEnd = true).orEmpty()
                completedVisibleTurns(visibleKeys, currentAssistants, ::projectionReady, ::revealSettled)
            }
            Triple(currentReadAction, layout, completed)
        }.collect { (_, _, completed) ->
            if (presentationActive && scrollResumed && pageActive && !initialPositionPending && !currentRetainingRows && completed.isNotEmpty()) {
                // Wait for the formatted terminal body, not a shorter raw-text placeholder.
                withFrameNanos { }
                withFrameNanos { }
                if (readVisit != resumeFollowEpoch || readOwner !== (currentReadAction as? CompletionReadAction)) return@collect
                val layout = listState.layoutInfo
                val stillVisible = measuredReplyKeys(layout, requireEnd = true).orEmpty()
                val current = currentAssistants
                actions.onVisibleCompleted(completed.filter {
                    presentationActive && scrollResumed && pageActive && !initialPositionPending && !currentRetainingRows && it.listKey in stillVisible && current[it.listKey] == it && projectionReady(it) && revealSettled(it)
                }.map { it.listKey }.toSet())
            }
        }
    }
    // Wait only on the incoming, bottom-following visit. A changing stream or a new
    // archive layout must never restart the budget or postpone the old page's release.
    val partialSidebarWindow by rememberUpdatedState(scrollRequest?.bottomAlignRecentWindow == true)
    var projectionWaitExpired by remember(listState) { mutableStateOf(false) }
    var historyGapWaitExpired by remember(listState) { mutableStateOf(false) }
    if (sidebarLandingPending && allowPendingProjection) {
        LaunchedEffect(listState) {
            delay(SidebarProjectionBudgetMs)
            projectionWaitExpired = true
        }
        if (partialSidebarWindow) LaunchedEffect(listState) {
            delay(SidebarHistoryGapBudgetMs)
            historyGapWaitExpired = true
        }
    }
    fun needsSidebarHistory(layout: LazyListLayoutInfo): Boolean {
        if (!partialSidebarWindow || !sidebarLandingOwnsFollow() || historyGapWaitExpired ||
            currentIndexedHistory?.preview == false) return false
        // Offsets exclude toolbar padding. Only wait for space actually left above the tail.
        val first = layout.visibleItemsInfo.firstOrNull() ?: return false
        return first.index == 0 && first.offset > 1
    }
    val presentationTrace = remember(listState) { ChatPresentationTrace(System.identityHashCode(listState)) }
    LaunchedEffect(listState, presentationProgress) {
        snapshotFlow {
            val layout = listState.layoutInfo
            val missing = layout.visibleItemsInfo.count { item ->
                currentAssistants[item.key]?.let { !projectionReady(it) } == true
            }
            // LIST bits: history/retained/initial/page/presentation/resumed/empty/serial/formatted/items/history gap.
            val flags = (if (currentHistoryReady) 1L else 0L) or (if (currentRetainingRows) 2L else 0L) or
                (if (initialPositionPending) 4L else 0L) or (if (pageActive) 8L else 0L) or
                (if (presentationActive) 16L else 0L) or (if (scrollResumed) 32L else 0L) or
                (if (currentTurns.isEmpty() && currentTailIndex < 0) 64L else 0L) or
                (if (currentScrollSerial == null || currentScrollSerial == consumedScrollSerial) 128L else 0L) or
                (if (missing == 0) 256L else 0L) or (if (layout.visibleItemsInfo.isNotEmpty()) 512L else 0L) or
                (if (!initialPositionPending && needsSidebarHistory(layout)) ChatPresentationSnapshot.LIST_HISTORY_GAP else 0L)
            ChatPresentationSnapshot(flags, layout.totalItemsCount, layout.viewportSize.width, layout.viewportSize.height, missing)
        }.collect {
            presentationTrace.record(ChatPresentationPhase.LIST, it)
            presentationProgress?.invoke(ChatPresentationPhase.LIST, it)
        }
    }
    val switchListDraw = LocalSidebarSwitchListDraw.current
    val pageLanding = LocalChatPageLanding.current
    // Keep sampling the mounted reply independently of the short list-motion budget. Bind to this
    // mounted running reply, but read the latest source and cuts on every sample.
    val switchVisit = remember(runningReply?.listKey, reopenedControl, resumeFollowEpoch) { Any() }
    val switchProbe by rememberUpdatedState<(Any, Long, Long) -> Boolean> { visit, selection, started ->
        if (visit !== switchVisit || runningReply == null || !ChatGeometryTrace.active) false
        else androidx.compose.runtime.snapshots.Snapshot.withoutReadObservation {
            val elapsed = android.os.SystemClock.uptimeMillis() - started
            if (elapsed > 1_200L) return@withoutReadObservation false
            val reply = runningReply
            val control = reopenedControl?.takeIf { it.matches(reply) }
            val split = reconnectPartsByKey[reply.listKey]
            val liveRow = split?.parts?.lastOrNull()?.turn?.listKey ?: reply.listKey
            ChatGeometryTrace.sample("reply_switch_entry", "switch" to selection, "elapsed_ms" to elapsed,
                "reply" to control?.diagnosticId, "row" to ChatGeometryTrace.replayOwnerId(reply.listKey),
                "tail_owner" to nestedTail.diagnosticOwner, "cuts" to (split?.placedIds?.size ?: 0),
                "snapshot_chars" to reopenedSnapshot?.diagnosticTextLength(), "ui_text_chars" to reply.diagnosticTextLength(),
                "snapshot_applied" to reopenBaselineApplied, "restore_eligible" to restoreOnEntry,
                "paused" to replyPlayback?.paused, "projected" to projectionReady(reply),
                "settled" to revealSettled(reply), "typing_pending" to nestedTail.textClearance.typingPending)
            control?.traceSwitchBody(selection, elapsed, liveRow)
            true
        }
    }
    SideEffect { onViewportReady(!initialPositionPending && incomingTurns.isNotEmpty()) }
    // A receipt owns the observation too. Never redirect the previous collector to a
    // new request. A new collector samples even when both Boolean results are true.
    LaunchedEffect(listState, onPresentationReady) {
        snapshotFlow {
            val layout = listState.layoutInfo
            // Ordinary restore still requires every projection. Sidebar readiness below
            // only depends on finished replies, never on live typing or draw callbacks.
            val formatted = allowPendingProjection || layout.visibleItemsInfo.none { item ->
                val turn = currentAssistants[item.key] ?: return@none false
                !projectionReady(turn)
            }
            val confirmedEmpty = currentHistoryReady && currentTurns.isEmpty() && currentTailIndex < 0
            val landingReady = !sidebarLandingOwnsFollow() || sidebarLandingAligned(layout)
            if (sidebarLandingOwnsFollow() && !confirmedEmpty) {
                if (needsSidebarHistory(layout)) return@snapshotFlow false
                if (!projectionWaitExpired && layout.visibleItemsInfo.any { item ->
                        val reply = currentAssistants[item.key] ?: return@any false
                        reply.status != RunStatus.RUNNING && !reply.isStreaming && !projectionReady(reply)
                    }) return@snapshotFlow false
            }
            currentHistoryReady && !currentRetainingRows &&
                layout.viewportSize.width > 0 && layout.viewportSize.height > 0 &&
                (confirmedEmpty || !initialPositionPending && layout.visibleItemsInfo.isNotEmpty() &&
                    (currentScrollSerial == null || currentScrollSerial == consumedScrollSerial) && formatted && landingReady)
        }.collect { ready -> onPresentationReady(ready) }
    }

    val checkpoint by rememberUpdatedState(onViewportCheckpoint)
    val checkpointTransient by rememberUpdatedState(submissionPreview != null || revisionExit != null)
    LaunchedEffect(listState, onViewportCheckpoint != null) {
        if (checkpoint == null) return@LaunchedEffect
        snapshotFlow {
            if (!presentationActive || !pageActive || !scrollResumed || !currentHistoryReady ||
                initialPositionPending || currentRetainingRows || listState.isScrollInProgress ||
                currentNestedTail.scroller?.isScrollInProgress == true || checkpointTransient ||
                currentScrollSerial != null && currentScrollSerial != consumedScrollSerial) return@snapshotFlow null
            if (followBottom) return@snapshotFlow ViewportCheckpoint(null)
            val index = listState.firstVisibleItemIndex
            val row = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.index == index } ?: return@snapshotFlow null
            val key = row.key as? String ?: return@snapshotFlow null
            val owner = if (index < currentHistoryPrefix) {
                currentIndexedHistory?.let { if (it.slotKey(index) == key) it.slotOwner(index) else null }
            } else currentTurns.getOrNull(index - currentHistoryPrefix)?.takeIf { it.listKey == key }?.ownerMessageId
            if (owner.isNullOrBlank() || owner.length > 200 || key.isBlank() || key.length > 1024) return@snapshotFlow null
            ViewportCheckpoint(ChatViewportAnchor(owner, key, listState.firstVisibleItemScrollOffset
                .coerceIn(0, ChatViewportAnchor.MAX_OFFSET)))
        }.collect { value -> if (value != null) checkpoint?.invoke(value.anchor) }
    }

    DisposableEffect(userMessageEntrance, listState) {
        onDispose { userMessageEntrance?.updatePlacement(listState, false) }
    }
    fun entrancePlacement(entrance: UserMessageEntranceMotion): String {
        val layout = listState.layoutInfo
        val item = layout.visibleItemsInfo.firstOrNull { item ->
            val row = currentTurns.getOrNull(item.index - currentHistoryPrefix) as? ChatTurnUi.User
            row != null && item.key == row.listKey &&
                (row.matchesKey(entrance.request.key) || row.matchesKey(entrance.request.messageId))
        }
        val visibleBottom = layout.viewportEndOffset - currentOcclusionPx
        return when {
            !presentationActive || !pageActive || !scrollResumed -> "inactive"
            initialPositionPending || currentRetainingRows -> "initial_layout"
            currentScrollSerial != null && currentScrollSerial != consumedScrollSerial -> "pending_scroll"
            item == null -> "row_not_measured"
            item.size <= 0 || item.offset >= visibleBottom || item.offset + item.size <= visibleTop(layout) -> "row_outside_viewport"
            followBottom && listState.canScrollForward -> "tail_not_aligned"
            // A detached viewport won't scroll to clear the composer. Reveal the visible part in place.
            followBottom && item.offset + item.size > visibleBottom - currentFollowClearancePx + 1 -> "row_below_clearance"
            else -> "ready"
        }
    }
    fun resumeSupplementFollow(request: UserMessageEntrance) {
        val anchor = request.supplementAnchor ?: return
        // One opportunity, not a pending jump after a gesture, navigation or page return.
        request.supplementAnchor = null
        if (request.claimed || followBottom || !presentationActive || !pageActive || !scrollResumed ||
            initialPositionPending || currentRetainingRows || currentRevisionExit != null || holdingReplacement ||
            handoffPointer.pressed || currentDragging || listState.isScrollInProgress ||
            nestedStates[anchor]?.scroller?.isScrollInProgress == true || disclosureViewport.active != null ||
            exactNavigationOwnsScroll || navigationAnchor != null || navigationStepJob?.isActive == true ||
            currentScrollSerial != consumedScrollSerial) return
        // A bounded reply can leave the outer list at its end but follow detached.
        // Judge the previous tail, not the distance added by the new bubble and reply.
        val layout = listState.layoutInfo
        val previous = layout.visibleItemsInfo.firstOrNull { it.key == anchor } ?: return
        val top = visibleTop(layout)
        val bottom = layout.viewportEndOffset - currentOcclusionPx
        val end = previous.offset + previous.size
        if (previous.size <= 0 || previous.offset >= bottom || end <= top || end - bottom > bottom - top) return
        if (currentTurns.none { it is ChatTurnUi.User && !it.pending && it.id == request.messageId }) return
        wasDragged = false
        followBottom = true
        traceSendScroll("supplement_resume")
    }
    LaunchedEffect(userMessageEntrance, listState) {
        val entrance = userMessageEntrance ?: return@LaunchedEffect
        resumeSupplementFollow(entrance.request)
        snapshotFlow { entrancePlacement(entrance) }.collect { placement ->
            val positioned = placement == "ready"
            entrance.updatePlacement(listState, positioned)
            entrance.request.trace("placement", "ready" to positioned, "reason" to placement,
                "edit" to (submissionPreview?.isEdit == true), "revision_exit" to (currentRevisionExit != null),
                "replacement_space" to holdingReplacement)
        }
    }

    // The reserve reuses the removed row's key to hold the old extent. If the lazy list
    // follows that key into the reserve, hand the viewport to the edited row instead.
    val editEntrance = userMessageEntrance?.takeIf { it.request.editReplacement }
    val editGesture = remember(editEntrance) { touchEpoch }
    val editNavigation = remember(editEntrance) { currentScrollSerial }
    LaunchedEffect(editEntrance, listState) {
        val entrance = editEntrance ?: return@LaunchedEffect
        val index = snapshotFlow {
            if (currentRevisionExit != null || !entrance.request.revisionReady ||
                touchEpoch != editGesture || currentScrollSerial != editNavigation ||
                currentDragging || listState.isScrollInProgress) return@snapshotFlow null
            val placeholder = replacementPlaceholder ?: return@snapshotFlow null
            val placement = entrancePlacement(entrance)
            if (placement != "row_not_measured" && placement != "row_outside_viewport" &&
                placement != "tail_not_aligned") return@snapshotFlow null
            val layout = listState.layoutInfo
            if (layout.visibleItemsInfo.none { it.key == placeholder &&
                    it.offset < layout.viewportEndOffset - currentOcclusionPx &&
                    it.offset + it.size > visibleTop(layout) }) return@snapshotFlow null
            currentTurns.indexOfLast { it is ChatTurnUi.User &&
                (it.matchesKey(entrance.request.key) || it.matchesKey(entrance.request.messageId)) }
                .takeIf { it >= 0 }?.plus(currentHistoryPrefix)
        }.first { it != null } ?: return@LaunchedEffect
        if (!replacementSpace.releaseEdit(entrance.request.key)) return@LaunchedEffect
        disclosureViewport.cancelAnchor()
        listState.requestScrollToItem(index)
        entrance.request.trace("replacement_viewport_released")
    }

    // One delayed sample per edit: separate a missing row, a viewport gate and an
    // entrance still transparent after the normal revision/IME/entrance transitions.
    LaunchedEffect(userMessageEntrance, listState) {
        val entrance = userMessageEntrance?.takeIf { it.request.editReplacement } ?: return@LaunchedEffect
        val gestureAtStart = touchEpoch
        delay(900)
        fun blocked(placement: String) = placement != "inactive" &&
            (placement == "row_not_measured" || placement == "row_outside_viewport" || entrance.progress.value == 0f)
        val placement = entrancePlacement(entrance)
        if (!blocked(placement)) return@LaunchedEffect
        val projected = currentTurns.any { it is ChatTurnUi.User &&
            (it.matchesKey(entrance.request.key) || it.matchesKey(entrance.request.messageId)) }
        android.util.Log.w("DaiyuEditBubble", "edit_bubble_waiting placement=$placement projected=$projected " +
            "revision_ready=${entrance.request.revisionReady} revision_exit=${currentRevisionExit != null} " +
            "positioned=${entrance.positioned} progress_bucket=${(entrance.progress.value * 10).toInt()} " +
            "replacement_space=$holdingReplacement follow_bottom=$followBottom gesture=${touchEpoch != gestureAtStart}")
        val recovered = withTimeoutOrNull(10_000) {
            snapshotFlow { entrancePlacement(entrance).let { it to blocked(it) } }.first { !it.second }.first
        }
        if (recovered != null && recovered != "inactive") {
            android.util.Log.i("DaiyuEditBubble", "edit_bubble_wait_cleared placement=$recovered " +
                "replacement_space=$holdingReplacement follow_bottom=$followBottom gesture=${touchEpoch != gestureAtStart}")
        }
    }

    fun navigationSlot(index: Int) = scrollSlot(index, currentIndexedHistory, currentHistoryPrefix, currentTurns)

    // A numeric animation would otherwise keep scrolling through an unrelated
    // replacement until animateScrollToItem returns. Never cancel for text growth.
    SideEffect {
        val target = navigationAnchor
        if (target != null && navigationSlot(target.index) != target) {
            cancelNavigationStep()
            navigationAnchor = null
        }
    }

    fun visibleMessageEnd(index: Int): Boolean {
        val key = navigationSlot(index)?.key ?: return false
        val layout = listState.layoutInfo
        val bottom = layout.viewportEndOffset - currentOcclusionPx
        val item = layout.visibleItemsInfo.firstOrNull { it.index == index && it.key == key } ?: return false
        val end = item.offset + item.size
        return item.size > 0 && item.offset < bottom && end > visibleTop(layout) && end <= bottom + 1
    }

    fun navigationTargets(): MessageNavigationTargets {
        val lastMessage = currentHistoryPrefix + currentTurns.lastIndex
        // Older rows may still be visible above the latest message, even when it has reached its end.
        val anchor = if (followBottom) lastMessage else {
            navigationAnchor?.takeIf { navigationSlot(it.index) == it }?.index
                ?: if (visibleMessageEnd(lastMessage)) lastMessage
                else listState.firstVisibleItemIndex.coerceAtMost(lastMessage.coerceAtLeast(0))
        }
        val inner = currentNestedTail
        // Streaming can briefly leave room below the viewport while the active follower catches up.
        // Returning to the bottom is only useful when the user has detached from that follower.
        return MessageNavigationTargets(lastMessage, anchor,
            canGoTop = listState.canScrollBackward || inner.bounded && inner.scrollOffset > 0f,
            canGoBottom = !followBottom && (listState.canScrollForward ||
                inner.bounded && inner.scrollOffset < inner.maxOffset || listState.canScrollBackward))
    }

    fun navigateMessages(action: MessageNavigationAction) {
        if (!navigationAvailable) return
        val targets = navigationTargets()
        if (!targets.enabled(action)) return
        val index = when (action) {
            MessageNavigationAction.TOP -> 0
            MessageNavigationAction.PREVIOUS -> targets.anchor - 1
            MessageNavigationAction.NEXT -> targets.anchor + 1
            MessageNavigationAction.BOTTOM -> currentTailIndex
        }
        if (index < 0) return
        val toBottom = action == MessageNavigationAction.BOTTOM
        val destination = navigationSlot(if (toBottom) targets.lastMessageIndex else index) ?: return
        cancelNavigationStep()
        disclosureViewport.cancelAnchor()
        replacementSpace.clearAnchor()
        consumedScrollSerial = currentScrollSerial
        touchEpoch++
        wasDragged = false
        followBottom = toBottom
        resumeFollowPending = toBottom
        navigationAnchor = destination
        if (toBottom) {
            val tail = currentNestedTail
            tail.boundaryDelta = 0f
            if (tail.bounded) tail.scrollOffset = tail.maxOffset.toFloat()
            traceSendScroll("navigation_bottom")
            listState.requestScrollToItem(index, Int.MAX_VALUE / 4)
        } else {
            nestedStates[destination.key]?.takeIf { destination.live && destination.assistant }?.let { viewport ->
                viewport.bounded = false
                viewport.boundaryDelta = 0f
                viewport.viewportOffset = 0
                viewport.scrollOffset = 0f
            }
            if (action == MessageNavigationAction.TOP) {
                listState.requestScrollToItem(index)
            } else {
                // Retain the logical destination immediately so quick taps continue from it.
                val serial = currentScrollSerial
                val gesture = touchEpoch
                fun ownsStep() = navigationAvailable && currentScrollSerial == serial && touchEpoch == gesture &&
                    navigationAnchor == destination && navigationSlot(index) == destination
                val step = navigationScope.launch(start = CoroutineStart.LAZY) {
                    var landed = false
                    try {
                        if (ownsStep()) {
                            listState.animateScrollToItem(index)
                            landed = ownsStep()
                        }
                    } finally {
                        if (navigationStepJob === coroutineContext[Job]) {
                            navigationStepJob = null
                            if (!landed) navigationAnchor = null
                            noteNavigationScroll()
                        }
                    }
                }
                navigationStepJob = step
                step.start()
            }
        }
        noteNavigationScroll()
    }

    // Keep source publication separate from actual draws so a stationary viewport can be diagnosed.
    SideEffect {
        if (ChatGeometryTrace.active && presentationActive && pageActive && scrollResumed) {
            val rows = currentTurns
            val last = rows.lastOrNull()
            val tail = last as? ChatTurnUi.Assistant
            val user = last as? ChatTurnUi.User ?: rows.getOrNull(rows.lastIndex - 1) as? ChatTurnUi.User
            val work = tail?.workProcess
            ChatGeometryTrace.record("chat_tail_follow_source",
                "row" to ChatGeometryTrace.replayOwnerId(last?.listKey), "status" to tail?.status?.name,
                "reply_owner" to ChatGeometryTrace.replayOwnerId(tail?.ownerMessageId),
                "user_row" to ChatGeometryTrace.replayOwnerId(user?.listKey), "user_pending" to user?.pending,
                "incoming_rows" to incomingTurns.size, "live_rows" to rows.size,
                "history_rows" to currentHistoryPrefix, "retained" to currentRetainingRows,
                "streaming" to tail?.isStreaming, "parts" to tail?.content?.size,
                "workflow_segments" to work?.segments?.size,
                "workflow_steps" to work?.segments?.sumOf { it.steps.size },
                "workflow_completed" to work?.completedStepCount,
                "workflow_running" to work?.running)
        }
    }
    fun traceTailFollowDraw() {
        if (!ChatGeometryTrace.active) return
        // The probe is passive: reading a gate must not itself schedule a new draw.
        androidx.compose.runtime.snapshots.Snapshot.withoutReadObservation {
            if (!pageActive || !scrollResumed || !presentationActive) return@withoutReadObservation
            val rows = currentTurns
            val last = rows.lastOrNull()
            val tail = last as? ChatTurnUi.Assistant
            val user = last as? ChatTurnUi.User ?: rows.getOrNull(rows.lastIndex - 1) as? ChatTurnUi.User
            val layout = listState.layoutInfo
            if (!initialPositionPending) traceSendScroll("draw")
            val visibleItems = layout.visibleItemsInfo
            val measured = visibleItems.lastOrNull { last != null && it.key == last.listKey }
            val measuredUser = visibleItems.lastOrNull { user != null && it.key == user.listKey }
            val visibleTop = visibleTop(layout)
            val visibleBottom = layout.viewportEndOffset - currentOcclusionPx
            fun inViewport(item: LazyListItemInfo) = item.size > 0 &&
                minOf(item.offset + item.size, visibleBottom) > maxOf(item.offset, visibleTop)
            val firstVisible = visibleItems.firstOrNull(::inViewport)
            val lastVisible = visibleItems.lastOrNull(::inViewport)
            val inner = currentNestedTail
            ChatGeometryTrace.record("chat_tail_follow_draw",
                "row" to ChatGeometryTrace.replayOwnerId(last?.listKey),
                "reply_owner" to ChatGeometryTrace.replayOwnerId(tail?.ownerMessageId),
                "status" to tail?.status?.name,
                "user_row" to ChatGeometryTrace.replayOwnerId(user?.listKey),
                "user_visible" to (measuredUser?.let(::inViewport) == true),
                "layout_rows" to layout.totalItemsCount, "tail_index" to currentTailIndex,
                "first_visible_index" to firstVisible?.index, "last_visible_index" to lastVisible?.index,
                "outer_scrolling" to listState.isScrollInProgress, "inner_migrating" to inner.migrating,
                "follow" to followBottom, "can_follow" to canFollowBottom(),
                "initial_pending" to initialPositionPending, "resume_pending" to resumeFollowPending,
                "resume_sections_ready" to tail?.let(::resumeSectionsLaidOut),
                "projected" to tail?.let(::projectionReady), "reveal_settled" to tail?.let(::revealSettled),
                "typing_pending" to inner.textClearance.typingPending,
                "scroll_request_pending" to (currentScrollSerial != null && currentScrollSerial != consumedScrollSerial),
                "disclosure_owns_anchor" to (disclosureViewport.active != null),
                "gesture" to touchEpoch, "dragging" to currentDragging, "draw_enabled" to !initialPositionPending,
                "measured" to (measured != null), "visible" to (measured?.let(::inViewport) == true),
                "tail_clipped_below" to measured?.let { it.offset + it.size > visibleBottom },
                "outer_can_scroll" to listState.canScrollForward, "inner_bounded" to inner.bounded,
                "inner_at_end" to (inner.scrollOffset >= inner.maxOffset - 0.5f))
        }
    }

    val viewportHeightPx = remember { mutableIntStateOf(0) }
    val canRetainReplies = pageActive && presentationActive && scrollResumed && !retainingRows &&
        !initialPositionPending && revisionExit == null && regeneration == null
    val historyPin = if (canRetainReplies)
        rememberReplyScrollPin(tailAssistant?.listKey, revealResetEpoch, liveReply) {
            !followBottom && (currentDragging || listState.isScrollInProgress)
        } else null
    // Separate from live playback: a settled return must not rearm tail clearance or follow.
    val settledPins = if (canRetainReplies && historyPin == null && !liveReply)
        remember(listState, currentTailKey) { SettledReplyPins() } else null
    val touchExploration = exploration
    val exposeSemantics = exposeChatSemantics(touchExploration)
    // Keep the list's semantics policy independent of the physical viewport. A screen
    // reader still receives every cell, including those well outside the visible clip.
    val tableViewport = if (touchExploration) null else remember(clearanceLayout, listState) {
        MarkdownTableViewport { clearanceLayout.coordinates }
    }
    // A send failure is interactive: never draw part of its hit target in a reclaimed
    // list gap. Use the split-row spacing and top up ordinary boundaries as usual,
    // leaving only the boundary immediately before the failure for noticePadding.
    val turnSpacing = localSendFailureKey != null || (indexedHistory?.separateTurns == true && indexedPrefixSize > 0)
    val replySegments = rememberReplySegments(listState, exposeSemantics) { clearanceLayout.coordinates }
    Box(modifier.fillMaxSize()) {
      Layout(modifier = Modifier.fillMaxSize().then(messageBackdrop?.capture ?: Modifier), content = {
        LazyColumn(state = listState, flingBehavior = archiveFling, userScrollEnabled = pageActive && !initialPositionPending && !retainingRows && presentationActive,
            modifier = Modifier.testTag("chat-messages").fillMaxSize()
                .nestedScroll(historyGestures)
                .then(clearanceLayout)
                .onPlaced { clearanceLayout.coordinates = it }
                .onGloballyPositioned { coordinates ->
                    clearanceLayout.coordinates = coordinates
                    if (coordinates.isAttached) scheduleFollowClearance()
                }
                .drawWithContent {
                    if (app.daiyu.android.diagnostics.ChatGeometryTrace.active) {
                        val coords = clearanceLayout.coordinates?.takeIf { it.isAttached }
                        val layout = listState.layoutInfo
                        val first = layout.visibleItemsInfo.firstOrNull { it.size > 0 && it.offset + it.size > visibleTop(layout) }
                        val tail = currentTurns.lastOrNull() as? ChatTurnUi.Assistant
                        val handoff = currentNestedTail
                        if (!initialPositionPending && handoff.edgeHandoffDrawCount < 6 &&
                            System.nanoTime() <= handoff.edgeHandoffDrawUntilNs) {
                            val row = layout.visibleItemsInfo.firstOrNull { it.key == assistantOwnerKey }
                            val preceding = row?.let { tailRow -> layout.visibleItemsInfo.lastOrNull { it.index < tailRow.index } }
                            val viewport = handoff.viewportCoordinates?.takeIf { it.isAttached }
                            val paintedOrigin = if (coords != null && viewport != null)
                                coords.localPositionOf(viewport, Offset.Zero).y - handoff.scrollOffset else null
                            handoff.edgeHandoffDrawCount++
                            app.daiyu.android.diagnostics.ChatGeometryTrace.sample("chat_tail_edge_handoff_draw",
                                "owner" to handoff.diagnosticOwner, "draw" to handoff.edgeHandoffDrawCount,
                                "touch_epoch" to touchEpoch, "dragging" to currentDragging,
                                "scrolling" to listState.isScrollInProgress, "follow" to followBottom,
                                "expected_origin_px" to handoff.edgeHandoffExpectedOrigin,
                                "total_consumed_y_px" to handoff.edgeHandoffConsumedY,
                                "anchor_index" to listState.firstVisibleItemIndex,
                                "anchor_offset_px" to listState.firstVisibleItemScrollOffset,
                                "preceding_index" to preceding?.index, "preceding_offset_px" to preceding?.offset,
                                "preceding_height_px" to preceding?.size,
                                "row_offset_px" to row?.offset, "row_height_px" to row?.size,
                                "placed_row_origin_px" to handoff.itemOrigin, "painted_origin_px" to paintedOrigin,
                                "list_top_px" to coords?.positionInWindow()?.y,
                                "viewport_start_px" to layout.viewportStartOffset,
                                "bottom_padding_px" to layout.afterContentPadding,
                                "inner_offset_px" to handoff.scrollOffset, "viewport_offset_px" to handoff.viewportOffset)
                        }
                        userMessageEntrance?.takeIf { it.request.editReplacement }?.let { motion ->
                            val request = motion.request
                            val row = currentTurns.lastOrNull {
                                it is ChatTurnUi.User && (it.matchesKey(request.key) || it.matchesKey(request.messageId))
                            } as? ChatTurnUi.User
                            val measured = layout.visibleItemsInfo.firstOrNull { row != null && it.key == row.listKey }
                            val visibleBottom = layout.viewportEndOffset - currentOcclusionPx
                            val revision = currentRevisionExit
                            request.traceEditDraw("row_projected" to (row != null), "preview" to row?.pending,
                                "row_measured" to (measured != null), "row_size_px" to measured?.size,
                                "visible" to (measured != null && measured.size > 0 && measured.offset < visibleBottom &&
                                    measured.offset + measured.size > visibleTop(layout)),
                                "old_suffix_fading" to (revision != null), "old_suffix_hidden" to (revision?.alpha?.value == 0f),
                                "list_draw_enabled" to !initialPositionPending, "replacement_space" to holdingReplacement,
                                "entrance_placed" to motion.positioned, "revision_ready" to request.revisionReady,
                                "entrance_progress_bucket" to (motion.progress.value * 10).toInt(),
                                "follow_bottom" to followBottom, "pending_scroll" to
                                    (currentScrollSerial != null && currentScrollSerial != consumedScrollSerial))
                        }
                        regenerationTrace?.let { trace ->
                            val measuredTail = layout.visibleItemsInfo.lastOrNull { it.key == currentTailKey }
                            val tailOverflow = measuredTail?.let {
                                it.offset + it.size + layout.afterContentPadding - layout.viewportEndOffset
                            }
                            val atEnd = tailOverflow != null && tailOverflow <= 1
                            val fading = currentRevisionExit != null
                            val state = listOf(fading, placedRegeneration, initialPositionPending,
                                measuredTail != null, atEnd, followBottom, touchEpoch)
                            if (trace.drawState != state) {
                                trace.drawState = state
                                app.daiyu.android.diagnostics.ChatGeometryTrace.record("regeneration_position_draw",
                                    "trace" to trace.id, "fading_original" to fading,
                                    "placed" to placedRegeneration, "drawing" to !initialPositionPending,
                                    "tail_measured" to (measuredTail != null), "tail_overflow_px" to tailOverflow,
                                    "first_index" to first?.index, "first_offset_px" to first?.offset,
                                    "tail_status" to tail?.status?.name, "follow_bottom" to followBottom,
                                    "touch_epoch" to touchEpoch)
                            }
                        }
                        val (geometryTail, recoveryFields) = androidx.compose.runtime.snapshots.Snapshot.withoutReadObservation {
                            val geometryTail = layout.visibleItemsInfo.lastOrNull { it.key == currentTailKey }
                            // Only enrich existing draws of a stationary, completed reply. No new frame observer.
                            val settled = if (tail != null && tail.status == RunStatus.COMPLETED && !tail.isStreaming &&
                                tail.listKey == currentTailKey && geometryTail != null && followBottom && !currentDragging &&
                                !initialPositionPending && pageActive && presentationActive && scrollResumed) {
                                val preceding = layout.visibleItemsInfo.lastOrNull { it.index < geometryTail.index }
                                val viewport = handoff.viewportCoordinates?.takeIf { it.isAttached }
                                val safeBottom = layout.viewportEndOffset -
                                    maxOf(layout.afterContentPadding, currentOcclusionPx + currentFollowClearancePx)
                                arrayOf<Pair<String, Any?>>(
                                    "settled_owner" to handoff.diagnosticOwner,
                                    "paint_origin_px" to if (coords != null && viewport != null)
                                        coords.localPositionOf(viewport, Offset.Zero).y - handoff.scrollOffset else null,
                                    "tail_overflow_px" to geometryTail.offset + geometryTail.size - safeBottom,
                                    "anchor_index" to listState.firstVisibleItemIndex,
                                    "anchor_offset_px" to listState.firstVisibleItemScrollOffset,
                                    "first_owner" to ChatGeometryTrace.replayOwnerId(first?.key as? String),
                                    "preceding_size_px" to preceding?.size, "preceding_offset_px" to preceding?.offset,
                                    "history_prefix" to currentHistoryPrefix, "landing_pending" to sidebarLandingPending,
                                    "can_follow" to canFollowBottom(), "reveal_settled" to revealSettled(tail),
                                    "correction_posted" to clearanceLayout.correctionPosted,
                                    "restore_sum_px" to clearanceLayout.tracedRestorePx,
                                    "follow_sum_px" to clearanceLayout.tracedFollowPx)
                            } else emptyArray()
                            geometryTail to arrayOf(
                                *settled,
                                "resume_epoch" to resumeFollowEpoch, "resume_pending" to resumeFollowPending,
                                "resume_sections_laid_out" to tail?.let(::resumeSectionsLaidOut),
                                "reopen_waiting_baseline" to (restoreOnEntry && !reopenBaselineApplied),
                                "reopen_baseline_applied" to reopenBaselineApplied,
                                "tail_projected" to tail?.let(::projectionReady),
                                "tail_content_px" to currentNestedTail.contentHeight)
                        }
                        app.daiyu.android.diagnostics.ChatGeometryTrace.record("chat_list_draw",
                            "drawing" to !initialPositionPending, "retaining_rows" to currentRetainingRows,
                            "list_top_px" to coords?.positionInWindow()?.y, "list_height_px" to coords?.size?.height,
                            "list_visible_top_px" to coords?.boundsInWindow()?.top, "list_visible_bottom_px" to coords?.boundsInWindow()?.bottom,
                            "header_inset_px" to currentHeaderInsetPx, "editor_inset_px" to currentOcclusionPx,
                            "viewport_start_px" to layout.viewportStartOffset, "top_padding_px" to layout.beforeContentPadding,
                            "first_index" to first?.index, "first_offset_px" to first?.offset, "first_size_px" to first?.size,
                            "last_visible_index" to layout.visibleItemsInfo.lastOrNull()?.index,
                            "total_layout_items" to layout.totalItemsCount, "turn_count" to currentTurns.size,
                            "history_ready" to currentHistoryReady, "page_active" to pageActive,
                            "follow_bottom" to followBottom, "touch_epoch" to touchEpoch,
                            "dragging" to currentDragging, "scroll_in_progress" to listState.isScrollInProgress,
                            "scroll_serial_pending" to (currentScrollSerial != null && currentScrollSerial != consumedScrollSerial),
                            "presentation_active" to presentationActive, "tail_run_status" to tail?.status?.name,
                            "tail_streaming" to tail?.isStreaming, "tail_content_count" to tail?.content?.size,
                            "tail_measured_px" to geometryTail?.size, "tail_offset_px" to geometryTail?.offset,
                            *recoveryFields,
                            "follow_clearance_px" to currentFollowClearancePx,
                            "replacement_clearance_px" to replacementClearancePx,
                            "revision_alpha" to currentRevisionExit?.alpha?.value,
                            "regeneration_landed" to placedRegeneration,
                            "tail_bounded" to currentNestedTail.bounded, "tail_viewport_offset_px" to currentNestedTail.viewportOffset,
                            "tail_inner_scroll_px" to currentNestedTail.scrollOffset, "tail_max_offset_px" to currentNestedTail.maxOffset)
                    }
                    if (!initialPositionPending) chatScrollTrace("daiyu.chat.list.draw") { drawContent() }
                    traceTailFollowDraw()
                    if (!initialPositionPending) {
                        // A settled, actually drawn list can retire this visit's freeze. This does
                        // not consume the scroll command or participate in deciding the handoff.
                        if (pageLanding != null && !pageLanding.drawn && !sidebarLandingPending &&
                            presentationActive && pageActive && scrollResumed && !retainingRows) {
                            pageLanding.confirm(currentScrollSerial, consumedScrollSerial)
                        }
                        if (presentationActive && pageActive && scrollResumed && !retainingRows &&
                            scrollRequest?.snapToTarget == true && scrollRequest.serial == consumedScrollSerial) {
                            val targetKey = requestSlot?.key
                            val layout = listState.layoutInfo
                            val visible = layout.visibleItemsInfo.firstOrNull { it.key == targetKey && it.size > 0 }
                            if (visible != null && visible.offset + visible.size > visibleTop(layout) &&
                                visible.offset < layout.viewportEndOffset - currentOcclusionPx) {
                                onHistoryHitDraw(scrollRequest.serial)
                            }
                        }
                        if (historyAnchor != null && presentationActive && touchEpoch == requestTouchEpoch &&
                            !exactNavigationOwnsScroll && canFollowBottom() && !listState.isScrollInProgress) {
                            val tail = currentTailKey
                            if (tail != null && tail == currentTurns.lastOrNull()?.listKey)
                                historyAnchor.recordAligned(listState, currentTailIndex, tail)
                        }
                        if (presentationActive && sidebarLandingPending &&
                            (!sidebarLandingOwnsFollow() || sidebarLandingAligned(listState.layoutInfo))) {
                            chatView.post { sidebarLandingPending = false }
                        }
                        if (pageActive && presentationActive) ChatPageHostProbe.sampleList?.invoke(listState,
                            currentHistoryPrefix, currentIndexedHistory, currentTurns, visibleTop(listState.layoutInfo),
                            listState.layoutInfo.viewportEndOffset - currentOcclusionPx, listState.layoutInfo.visibleItemsInfo.count { item ->
                                currentAssistants[item.key]?.let { !projectionReady(it) } == true
                            }, true)
                        switchListDraw?.invoke describe@{ switchTrace ->
                            if (switchTrace?.captureFirstHistorySwipe == true && touchEpoch > 0) {
                                val layout = listState.layoutInfo
                                val top = visibleTop(layout)
                                val bottom = layout.viewportEndOffset - currentOcclusionPx
                                val archive = currentIndexedHistory
                                val exposed = currentHistoryPrefix > 0 && layout.visibleItemsInfo.any { item ->
                                    item.index < currentHistoryPrefix && item.size > 0 &&
                                        item.offset + item.size > top && item.offset < bottom &&
                                        archive?.slotKey(item.index) == item.key
                                }
                                switchTrace.firstHistoryFrame(touchEpoch,
                                    historyGestureObserved && historyScrollForward == false, handoffPointer.pressed,
                                    listState.isScrollInProgress, listState.canScrollBackward, currentHistoryPrefix,
                                    when (archive?.preview) { null -> "none"; true -> "near"; false -> "full" },
                                    exposed, listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset,
                                    handoffPointer.totalY.roundToInt(), currentNestedTail.scrollOffset.roundToInt())
                            }
                            if (switchTrace?.historyProbeOnly == true) return@describe ""
                            val layout = listState.layoutInfo
                            var pendingSettled = 0
                            var pendingRunning = 0
                            for (item in layout.visibleItemsInfo) {
                                val turn = currentAssistants[item.key] ?: continue
                                if (!projectionReady(turn)) {
                                    if (turn.status == RunStatus.RUNNING) pendingRunning++ else pendingSettled++
                                }
                            }
                            val rows = layout.visibleItemsInfo.take(10).joinToString(",") { item ->
                                val turn = currentTurns.getOrNull(item.index - currentHistoryPrefix)
                                val kind = if (turn?.listKey != item.key) 'x' else if (turn is ChatTurnUi.User) 'u' else 'a'
                                "$kind${item.index}:${item.offset}:${item.size}"
                            }
                            val listTop = clearanceLayout.coordinates?.takeIf { it.isAttached }?.positionInWindow()?.y
                            val tail = currentNestedTail
                            val last = layout.visibleItemsInfo.lastOrNull { it.index == currentTailIndex && it.key == currentTailKey }
                            val overflow = last?.let { it.offset + it.size + layout.afterContentPadding - layout.viewportEndOffset }
                            if (switchTrace?.captureGeometry == true) {
                                val viewport = tail.viewportCoordinates?.takeIf { it.isAttached }
                                val reply = currentTailKey?.let { currentAssistants[it] }
                                // Keep layout and painted positions separate: an inner scroll or a moved
                                // viewport can shift the reply even when the lazy-list anchor is unchanged.
                                // Lazy layout also reports rows behind the header or composer. Measure the
                                // uncovered part of the chat, not the intentional insets or a zero-size row.
                                val top = visibleTop(layout)
                                val bottom = layout.viewportEndOffset - currentOcclusionPx
                                val firstExposed = layout.visibleItemsInfo.firstOrNull {
                                    it.size > 0 && it.offset + it.size > top && it.offset < bottom
                                }
                                val firstReply = firstExposed?.let { currentAssistants[it.key] }
                                if (runningReply != null && reply?.listKey == runningReply.listKey && last != null) {
                                    switchTrace.beginReplySample()?.let { selection ->
                                        val started = android.os.SystemClock.uptimeMillis()
                                        val visit = switchVisit
                                        if (switchProbe(visit, selection, started)) navigationScope.launch {
                                            for (at in longArrayOf(80L, 240L, 520L, 900L)) {
                                                val remaining = started + at - android.os.SystemClock.uptimeMillis()
                                                if (remaining <= 0L) continue
                                                kotlinx.coroutines.delay(remaining)
                                                if (!switchProbe(visit, selection, started)) break
                                            }
                                        }
                                    }
                                }
                                switchTrace.recordSwitchGeometry(
                                    "deferred_landing" to (scrollRequest?.bottomAlignRecentWindow == true),
                                    "live_turns" to currentTurns.size, "first_exposed_index" to firstExposed?.index,
                                    "top_gap_px" to firstExposed?.let { (it.offset - top).coerceAtLeast(0) },
                                    "first_indexed" to firstExposed?.let { item ->
                                        item.index < currentHistoryPrefix && currentIndexedHistory?.slotKey(item.index) == item.key
                                    },
                                    "first_projected" to firstReply?.let(::projectionReady),
                                    "first_revealed" to firstReply?.let(::revealSettled),
                                    "rows" to rows, "total" to layout.totalItemsCount, "history_prefix" to currentHistoryPrefix,
                                    "anchor_index" to listState.firstVisibleItemIndex, "anchor_offset_px" to listState.firstVisibleItemScrollOffset,
                                    "list_top_px" to listTop, "height_px" to layout.viewportSize.height,
                                    "top_pad_px" to layout.beforeContentPadding, "bottom_pad_px" to layout.afterContentPadding,
                                    "occlusion_px" to currentOcclusionPx, "clearance_px" to currentFollowClearancePx,
                                    "pending_settled" to pendingSettled, "pending_running" to pendingRunning,
                                    "tail_owner" to tail.diagnosticOwner, "tail_index" to currentTailIndex,
                                    "tail_offset_px" to last?.offset, "tail_size_px" to last?.size, "overflow_px" to overflow,
                                    "content_px" to tail.contentHeight, "bounded" to tail.bounded,
                                    "viewport_offset_px" to tail.viewportOffset, "inner_scroll_px" to tail.scrollOffset,
                                    "paint_window_y_px" to viewport?.let { it.positionInWindow().y - tail.scrollOffset },
                                    "running" to (reply?.status == RunStatus.RUNNING), "streaming" to reply?.isStreaming,
                                    "projected" to reply?.let(::projectionReady), "revealed" to reply?.let(::revealSettled),
                                    "landing_pending" to sidebarLandingPending, "follow" to followBottom, "can_follow" to canFollowBottom(),
                                    "correction_posted" to clearanceLayout.correctionPosted, "restore_sum_px" to clearanceLayout.tracedRestorePx,
                                    "follow_sum_px" to clearanceLayout.tracedFollowPx, "dragging" to currentDragging,
                                    "scrolling" to listState.isScrollInProgress, "gesture" to touchEpoch)
                            }
                            "first=${listState.firstVisibleItemIndex}:${listState.firstVisibleItemScrollOffset} " +
                                "rows=$rows total=${layout.totalItemsCount} top=$listTop viewport=${layout.viewportSize.height} " +
                                "bottomPad=${layout.afterContentPadding} occlusion=$currentOcclusionPx clearance=$currentFollowClearancePx " +
                                "pendingSettled=$pendingSettled pendingRunning=$pendingRunning follow=$followBottom " +
                                "dragging=$currentDragging scrolling=${listState.isScrollInProgress} " +
                                "gesture=$touchEpoch pressed=${handoffPointer.pressed} dy=${handoffPointer.totalY.roundToInt()} " +
                                "prefix=$currentHistoryPrefix canBack=${listState.canScrollBackward} " +
                                "tail=${currentTailIndex}:${tail.contentHeight}:${tail.scrollOffset} tailOverflow=$overflow " +
                                "followStep=${tail.followDiagnostic} userEntrance=${userMessageEntrance?.progress?.value}"
                        }
                        val receipt = replyDraw.value
                        if (receipt != null && admissionFrame() == receipt) chatView.post {
                            if (app.daiyu.android.diagnostics.ChatGeometryTrace.active)
                                app.daiyu.android.diagnostics.ChatGeometryTrace.record("reply_admission_draw",
                                    "revision" to receipt.revision, "current_frame" to (replyDraw.value === receipt))
                            // Posting from this actual draw waits until the final frame's draw
                            // has returned. A newer source/revision cannot consume the receipt.
                            if (replyDraw.value === receipt && admissionFrame() == receipt) {
                                replyDraw.value = null
                                actions.onReplyAdmissionReady(receipt.revision)
                            }
                        }
                    }
                }
                .then(if (initialPositionPending) Modifier.clearAndSetSemantics {} else Modifier)
                .then(if (exposeSemantics) Modifier.semantics {
                    if (ChatGeometryTrace.active && indexedPrefixSize > 0) {
                        this[ArchiveFullyVisible] = {
                            val view = listState.layoutInfo
                            view.visibleItemsInfo.filter { row ->
                                row.index in 0 until indexedPrefixSize && row.size > 0 &&
                                    row.offset >= view.viewportStartOffset && row.offset + row.size <= view.viewportEndOffset
                            }.map { it.index }
                        }
                    }
                    this[ChatListMeasurePosition] = {
                        val layout = listState.layoutInfo
                        ChatListReadingPosition(listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset,
                            layout.visibleItemsInfo.lastOrNull()?.index == layout.totalItemsCount - 1)
                    }
                } else Modifier.clearAndSetSemantics {})
                .pointerInput(Unit) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                if (currentTailIndex < 0) return@awaitEachGesture
                traceSendScroll("before_press")
                if (initialPositionPending) {
                    down.consume()
                    do {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        event.changes.forEach { it.consume() }
                    } while (event.changes.any { it.pressed })
                    return@awaitEachGesture
                }
                val pressedTail = currentTailKey
                val pressedRequest = currentScrollSerial
                val layoutAtDown = listState.layoutInfo
                val safeBottomAtDown = layoutAtDown.viewportEndOffset -
                    maxOf(layoutAtDown.afterContentPadding, currentOcclusionPx + currentFollowClearancePx)
                val innerAtDown = currentNestedTail
                // An idle tap can pause following, but should not leave a stationary, aligned tail detached.
                // Keep deliberate interruption of an unfinished follow, dragging and disclosure unchanged.
                var idleTap = canFollowBottom() && !listState.isScrollInProgress &&
                    innerAtDown.scroller?.isScrollInProgress != true &&
                    (!innerAtDown.bounded || innerAtDown.scrollOffset >= innerAtDown.maxOffset - 1f) &&
                    layoutAtDown.visibleItemsInfo.lastOrNull { it.index == currentTailIndex && it.key == pressedTail }
                        ?.let { it.offset + it.size <= safeBottomAtDown + 1 } == true
                var released = false
                // A downward disclosure stays detached; an upward one may restore this press's follow intent.
                runningProbe("before_press")
                terminalProbe("before_press")
                disclosureViewport.pointerDown(followBottom)
                if (ChatGeometryTrace.active) ChatGeometryTrace.record("chat_tail_follow_press",
                    "row" to ChatGeometryTrace.replayOwnerId(currentTurns.lastOrNull()?.listKey),
                    "next_gesture" to (touchEpoch + 1), "follow_before" to followBottom,
                    "outer_can_scroll" to listState.canScrollForward)
                // A down over a child action also cancels follow and an in-flight user-message jump.
                followBottom = false; wasDragged = false
                consumedScrollSerial = currentScrollSerial
                touchEpoch++
                cancelNavigationStep()
                navigationAnchor = null
                historyGestureObserved = false
                val pointerEpoch = touchEpoch
                handoffPointer.begin(pointerEpoch, down.uptimeMillis)
                topEdge.begin()
                traceSendScroll("press")
                try {
                    do {
                        // Sample before nested scroll dispatch on Main, without consuming the event.
                        val initial = awaitPointerEvent(PointerEventPass.Initial)
                        val change = initial.changes.firstOrNull { it.id == down.id }
                        if (initial.changes.any { it.id != down.id && it.pressed }) handoffPointer.end(pointerEpoch)
                        if (change != null) handoffPointer.observe(change.position.y - change.previousPosition.y,
                            change.uptimeMillis, change.pressed)
                        val event = awaitPointerEvent(PointerEventPass.Final)
                        val pointer = event.changes.firstOrNull { it.id == down.id }
                        val movement = pointer?.let { it.position - down.position }
                        if (idleTap) {
                            idleTap = pointer != null && !pointer.isConsumed &&
                                pointer.uptimeMillis - down.uptimeMillis < viewConfiguration.longPressTimeoutMillis &&
                                movement != null && movement.getDistance() <= viewConfiguration.touchSlop &&
                                event.changes.none { it.id != down.id && it.pressed }
                            released = pointer?.changedToUpIgnoreConsumed() == true
                        }
                        if (movement != null && abs(movement.y) > viewConfiguration.touchSlop &&
                            abs(movement.y) > abs(movement.x) && !historyGestureObserved) {
                            historyScrollForward = movement.y < 0f
                            historyGestureObserved = true
                            noteNavigationScroll()
                        }
                    } while (event.changes.any { it.pressed })
                } finally {
                    handoffPointer.end(pointerEpoch)
                    topEdge.phase("pointer_end")
                }
                val unclaimed = disclosureViewport.pointerUp()
                if (idleTap && released && unclaimed && !historyGestureObserved && touchEpoch == pointerEpoch &&
                    currentTailKey == pressedTail && currentScrollSerial == pressedRequest && pageActive &&
                    pageInputOwned && scrollResumed && !currentDragging && !listState.isScrollInProgress) {
                    followBottom = true
                    traceSendScroll("idle_tap_resume")
                }
                traceSendScroll("release")
                runningProbe("after_release")
            }
        }.overScrollVertical().nestedScroll(archiveFling),
            // Foundation skips its default effect when neither direction can scroll. Keep a
            // single spring on the nested remainder, even as a streaming reply fills the page.
            overscrollEffect = null,
            contentPadding = PaddingValues(start = 14.dp, end = 14.dp, top = headerTopInset + 11.dp, bottom = composerBottomInset + tailClearance + pendingReplyGap),
            // A partial recent window is the end of a longer list, not a complete short chat.
            // Put spare space above it on the first measure, before the archive can fill that space.
            verticalArrangement = if (turnSpacing) {
                if (scrollRequest?.bottomAlignRecentWindow == true && scrollRequest.followBottom)
                    Arrangement.spacedBy(ArchiveTurnSpacing, Alignment.Bottom)
                else Arrangement.spacedBy(ArchiveTurnSpacing)
            } else if (scrollRequest?.bottomAlignRecentWindow == true && scrollRequest.followBottom)
                Arrangement.spacedBy(ChatTurnSpacing, Alignment.Bottom)
            else Arrangement.spacedBy(ChatTurnSpacing)) {
            if (indexedHistory != null && indexedPrefixSize > 0) {
                items(indexedPrefixSize, key = { checkNotNull(indexedHistory.slotKey(it)) }, contentType = { "indexed-history" }) { index ->
                    val exact = scrollRequest?.takeIf { it.viewportOffsetPx == null && index == archiveTarget &&
                        it.serial != consumedScrollSerial && liveTarget < 0 }
                    // Reuse the list's viewport and pin budget across the archive boundary.
                    // Scroll consumes ready sources only; no storage or parser jobs here.
                    if (historyPin != null || settledPins != null) {
                        val rowKey = indexedHistory.retainableReplyKey(index)
                        if (rowKey != null) {
                            if (historyPin != null) RetainVisitedLongHistory(historyPin, listState, rowKey)
                            else if (settledPins != null) RetainSettledReply(settledPins, listState, rowKey)
                        }
                    }
                    val edge = if (index == 0) topEdge.firstRow(checkNotNull(indexedHistory.slotKey(index))) else Modifier
                    IndexedHistoryRow(indexedHistory, index, actions, imageLoader, toolContent,
                        exact, speechMessageId, speechPreparingMessageId, onTurnComposed, turnExtras, replySegments,
                        if (promotedFloor != null && index == promotedFloor.index) promotedFloor.applyTo(edge) else edge,
                        pages = archivePages, landing = landingWork?.detail,
                        trailingGap = if (indexedHistory.continuedAfter(index)) ArchiveTurnSpacing
                            else gapAfterTurn(index == indexedPrefixSize - 1 && turnKeys.isEmpty())) {
                        if (scrollRequest != null && scrollRequest.serial == it) {
                            consumedScrollSerial = it
                            if (scrollRequest.snapToTarget) RuntimeDiagnostics.historySearchJump(HC.HISTORY_HIT_POSITIONED, it)
                        }
                    }
                    if (turnSpacing && !indexedHistory.continuedAfter(index) &&
                        (index < indexedPrefixSize - 1 || turnKeys.isNotEmpty() ||
                            replacementSpace.placeholderKey != null || tailCompressions.isNotEmpty())) ArchiveBoundaryGap()
                }
            }
            // Keep the lazy provider on the installed order. A content update invalidates
            // its own cell, not every row via a new list captured by the item lambda.
            items(turnKeys.size, key = { turnKeys[it] },
                contentType = { if (rowStructure.isAssistant(it)) "assistant" else "user" }) { rowIndex ->
                val turn = publishedRows[rowIndex]
                val viewportState = nestedStates[turn.listKey]
                val rowStartedNs = remember(turn.listKey) { System.nanoTime() }
                val isTailRow = rowIndex == turnKeys.lastIndex
                if (settledPins != null && turn is ChatTurnUi.Assistant && turn.status == RunStatus.COMPLETED &&
                    !turn.isStreaming && !turn.stopRequested && !turn.workflowPrefixSealed) {
                    RetainSettledReply(settledPins, listState, turn.listKey)
                }
                if (historyPin != null && !isTailRow && turn is ChatTurnUi.Assistant &&
                    turn.listKey != tailOwner && turn.status == RunStatus.COMPLETED &&
                    !turn.isStreaming && !turn.workflowPrefixSealed && !turn.stopRequested) {
                    RetainVisitedLongHistory(historyPin, listState, turn.listKey)
                }
                if (historyPin != null && isTailRow && turn is ChatTurnUi.Assistant &&
                    turn.status == RunStatus.COMPLETED && replyPlayback?.control?.matches(turn) == true &&
                    !turn.stopRequested && !turn.workflowPrefixSealed) {
                    RetainNearbyReply(listState, turn.listKey)
                }
                val turnContent: @Composable () -> Unit = turnContent@{
                    // A fresh candidate must wait for its entrance baseline. A sheet, however,
                    // keeps this very row mounted. Removing its children for one commit would
                    // measure it at zero and let LazyColumn backfill the previous conversation turn.
                    val waitingForBaseline = restoreOnEntry && turn.listKey == reopenedSnapshot?.listKey && !reopenBaselineApplied
                    if (turn is ChatTurnUi.Assistant && reopenedControl?.matches(turn) == true) {
                        val mounted = remember(reopenedControl, turn.listKey) { mutableStateOf(false) }
                        if (!mounted.value) {
                            if (waitingForBaseline) return@turnContent
                            SideEffect { mounted.value = true }
                        }
                    }
                    val composition = if (turn !is ChatTurnUi.Assistant) null else if (isTailRow)
                        landingWork?.tailCompose else landingWork?.earlierCompose
                    val composeStart = composition?.begin() ?: 0L
                    if (onTurnComposed != null) SideEffect { onTurnComposed(turn.listKey) }
                    val entries = fallbackAfter[turn.listKey].orEmpty()
                    val firstCompression = if (ChatGeometryTrace.active) entries.firstOrNull {
                        it is ChatTimelineEntry.Compression && it.showsDivider()
                    } else null
                    val boundary = if (firstCompression == null) null else remember(turn.listKey, firstCompression.id) {
                        CompressionBoundaryTrace(turn.listKey)
                    }
                    if (boundary != null) DisposableEffect(compressionBounds, boundary) {
                        compressionBounds.add(boundary)
                        onDispose { compressionBounds.remove(boundary) }
                    }
                    when (turn) {
                        is ChatTurnUi.User -> UserTurn(turn, actions, imageLoader,
                            userMessageEntrance.takeUnless { revisionExit != null && turn.listKey in revisionExit.suffix })
                        is ChatTurnUi.Assistant -> {
                            val visualScope = if (turn.workflowPrefixSealed) remember(turn.listKey) { WorkflowVisualScope(baseline = true) }
                                else workflowAdmissions.scope(turn.listKey, initialPositionPending)
                            val playback = if (turn.workflowPrefixSealed) null
                                else visualScope.replyPlayback(replyPlayback?.takeIf { it.control.matches(turn) })
                            // Whole-message segmentation and table placement have different
                            // owners. Neither is evidence of a completed historical turn.
                            val earlierCompleted = !isTailRow &&
                                turn.listKey != tailOwner && playback == null && visualScope.historicalBaseline &&
                                turn.status == RunStatus.COMPLETED && !turn.isStreaming && !turn.stopRequested &&
                                !turn.workflowPrefixSealed && turn.listKey !in actions.replyAdmissionKeys &&
                                turn.listKey !in actions.workflowClosingKeys && reconnectPartsByKey[turn.listKey]?.parts.isNullOrEmpty()
                            // Observe the exact settled projection and pending lanes in composition;
                            // their final update must re-run the row receipt without a new gesture.
                            val detachedControlsReady = turn.listKey == tailOwner && detachedBody.value &&
                                playback?.control?.canReleaseDetachedControls(turn) == true
                            val feedbackKey = turn.listKey
                            val feedbackRunning = turn.status == RunStatus.RUNNING
                            androidx.compose.runtime.CompositionLocalProvider(
                            LocalReasoningReader provides reader,
                            LocalSealedBodies provides (if (turn.workflowPrefixSealed) sealedBodies?.ready.orEmpty() else emptyList()),
                            LocalCompressionBoundary provides boundary,
                            LocalGeneratedReplyKey provides turn.listKey,
                            LocalReplySegments provides replySegments,
                            LocalMarkdownTableViewport provides tableViewport,
                            LocalPreparedHistoryMarkdown provides (if (!isTailRow && playback == null &&
                                visualScope.historicalBaseline && scrollRequest?.bottomAlignRecentWindow == true)
                                indexedHistory?.expandedMarkdown(indexedPrefixSize, turn) else null),
                            LocalEarlierHistory provides (replySegments != null && earlierCompleted),
                            LocalTableHistory provides (tableViewport != null && earlierCompleted),
                            LocalScrollTextOrigin provides remember(rowStartedNs, isTailRow, landingWork?.detail) {
                                ScrollTextTiming.Origin(if (isTailRow) ScrollTextTiming.RowKind.TAIL
                                    else ScrollTextTiming.RowKind.EARLIER, rowStartedNs, landing = landingWork?.detail)
                            },
                            LocalReplyPlayback provides playback,
                            LocalReplyCursorDetached provides (playback != null && turn.listKey == tailOwner && detachedReplyOwnsCursor()),
                            LocalChatBottomFollowIntent provides followIntentState,
                            LocalChatPresentationActive provides (!waitingForBaseline && presentationActive && pageActive && scrollResumed),
                            LocalWorkflowVisualScope provides visualScope,
                            LocalReopenedInterlude provides (if (playback != null && playback.control === reopenedControl)
                                interlude else null),
                            LocalToolCardPaintFeedback provides { callId, header ->
                                val list = clearanceLayout.coordinates?.takeIf { it.isAttached }
                                if (!waitingForBaseline && list != null && header.isAttached && presentationActive && pageActive && scrollResumed &&
                                    !currentRetainingRows && !initialPositionPending && feedbackRunning) {
                                    val headerBounds = header.boundsInWindow()
                                    val listBounds = list.boundsInWindow()
                                    val visibleBottom = minOf(listBounds.bottom, list.positionInWindow().y + list.size.height - currentOcclusionPx)
                                    if (headerBounds.width > 0f && headerBounds.height > 0f &&
                                        headerBounds.bottom > listBounds.top && headerBounds.top < visibleBottom) {
                                        actions.onVisibleToolCard(feedbackKey, callId)
                                    } else false
                                } else false
                            },
                            LocalWorkflowDisclosureContext provides remember(turn.listKey, disclosureViewport) {
                                WorkflowDisclosureContext(disclosureViewport, turn.listKey) {
                                    !currentRetainingRows && currentAssistants[turn.listKey]?.let { it.status == RunStatus.RUNNING && it.isStreaming } == true
                                }
                            }) { Column {
                            ReconnectedAssistantTurn(turn, reconnectPartsByKey[turn.listKey] ?: noReconnect, actions, imageLoader,
                                dedicatedTool = dedicatedTool, toolContent = toolContent,
                                speaking = speechMessageId == turn.listKey || speechMessageId == turn.actionKey || speechMessageId == turn.id,
                                preparing = speechPreparingMessageId == turn.listKey || speechPreparingMessageId == turn.actionKey || speechPreparingMessageId == turn.id,
                                revealResetEpoch = revealResetEpoch,
                                onVisibleAdvance = {
                                    val layout = listState.layoutInfo
                                    val visibleBottom = layout.viewportEndOffset - currentOcclusionPx
                                    if (!waitingForBaseline && !turn.workflowPrefixSealed && presentationActive && pageActive && !currentRetainingRows && !initialPositionPending && scrollResumed && turn.status in setOf(RunStatus.RUNNING, RunStatus.COMPLETED) &&
                                        !(turn.listKey == tailOwner && detachedBody.value) && layout.visibleItemsInfo.any { it.key == turn.listKey && it.size > 0 &&
                                            it.offset < visibleBottom && it.offset + it.size > visibleTop(layout) }) {
                                        if (turn.status == RunStatus.RUNNING) {
                                            HapticTrace.mark(HC.ROW_FORWARD)
                                            actions.onVisibleTextAdvance(turn.listKey)
                                        } else if (replyPlayback?.control?.permitsTerminalFeedback(turn) == true)
                                            actions.onTerminalTextAdvance(turn.listKey)
                                        else HapticTrace.mark(HC.TERMINAL_GATE)
                                    } else HapticTrace.mark(HC.ROW_HIDDEN)
                                },
                                onRevealSettled = { settled ->
                                    viewportState?.receipt?.let { receipt ->
                                        receipt.revealed = turn.takeIf { settled }
                                        receipt.admissionRevision = actions.replyAdmissionRevision.takeIf { settled }
                                    }
                                    playback?.control?.setSettled(turn, settled)
                                },
                                onContentReady = { ready ->
                                    viewportState?.receipt?.ready = turn.takeIf { ready }
                                },
                                onResumeSectionsLaidOut = { laidOut ->
                                    viewportState?.receipt?.resumeSectionsLaidOut = turn.takeIf { laidOut }
                                },
                                onTerminalDrawn = { drawn ->
                                    val currentTurn = currentAssistants[turn.listKey] == turn
                                    val detached = turn.listKey == tailOwner && detachedBody.value
                                    if (presentationActive && currentTurn && turn.status == RunStatus.COMPLETED) {
                                        replyPlayback?.control?.takeIf { it.needsComposerControls(turn) }?.observeTerminalGates(turn,
                                            TerminalReplyGates(viewportState?.receipt?.readyFor(turn) == true,
                                                viewportState?.receipt?.revealedFor(turn) == true, drawn, pageActive, scrollResumed,
                                                initialPositionPending, currentRetainingRows, currentTurn, detached,
                                                playback != null && playback.control === replyPlayback?.control))
                                    }
                                    if (drawn && presentationActive && pageActive && scrollResumed && !initialPositionPending &&
                                        !currentRetainingRows && currentTurn) {
                                        if (!detached) playback?.control?.confirmTerminalDraw(turn)
                                        else if (detachedControlsReady) playback?.control?.releaseDetachedControls(turn)
                                    }
                                })
                            if (turn.finalText.startsWith(app.daiyu.android.model.generation.StChatVideo.PREFIX) ||
                                turn.status in setOf(RunStatus.INTERRUPTED, RunStatus.STOPPED) && turn.finalText.isEmpty()) {
                                StVideoTaskCard(turn.listKey, turn.status == RunStatus.RUNNING)
                            }
                            turnExtras(ReplySnapshotKey(turn))
                        } }
                        }
                    }
                    val activeNotices = compressionAfter[turn.listKey].orEmpty()
                    if (entries.isNotEmpty() || activeNotices.isNotEmpty()) {
                        TurnTimelineNotices(entries, gapAfterTurn(isTailRow), activeNotices, firstCompression, boundary)
                    }
                    composition?.end(composeStart)
                }
                val turnModifier = Modifier.testTag("chat-turn:${turn.id}")
                    .then(if (indexedPrefixSize == 0 && rowIndex == 0)
                        topEdge.firstRow(turn.listKey) else Modifier)
                    .then(if (revisionExit != null && turn.listKey in revisionExit.suffix) Modifier.graphicsLayer {
                        alpha = revisionExit.alpha.value
                    } else Modifier).onSizeChanged { turnHeights[turn.listKey] = it.height }.then(if (turn.listKey == currentTailKey) Modifier.onGloballyPositioned { coordinates ->
                    if (coordinates.isAttached) scheduleFollowClearance()
                } else Modifier)
                if (turn is ChatTurnUi.Assistant && viewportState != null) {
                    val revision = viewportState.receipt.revision
                    var releasedClearanceTurn by remember(viewportState) {
                        mutableStateOf<ChatTurnUi.Assistant?>(null, revision)
                    }
                    val terminalRevealSettled = turn.status != RunStatus.RUNNING && revealSettled(turn)
                    // Changing the clearance invalidates its text readers. Keep
                    // the established tree for this detached fling only, not the reply gates.
                    val deferClearance = terminalRevealSettled && !revision.equivalent(releasedClearanceTurn, turn) &&
                        turn.status == RunStatus.COMPLETED && turn.listKey == currentTailKey &&
                        historyPin != null && !followBottom && !viewportState.bounded &&
                        (currentDragging || listState.isScrollInProgress)
                    if (!deferClearance) SideEffect {
                        if (terminalRevealSettled) releasedClearanceTurn = turn
                    }
                    val tailViewportHeight = {
                        viewportHeightPx.intValue - currentHeaderInsetPx - currentOcclusionPx - with(density) { 11.dp.roundToPx() + currentFollowClearancePx }
                    }
                    StreamingTailContainer(viewportState, { clearanceLayout.coordinates }, turn.listKey,
                        switchMeasure = if (isTailRow) landingWork?.tailMeasure else landingWork?.earlierMeasure,
                        bodyModifier = if (isTailRow) liveBodyModifier else Modifier,
                        userScrollEnabled = pageActive && !initialPositionPending && !retainingRows && presentationActive,
                        follows = { turn.listKey == assistantOwnerKey && followBottom && (initialPositionPending || canFollowBottom()) },
                        clearance = { currentOcclusionPx + currentFollowClearancePx },
                        protectClearance = { turn.listKey == assistantOwnerKey && followBottom },
                        viewportHeight = tailViewportHeight,
                        // Once the terminal row has ink receipts, the outer viewport clip is enough.
                        preserveTextClearance = turn.listKey == currentTailKey &&
                            (turn.status == RunStatus.RUNNING || !revision.equivalent(releasedClearanceTurn, turn)),
                        documentFollow = turn.listKey == documentFollowOwner,
                        paceDocumentFollow = turn.listKey == pacedDocumentOwner,
                        reserveNextLine = turn.listKey != reasoningDocumentOwner && turn.listKey != workflowTailOwner,
                        proseHandoff = when {
                            !isTailRow || !followBottom || turn.status != RunStatus.RUNNING || turn.stopRequested ||
                                turn.reasoningStopped || turn.workflowPrefixSealed || tailCompressions.isNotEmpty() -> ProseHandoff.NONE
                            turn.listKey == bodyDocumentOwner && !tailHasWork -> ProseHandoff.PROSE
                            turn.listKey == workflowTailOwner && turn.workProcess?.running == true -> ProseHandoff.WORKFLOW
                            else -> ProseHandoff.NONE
                        },
                        tailGap = if (isTailRow) tailClearance else 0.dp,
                        trackViewport = viewportState.bounded || viewportState.migrating ||
                            turn.listKey == currentTailKey || turn.listKey == assistantOwnerKey,
                        listViewportHeight = { viewportHeightPx.intValue },
                        initialContent = initialQuestionContent,
                        followIntent = { turn.listKey == assistantOwnerKey && followBottom },
                        onContentPositioned = { if (turn.listKey == currentTailKey) scheduleFollowClearance() },
                        modifier = turnModifier,
                        rowStartVisible = {
                            val layout = listState.layoutInfo
                            layout.visibleItemsInfo.lastOrNull { it.key == turn.listKey }
                                ?.let { it.offset >= visibleTop(layout) } == true
                        },
                        relayTopEdge = { relayTailTopEdge(turn.listKey, viewportState, it) }, content = turnContent)
                } else Column(turnModifier) { turnContent() }
                if (turnSpacing && (!isTailRow || replacementSpace.placeholderKey != null ||
                    tailCompressions.isNotEmpty())) ArchiveBoundaryGap()
            }
            replacementSpace.placeholderKey?.let { key ->
                item(key = key, contentType = "revision-tail-space") {
                    Box(Modifier.height((replacementClearance - ChatTurnSpacing).coerceAtLeast(0.dp))
                        .testTag("revision-tail-space"))
                    if (turnSpacing && tailCompressions.isNotEmpty()) ArchiveBoundaryGap()
                }
            }
            tailCompressions.forEachIndexed { index, activity ->
                val hasPrecedingItem = index > 0 || turnKeys.isNotEmpty() || indexedPrefixSize > 0 ||
                    replacementSpace.placeholderKey != null
                val precedingGap = if (hasPrecedingItem) standaloneGap else 0.dp
                val followingGap = if (index == tailCompressions.lastIndex && localSendFailureKey == null)
                    composerVisualGap else standaloneGap
                item(key = "chat-context-compressing:${activity.id}", contentType = "compression") {
                    // Lazy item alpha would clip the part drawn in the reclaimed gap. Fade the
                    // full-size child instead, after the outer layout has adjusted its position.
                    val entrance = remember(activity.id) { androidx.compose.animation.core.Animatable(0f) }
                    LaunchedEffect(entrance) { entrance.animateTo(1f, androidx.compose.animation.core.tween(180)) }
                    CompressionProgressNotice(activity, Modifier.onGloballyPositioned { coordinates ->
                        if (coordinates.isAttached && currentTailKey == "chat-context-compressing:${activity.id}") scheduleFollowClearance()
                    }.then(if (hasPrecedingItem) Modifier.reclaimCompressionLeadGap(standaloneGap) else Modifier)
                        .graphicsLayer { alpha = entrance.value }
                        .padding(noticePadding(precedingGap, followingGap)))
                    if (turnSpacing && index < tailCompressions.lastIndex) ArchiveBoundaryGap()
                }
            }
            if (visibleLocalSendFailure != null && localSendFailureKey != null) {
                item(key = localSendFailureKey, contentType = "local-send-failure") {
                    val precedingGap = if (tailIndex > 0 || replacementSpace.placeholderKey != null) ArchiveTurnSpacing else 0.dp
                    Box(Modifier.padding(noticePadding(precedingGap, composerVisualGap))) {
                        ChatFailureDivider(visibleLocalSendFailure.id, visibleLocalSendFailure.details)
                    }
                }
            }
        }
      }) { measurables, constraints ->
          viewportHeightPx.intValue = constraints.maxHeight
          val listStart = landingWork?.listMeasure?.begin() ?: 0L
          val list = chatScrollTrace("daiyu.chat.list.measure") { measurables.single().measure(constraints) }
          landingWork?.listMeasure?.end(listStart, list.height)
          layout(list.width, list.height) {
              val placeStart = landingWork?.listPlace?.begin() ?: 0L
              chatScrollTrace("daiyu.chat.list.place") { list.placeRelative(0, 0) }
              landingWork?.listPlace?.end(placeStart, list.height)
          }
      }

      Box(Modifier.fillMaxSize().clipToBounds().padding(start = MessageNavigationEdgeInset,
          end = MessageNavigationEdgeInset, top = headerTopInset, bottom = composerBottomInset)) {
          val onRight = appearance.messageNavigationSide == AppearanceMessageNavigationSide.RIGHT
          val side = if (onRight) AbsoluteAlignment.CenterRight else AbsoluteAlignment.CenterLeft
          ChatMessageNavigation(available = navigationAvailable, onRight = onRight,
              lastInteraction = { navigationInteraction },
              keepingVisible = { currentDragging || wasDragged || navigationStepJob != null },
              targets = ::navigationTargets, onNavigate = ::navigateMessages, modifier = Modifier.align(side))
      }
    }
    listWork?.finish(inputFlags or stableFlags or (if (listPageActive) 0 else 1))
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun UserTurn(turn: ChatTurnUi.User, actions: ChatScreenActions, imageLoader: MessageImageLoader? = null,
    entrance: UserMessageEntranceMotion? = null) {
    val entering = entrance?.takeIf {
        it.request.messageId == turn.id || it.request.messageId == turn.listKey ||
            it.request.key == turn.id || it.request.key == turn.listKey
    }
    val actionsAvailable by remember(entering) {
        derivedStateOf { entering == null || entering.progress.value > .25f }
    }
    Column(Modifier.fillMaxWidth().then(if (turn.pending) Modifier.testTag("chat-send-preview") else Modifier),
        horizontalAlignment = Alignment.End) {
        BoxWithConstraints(Modifier.fillMaxWidth(), contentAlignment = Alignment.TopEnd) {
            val bubbleWidth = maxWidth * 0.9f
            Box {
            Column(Modifier.widthIn(max = bubbleWidth)
                .then(if (entering == null) Modifier else Modifier.graphicsLayer {
                    val progress = entering.progress.value
                    if (app.daiyu.android.diagnostics.ChatGeometryTrace.active)
                        entering.request.trace("bubble_layer", "progress_bucket" to (progress * 10).toInt(),
                            "preview_row" to turn.pending)
                    alpha = (progress * 2f).coerceIn(0f, 1f)
                    transformOrigin = TransformOrigin(1f, 0f)
                    scaleX = userMessageEntranceScale(progress)
                    scaleY = scaleX
                })
                .testTag("message-user-bubble:${turn.listKey}")
                .clip(RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp, bottomEnd = 5.dp, bottomStart = 16.dp))
                .background(conversationColors().bubble)
                .padding(horizontal = 12.dp, vertical = 9.dp)) {
                val receiptKey = turn.listKey.takeUnless {
                    turn.pending || turn.status == RunStatus.FAILED || actions.editingMessageKey == it
                }
                CompositionLocalProvider(LocalDirectMediaMessageKey provides receiptKey) {
                    if (turn.pending && turn.editMedia != null) {
                        PendingEditMedia(turn.text, turn.editMedia, imageLoader)
                    } else if (turn.pending && turn.draftMedia.isNotEmpty()) {
                        PendingDraftMedia(turn.text, turn.draftMedia)
                    } else if (turn.content.isNotEmpty()) {
                        MessageContent(turn.content, imageLoader, markdown = false, fillWidth = false,
                            textBody = { text, modifier -> UserMessageText(text.text, modifier) })
                    } else {
                        if (turn.text.isNotEmpty() || turn.attachmentLabel == null) UserMessageText(turn.text)
                        turn.attachmentLabel?.let { UserMessageText(it) }
                    }
                }
            }
            }
        }
        if (actions.editingMessageKey != turn.listKey) MessageActionBar(
            id = turn.listKey,
            actions = actions,
            modifier = Modifier.testTag("message-user-actions:${turn.listKey}")
                .then(if (entering == null) Modifier else Modifier.graphicsLayer {
                    alpha = userMessageActionEntranceAlpha(entering.progress.value)
                }).then(if (actionsAvailable) Modifier else Modifier.clearAndSetSemantics {
                    testTag = "message-user-actions:${turn.listKey}"
                }),
            interactionEnabled = actionsAvailable,
            messageActionsEnabled = !turn.pending,
            branchEnabled = !turn.pending,
            showEditAction = true,
            allowSpeech = false,
            showRegenerateAction = false,
            endAligned = true,
        )
    }
}

internal fun assistantActionSlotAppended(previous: List<MarkdownTypingSource>, next: List<MarkdownTypingSource>): Boolean =
    markdownTypingAppends(previous, next) &&
        next.sumOf { it.text.length.toLong() } > previous.sumOf { it.text.length.toLong() }

// A live suffix can republish equal prefix sections as new objects. Reuse only a
// fully equal, already held receipt for comparisons, never for rendering. A mixed
// set of receipts must still check each channel against the current section.
internal inline fun sectionReceiptSources(
    sections: List<AssistantWorkflowContent>, prior: (Int) -> AssistantWorkflowContent?,
): List<AssistantWorkflowContent> {
    var matched: MutableList<AssistantWorkflowContent>? = null
    sections.forEachIndexed { index, section ->
        val previous = prior(index)
        if (previous != null && previous !== section && previous == section) {
            val result = matched ?: sections.toMutableList().also { matched = it }
            result[index] = previous
        }
    }
    return matched ?: sections
}

// Forward before Compose can compare an entire reply at the restart boundary.
@androidx.compose.runtime.NonRestartableComposable
@Composable
internal fun AssistantTurn(
    turn: ChatTurnUi.Assistant,
    actions: ChatScreenActions,
    imageLoader: MessageImageLoader? = null,
    dedicatedTool: @Composable (WorkStepUi) -> Boolean = { false },
    toolContent: @Composable (WorkStepUi) -> Unit = {},
    speaking: Boolean = false,
    revealResetEpoch: Long = 0L,
    onVisibleAdvance: () -> Unit = {},
    onRevealSettled: (Boolean) -> Unit = {},
    onContentDisplayed: (Boolean) -> Unit = {},
    showIdentity: Boolean = true,
    showActions: Boolean = true,
    actionTurn: ChatTurnUi.Assistant = turn,
    onContentReady: (Boolean) -> Unit = {},
    onResumeSectionsLaidOut: (Boolean) -> Unit = {},
    workflowContent: AssistantWorkflowContent? = null,
    preparing: Boolean = false,
    actionSlotOwner: Boolean = showActions,
    onTerminalDrawn: (Boolean) -> Unit = {},
) {
    val replies = SectionReplies(turn, actionTurn)
    // Narrow the inputs BEFORE the reply restart scope. Rebinding the row must still
    // deliver all five existing gates to the current readers, even if the body skips.
    val bindings = rememberReplySectionBindings(replies, actions, onVisibleAdvance, dedicatedTool, toolContent)
    bindings.bindImages(imageLoader)
    AssistantTurn(turn, bindings, speaking, revealResetEpoch, onRevealSettled,
        onContentDisplayed, showIdentity, showActions, actionTurn, onContentReady, onResumeSectionsLaidOut,
        workflowContent, preparing, actionSlotOwner, onTerminalDrawn)
}

// Split parts share their parent's dispatchers, never a section snapshot or receipt.
@androidx.compose.runtime.NonRestartableComposable
@Composable
internal fun AssistantTurn(
    turn: ChatTurnUi.Assistant, bindings: ReplySectionBindings,
    speaking: Boolean, revealResetEpoch: Long, onRevealSettled: (Boolean) -> Unit,
    onContentDisplayed: (Boolean) -> Unit, showIdentity: Boolean, showActions: Boolean,
    actionTurn: ChatTurnUi.Assistant, onContentReady: (Boolean) -> Unit,
    onResumeSectionsLaidOut: (Boolean) -> Unit, workflowContent: AssistantWorkflowContent?,
    preparing: Boolean, actionSlotOwner: Boolean, onTerminalDrawn: (Boolean) -> Unit,
) {
    val replies = SectionReplies(turn, actionTurn)
    val callbacks = key(turn.listKey, actionTurn.listKey) {
        rememberUpdatedState(ReplyReceiptCallbacks(onContentReady, onContentDisplayed, onRevealSettled,
            onTerminalDrawn, onResumeSectionsLaidOut))
    }
    AssistantTurnContent(replies, bindings, callbacks, speaking, revealResetEpoch,
        showIdentity, showActions, workflowContent, preparing, actionSlotOwner)
}

internal class ReplyReceiptCallbacks(
    val onContentReady: (Boolean) -> Unit,
    val onContentDisplayed: (Boolean) -> Unit,
    val onRevealSettled: (Boolean) -> Unit,
    val onTerminalDrawn: (Boolean) -> Unit,
    val onResumeSectionsLaidOut: (Boolean) -> Unit,
)

@Composable
internal fun ReplyReceiptSlot(
    callbacks: State<ReplyReceiptCallbacks>,
    allReady: Boolean, allDisplayed: Boolean, allSettled: Boolean, allDrawn: Boolean,
    allBackgroundSectionsLaidOut: Boolean,
) {
    val current = callbacks.value
    SideEffect {
        current.onContentReady(allReady)
        current.onContentDisplayed(allDisplayed)
        current.onRevealSettled(allSettled)
        current.onTerminalDrawn(allDrawn)
        current.onResumeSectionsLaidOut(allBackgroundSectionsLaidOut)
    }
    DisposableEffect(callbacks) {
        onDispose {
            with(callbacks.value) {
                onContentReady(false); onRevealSettled(false); onContentDisplayed(false)
                onTerminalDrawn(false); onResumeSectionsLaidOut(false)
            }
        }
    }
}

@Composable
private fun AssistantTurnContent(
    replies: SectionReplies,
    actions: ReplySectionBindings,
    callbacks: State<ReplyReceiptCallbacks>,
    speaking: Boolean,
    revealResetEpoch: Long,
    showIdentity: Boolean,
    showActions: Boolean,
    workflowContent: AssistantWorkflowContent?,
    preparing: Boolean,
    actionSlotOwner: Boolean,
) = key(replies.section.listKey) {
    val replyWork = navigationDetail(NavigationStage.REPLY)
    ChatPageHostProbe.sampleRebuild?.invoke("reply")
    val turn = replies.section
    val actionTurn = replies.owner
    val sourceWorkflow = workflowContent ?: rememberAssistantWorkflowContent(turn)
    // Only the exact immutable archive partition can bypass live prefix tracking.
    val sections = LocalArchivePlan.current?.sections(turn, sourceWorkflow)
        ?: rememberWorkflowPartition(turn.listKey, revealResetEpoch, sourceWorkflow)
    val ready = remember(turn.listKey) { mutableStateMapOf<Int, AssistantWorkflowContent>() }
    val displayed = remember(turn.listKey) { mutableStateMapOf<Int, AssistantWorkflowContent>() }
    val settled = remember(turn.listKey) { mutableStateMapOf<Int, AssistantWorkflowContent>() }
    val drawn = remember(turn.listKey) { mutableStateMapOf<Int, AssistantWorkflowContent>() }
    // Lazy eviction must not revoke section handoffs that already happened in this reply.
    var passedThrough by rememberSaveable(turn.listKey, revealResetEpoch) { mutableIntStateOf(-1) }
    val observedLive = remember(turn.listKey, turn.workflowPrefixSealed) { !turn.workflowPrefixSealed && turn.status == RunStatus.RUNNING }
    val scope = LocalWorkflowVisualScope.current
    val playbackControl = LocalReplyPlayback.current?.control
    val reopenedLayout = scope?.reopenedLayout(turn.listKey)
    val reopenedSections = reopenedLayout?.count ?: 0
    val backgroundSections = scope?.backgroundSectionCount(turn.listKey, sections) ?: 1
    val handoffBody = if (observedLive && sections.size > 1) replies.bodyBeforeWaitingSection(
        playbackControl, sections.size, passedThrough, reopenedSections, backgroundSections) else null
    val laidOutSections = remember(turn.listKey, revealResetEpoch, reopenedLayout) { mutableStateMapOf<Int, AssistantWorkflowContent>() }
    // A saved stop has no moving frontier. Never open a live or retained stop-at-visible cursor.
    val savedStop = turn.status == RunStatus.STOPPED && !turn.isStreaming && scope?.historicalBaseline == true &&
        playbackControl?.hasObservedLive() != true
    // The parent stays live across a reconnect, but the completed part before its
    // divider already owns a baseline. Lay out its cards and prose together, not
    // one handoff per frame. Keep the real playback and all draw receipts intact.
    val reconnectPrefix = workflowContent != null && !actionSlotOwner &&
        actionTurn.reconnectSource != null && turn.status == RunStatus.COMPLETED &&
        !turn.isStreaming && !actionTurn.stopRequested && actionTurn.status == RunStatus.RUNNING &&
        LocalReplyPlayback.current?.paused != true && playbackControl?.stopped != true
    val historicalSections = !observedLive && (!turn.reasoningStopped || savedStop) &&
        (turn.workflowPrefixSealed || turn.status != RunStatus.RUNNING && scope?.historicalBaseline == true) &&
        (playbackControl == null || playbackControl.finished && !playbackControl.stopped || reconnectPrefix)
    LaunchedEffect(turn.listKey, sections.size) {
        if (app.daiyu.android.diagnostics.ChatGeometryTrace.active && sections.size > 1) {
            app.daiyu.android.diagnostics.ChatGeometryTrace.record("reply_workflow_grouping",
                "scope" to scope?.diagnosticId, "sections" to sections.size,
                "source_segments" to turn.sourceListKeys.size,
                "historical" to historicalSections, "passed_through" to passedThrough,
                "reopened_sections" to reopenedSections, "background_sections" to backgroundSections,
                "source_body_boundaries" to sections.dropLast(1).count { section ->
                    section.body.any { it !is MessageContentUi.Text || it.text.isNotBlank() }
                })
        }
    }
    // Subscribe during composition. A child may publish its final receipt without ever
    // invalidating this parent otherwise, leaving Pause up until unrelated UI activity.
    val receiptWork = navigationDetail(NavigationStage.RECEIPTS)
    val receiptSources = sectionReceiptSources(sections) { ready[it] ?: displayed[it] ?: settled[it] ?: drawn[it] }
    val allReady = sections.indices.all { ready[it] == receiptSources[it] }
    val allDisplayed = sections.indices.all { displayed[it] == receiptSources[it] }
    val allSettled = sections.indices.all { settled[it] == receiptSources[it] }
    // A section may paint before the whole turn becomes terminal. Keep that
    // receipt separate from animation settlement and from the terminal gate.
    val allDrawn = turn.status == RunStatus.COMPLETED && allReady && allSettled &&
        sections.indices.all { drawn[it] == receiptSources[it] }
    receiptWork?.finish()
    // Background playback and Activity refresh have distinct frontiers. A stop
    // with no background frames can still restore a later, taller live section.
    val allBackgroundSectionsLaidOut = (0 until backgroundSections).all {
        it in receiptSources.indices && laidOutSections[it] == receiptSources[it]
    } && (backgroundSections until minOf(reopenedSections, receiptSources.size)).all {
        laidOutSections[it] == receiptSources[it]
    }
    // Capture the token used by laidOutSections, not the latest token at apply time.
    // Placement does not grant a draw, tool feedback or completion receipt.
    if (reopenedLayout != null && allBackgroundSectionsLaidOut) SideEffect { reopenedLayout.confirmPlacement() }
    ReplyReceiptSlot(callbacks, allReady, allDisplayed, allSettled, allDrawn, allBackgroundSectionsLaidOut)
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        var imageOffset = 0
        for ((index, section) in sections.withIndex()) {
            val last = index == sections.lastIndex
            val sectionKey = workflowSectionKey(turn.listKey, index)
            val sectionImageOffset = imageOffset
            // Only subsequent sections consume this count. In particular, never walk the
            // entire tool history of a single-section reply on a navigation rebind.
            if (!last) imageOffset += remember(WorkflowSnapshotKey(section)) {
                section.leading.count { it is MessageContentUi.Image } + section.steps.count { it is MessageContentUi.Image } +
                    section.body.count { it is MessageContentUi.Image } + section.pending.count { it is MessageContentUi.Image }
            }
            // The foreground cannot wait for a clipped glyph to mount a card already
            // reached offscreen: resume alignment itself waits for all cards to mount.
            // This grants layout only. Draw, reveal and action receipts stay independent.
            val admitSection = if (historicalSections || index < reopenedSections || index < backgroundSections || index <= passedThrough + 1) key(sectionKey) {
                val archiveTurns = LocalArchiveTurnCount.current
                val eligible = archiveTurns > 0 && (sections.size > 1 || archiveTurns > 1) &&
                    historicalSections && playbackControl == null &&
                    (turn.status == RunStatus.COMPLETED || turn.staticInterruptedArchive(archiveTurns, section) ||
                        !last && remember(ReplySnapshotKey(turn), WorkflowSnapshotKey(section)) { turn.staticArchivePrefix(section) }) &&
                    !turn.isStreaming && !turn.stopRequested &&
                    (!turn.workflowPrefixSealed || LocalReplySegments.current?.reuseSealedSections == true &&
                        remember(ReplySnapshotKey(turn), WorkflowSnapshotKey(section)) { turn.staticSealedArchive(section) }) &&
                    section.work?.running == false && section.pending.isEmpty() &&
                    section.leading.all { it is MessageContentUi.Text && it.markdownWindow?.streaming != true } &&
                    section.body.all { it is MessageContentUi.Text && it.markdownWindow?.streaming != true } &&
                    section.steps.none { it.isInlineMedia() }
                val segment = if (eligible) remember(ReplySnapshotKey(turn), index, showIdentity, showActions) {
                    ReplySegment.Section(ReplySegment.Prose(turn), index, showIdentity && index == 0, showActions && last)
                } else null
                ArchiveSectionSlot(segment, force = speaking || preparing || sectionKey in actions.workflowClosingKeys ||
                    turn.listKey in actions.workflowClosingKeys) { modifier ->
                    val source = receiptSources[index]
                    DisposableEffect(sectionKey, revealResetEpoch, reopenedLayout) {
                        onDispose { laidOutSections.remove(index) }
                    }
                    Box(modifier.onGloballyPositioned { coordinates ->
                        if (coordinates.isAttached && laidOutSections[index] !== source) laidOutSections[index] = source
                    }) {
                        val sectionTurn = remember(ReplySnapshotKey(turn), sectionKey, last) {
                            if (index == 0 && last) turn else turn.copy(listKey = sectionKey, error = turn.error.takeIf { last },
                                cleanupUnconfirmed = last && turn.cleanupUnconfirmed)
                        }
                        fun update(receipts: MutableMap<Int, AssistantWorkflowContent>, value: Boolean) {
                            if (!value) receipts.remove(index)
                            else if (receipts[index] !== receiptSources[index]) receipts[index] = receiptSources[index]
                        }
                        AssistantTurnSection(SectionReplies(sectionTurn, actionTurn), actions, speaking, revealResetEpoch,
                            onRevealSettled = {
                                update(settled, it)
                                if (it && !last && index > passedThrough) passedThrough = index
                            },
                            onContentDisplayed = { update(displayed, it) },
                            showIdentity = showIdentity && index == 0,
                            showActions = showActions && last,
                            onContentReady = { update(ready, it) }, sourceWorkflow = section, preparing = preparing,
                            archiveBody = LocalArchivePlan.current?.body(LocalPreparedHistoryMarkdown.current, turn, index, section),
                            unplannedRow = if (index == 0 && last && section === sourceWorkflow && workflowContent == null)
                                LocalUnplannedArchiveRow.current else null,
                            actionSlotOwner = actionSlotOwner && last, onTerminalDrawn = { update(drawn, it) },
                            sectionComplete = !last, observedLive = observedLive, imageOffset = sectionImageOffset,
                            // A saved interrupted turn can mount twice (indexed prefix, then full row).
                            // Include its existing prose in both first measurements, not after card handoff.
                            settledHistory = historicalSections && (turn.status == RunStatus.COMPLETED || savedStop ||
                                turn.workflowPrefixSealed && turn.status == RunStatus.RUNNING && !turn.isStreaming && !turn.stopRequested ||
                                (turn.status == RunStatus.FAILED || turn.status == RunStatus.INTERRUPTED) && !turn.isStreaming),
                            backgroundBodyComplete = index + 1 < backgroundSections, successorWaiting = index == handoffBody)
                    }
                }
                true
            } else false
            if (last && observedLive && replayWorkflowSampling) {
                val thought = (section.steps.lastOrNull { it is MessageContentUi.Reasoning } as? MessageContentUi.Reasoning)?.reported
                if (thought != null) {
                    val waitingBody = !admitSection && index > 0 && sections[index - 1].body.isNotEmpty() &&
                        settled[index - 1] != receiptSources[index - 1]
                    val priorMask = if (!waitingBody) 0 else {
                        val prior = receiptSources[index - 1]
                        (if (ready[index - 1] == prior) 1 else 0) or
                            (if (displayed[index - 1] == prior) 2 else 0) or
                            (if (drawn[index - 1] == prior) 4 else 0)
                    }
                    SideEffect {
                        ChatGeometryTrace.replayWorkflow?.sectionGate(checkNotNull(ChatGeometryTrace.replayOwnerId(thought.itemId)),
                            admitSection, waitingBody, priorMask, if (waitingBody) ChatGeometryTrace.replayOwnerId(
                                workflowSectionKey(turn.listKey, index - 1)) else null)
                    }
                }
            }
        }
    }
    replyWork?.finish()
    Unit
}

// Keep the section and its action owner distinct. The restart check must not walk either
// reply's tool history. A replacement of either snapshot invalidates the whole pair.
@androidx.compose.runtime.Stable
internal class SectionReplies(val section: ChatTurnUi.Assistant, val owner: ChatTurnUi.Assistant) {
    override fun equals(other: Any?) = other is SectionReplies && section === other.section && owner === other.owner
    override fun hashCode() = 31 * System.identityHashCode(section) + System.identityHashCode(owner)
}

// The first section not already mounted through ordinary, reopen or background admission
// is the only one waiting for a handoff. This hint never changes any of those gates.
internal fun SectionReplies.bodyBeforeWaitingSection(control: ReplyPresentationControl?, sectionCount: Int,
    passedThrough: Int, reopenedSections: Int, backgroundSections: Int): Int? {
    if (section.ownerMessageId != owner.ownerMessageId || section.workflowPrefixSealed ||
        section.reasoningStopped || owner.reasoningStopped ||
        (section.status != RunStatus.RUNNING && section.status != RunStatus.COMPLETED) ||
        control == null || !control.matches(owner) || control.finished) return null
    val lastMounted = maxOf(passedThrough + 1, reopenedSections - 1, backgroundSections - 1)
    return lastMounted.takeIf { it < sectionCount - 1 }
}

@Composable
private fun AssistantTurnSection(
    replies: SectionReplies,
    actions: ReplySectionBindings,
    speaking: Boolean,
    revealResetEpoch: Long,
    onRevealSettled: (Boolean) -> Unit = {},
    onContentDisplayed: (Boolean) -> Unit = {},
    showIdentity: Boolean = true,
    showActions: Boolean = true,
    onContentReady: (Boolean) -> Unit = {},
    sourceWorkflow: AssistantWorkflowContent,
    archiveBody: ArchiveRenderPlan.Body?,
    unplannedRow: UnplannedArchiveRow?,
    preparing: Boolean = false,
    actionSlotOwner: Boolean = showActions,
    onTerminalDrawn: (Boolean) -> Unit = {},
    sectionComplete: Boolean,
    observedLive: Boolean,
    imageOffset: Int,
    settledHistory: Boolean,
    backgroundBodyComplete: Boolean,
    successorWaiting: Boolean,
) = key(replies.section.listKey) {
    val sectionWork = navigationDetail(NavigationStage.SECTION)
    ChatPageHostProbe.sampleRebuild?.invoke("section")
    val onVisibleAdvance = actions.onVisibleAdvance
    val turn = replies.section
    val actionTurn = replies.owner
    val currentBoundary = sectionComplete || turn.workflowPrefixSealed ||
        turn.listKey in actions.replyAdmissionKeys || actionTurn.listKey in actions.replyAdmissionKeys
    // The display target can move while the terminal row is still being published. Once this
    // card has handed off its answer, don't repartition that same text back into pending.
    // This is local presentation state, never a revision or an admission receipt.
    val releasedTail = if (turn.status == RunStatus.RUNNING && !turn.isStreaming && !turn.reasoningStopped &&
        (sourceWorkflow.work?.running == true || sourceWorkflow.delivery != null) && sourceWorkflow.pending.isNotEmpty()) {
        val sameSection = rememberEqualNavigationInput(NavigationInput(sourceWorkflow))
        remember(actionTurn.ownerMessageId, turn.listKey, turn.actionKey, revealResetEpoch,
            LocalWorkflowVisualScope.current, WorkflowSnapshotKey(sameSection)) { mutableStateOf(false) }
    } else null
    val requestComplete = currentBoundary || releasedTail?.value == true
    val requireWorkflowClose = turn.listKey in actions.workflowClosingKeys || actionTurn.listKey in actions.workflowClosingKeys
    if (!sectionComplete && turn.status == RunStatus.RUNNING &&
        app.daiyu.android.diagnostics.ChatGeometryTrace.active) {
        val terminalTail = remember(WorkflowSnapshotKey(sourceWorkflow)) { TerminalWorkflowTail.capture(sourceWorkflow.steps) }
        DisposableEffect(turn.listKey, terminalTail) {
            terminalTail.record(turn.listKey)
            onDispose { }
        }
    }
    val ordered = remember(WorkflowSnapshotKey(sourceWorkflow), requestComplete) {
        sourceWorkflow.withResolvedTerminalCards().admitAnswerTail(requestComplete)
    }.withGrowingProse(turn, revealResetEpoch).withRetainedSteps()
    val streamingPart = streamingBodyPart(turn, ordered, requestComplete)
    // Only a settled, unchanged body can skip the live projection's append state.
    // Card resolution may replace steps; admitted pending text changes the body.
    val preparedBody = if (archiveBody != null && settledHistory && streamingPart == null &&
        ordered.leading === sourceWorkflow.leading && ordered.body === sourceWorkflow.body &&
        LocalMarkdownParser.current === defaultMarkdownParser) archiveBody else null
    if (ChatGeometryTrace.active && archiveBody != null) {
        DisposableEffect(archiveBody, preparedBody) {
            ChatGeometryTrace.sample("archive_body_bind", "direct" to (preparedBody != null))
            onDispose { }
        }
    }
    val bodySources = preparedBody?.inputs ?: remember(ordered.leading, ordered.body) { ordered.bodyTypingSources() }
    val sources = preparedBody?.projection?.sources ?: remember(bodySources) { bodySources.map { it.text } }
    val visualScope = LocalWorkflowVisualScope.current
    val reportedReasoning = remember(ordered.steps) {
        ordered.steps.filterIsInstance<MessageContentUi.Reasoning>().map { it.reported }
    }
    val handoff = remember(turn.listKey, visualScope) {
        visualScope?.handoff(turn.listKey, reportedReasoning) ?: ReasoningHandoff(reportedReasoning)
    }.let { retained ->
        if (visualScope == null || reportedReasoning.isEmpty()) retained else {
            val received = visualScope.receivedThoughts(turn.listKey)
            remember(retained, ordered.steps, received) { retained.forPublication(ordered.steps, received) }
        }
    }
    // A request boundary is not a display boundary: a thought that is still typing or closing keeps
    // later tools, narration and the answer out until its own card reports the handoff.
    SideEffect {
        reportedReasoning.filter { turn.workflowPrefixSealed || turn.reasoningStopped ||
            it.activeSinceNanos == null && !hasReportedReasoningText(it.text) }
            .forEach(handoff::complete)
    }
    val reasoningReady = turn.workflowPrefixSealed || turn.reasoningStopped || handoff.ready(reportedReasoning)
    val projection = preparedBody?.projection ?: rememberReplyBodyProjection(bodySources, streamingPart != null)
    // A workflow-only row has no Markdown body to parse or paint before admission.
    val hasNoBodyText = bodySources.isEmpty()
    val sourceWindows = preparedBody?.projection?.windows ?: remember(bodySources) {
        bodySources.map { it.window }.takeIf { it.any { window -> window != null } }.orEmpty()
    }
    val contentReady = hasNoBodyText || (projection?.sources == sources &&
        projection?.windows.orEmpty() == sourceWindows)
    val generationComplete = (turn.status != RunStatus.RUNNING || requestComplete) && ordered.pending.isEmpty() && contentReady
    var answerReleased by rememberSaveable(turn.listKey, ordered.work != null) {
        mutableStateOf(ordered.work == null && reasoningReady && ordered.body.isNotEmpty())
    }
    val canReleaseWithoutWorkflow = ordered.work == null && reasoningReady
    // A restored terminal section already owns its prose. Waiting for its closed card's
    // callback measures a header-only lazy row, then inserts the body under the reader.
    // This is initial layout admission only; the draw and typing receipts stay unchanged.
    val showSettledHistory = settledHistory && ordered.work?.running != true && ordered.pending.isEmpty()
    val bodyVisible = showSettledHistory || answerReleased || canReleaseWithoutWorkflow ||
        backgroundBodyComplete || visualScope?.bodyWasReleased(turn.listKey) == true
    if (currentBoundary && answerReleased && releasedTail != null) {
        SideEffect { releasedTail.value = true }
    }
    val blockedSources = remember(ordered.body, bodyVisible) {
        if (bodyVisible) emptySet() else ordered.body.filterIsInstance<MessageContentUi.Text>().map { it.itemId }.toSet()
    }
    val initialBaseline = if (turn.workflowPrefixSealed) bodySources else remember(turn.listKey, visualScope, revealResetEpoch) {
        visualScope?.bodyBaseline(turn.listKey, bodySources)
    }
    // No speculative ticket is required for an exact, already published first-screen
    // body. Reuse the fallback's projection and the same offsets the renderer needs.
    // Do not create a plan on the UI thread, or turn a plan/section mismatch into a hit.
    val archiveProse = preparedBody?.prose ?: if (unplannedRow != null && archiveBody == null &&
        showSettledHistory && streamingPart == null && projection != null &&
        ordered.leading === sourceWorkflow.leading && ordered.body === sourceWorkflow.body &&
        LocalMarkdownParser.current === defaultMarkdownParser) {
        val owner = LocalPreparedHistoryMarkdown.current
        remember(unplannedRow, owner, ReplySnapshotKey(turn), WorkflowSnapshotKey(sourceWorkflow), projection) {
            unplannedRow.prose(owner, turn, sourceWorkflow, bodySources, projection)
        }
    } else null
    // Fixed and live mounts never inherit one another's motion or receipts.
    val fixedProse = if (archiveProse != null && showSettledHistory && generationComplete &&
        reasoningReady && !observedLive && !requireWorkflowClose && !turn.isStreaming &&
        !turn.stopRequested && !turn.workflowPrefixSealed && turn.status == RunStatus.COMPLETED &&
        visualScope?.historicalBaseline == true && initialBaseline == bodySources &&
        visualScope.reopenedBody(turn.listKey).isEmpty() && LocalReplyPlayback.current == null &&
        !LocalReplyCursorDetached.current && LocalStreamingTextClearance.current == null) archiveProse else null
    // Only the control's live scope receives an interlude. Reconnect prefixes
    // have their own historical scopes and the last section has no successor.
    val interlude = if (sectionComplete && visualScope?.historicalBaseline != true)
        LocalReopenedInterlude.current else null
    val interludePrefix = if (sectionComplete && bodyVisible && reasoningReady && !turn.reasoningStopped &&
        !turn.workflowPrefixSealed && interlude != null) remember(interlude, turn.listKey, WorkflowSnapshotKey(sourceWorkflow)) {
        interlude.prefix(turn.listKey, sourceWorkflow, hasSuccessor = sectionComplete)
    } else null
    val receivedBody = interludePrefix ?: visualScope?.reopenedBody(turn.listKey).orEmpty()
    SectionRevealClock(clock = {
        key(turn.workflowPrefixSealed) {
            if (fixedProse != null) remember(fixedProse, revealResetEpoch, visualScope) {
                fixedProse.bind(ChatGeometryTrace.newId())
            } else rememberMarkdownReveal(bodySources, projection, streaming = turn.isStreaming,
                terminal = generationComplete, resetEpoch = revealResetEpoch,
                onVisibleAdvance = onVisibleAdvance, enabled = ordered.leading.isNotEmpty() || reasoningReady, blockedSources = blockedSources,
                live = !turn.workflowPrefixSealed && (turn.status == RunStatus.RUNNING || ordered.pending.isNotEmpty()), paceTerminal = true,
                initialBaseline = initialBaseline, presentationLane = "body:${turn.listKey}", awaitPaintAdmission = true,
                streamSnapshot = true, reopenedSources = receivedBody)
        }
    }) { reveal ->
    ChatPageHostProbe.sampleRebuild?.invoke("settlement")
    // A completed section can arrive in the snapshot itself, not just as a later
    // interlude. Its cold projection must not install an empty first ink owner.
    // Keep mounted content, mixed media and the live (still growing) tail in place.
    val awaitingReceivedBody = receivedBody.isNotEmpty() && reveal is MarkdownReveal &&
        LocalReplyPlayback.current?.let { it.paused || it.control.stopped } != true &&
        !reveal.interludeReady(receivedBody) && (interludePrefix != null ||
            sectionComplete && bodyVisible && receivedBody == bodySources && ordered.body.isNotEmpty() &&
            ordered.body.all { it is MessageContentUi.Text && reveal.existingInk(it.itemId) == null })
    if (ChatGeometryTrace.active && fixedProse != null) {
        val row = LocalArchivePlan.current?.diagnosticRow ?: unplannedRow?.row
        DisposableEffect(reveal) {
            ChatGeometryTrace.sample("archive_prose_bind", "row" to row, "owner" to reveal.diagnosticOwner,
                "from_page" to (preparedBody != null), "receipt_only" to (reveal is ArchiveProse.Mount),
                "leaves" to fixedProse.ends.size, "display_chars" to fixedProse.ends.last())
            onDispose {
                if (ChatGeometryTrace.active) ChatGeometryTrace.sample("archive_prose_detach", "row" to row,
                    "owner" to reveal.diagnosticOwner)
            }
        }
    }
    SideEffect { if (canReleaseWithoutWorkflow && ordered.body.isNotEmpty()) answerReleased = true }
    SideEffect {
        if (app.daiyu.android.diagnostics.ChatGeometryTrace.active)
            app.daiyu.android.diagnostics.ChatGeometryTrace.record("reply_body_state",
                "owner" to reveal.diagnosticOwner, "body_visible" to bodyVisible,
                "interlude_chars" to interludePrefix?.sumOf { it.text.length }, "await_interlude" to (interludePrefix != null && awaitingReceivedBody),
                "await_received_body" to awaitingReceivedBody,
                "settled_history" to settledHistory, "show_settled_history" to showSettledHistory,
                "answer_released" to answerReleased, "reasoning_ready" to reasoningReady,
                "work_running" to ordered.work?.running, "request_complete" to requestComplete,
                "retained_boundary" to (requestComplete && !currentBoundary),
                "generation_complete" to generationComplete, "content_ready" to contentReady,
                "body_chars" to bodySources.sumOf { it.text.length },
                "pending_chars" to ordered.pending.filterIsInstance<MessageContentUi.Text>().sumOf { it.text.length })
    }
    // The ordered workflow can hold live prose before reply-ready or paint diagnostics see it.
    // Keep a single sample for a sustained wait; streaming chunks must not restart the timer.
    val playback = LocalReplyPlayback.current
    val retainedText = ordered.pending.any { it is MessageContentUi.Text && it.text.isNotBlank() }
    val blockedStage = when {
        retainedText && !reasoningReady -> "pending_reasoning"
        retainedText -> "pending_request_boundary"
        !bodyVisible && ordered.body.any { it is MessageContentUi.Text && it.text.isNotBlank() } -> "pending_disclosure"
        else -> null
    }?.takeIf { app.daiyu.android.diagnostics.ChatGeometryTrace.active && LocalChatPresentationActive.current &&
        !turn.reasoningStopped && playback?.let { it.paused || it.control.stopped } != true }
    val waitingParts by rememberUpdatedState(if (retainedText) ordered.pending else ordered.body)
    LaunchedEffect(turn.listKey, revealResetEpoch, blockedStage) {
        if (blockedStage == null) return@LaunchedEffect
        val started = System.nanoTime()
        kotlinx.coroutines.delay(2_000)
        if (app.daiyu.android.diagnostics.ChatGeometryTrace.active)
            app.daiyu.android.diagnostics.ChatGeometryTrace.sample("reply_body_blocked",
                "owner" to reveal.diagnosticOwner, "row" to ChatGeometryTrace.replayOwnerId(actionTurn.listKey),
                "stage" to blockedStage,
                "wait_started_ns" to started, "elapsed_ms" to ((System.nanoTime() - started) / 1_000_000),
                "withheld_chars" to waitingParts.sumOf { if (it is MessageContentUi.Text) it.text.length else 0 })
    }
    val hasDisplayBody = projection?.sources?.any { it.isNotBlank() } == true
    SideEffect { onContentReady(contentReady) }
    SideEffect { onContentDisplayed(hasDisplayBody || contentReady) }
    val workflowSettled = remember(turn.listKey, ordered.steps, ordered.work?.running, requestComplete, requireWorkflowClose) {
        mutableStateOf(ordered.work == null)
    }
    val bodyControl = LocalReplyPlayback.current?.control
    val stoppedAtVisible = bodyControl?.let { it.matches(actionTurn) && it.stopped } == true
    val textSettled = if (hasNoBodyText) true
        else if (stoppedAtVisible) generationComplete && reveal.settledAtVisibleFrontier()
        else reveal.settled && (!(turn.status == RunStatus.COMPLETED || requestComplete) || generationComplete && reveal.bodyInkComplete())
    val revealSettled = textSettled && reasoningReady && (bodyVisible || ordered.body.isEmpty()) && (!requestComplete || workflowSettled.value)
    if (observedLive && ChatGeometryTrace.replayWorkflow?.sampleHandoffTiming == true &&
        LocalChatPresentationActive.current && (ordered.pending.isNotEmpty() || ordered.body.isNotEmpty())) {
        SideEffect {
            val pending = ordered.pending.sumOf { (it as? MessageContentUi.Text)?.text?.length ?: 0 }
            val answer = ordered.body.sumOf { (it as? MessageContentUi.Text)?.text?.length ?: 0 }
            ChatGeometryTrace.replayWorkflow?.bodyHandoffTiming(checkNotNull(ChatGeometryTrace.replayOwnerId(turn.listKey)),
                pending, answer, requestComplete, contentReady, bodyVisible, revealSettled,
                interludePrefix?.sumOf { it.text.length } ?: 0,
                (reveal as? MarkdownReveal)?.replayRestoredChars() ?: 0)
        }
    }
    if (requestComplete && app.daiyu.android.diagnostics.ChatGeometryTrace.active) SideEffect {
        app.daiyu.android.diagnostics.ChatGeometryTrace.record("reply_admission_turn",
            "text_settled" to textSettled, "reasoning_ready" to reasoningReady,
            "body_visible" to bodyVisible, "body_empty" to ordered.body.isEmpty(),
            "workflow_settled" to workflowSettled.value, "reveal_settled" to revealSettled)
    }
    // Without a retained lane, only a completely presented body can become a silent remount.
    if (bodyControl == null && visualScope != null && bodyVisible && bodySources.isNotEmpty() &&
        revealSettled && reveal.bodyInkComplete()) {
        SideEffect { visualScope.bodyPresented(turn.listKey, bodySources) }
    }
    // A projection, a placement and a settled animation are not a paint. A
    // completed earlier section may already be offscreen at terminal handoff.
    val paintEligible = (sectionComplete || turn.status == RunStatus.COMPLETED) &&
        !turn.reasoningStopped && !stoppedAtVisible && generationComplete && revealSettled && workflowSettled.value
    val paint = remember(turn.listKey, revealResetEpoch, WorkflowSnapshotKey(sourceWorkflow)) { SectionPaint() }
    val terminalDrawn = paintEligible && paint.drawn
    if (sectionComplete && observedLive && replayWorkflowSampling) {
        val mask = (if (!textSettled) 1 else 0) or (if (!reasoningReady) 2 else 0) or
            (if (!bodyVisible && ordered.body.isNotEmpty()) 4 else 0) or (if (!workflowSettled.value) 8 else 0) or
            (if (!generationComplete) 16 else 0)
        SideEffect {
            val waits = if (!textSettled && reveal is MarkdownReveal)
                androidx.compose.runtime.snapshots.Snapshot.withoutReadObservation { reveal.replayWaitFlags() } else 0
            val sectionId = checkNotNull(ChatGeometryTrace.replayOwnerId(turn.listKey))
            val selectedForHandoff = if (successorWaiting) 1 shl 12 else 0
            ChatGeometryTrace.replayWorkflow?.sectionFrontier(sectionId, mask or (waits shl 5) or selectedForHandoff)
            ChatGeometryTrace.replayWorkflow?.bodyOwner(sectionId, reveal.diagnosticOwner)
        }
    }
    SideEffect { onRevealSettled(revealSettled) }
    SideEffect { onTerminalDrawn(terminalDrawn) }
    DisposableEffect(turn.listKey) {
        onDispose { onContentReady(false); onRevealSettled(false); onContentDisplayed(false); onTerminalDrawn(false) }
    }
    // Only the footer owner can retain a measured slot. In multi-section history,
    // don't repartition the entire reply for each preceding tool group.
    val skipFooter = settledHistory && !actionSlotOwner && !showActions
    val actionSnapshot = ReplySnapshotKey(actionTurn)
    val preparedFooter = if (skipFooter) null else LocalArchivePlan.current?.footer(actionTurn)
    // Slot reservation includes pending text; copy/share must not. Use one unfiltered
    // snapshot for both decisions, not the resolved card or an admitted answer tail.
    val actionFooter = if (skipFooter) null else remember(actionSnapshot, preparedFooter) {
        val workflow = actionTurn.workflowContent()
        val sources = preparedFooter ?: (workflow.leading + workflow.body + workflow.pending)
            .filterIsInstance<MessageContentUi.Text>().map { MarkdownTypingSource(it.itemId, it.text) }
        sources to workflow.hasMessageActionText()
    }
    val actionSlotSources = actionFooter?.first.orEmpty()
    var actionSlotHeightPx by remember(actionTurn.actionKey, actionTurn.status == RunStatus.RUNNING, actionSlotOwner) {
        mutableStateOf(0)
    }
    var previousActionSlotSources by remember(actionTurn.actionKey, actionTurn.status == RunStatus.RUNNING, actionSlotOwner) {
        mutableStateOf(actionSlotSources)
    }
    val stoppedFooter = actionTurn.status == RunStatus.STOPPED ||
        actionTurn.status == RunStatus.COMPLETED && LocalReplyPlayback.current?.control?.stopped == true
    val actionRunning = actionTurn.status == RunStatus.RUNNING
    val hasTextActions = actionFooter?.second == true
    val responseVisible = remember(ReplySnapshotKey(turn)) { turn.hasVisibleResponse() }
    val actionResponseVisible = if (actionTurn === turn) responseVisible
        else remember(actionSnapshot) { actionTurn.hasVisibleResponse() }
    val actionsVisible = showActions && when {
        actionRunning || actionTurn.stopRequested -> false
        stoppedFooter -> actionResponseVisible
        else -> actionResponseVisible && generationComplete && revealSettled
    }
    // A settled history row can be measured while it is still above the viewport.
    // Admit the final footer extent now; its presentation still waits for the existing receipts.
    // A restored interruption can end on a tool-only section. Its action bar still belongs
    // to the whole reply, even before the last section reports that it has settled.
    val reserveHistoryActionSlot = actionSlotOwner && showSettledHistory && generationComplete &&
        (actionTurn.status == RunStatus.COMPLETED ||
            actionTurn.status == RunStatus.INTERRUPTED && !actionTurn.isStreaming ||
            // A newly mounted failed archive also owes a footer. Reserve height
            // without releasing its buttons or treating failure as completion.
            actionTurn.status == RunStatus.FAILED && !actionTurn.isStreaming && !actionTurn.cleanupUnconfirmed &&
                LocalArchiveTurnCount.current > 0) &&
        !actionTurn.stopRequested && !stoppedFooter && actionResponseVisible
    SideEffect {
        if (app.daiyu.android.diagnostics.ChatGeometryTrace.active)
            app.daiyu.android.diagnostics.ChatGeometryTrace.record("reply_action_state",
                "owner" to reveal.diagnosticOwner, "status" to actionTurn.status.name,
                "stop_requested" to actionTurn.stopRequested, "stopped_footer" to stoppedFooter,
                "show_actions" to showActions, "actions_visible" to actionsVisible,
                "history_slot_reserved" to reserveHistoryActionSlot)
    }
    if (previousActionSlotSources != actionSlotSources) {
        val appended = assistantActionSlotAppended(previousActionSlotSources, actionSlotSources)
        val retainDetachedSlot = appended && actionSlotOwner && actionSlotHeightPx > 0 &&
            !LocalChatBottomFollowIntent.current.value
        if (appended && !retainDetachedSlot) actionSlotHeightPx = 0
        // Preserve the reading extent until the new footer is ready or follow intent returns.
        if (!retainDetachedSlot || actionsVisible) previousActionSlotSources = actionSlotSources
    }
    val holdActionSlot = actionSlotOwner && actionTurn.status != RunStatus.RUNNING && actionSlotHeightPx > 0 &&
        actionResponseVisible && (!generationComplete || !revealSettled || !showActions)
    val identity = turn.assistantIdentity
    val customAvatar = identity?.avatarPng
    val avatar = key(customAvatar) {
        produceState<Result<android.graphics.Bitmap?>?>(null, customAvatar) {
            if (customAvatar != null) value = withContext(Dispatchers.IO) { runCatching { identity?.avatarBitmap() } }
        }
    }
    val animateReplyEntrance = turn.status == RunStatus.RUNNING
    val replyEntranceAllowed = !stoppedFooter && !actionTurn.stopRequested
    // A ready but empty reconnect tail must not add a spaced child before its action bar exists.
    if (responseVisible || actionsVisible || holdActionSlot || reserveHistoryActionSlot) SectionPaintColumn(
        paint, paintEligible, terminalDrawn, hasNoBodyText, reveal,
    ) {
        ChatPageHostProbe.sampleRebuild?.invoke("render")
        if (showIdentity) Row(Modifier.testTag("reply-identity:${turn.listKey}").workflowInkClearance().drawWithContent {
            if (customAvatar == null || avatar.value != null) drawContent()
        }.replyEntrance(visualScope, ReplyEntrancePart.Identity, animateReplyEntrance, replyEntranceAllowed,
            ready = customAvatar == null || avatar.value != null)
            .padding(bottom = 2.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp)) {
            AssistantAvatar(bitmap = avatar.value?.getOrNull(), size = 26.dp)
            Text(identity?.name ?: "助手", color = conversationColors().text,
                style = MiuixTheme.textStyles.body2.copy(fontSize = 13.sp, lineHeight = 18.sp))
        }
        AssistantTextContent(ReplySnapshotKey(turn), NavigationInput(ordered), bodyVisible, { answerReleased = true }, bodySources, projection, reveal, generationComplete,
            revealResetEpoch, onVisibleAdvance, handoff, actions.images, actions.dedicatedTool, actions.toolContent,
            firstReplyPart = showIdentity, replyEntranceAllowed = replyEntranceAllowed,
            requestComplete = requestComplete, requireWorkflowClose = requireWorkflowClose,
            onWorkflowSettled = { workflowSettled.value = it }, streamingPart = streamingPart,
            observedLive = observedLive, imageOffset = imageOffset, settledHistory = showSettledHistory,
            awaitingReceivedBody = awaitingReceivedBody, successorWaiting = successorWaiting)
        if (!turn.error.isNullOrBlank() || turn.cleanupUnconfirmed) {
            // SectionPaintColumn already contributes 10dp on either side.
            Column(Modifier.padding(noticePadding(10.dp, 10.dp)),
                verticalArrangement = Arrangement.spacedBy(TimelineNoticeGap)) {
                if (!turn.error.isNullOrBlank()) ChatFailureDivider(turn.listKey, turn.error)
                if (turn.cleanupUnconfirmed) ChatCleanupDivider(turn.listKey)
            }
        }
        if (actionsVisible || reserveHistoryActionSlot) ReplyActionSlot(actions) { actions ->
            MessageActionBar(actionTurn.actionKey, actions, timestamp = actionTurn.timestamp,
                modifier = Modifier.onSizeChanged { actionSlotHeightPx = it.height }.then(
                    if (actionsVisible) Modifier else Modifier.clearAndSetSemantics { }.layout { measurable, constraints ->
                        val footer = measurable.measure(constraints)
                        layout(footer.width, footer.height) { /* Do not place the unreleased controls. */ }
                    }),
                messageActionsEnabled = !actionRunning, branchEnabled = !actionRunning,
                allowSpeech = hasTextActions, showCopyAction = hasTextActions && actionsVisible, speaking = speaking, preparing = preparing,
                interactionEnabled = actionsVisible)
        } else if (holdActionSlot) {
            Box(Modifier.fillMaxWidth().height(
                with(androidx.compose.ui.platform.LocalDensity.current) { actionSlotHeightPx.toDp() }))
        }
    }
    }
    sectionWork?.finish()
    Unit
}

/** Reading the route inside the clock keeps the original pause, detach, receipt
 * and frame effects live, without also restarting the source partition or footer.
 * The reader of the reveal still observes its mutable progress and ink directly. */
@Composable
private fun SectionRevealClock(
    clock: @Composable () -> MarkdownPresentation,
    content: @Composable (MarkdownPresentation) -> Unit,
) {
    ChatPageHostProbe.sampleRebuild?.invoke("clock")
    content(clock())
}

/** The observer belongs to the existing column, not a new layout node. An
 * unpainted offscreen section needs the route gate but not new workflow content. */
@Composable
private fun SectionPaintColumn(
    paint: SectionPaint, paintEligible: Boolean, terminalDrawn: Boolean,
    hasNoBodyText: Boolean, reveal: MarkdownPresentation,
    content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit,
) {
    ChatPageHostProbe.sampleRebuild?.invoke("paint")
    // Do not detach and rebuild every pending position/draw modifier on cover and return.
    // The authorization is read again during a real draw, not captured when installed.
    val receiptModifier = if (!paintEligible || terminalDrawn) Modifier else {
        val authorized = remember { mutableStateOf(false) }
        BindSectionPaintRoute(paintEligible, terminalDrawn, authorized)
        remember(paint, authorized, hasNoBodyText, reveal) {
            ChatPageHostProbe.sampleRebuild?.invoke("paintInstall")
            Modifier.onGloballyPositioned { paint.coordinates = it }
                .drawWithContent {
                    drawContent()
                    val placed = paint.coordinates
                    if (authorized.value && placed != null && placed.isAttached && size.width > 0f && size.height > 0f &&
                        !placed.boundsInWindow().isEmpty && (hasNoBodyText || reveal.bodyInkComplete())) paint.drawn = true
                }
        }
    }
    Column(Modifier.fillMaxWidth().then(receiptModifier), verticalArrangement = Arrangement.spacedBy(10.dp),
        content = content)
}

// A failed composition must not authorize a retained observer. Only changes to the
// committed gate invalidate its draw. A settled section has no route subscription.
@Composable
private fun BindSectionPaintRoute(paintEligible: Boolean, terminalDrawn: Boolean,
    authorized: androidx.compose.runtime.MutableState<Boolean>) {
    ChatPageHostProbe.sampleRebuild?.invoke("paintGate")
    val active = paintEligible && !terminalDrawn && LocalChatPresentationActive.current &&
        app.daiyu.android.ui.navigation.LocalPageContentActive.current
    SideEffect { authorized.value = active }
}

private class SectionPaint {
    var coordinates: LayoutCoordinates? = null
    var drawn by mutableStateOf(false)
}

@Composable
private fun rememberWorkflowEntrances(turn: ChatTurnUi.Assistant, ordered: AssistantWorkflowContent,
    handoff: ReasoningHandoff): WorkflowEntrances {
    val entrances = remember(turn.listKey) { WorkflowEntrances(visibleWorkflowKeys(ordered.steps, handoff)) }
    return entrances
}

// The diagnostic needs to pause and resume immediately, but the surrounding body
// does not need to rebuild a workflow just to restart that wait.
@Composable
private fun ReplyBodyWait(workflow: NavigationInput<AssistantWorkflowContent>, scope: WorkflowVisualScope?,
    reveal: MarkdownPresentation, bodyVisible: Boolean, reasoningReady: Boolean) {
    if (LocalChatPresentationActive.current &&
        LocalReplyPlayback.current?.let { it.paused || it.control.stopped } != true) {
        workflow.value.body.filterIsInstance<MessageContentUi.Text>().firstOrNull {
            it.text.isNotBlank() && (!bodyVisible || !reveal.wasDrawn(it.itemId, it.text, it.markdownWindow))
        }?.let { text ->
            val stage = when {
                !reasoningReady -> app.daiyu.android.diagnostics.RuntimeDiagnostics.Stage.REPLY_WAIT_REASONING
                !bodyVisible -> app.daiyu.android.diagnostics.RuntimeDiagnostics.Stage.REPLY_WAIT_ADMISSION
                else -> reveal.waitStage(text)
            }
            RecordReplyUiWait(scope, text.itemId, stage)
        }
    }
}

@Composable
private fun AssistantTextContent(snapshot: ReplySnapshotKey, workflow: NavigationInput<AssistantWorkflowContent>, bodyVisible: Boolean, onAnswerReleased: () -> Unit, bodySources: List<MarkdownTypingSource>, projection: MarkdownProjection?, reveal: MarkdownPresentation, generationComplete: Boolean, revealResetEpoch: Long, onVisibleAdvance: () -> Unit, handoff: ReasoningHandoff, images: State<MessageImageLoader?>, dedicatedTool: @Composable (WorkStepUi) -> Boolean,
    toolContent: @Composable (WorkStepUi) -> Unit, firstReplyPart: Boolean, replyEntranceAllowed: Boolean,
    requestComplete: Boolean, requireWorkflowClose: Boolean, onWorkflowSettled: (Boolean) -> Unit, streamingPart: String?, observedLive: Boolean, imageOffset: Int, settledHistory: Boolean,
    awaitingReceivedBody: Boolean, successorWaiting: Boolean) {
    val turn = snapshot.reply
    val ordered = workflow.value
    val work = ordered.work
    val workReasoning = remember(ordered.steps) { ordered.steps.filterIsInstance<MessageContentUi.Reasoning>().map { it.reported } }
    val reasoningReady = turn.workflowPrefixSealed || turn.reasoningStopped || handoff.ready(workReasoning)
    // Delay the owners of a closed historical detail, not its header or actual
    // receipts. An interruption needs a settled body and the original indexed row.
    val archived = settledHistory && (turn.status == RunStatus.COMPLETED ||
        generationComplete && streamingPart == null && turn.status == RunStatus.INTERRUPTED &&
            turn.staticInterruptedArchive(LocalArchiveTurnCount.current, ordered)) && !turn.stopRequested &&
        !turn.isStreaming && work?.running == false && !observedLive && !requireWorkflowClose &&
        reasoningReady && scopeForArchivedDetails() != null &&
        // A cold Markdown projection can lag the already terminal workflow. Its text still
        // owes all its normal receipts; do not build live step owners just to discard them.
        (generationComplete || (LocalEarlierHistory.current && streamingPart == null &&
            ordered.pending.isEmpty() && ordered.steps.none { it.isInlineMedia() ||
                it is MessageContentUi.Text && (it.markdownWindow != null || it.replyImageOwner != null) } &&
            ordered.leading.all { it is MessageContentUi.Text && it.markdownWindow == null && it.replyImageOwner == null } &&
            ordered.body.all { it is MessageContentUi.Text && it.markdownWindow == null && it.replyImageOwner == null }))
    val entrances = if (archived) null else rememberWorkflowEntrances(turn, ordered, handoff)
    val bodyEntrances = remember(turn.listKey) {
        WorkflowEntrances(if (reasoningReady) ordered.body.mapIndexed { index, item -> item.workflowKey(index) } else emptyList())
    }
    val bodyTextEntries = remember(ordered.body) {
        ordered.body.mapIndexedNotNull { index, item ->
            (item as? MessageContentUi.Text)?.workflowKey(index)
        }.toSet()
    }
    val leadingText = remember(ordered.leading) { ordered.leading.filterIsInstance<MessageContentUi.Text>() }
    val textBody = rememberAssistantTextBody(emptySet(), bodySources, projection, reveal, generationComplete,
        streamAnswer = true, reportNarrationDraw = leadingText.isNotEmpty(), streamingPart = streamingPart, traceRow = turn.listKey)
    val scope = LocalWorkflowVisualScope.current
    val workflowVisible = settledHistory || scope == null || scope.leadingAlreadyReleased(turn.listKey) || turn.reasoningStopped ||
        LocalReplyPlayback.current?.control?.finished == true ||
        leadingText.all { it.text.isBlank() || reveal.wasDrawn(it.itemId, it.text, it.markdownWindow) }
    SideEffect { if (workflowVisible && work != null) scope?.releaseLeading(turn.listKey) }
    if (work != null && !workflowVisible && LocalReplyPlayback.current?.paused != true) {
        leadingText.firstOrNull { it.text.isNotBlank() && !reveal.wasDrawn(it.itemId, it.text, it.markdownWindow) }
            ?.let { RecordReplyUiWait(scope, it.itemId, reveal.waitStage(it)) }
    }
    val answerPending = ordered.body.isNotEmpty()
    if (app.daiyu.android.diagnostics.RuntimeDiagnostics.enabled) {
        ReplyBodyWait(workflow, scope, reveal, bodyVisible, reasoningReady)
    }
    val currentVisibleAdvance = rememberUpdatedState(onVisibleAdvance)
    val notifyVisibleAdvance = remember { { currentVisibleAdvance.value() } }
    if (ordered.leading.isNotEmpty()) {
        val imageLoader = images.forInlineMedia(ordered.leading)
        MessageContent(ordered.leading, imageLoader, markdown = true, imageOffset = imageOffset, textBody = textBody)
    }
    val leadingImages = remember(NavigationInput(ordered.leading)) {
        ordered.leading.count { it is MessageContentUi.Image }
    }
    work?.takeIf { workflowVisible }?.let {
        val workflowEntrance = if (firstReplyPart) Modifier.replyEntrance(scope, ReplyEntrancePart.FirstWorkflow,
            eligible = !turn.workflowPrefixSealed && turn.status == RunStatus.RUNNING && ordered.leading.all { it is MessageContentUi.Text && it.text.isBlank() },
            allowed = replyEntranceAllowed) else Modifier
        AssistantWorkflow(it, ordered.steps, turn.listKey, images,
            modifier = workflowEntrance,
            live = !turn.workflowPrefixSealed && turn.status == RunStatus.RUNNING, observedLive = observedLive,
            generationComplete = generationComplete, stopped = turn.reasoningStopped,
            revealResetEpoch = revealResetEpoch, onVisibleAdvance = notifyVisibleAdvance, handoff = handoff,
            entrances = entrances, answerPending = answerPending,
            requestComplete = requestComplete,
            requireWorkflowClose = requireWorkflowClose || (answerPending && !bodyVisible),
            closeForQueuedUser = requireWorkflowClose,
            onWorkflowSettled = onWorkflowSettled,
            onAnswerReleased = { if (reasoningReady && answerPending) onAnswerReleased() },
            dedicatedTool = dedicatedTool, toolContent = toolContent, plainNarration = ordered.plainNarration, plainText = turn.content.isEmpty(),
            imageOffset = imageOffset + leadingImages)
    }
    // Receipt visibility is independent of answer admission, typing and the run's final status.
    if (workflowVisible) ordered.delivery?.let { step -> LocalDeliveryCard.current(turn.listKey, step) }
    if (ordered.body.isNotEmpty() && bodyVisible) {
        // Keep the card and leading text mounted. The new body must not create
        // a zero-origin ink cursor while its received prefix is still parsing.
        if (awaitingReceivedBody) return
        SideEffect { scope?.rememberReleasedBody(turn.listKey) }
        // The answer can advance while a long tool timeline stays unchanged.
        val stepImages = remember(NavigationInput(ordered.steps)) {
            ordered.steps.count { it is MessageContentUi.Image }
        }
        // Only this mounted body can spend the extra frame budget, never leading text or cards.
        val handoffBody = if (successorWaiting && generationComplete && reasoningReady) reveal else null
        CompositionLocalProvider(LocalBodyHandoff provides handoffBody) {
            val imageLoader = images.forInlineMedia(ordered.body)
            MessageContent(ordered.body, imageLoader, markdown = true,
                imageOffset = imageOffset + leadingImages + stepImages,
                entryBody = { key, body ->
                    // Text already reveals through its glyph cursor. A second height animation can
                    // uncover fully spent background text line by line when the foreground mounts it.
                    WorkflowEntry(key, bodyEntrances, animate = observedLive && key !in bodyTextEntries,
                        stopped = turn.reasoningStopped, content = body)
                }, textBody = textBody)
        }
    }
}

@Composable
internal fun UserMessageText(text: String, modifier: Modifier = Modifier) {
    val projected = remember(text) { ComposerReferences(text) }
    if (projected.references.isEmpty()) {
        UserMessageBody(text, modifier)
    } else {
        Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (projected.text.isNotEmpty()) UserMessageBody(projected.text)
            MessageReferenceChips(projected.references)
        }
    }
}

@Composable
private fun UserMessageBody(text: String, modifier: Modifier = Modifier) {
    SelectionContainer {
        Text(text, modifier, color = conversationColors().bubbleText,
            style = MiuixTheme.textStyles.body1.copy(fontSize = 16.sp, lineHeight = 26.sp))
    }
}

/** Projection and reveal updates are consumed only by text leaves, not the workflow host. */
@Composable
internal fun rememberAssistantTextBody(plainNarration: Set<String>, sources: List<MarkdownTypingSource>, projection: MarkdownProjection?,
    reveal: MarkdownPresentation, generationComplete: Boolean, streamAnswer: Boolean = false,
    reportNarrationDraw: Boolean = false, streamingPart: String? = null, traceRow: String? = null): @Composable (MessageContentUi.Text, Modifier) -> Unit {
    val currentSources = rememberUpdatedState(sources)
    val currentProjection = rememberUpdatedState(projection)
    val currentReveal = rememberUpdatedState(reveal)
    val currentComplete = rememberUpdatedState(generationComplete)
    val currentStreamingPart = rememberUpdatedState(streamingPart)
    return remember(plainNarration, streamAnswer, reportNarrationDraw, traceRow) { { text, modifier ->
        val index = currentSources.value.indexOfFirst { it.id == text.itemId }
        val accepted = currentProjection.value
        val displayed = accepted?.sources?.getOrNull(index)?.takeIf { text.text.startsWith(it) } ?: text.text
        val tableCount = if (app.daiyu.android.diagnostics.ChatGeometryTrace.active)
            remember(accepted, index) { accepted?.blocksAt(index).orEmpty().count { it is app.daiyu.android.MarkdownBlock.Table } } else 0
        val sampled = if (replayExpandedCards && streamAnswer && traceRow != null && text.itemId.startsWith("body-")) {
            val key = remember(traceRow, text.itemId) { "body:${traceRow.length}:$traceRow:${text.itemId}" }
            modifier.replayContentPaint(key, 4) { minOf(displayed.length, currentReveal.value.limit(text.itemId)) }
        } else modifier
        val measured = if (ChatGeometryTrace.active && currentReveal.value is ArchiveProse.Mount) {
            val owner = currentReveal.value.diagnosticOwner
            val placement = remember(owner) {
                var placed = false
                Modifier.onPlaced { coordinates ->
                    val size = coordinates.size
                    if (!placed && size.width > 0 && size.height > 0) {
                        placed = true
                        ChatGeometryTrace.sample("archive_prose_placed", "owner" to owner,
                            "width" to size.width, "height" to size.height)
                    }
                }
            }
            sampled.then(placement)
        } else sampled
        val drawReceipt = if (!reportNarrationDraw && !app.daiyu.android.diagnostics.ChatGeometryTrace.active) modifier else measured.drawWithContent {
            drawContent()
            val current = currentReveal.value
            if (app.daiyu.android.diagnostics.ChatGeometryTrace.active) {
                val ink = current.existingInk(text.itemId)
                val cursor = androidx.compose.runtime.snapshots.Snapshot.withoutReadObservation { ink?.position }
                val drawSource = replyDrawSourceId(traceRow, if (streamAnswer) "body" else "workflow", text.itemId)
                val sourceDrawn = current.wasDrawn(text.itemId, text.text, text.markdownWindow)
                if (streamAnswer && drawSource != null && RuntimeDiagnostics.enabled &&
                    (sourceDrawn || ink != null && current.hasSource(text.itemId, text.text, text.markdownWindow))) {
                    val window = text.markdownWindow
                    RuntimeDiagnostics.recordReplyBodyDraw(drawSource,
                        current.diagnosticOwner, text.text.length, window?.start ?: 0, window?.end ?: text.text.length,
                        ink?.layoutPosition?.toInt(), sourceDrawn)
                }
                app.daiyu.android.diagnostics.ChatGeometryTrace.sample("reply_text_draw",
                    "owner" to current.diagnosticOwner, "part" to index, "lane" to if (streamAnswer) "body" else "workflow",
                    "row" to app.daiyu.android.diagnostics.ChatGeometryTrace.replayOwnerId(traceRow),
                    "draw_source" to drawSource,
                    "source_chars" to text.text.length, "parsed_chars" to displayed.length,
                    "visible_chars" to current.limit(text.itemId), "ink_cursor_chars" to cursor,
                    "layout_cursor_chars" to ink?.layoutPosition,
                    "ink_baseline_chars" to ink?.baselineEnd, "has_painted_glyph" to ink?.hasPaintedGlyph,
                    "table_count" to tableCount, "feedback_frontier" to ink?.feedbackFrontier,
                    "feedback_bound" to (ink?.onGlyphDrawn != null), "detached_cursor" to ink?.detached,
                    "first_glyph_cursor_chars" to ink?.firstGlyphCursor, "first_glyph_route" to ink?.firstGlyphRoute,
                    "source_drawn" to sourceDrawn)
            }
            if (reportNarrationDraw && current is MarkdownReveal && !current.wasDrawn(text.itemId, text.text, text.markdownWindow) &&
                current.ready(text.itemId, text.text, text.markdownWindow)) current.drawn(text.itemId)
        }
        if (text.itemId in plainNarration) {
            val visibility = currentReveal.value.visibility(text.itemId)
            val boundaries = remember(displayed) { MarkdownTextBoundaries(displayed) }
            val end by remember(visibility, boundaries) { androidx.compose.runtime.derivedStateOf { boundaries.end(visibility.value) } }
            val sourceReady = currentReveal.value.ready(text.itemId, displayed, text.markdownWindow)
            SideEffect { if (sourceReady) currentReveal.value.presented(text.itemId) }
            Text(displayed.take(end), drawReceipt.fillMaxWidth(), color = conversationColors().muted,
                style = MiuixTheme.textStyles.footnote1.copy(fontSize = 14.sp, lineHeight = 22.sp))
        } else {
            val body: @Composable () -> Unit = {
                RevealedMessageMarkdown(displayed, accepted?.blocksAt(index), currentReveal.value, text.itemId, drawReceipt,
                    generationComplete = (if (streamAnswer) text.itemId != currentStreamingPart.value else currentComplete.value) &&
                        displayed == text.text, deferBlockReveal = true,
                    sourceWindow = accepted?.windows?.getOrNull(index) ?: text.markdownWindow, bodyPaintFeedback = streamAnswer)
            }
            // Put the inset outside the selectable text node so its layout origin is the ink origin.
            if (streamAnswer && text.markdownWindow == null) {
                Box(Modifier.padding(horizontal = 4.dp), propagateMinConstraints = true) { body() }
            } else body()
        }
    } }
}

@Composable
private fun scopeForArchivedDetails(): WorkflowVisualScope? {
    if (LocalReplyPlayback.current != null) return null
    if (LocalArchivedToolDetail.current == null && !LocalEarlierHistory.current) return null
    return LocalWorkflowVisualScope.current?.takeIf { it.historicalBaseline }
}

@Composable
private fun AssistantWorkflow(work: WorkProcessUi, steps: List<MessageContentUi>, ownerKey: String,
    images: State<MessageImageLoader?>, live: Boolean, observedLive: Boolean, generationComplete: Boolean,
    stopped: Boolean, revealResetEpoch: Long, onVisibleAdvance: () -> Unit, handoff: ReasoningHandoff,
    entrances: WorkflowEntrances?, answerPending: Boolean, onAnswerReleased: () -> Unit,
    requestComplete: Boolean, requireWorkflowClose: Boolean, closeForQueuedUser: Boolean,
    onWorkflowSettled: (Boolean) -> Unit, dedicatedTool: @Composable (WorkStepUi) -> Boolean, toolContent: @Composable (WorkStepUi) -> Unit,
    plainNarration: Set<String>, plainText: Boolean, imageOffset: Int, modifier: Modifier) {
    val workflowWork = navigationDetail(NavigationStage.WORKFLOW)
    ChatPageHostProbe.sampleRebuild?.invoke("workflow")
    val timing = ScrollTextTiming.active?.draws
    val start = if (timing != null) System.nanoTime() else 0L
    val textSources = remember(steps) { steps.filterIsInstance<MessageContentUi.Text>().map { MarkdownTypingSource(it.itemId, it.text, it.markdownWindow) } }
    val visualScope = LocalWorkflowVisualScope.current
    val deferred = entrances == null
    val eagerAdmission = if (deferred) null else remember(ownerKey, visualScope) {
        visualScope?.owner(ownerKey, steps, work.running || observedLive)
    }
    val nodeMotions = if (deferred) null else remember(ownerKey, visualScope) {
        visualScope?.motions(ownerKey, steps, work.running) ?: WorkflowNodeMotions(steps)
    }
    val textPhase = textSources to (work.running && !requestComplete)
    val playback = LocalReplyPlayback.current
    val trace = app.daiyu.android.diagnostics.ChatGeometryTrace
    if (trace.active) {
        val currentSteps by rememberUpdatedState(steps)
        val currentRunning by rememberUpdatedState(work.running)
        val earlierHistory = LocalEarlierHistory.current
        val archiveNs = LocalScrollTextOrigin.current?.indexed?.lookupNs
        DisposableEffect(ownerKey, visualScope, eagerAdmission, deferred, playback?.control, earlierHistory, archiveNs) {
            fun traceWorkflow(phase: String, snapshot: List<MessageContentUi>, running: Boolean) {
                if (trace.active) trace.sample("workflow_presentation_binding",
                    "phase" to phase, "archive_ns" to archiveNs,
                    "row" to trace.replayOwnerId(ownerKey), "reply" to playback?.control?.diagnosticId,
                    "scope" to visualScope?.diagnosticId, "steps" to snapshot.size,
                    "admitted" to if (deferred) snapshot.size else eagerAdmission?.admittedCount(snapshot),
                    "deferred_detail" to deferred, "earlier_history" to earlierHistory,
                    "background_closed" to visualScope?.backgroundClosed(ownerKey, snapshot),
                    "running" to running, "observed_live_at_mount" to observedLive)
            }
            traceWorkflow("mount", steps, work.running)
            onDispose { traceWorkflow("unmount", currentSteps, currentRunning) }
        }
    }
    var settledPhase by remember(ownerKey) { mutableStateOf<Pair<List<MarkdownTypingSource>, Boolean>?>(null) }
    var disclosureExpanded by remember(ownerKey) { mutableStateOf((work.running || observedLive) && !stopped) }
    val workflowTextSettled = visualScope?.backgroundClosed(ownerKey, steps) == true || !disclosureExpanded ||
        ((textSources.isEmpty() || settledPhase == textPhase) && eagerAdmission?.settled(steps) != false)
    WorkProcessCard(work, ownerKey, modifier = modifier, nodeMotions = nodeMotions, motionItems = steps,
        allowLiveTiming = live, generationComplete = generationComplete, stopped = stopped,
        revealResetEpoch = revealResetEpoch, onVisibleAdvance = onVisibleAdvance, handoff = handoff,
        answerPending = answerPending, workflowTextSettled = workflowTextSettled, requireClose = requireWorkflowClose,
        closeForQueuedUser = closeForQueuedUser, deferredArchive = if (deferred) visualScope else null,
        onDisclosureHandoffReady = { ready ->
            // Publish from the card's committed handoff. A mirrored value read only in
            // SideEffect could change without scheduling a new parent composition.
            onWorkflowSettled(workflowTextSettled && (!requireWorkflowClose || ready))
            if (ready) {
                eagerAdmission?.let { playback?.control?.skipLane(it, ReplyLaneSkip.WORKFLOW_HANDOFF) }
                onAnswerReleased()
            }
        },
        onExpandedChange = { expanded ->
            disclosureExpanded = expanded
            if (!expanded) {
                entrances?.suppressSteps(steps)
                settledPhase = textPhase
            }
        }, content = { expanded ->
            // This lambda runs only for the real detail, including a restored expansion.
            // The scope keeps the same admission across close/reopen and exit reversal.
            val visualAdmission = if (deferred) remember(ownerKey, visualScope) {
                checkNotNull(visualScope).owner(ownerKey, steps, running = false)
            } else eagerAdmission
            val detailEntrances = entrances ?: remember(ownerKey) { WorkflowEntrances() }
            WorkflowNarrationContent(steps, plainText, textSources,
                running = work.running && !requestComplete, paused = work.controlActivity == ToolActivityUi.PAUSED || work.controlActivity == ToolActivityUi.PAUSING,
                expanded = expanded, stopped = stopped, revealResetEpoch = revealResetEpoch,
                reasoningReady = { stopped || handoff.ready(it) }, onVisibleAdvance = onVisibleAdvance,
                admission = visualAdmission, exiting = !expanded) { narration ->
                val narrationSettled = narration.reveal.settled && narration.reveal.bodyInkComplete()
                SideEffect { if (narrationSettled) settledPhase = textPhase }
                val textBody = rememberAssistantTextBody(plainNarration, textSources, narration.projection, narration.reveal, generationComplete, reportNarrationDraw = true, traceRow = ownerKey)
                // Decide once per mount. Appending a step must not move existing disclosures.
                val segmented = remember(ownerKey) { steps.size >= 12 } && LocalReplySegments.current != null
                androidx.compose.runtime.CompositionLocalProvider(LocalSegmentedTimeline provides segmented) {
                val imageLoader = images.forInlineMedia(steps)
                MessageContent(steps, imageLoader, markdown = true, dedicatedTool = dedicatedTool,
                    workflowTimeline = true, entryVisible = narration.entryVisible, imageOffset = imageOffset,
                    toolContent = toolContent, flowRunning = work.running,
                    reasoningReady = { stopped || handoff.ready(it) },
                    reasoningBody = { reported, connector ->
                        ReasoningStepRow(ownerKey, reported, connector,
                            allowLiveTiming = live, generationComplete = generationComplete, stopped = stopped,
                            revealResetEpoch = revealResetEpoch, parentExpanded = expanded,
                            onVisibleAdvance = { if (expanded) onVisibleAdvance() },
                            onHandoffReady = { if (it) handoff.complete(reported) })
                    }, entryBody = rememberWorkflowDetailEntry(detailEntrances, stopped), textBody = textBody)
                }
            }
        }, toolContent = toolContent)
    timing?.add(ScrollDrawTiming.Kind.WORKFLOW_COMPOSE, start, System.nanoTime())
    workflowWork?.finish()
}

// A capturing composable supplied inline by the publishing scope invalidates every
// caller when its block is updated. Keep the wrapper per admission owner instead;
// the body is still supplied by the current row, never stored in the owner.
@Composable
internal fun rememberWorkflowDetailEntry(
    detailEntrances: WorkflowEntrances,
    stopped: Boolean,
    onEntryCommitted: ((String) -> Unit)? = null,
): @Composable (String, @Composable () -> Unit) -> Unit =
    remember(detailEntrances, stopped, onEntryCommitted) {
        { key, body ->
            if (onEntryCommitted != null) SideEffect { onEntryCommitted(key) }
            WorkflowEntry(key, detailEntrances, animate = false, stopped = stopped, content = body)
        }
    }

internal fun ChatTurnUi.Assistant.workflowDisclosureToolOutput(): List<Any?> {
    fun stepOutput(step: WorkStepUi): List<Any?> = listOf(step.renderKey, step.detail, step.sections, step.categoryDetails)
    return listOf(
        content.filterIsInstance<MessageContentUi.Tool>().map { listOf(it.result, stepOutput(it.step)) },
        workProcess?.segments.orEmpty().flatMap { it.steps }.map { stepOutput(it) },
    )
}

private data class ViewportCheckpoint(val anchor: ChatViewportAnchor?)
