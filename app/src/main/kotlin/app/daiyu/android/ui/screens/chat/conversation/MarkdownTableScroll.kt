package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.foundation.MutatePriority
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.gestures.ScrollableDefaults
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.stopScroll
import androidx.compose.foundation.horizontalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.input.pointer.util.addPointerInputChange
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.scrollBy
import androidx.compose.ui.semantics.scrollByOffset
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.LayoutDirection
import app.daiyu.android.ui.components.LocalConversationDrawerGestures
import kotlin.math.abs
import kotlin.math.sign
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

@Composable
internal fun Modifier.markdownTableScroll(state: ScrollState): Modifier {
    if (!LocalConversationDrawerGestures.current) return horizontalScroll(state)
    val direction = if (LocalLayoutDirection.current == LayoutDirection.Ltr) 1f else -1f
    val fling = ScrollableDefaults.flingBehavior()
    val scope = rememberCoroutineScope()
    // Keep the native viewport, scroll range and placement, but don't let horizontalScroll
    // claim a drawer drag before the parent sees it. Restore its accessibility actions.
    return horizontalScroll(state, enabled = false).semantics {
        scrollBy { x, _ -> scope.launch { state.animateScrollBy(x) }; true }
        scrollByOffset { Offset(state.animateScrollBy(it.x), 0f) }
    }.pointerInput(state, direction, fling) {
        coroutineScope {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                if (down.type == PointerType.Mouse) return@awaitEachGesture
                val atStart = state.value == 0
                if (state.isScrollInProgress) launch(start = CoroutineStart.UNDISPATCHED) {
                    state.stopScroll(MutatePriority.UserInput)
                }
                val slop = viewConfiguration.touchSlop
                val maxVelocity = viewConfiguration.maximumFlingVelocity
                val tracker = VelocityTracker().also { it.addPointerInputChange(down) }
                // Skip the Main pass of DOWN. Descendants can still handle taps and selection.
                awaitPointerEvent(PointerEventPass.Main)
                var distance = Offset.Zero
                var deltas: Channel<Float>? = null
                var releaseVelocity = 0f
                try {
                    while (true) {
                        val change = awaitPointerEvent().changes.singleOrNull() ?: break
                        if (change.id != down.id || change.isConsumed) break
                        tracker.addPointerInputChange(change)
                        if (!change.pressed) {
                            if (deltas != null) releaseVelocity = (-direction * tracker.calculateVelocity().x)
                                .coerceIn(-maxVelocity, maxVelocity)
                            break
                        }
                        val delta = change.positionChange()
                        if (deltas == null) {
                            distance += delta
                            val dx = distance.x * direction
                            val dy = abs(distance.y)
                            if (dy >= slop && dy >= abs(dx)) break
                            if (abs(dx) < slop) continue
                            // Yield the entire gesture, including the slop-crossing event.
                            if (atStart && dx > 0f) break
                            val moves = Channel<Float>(Channel.UNLIMITED)
                            deltas = moves
                            launch(start = CoroutineStart.UNDISPATCHED) {
                                state.scroll(MutatePriority.UserInput) {
                                    for (move in moves) scrollBy(move)
                                }
                                if (releaseVelocity != 0f) state.scroll {
                                    with(fling) { performFling(releaseVelocity) }
                                }
                            }
                            moves.trySend(-dx + sign(dx) * slop)
                        } else {
                            deltas.trySend(-delta.x * direction)
                        }
                        // Even when scrollBy returns zero at a boundary, ownership never changes.
                        change.consume()
                    }
                } finally {
                    deltas?.close()
                }
            }
        }
    }
}
