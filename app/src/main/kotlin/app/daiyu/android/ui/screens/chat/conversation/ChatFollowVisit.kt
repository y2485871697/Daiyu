package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.Remeasurement
import androidx.compose.ui.layout.RemeasurementModifier
import app.daiyu.android.domain.BottomFollowViewport

/** Only the row that owns a placement may confirm it. The follower gets identity
 * and readiness, not a handle to the workflow, playback or disclosure controls. */
internal interface FollowLayout {
    val placementPending: Boolean
}

// Resolve the latest placement at decision time without exposing the row's writer.
internal interface FollowLayouts {
    fun reopenedLayout(row: String): FollowLayout?
}

// Main-thread only. A first mount is not a return; a pause while covered is not a second exit.
internal class FollowResumeGate {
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
internal class FollowHandoff {
    private var epoch = -1L
    private var layout: FollowLayout? = null
    fun install(committedEpoch: Long, received: FollowLayout?) {
        epoch = committedEpoch
        layout = received
    }
    fun receivedFor(visit: Long) = if (visit == epoch) layout else null
    fun finish(visit: Long) { if (visit == epoch) layout = null }
}

internal class FollowVisit(val epoch: Long, val gesture: Long, private val handoff: FollowHandoff) {
    fun matches(currentEpoch: Long, currentGesture: Long) = epoch == currentEpoch && gesture == currentGesture
    fun boundTo(source: FollowHandoff, touch: Long) = handoff === source && gesture == touch
    val receivedLayout get() = handoff.receivedFor(epoch)
    fun finish() = handoff.finish(epoch)
}

/** Only these observations from the physical list can settle a return. */
internal enum class FollowLanding(val diagnostic: String) {
    ALIGNED("aligned"), PHYSICAL_END("physical_end"), ALIGNMENT_SCROLL("alignment_scroll"),
}

/** Read only what this frame needs. In particular a follower cannot unwrap a row,
 * stop a fling, replace a receipt or move the inner text offset. */
internal interface FollowPacing {
    val typingPending: Boolean
    val pacedFollowing: Boolean
    fun finishPacedFollow()
}

internal interface FollowViewport {
    val bounded: Boolean
    val migrating: Boolean
    val contentHeight: Int
    val followCatchup: Boolean
    val textClearance: FollowPacing
    fun caughtUp()
    var followDiagnostic: String
    var clearanceDiagnostic: String
}

internal class FollowClearanceLayout : RemeasurementModifier {
    var remeasurement: Remeasurement? = null
    var correcting = false
    var correctionPosted = false
    // Plain counters: sampling them must never invalidate composition, measure or draw.
    var tracedRestorePx = 0f
    var tracedFollowPx = 0f
    var active = false
    var coordinates: LayoutCoordinates? = null
    var followViewport: Triple<androidx.compose.ui.unit.IntSize, Int, Int>? = null
        private set
    var viewportVisit: FollowVisit? = null
        private set
    private val viewportLoss = BottomFollowViewport()
    val pendingPx get() = viewportLoss.pendingPx

    fun clearViewport() {
        viewportLoss.reset()
        followViewport = null
    }

    fun observe(visit: FollowVisit, viewport: Triple<androidx.compose.ui.unit.IntSize, Int, Int>,
        owner: String?, safeHeight: Int, following: Boolean,
    ) {
        if (viewportVisit !== visit) {
            clearViewport()
            viewportVisit = visit
        }
        viewportLoss.observe(owner, safeHeight, following)
        followViewport = viewport
    }

    fun correction(obscured: Float) = viewportLoss.correction(obscured)

    fun consume(visit: FollowVisit, owner: String?, consumed: Float) {
        if (viewportVisit === visit && viewportLoss.owner == owner) viewportLoss.consume(consumed)
    }

    override fun onRemeasurementAvailable(remeasurement: Remeasurement) {
        this.remeasurement = remeasurement
    }
}
