package app.daiyu.android.ui.screens.chat.conversation

import android.os.SystemClock
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onPlaced
import app.daiyu.android.diagnostics.ChatGeometryTrace
import java.lang.ref.WeakReference
import kotlin.math.abs
import kotlin.math.roundToInt

/** Passive, per-list evidence. Neither a nested remainder nor an anchor at zero proves a stretch. */
internal class ChatTopEdgeTrace(
    private val list: LazyListState,
    private val pointer: ChatHandoffPointer,
    private val container: () -> LayoutCoordinates?,
    private val tail: () -> StreamingTailViewport,
) {
    private var first: WeakReference<LayoutCoordinates>? = null
    private var placedKey: Any? = null
    private var gesture = -1L
    private var started = 0L
    private var budget = 0
    private var frames = 0
    private var lastShift: Int? = null
    private var lastSample = 0L
    private var reached = false
    private var dragRemainder = 0f
    private var flingRemainder = 0f
    private var consumed = 0f
    private var replay = 0f
    private var nestedCalls = 0
    private var initialIndex = 0
    private var initialOffset = 0

    fun firstRow(key: Any): Modifier = Modifier.onPlaced { coordinates ->
        if (first?.get() !== coordinates) first = WeakReference(coordinates)
        placedKey = key
    }

    fun begin() {
        budget = 0
        if (!ChatGeometryTrace.active) return
        gesture = pointer.epoch
        started = SystemClock.uptimeMillis()
        budget = 20
        frames = 0
        lastShift = null
        lastSample = 0L
        reached = false
        dragRemainder = 0f
        flingRemainder = 0f
        consumed = 0f
        replay = 0f
        nestedCalls = 0
        initialIndex = list.firstVisibleItemIndex
        initialOffset = list.firstVisibleItemScrollOffset
        if (initialIndex == 0) record("press")
    }

    private fun active(): Boolean {
        if (budget <= 0) return false
        if (!ChatGeometryTrace.active || gesture != pointer.epoch || SystemClock.uptimeMillis() - started > 8000L) {
            budget = 0
            return false
        }
        return true
    }

    // Raw callback totals can include nested relays; do not treat them as physical travel.
    fun callbackTotal(epoch: Long): Float? = consumed.takeIf { gesture == epoch && active() }
    fun callbackCount(epoch: Long): Int? = nestedCalls.takeIf { gesture == epoch && active() }

    fun preScroll(replayedY: Float) {
        if (budget > 0) replay += replayedY
    }

    fun postScroll(usedY: Float, availableY: Float, direct: Boolean) {
        if (!active() || (usedY == 0f && availableY == 0f)) return
        nestedCalls++
        consumed += usedY
        if (availableY <= 0f || list.canScrollBackward) return
        if (direct) dragRemainder += availableY else flingRemainder += availableY
        if (!reached && availableY > 0.5f) {
            reached = true
            record(if (direct) "drag_edge" else "fling_edge")
        }
    }

    fun phase(stage: String, velocityY: Float? = null, usedVelocityY: Float? = null) {
        if (active() && (reached || initialIndex == 0 || list.firstVisibleItemIndex == 0 ||
                pointer.totalY > 0f || (velocityY ?: 0f) > 0f)) record(stage, velocityY, usedVelocityY)
    }

    // Sample in the existing pre-draw callback, including layer-only spring motion after release.
    fun beforeDraw() {
        if (!active() || frames >= 12 || list.firstVisibleItemIndex != 0) return
        val now = SystemClock.uptimeMillis()
        if (now - lastSample < 32L) return
        val shift = shiftPx() ?: return
        val previous = lastShift
        if (previous == shift || (previous != null && shift != 0 && abs(shift - previous) < 6)) return
        lastSample = now
        lastShift = shift
        frames++
        record("pre_draw", shift = shift)
    }

    // Compare in list-local coordinates; header padding and normal scrolling are not overscroll.
    private fun shiftPx(): Int? {
        val item = list.layoutInfo.visibleItemsInfo.firstOrNull { it.index == 0 } ?: return null
        if (item.key != placedKey) return null
        val row = first?.get()?.takeIf { it.isAttached } ?: return null
        val host = container()?.takeIf { it.isAttached } ?: return null
        val y = try { host.localPositionOf(row, Offset.Zero).y } catch (_: IllegalStateException) { return null }
            catch (_: IllegalArgumentException) { return null }
        return if (y.isFinite()) y.roundToInt() - list.layoutInfo.beforeContentPadding - item.offset else null
    }

    private fun record(stage: String, velocity: Float? = null, used: Float? = null, shift: Int? = null) {
        if (budget <= 0) return
        budget--
        Snapshot.withoutReadObservation {
            val inner = tail()
            ChatGeometryTrace.sample("chat_top_edge",
                "stage" to stage, "gesture" to gesture, "owner" to inner.diagnosticOwner,
                "elapsed_ms" to SystemClock.uptimeMillis() - started,
                "pointer_down" to pointer.pressed, "pointer_y_px" to pointer.totalY,
                "pointer_events" to pointer.sequence, "nested_calls" to nestedCalls,
                "consumed_y_px" to consumed, "replay_y_px" to replay,
                "drag_remainder_px" to dragRemainder, "fling_remainder_px" to flingRemainder,
                "velocity_y_px_s" to velocity, "consumed_velocity_y_px_s" to used,
                "start_index" to initialIndex, "start_offset_px" to initialOffset,
                "first_index" to list.firstVisibleItemIndex, "first_offset_px" to list.firstVisibleItemScrollOffset,
                "can_backward" to list.canScrollBackward, "can_forward" to list.canScrollForward,
                "row_shift_px" to (shift ?: shiftPx()), "outer_scrolling" to list.isScrollInProgress,
                "bounded" to inner.bounded, "relay" to inner.relayToList,
                "inner_offset_px" to inner.scrollOffset, "boundary_delta_px" to inner.boundaryDelta)
        }
    }
}
