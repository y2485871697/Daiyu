package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.layout.positionInWindow
import app.daiyu.android.diagnostics.ReplayFrameProbe

internal val LocalStreamingTextClearance = compositionLocalOf<StreamingTextClearance?> { null }

/** One geometry writer per streaming viewport. A text reservation may influence
 * follow intent, but is never a replacement for measured space or a draw receipt. */
internal class StreamingTextClearance : TableViewportBounds, FollowPacing {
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
    override fun tableRoot(host: LayoutCoordinates): LayoutCoordinates {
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
    override val typingPending: Boolean get() = typingOwners.isNotEmpty()
    override var pacedFollowing by ReplayFrameProbe.tag(ReplayFrameProbe.Source.VIEWPORT, mutableStateOf(false))
        private set

    fun setTypingPending(owner: Any, pending: Boolean) {
        if (pending) {
            typingOwners[owner] = Unit
            pacedFollowing = true
        } else typingOwners.remove(owner)
    }
    override fun finishPacedFollow() {
        if (!typingPending) pacedFollowing = false
    }
    val held: Boolean get() = !positioned || geometry?.let {
        it.height > availableHeight(it.viewport) + it.offset + .01f
    } == true

    fun update(list: LayoutCoordinates?, viewport: LayoutCoordinates?, offset: Int, clearance: Int,
        height: Int, protect: Boolean, clampToViewport: Boolean, projectedTop: Float? = null) {
        val attached = list?.isAttached == true && viewport?.isAttached == true
        val top = if (attached) projectedTop ?: list!!.localPositionOf(viewport!!, Offset.Zero).y else 0f
        val placed = Geometry(list, viewport, offset, clearance, height, clampToViewport,
            if (attached) list!!.size.height else 0, top, if (attached) viewport!!.size.height else 0)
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

    override fun availableHeight(coordinates: LayoutCoordinates?): Float = availableHeight(coordinates, Float.NaN)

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
    override fun protectsBelow(list: LayoutCoordinates, table: LayoutCoordinates, rowTop: Int,
        projectedTop: Float,
    ): Boolean {
        val current = geometry ?: return false
        if (!positioned || current.list !== list || !list.isAttached || !table.isAttached ||
            current.viewport?.isAttached != true || list.size.height <= 0) return false
        return availableHeight(table, projectedTop) <= rowTop.toFloat()
    }

    // Detachment removes the editor fence, not the physical list clip. This
    // is NOT an admission test. Only a fully spent, detached prefix can use
    // this extent, and it must still hold its publication until remounted.
    override fun detachedList(list: LayoutCoordinates): Boolean {
        val placed = membership ?: return false
        return positioned && !hasFence && placed.list === list && list.isAttached &&
            placed.viewport.isAttached && list.size.height > 0 && placed.listHeight == list.size.height
    }

    // The table has just projected its own origin into host, in this same
    // placement pass. Do not retain it or reuse it for a different list.
    override fun whollyAboveViewport(coordinates: LayoutCoordinates?, height: Int,
        host: LayoutCoordinates?, projectedTop: Float,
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
