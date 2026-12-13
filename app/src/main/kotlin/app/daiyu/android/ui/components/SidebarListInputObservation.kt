package app.daiyu.android.ui.components

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import app.daiyu.android.diagnostics.ChatGeometryTrace
import app.daiyu.android.diagnostics.sidebarInputSample
import kotlin.math.abs

/** Observe after the scroll and row handlers; this observer never consumes input. */
internal fun Modifier.observeSidebarListInput(state: LazyListState): Modifier = pointerInput(state) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Final)
        if (!ChatGeometryTrace.active) return@awaitEachGesture
        val firstIndex = state.firstVisibleItemIndex
        val firstOffset = state.firstVisibleItemScrollOffset
        sidebarInputSample("list", "down", "down_uptime_ms" to down.uptimeMillis,
            "can_scroll_forward" to state.canScrollForward, "can_scroll_backward" to state.canScrollBackward,
            "items" to state.layoutInfo.totalItemsCount)
        var maxX = 0f
        var maxY = 0f
        var positionConsumed = false
        var scrolling = state.isScrollInProgress
        do {
            val event = awaitPointerEvent(PointerEventPass.Final)
            val change = event.changes.firstOrNull { it.id == down.id } ?: break
            maxX = maxOf(maxX, abs(change.position.x - down.position.x))
            maxY = maxOf(maxY, abs(change.position.y - down.position.y))
            positionConsumed = positionConsumed || (change.isConsumed && change.position != change.previousPosition)
            scrolling = scrolling || state.isScrollInProgress
        } while (change.pressed)
        val slop = viewConfiguration.touchSlop
        val direction = when {
            maxY > slop && maxY > maxX -> "vertical"
            maxX > slop -> "horizontal"
            else -> "stationary"
        }
        sidebarInputSample("list", "end", "down_uptime_ms" to down.uptimeMillis, "direction" to direction,
            "position_consumed" to positionConsumed, "scrolling_observed" to scrolling,
            "position_changed" to (firstIndex != state.firstVisibleItemIndex || firstOffset != state.firstVisibleItemScrollOffset))
    }
}
