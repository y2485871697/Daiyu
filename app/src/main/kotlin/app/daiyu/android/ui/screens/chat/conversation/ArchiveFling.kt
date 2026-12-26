package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.foundation.gestures.FlingBehavior
import androidx.compose.foundation.gestures.ScrollScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** Stay inside the original scroll mutation. A new drag, navigation or disposal cancels
 * both the wait and the continuation. Never launch a second scroll from onPostFling. */
internal class ArchiveFling(
    private val native: FlingBehavior,
    private val list: LazyListState,
    private val visit: () -> Long?,
    private val gesture: () -> Long,
    private val more: () -> Boolean,
) : FlingBehavior {
    override suspend fun ScrollScope.performFling(initialVelocity: Float): Float {
        val owner = visit()
        val finger = gesture()
        val scope = this
        val probe = ChatPageHostProbe.sampleMotion
        if (probe == null && (initialVelocity >= 0 || owner == null || !more())) {
            return with(native) { scope.performFling(initialVelocity) }
        }
        fun owns() = owner != null && owner == visit() && finger == gesture()
        var debt = 0f
        val measured = object : ScrollScope {
            override fun scrollBy(pixels: Float): Float {
                val used = scope.scrollBy(pixels)
                debt = pixels - used
                probe?.invoke("step", -used, -debt, list)
                return used
            }
        }
        var velocity = initialVelocity
        probe?.invoke("start", -velocity, 0f, list)
        while (true) {
            debt = 0f
            velocity = with(native) { measured.performFling(velocity) }
            currentCoroutineContext().ensureActive()
            if (velocity >= -1f || debt >= -.5f || !owns() || !more() || list.canScrollBackward) break
            // No timer on the happy path. Require an actual measured extension, not an
            // index notification, and never replay a pixel consumed by a nested parent.
            while (debt < -.5f && owns() && more() && !list.canScrollBackward) {
                val old = list.layoutInfo.totalItemsCount
                val key = list.layoutInfo.visibleItemsInfo.firstOrNull { it.index == 0 }?.key ?: break
                probe?.invoke("edge", -velocity, -debt, list)
                withTimeoutOrNull(250L) {
                    snapshotFlow { !owns() || list.layoutInfo.totalItemsCount > old }.first { it }
                } ?: break
                if (!owns() || !list.canScrollBackward) break
                val layout = list.layoutInfo
                val moved = layout.totalItemsCount - old
                if (layout.visibleItemsInfo.none { it.index == moved && it.key == key }) break
                val used = scrollBy(debt)
                debt -= used
                probe?.invoke("resume", -used, -debt, list)
                if (used >= 0f) break
            }
            if (!owns() || debt < -.5f || !list.canScrollBackward) break
        }
        probe?.invoke("stop", -velocity, -debt, list)
        return velocity
    }
}
