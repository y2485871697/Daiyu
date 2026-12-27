package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.foundation.gestures.FlingBehavior
import androidx.compose.foundation.gestures.ScrollScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.MonotonicFrameClock
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** One visit, one scroll mutation. No job survives a new touch or navigation. */
internal class ArchiveFling(
    private val native: FlingBehavior,
    private val list: LazyListState,
    private val visit: () -> Long?,
    private val gesture: () -> Long,
    private val more: () -> Boolean,
    private val replacing: () -> Boolean = { false },
) : FlingBehavior, NestedScrollConnection {
    private class Edge(val owner: Long, val finger: Long, val count: Int, val key: Any)
    private var drag: Edge? = null

    private fun edge(): Edge? {
        val owner = visit() ?: return null
        if (!more() || list.canScrollBackward) return null
        val layout = list.layoutInfo
        val key = layout.visibleItemsInfo.firstOrNull { it.index == 0 }?.key ?: return null
        return Edge(owner, gesture(), layout.totalItemsCount, key)
    }

    // Inside the spring. Don't arm a rubber-band on an unfinished page: it would
    // consume the release before LazyColumn sees it. Never accumulate finger travel
    // into a delayed jump. A reversed drag or a new pointer invalidates the witness.
    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
        if (source != NestedScrollSource.UserInput) return Offset.Zero
        // Inner observer, before any spring or parent consumes the remainder.
        ChatPageHostProbe.sampleMotion?.invoke("listDrag", consumed.y, available.y, list)
        if (available.y < 0 || consumed.y < 0 || list.canScrollBackward) drag = null
        if (available.y <= .5f) return Offset.Zero
        val witness = edge() ?: return Offset.Zero
        drag = witness
        ChatPageHostProbe.sampleMotion?.invoke("dragEdge", consumed.y, available.y, list)
        return Offset(0f, available.y)
    }

    override suspend fun ScrollScope.performFling(initialVelocity: Float): Float {
        val owner = visit()
        val finger = gesture()
        val scope = this
        val probe = ChatPageHostProbe.sampleMotion
        var boundary = drag?.takeIf { it.owner == owner && it.finger == finger && initialVelocity < -1f }
        drag = null
        val watch = owner != null && initialVelocity < -1f && (boundary != null || more())
        if (!watch && probe == null) return with(native) { scope.performFling(initialVelocity) }
        fun owns() = owner != null && owner == visit() && finger == gesture()
        var debt = 0f
        val measured = object : ScrollScope {
            override fun scrollBy(pixels: Float): Float {
                // DOWN is delivered before the new drag acquires UserInput priority.
                // A queued old frame can otherwise traverse several screens during that gap.
                if (watch && !owns()) {
                    probe?.invoke("retired", -pixels, 0f, list)
                    boundary = null
                    debt = 0f
                    return 0f
                }
                probe?.invoke("request", -pixels, 0f, list)
                val used = scope.scrollBy(pixels)
                debt = pixels - used
                // Capture here. By the time native returns, even a final page may
                // already have been measured and canScrollBackward may be true again.
                boundary = if (watch && debt < -.5f && owns()) edge() else null
                probe?.invoke("step", -used, -debt, list)
                return used
            }
        }
        // A frame-clock continuation runs before the recomposer applies a prefix already
        // accepted on main. Only in that race, give the current traversal its turn before
        // measuring the delta. Keep the original frame time and native decay; never wait
        // for IO, request an extra tick, change DOWN/UP or defer the first sample.
        val clock = currentCoroutineContext()[MonotonicFrameClock]
        val ordered = if (!watch || clock == null) null else object : MonotonicFrameClock {
            private var first = true
            override suspend fun <R> withFrameNanos(onFrame: (Long) -> R): R {
                if (first) {
                    first = false
                    return clock.withFrameNanos(onFrame)
                }
                val time = clock.withFrameNanos { it }
                if (owns() && replacing()) {
                    probe?.invoke("splice", 0f, 0f, list)
                    // A coroutine yield can drain inside the same UI dispatcher before
                    // MeasureAndLayout. Return to the Looper, without posting a second
                    // frame or waiting for the history worker. A new touch cancels us.
                    suspendCancellableCoroutine<Unit> { continuation ->
                        val main = android.os.Handler(android.os.Looper.getMainLooper())
                        val resume = Runnable { continuation.resume(Unit) }
                        if (main.post(resume)) continuation.invokeOnCancellation { main.removeCallbacks(resume) }
                        else continuation.resume(Unit)
                    }
                    currentCoroutineContext().ensureActive()
                    probe?.invoke("spliced", 0f, 0f, list)
                }
                return onFrame(time)
            }
        }
        var velocity = initialVelocity
        probe?.invoke("start", -velocity, 0f, list)
        if (watch && boundary == null && !list.canScrollBackward) boundary = edge()
        while (true) {
            val old = boundary
            if (old != null) {
                if (!owns()) break
                probe?.invoke("edge", -velocity, -debt, list)
                if (list.layoutInfo.totalItemsCount <= old.count) {
                    withTimeoutOrNull(250L) {
                        snapshotFlow { !owns() || list.layoutInfo.totalItemsCount > old.count || !more() }.first { it }
                    } ?: break
                }
                currentCoroutineContext().ensureActive()
                if (!owns() || !list.canScrollBackward) break
                val layout = list.layoutInfo
                val moved = layout.totalItemsCount - old.count
                if (moved <= 0 || layout.visibleItemsInfo.none { it.index == moved && it.key == old.key }) break
                boundary = null
                val used = if (debt < -.5f) scrollBy(debt) else 0f
                debt -= used
                probe?.invoke("resume", -used, -debt, list)
                if (debt < -.5f) {
                    if (used >= 0f) break
                    boundary = edge() ?: break
                    continue
                }
                if (!list.canScrollBackward) break
            }
            debt = 0f
            velocity = if (ordered == null) with(native) { measured.performFling(velocity) }
                else withContext(ordered) { with(native) { measured.performFling(velocity) } }
            currentCoroutineContext().ensureActive()
            if (velocity >= -1f || boundary == null || !owns()) break
        }
        // An obsolete release has no residual velocity to pass to the parent spring.
        if (watch && !owns()) velocity = 0f
        probe?.invoke("stop", -velocity, -debt, list)
        return velocity
    }
}
