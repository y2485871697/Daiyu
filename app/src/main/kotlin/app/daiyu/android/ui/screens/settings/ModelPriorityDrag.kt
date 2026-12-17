package app.daiyu.android.ui.screens.settings

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import kotlinx.coroutines.isActive
import kotlin.math.abs

internal fun <T> List<T>.priorityMove(from: Int, to: Int): List<T> {
    if (from !in indices || to !in indices || from == to) return this
    return toMutableList().apply { add(to, removeAt(from)) }
}

/** Frozen row bounds, independent of transforms. Cross a neighbour's centre with the
 * leading edge, not the clamped centre of the moving row (which cannot pass the last row). */
internal class PriorityDrag(val rows: List<Rect>, val from: Int, val initialY: Float) {
    private val source = rows[from]
    var finger by mutableFloatStateOf(initialY)
    var scroll by mutableFloatStateOf(0f)
    private val shift get() = (finger - initialY + scroll).coerceIn(
        rows.first().top - source.top, rows.last().bottom - source.bottom)
    val target by derivedStateOf {
        val offset = shift
        var to = from
        if (offset > 0f) {
            while (to < rows.lastIndex && source.bottom + offset >= rows[to + 1].center.y) to++
        } else if (offset < 0f) {
            while (to > 0 && source.top + offset <= rows[to - 1].center.y) to--
        }
        to
    }
    fun offset(index: Int): Float = when {
        index == from -> shift
        index > from && index <= target -> -source.height
        index < from && index >= target -> source.height
        else -> 0f
    }
}

internal class PriorityGesture {
    private var origin = Offset.Zero
    private val bounds = mutableMapOf<Int, Rect>()
    private var drag by mutableStateOf<PriorityDrag?>(null)
    val active get() = drag != null

    fun row(index: Int): Modifier = Modifier.onGloballyPositioned {
        bounds[index] = Rect(it.positionInRoot(), androidx.compose.ui.geometry.Size(it.size.width.toFloat(), it.size.height.toFloat()))
    }.zIndex(if (drag?.from == index) 1f else 0f).graphicsLayer {
        val current = drag
        translationY = current?.offset(index) ?: 0f
        shadowElevation = if (current?.from == index) 6.dp.toPx() else 0f
    }

    // Stay on the stationary viewport; moving/recomposing rows must not cancel pointer input.
    @Composable
    fun viewport(list: LazyListState, count: Int, enabled: Boolean, onMove: (Int, Int) -> Unit): Modifier {
        val commit by rememberUpdatedState(onMove)
        val current = drag
        LaunchedEffect(current, list) {
            if (current == null) return@LaunchedEffect
            while (isActive && drag === current) {
                withFrameNanos { }
                if (drag !== current) break
                val height = list.layoutInfo.viewportSize.height.toFloat()
                val edge = (height * .14f).coerceAtMost(240f)
                if (edge <= 0f) continue
                val y = current.finger
                val speed = when {
                    y < edge -> (y - edge) / edge
                    y > height - edge -> (y - height + edge) / edge
                    else -> 0f
                }.coerceIn(-1f, 1f)
                if (speed != 0f) current.scroll += list.scrollBy(speed * edge * .14f)
            }
        }
        if (!enabled || count < 2) return Modifier
        return Modifier.onGloballyPositioned { origin = it.positionInRoot() }.pointerInput(this, count) {
            val grip = 47.dp.toPx()
            try {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    val hit = down.position + origin
                    val from = (0 until count).firstOrNull { index ->
                        val row = bounds[index] ?: return@firstOrNull false
                        row.contains(hit) && hit.x >= row.right - grip
                    } ?: return@awaitEachGesture
                    val frozen = (0 until count).map { bounds[it] ?: return@awaitEachGesture }
                    val move = PriorityDrag(frozen, from, down.position.y)
                    var destination: Int? = null
                    try {
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            val change = event.changes.singleOrNull { it.id == down.id } ?: break
                            if (change.isConsumed || event.changes.size != 1) break
                            move.finger = change.position.y
                            if (drag == null && abs(move.finger - down.position.y) > viewConfiguration.touchSlop) drag = move
                            if (drag === move) change.consume()
                            if (!change.pressed) {
                                if (drag === move) destination = move.target
                                break
                            }
                        }
                    } finally { drag = null }
                    destination?.takeIf { it != from }?.let { commit(from, it) }
                }
            } finally { drag = null }
        }
    }
}
