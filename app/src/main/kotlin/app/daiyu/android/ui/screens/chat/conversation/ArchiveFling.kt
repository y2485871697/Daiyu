package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.foundation.gestures.FlingBehavior
import androidx.compose.foundation.gestures.ScrollScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.MonotonicFrameClock
import androidx.compose.runtime.snapshotFlow
import androidx.compose.animation.SplineBasedFloatDecayAnimationSpec
import androidx.compose.ui.unit.Density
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
    density: Density,
    private val visit: () -> Long?,
    private val gesture: () -> Long,
    private val more: () -> Boolean,
    private val hasPrefix: () -> Boolean,
    private val replacing: () -> Boolean = { false },
) : FlingBehavior, NestedScrollConnection {
    private val spline = SplineBasedFloatDecayAnimationSpec(density)

    // Return to the input / traversal queue, not the current Compose dispatch loop.
    // There is no timer, second frame request or worker dependency here.
    private suspend fun dispatchPending() {
        suspendCancellableCoroutine<Unit> { continuation ->
            val main = android.os.Handler(android.os.Looper.getMainLooper())
            val resume = Runnable { continuation.resume(Unit) }
            if (main.post(resume)) continuation.invokeOnCancellation { main.removeCallbacks(resume) }
            else continuation.resume(Unit)
        }
        currentCoroutineContext().ensureActive()
    }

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
        // The last prepend must not switch a fast release back to an unbounded
        // synchronous measure. Keep ordinary fully loaded scrolling native.
        val watch = owner != null && initialVelocity < -1f && (boundary != null || more() ||
            (hasPrefix() && list.layoutInfo.viewportSize.height.let { it > 0 && -initialVelocity > 8f * it }))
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
        // A synchronous ScrollScope cannot suspend midway through a many-screen
        // measure. For archived releases, sample the same Android spline at
        // the original frame times. Drain each target before sampling the next;
        // never tell the parent that an unexecuted pixel was consumed.
        val clock = currentCoroutineContext()[MonotonicFrameClock]
        suspend fun advance(speed: Float, frames: MonotonicFrameClock): Float {
            val duration = spline.getDurationNanos(0f, speed)
            var origin = Long.MIN_VALUE
            var previous = 0f
            while (owns()) {
                val time = frames.withFrameNanos { it }
                if (!owns()) break
                if (origin == Long.MIN_VALUE) origin = time
                val elapsed = (time - origin).coerceIn(0L, duration)
                val target = spline.getValueFromNanos(elapsed, 0f, speed)
                var remaining = target - previous
                previous = target
                probe?.invoke("sample", -remaining, elapsed / 1_000_000f, list)
                var began = System.nanoTime()
                do {
                    if (!owns()) {
                        probe?.invoke("retired", -remaining, 0f, list)
                        return 0f
                    }
                    // A missed frame can demand dozens of screens even AFTER
                    // the final page. Give queued DOWN a chance between slow
                    // measures, not just between page offers. No frame cap.
                    val height = list.layoutInfo.viewportSize.height
                    val chunk = if (height > 0 && remaining < -1.5f * height)
                        -height.toFloat() else remaining
                    val used = measured.scrollBy(chunk)
                    if (kotlin.math.abs(chunk - used) > .5f) {
                        debt = remaining - used
                        return spline.getVelocityFromNanos(elapsed, 0f, speed)
                    }
                    remaining -= used
                    if (remaining < -.5f && (replacing() || System.nanoTime() - began >= 8_000_000L)) {
                        probe?.invoke("splice", -remaining, 0f, list)
                        dispatchPending()
                        probe?.invoke("spliced", -remaining, 0f, list)
                        began = System.nanoTime()
                    }
                } while (remaining < -.5f)
                if (elapsed == duration) break
            }
            return 0f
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
            velocity = if (watch && clock != null) advance(velocity, clock)
                else with(native) { measured.performFling(velocity) }
            currentCoroutineContext().ensureActive()
            if (velocity >= -1f || boundary == null || !owns()) break
        }
        // An obsolete release has no residual velocity to pass to the parent spring.
        if (watch && !owns()) velocity = 0f
        probe?.invoke("stop", -velocity, -debt, list)
        return velocity
    }
}
