package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.daiyu.android.diagnostics.ReplayFrameProbe

/** One physical reply, independent of the current list, row data, pointer and jobs.
 * The measure/gesture code owns the offsets. Changes of coordinate system are
 * transactions: cancel before placement rolls back only the opening it owns.
 * A subsequent explicit destination wins even when the old job unwinds late. */
internal open class ChatTailTransfer(initiallyBounded: Boolean) {
    // Kept settable for the instrumented row fixture. Production enters through
    // the commands below, never by writing a mode from the outer list.
    var bounded by ReplayFrameProbe.tag(ReplayFrameProbe.Source.VIEWPORT, mutableStateOf(initiallyBounded))
    var relayToList by ReplayFrameProbe.tag(ReplayFrameProbe.Source.VIEWPORT, mutableStateOf(false))
        private set
    var boundaryDelta by ReplayFrameProbe.tag(ReplayFrameProbe.Source.VIEWPORT, mutableStateOf(0f))
        private set
    var scrollOffset by ReplayFrameProbe.tag(ReplayFrameProbe.Source.TAIL_SCROLL, mutableStateOf(0f))
    var maxOffset by ReplayFrameProbe.tag(ReplayFrameProbe.Source.VIEWPORT, mutableStateOf(0))
    var viewportOffset by ReplayFrameProbe.tag(ReplayFrameProbe.Source.VIEWPORT, mutableIntStateOf(0))

    private var transfer by mutableStateOf<Transfer?>(null)
    val migrating get() = transfer != null

    fun resetPosition() {
        transfer = null
        bounded = false
        boundaryDelta = 0f
        viewportOffset = 0
        scrollOffset = 0f
    }

    fun pinRunning() {
        transfer = null
        boundaryDelta = 0f
        bounded = true
    }

    fun navigateBottom() {
        transfer = null
        boundaryDelta = 0f
        if (bounded) scrollOffset = maxOffset.toFloat()
    }

    fun offerBoundary(remaining: Float) { boundaryDelta += remaining }

    // Relay only the hidden origin. Compose retains the remainder and velocity.
    fun startRelay() {
        relayToList = true
        bounded = false
        viewportOffset = 0
    }

    fun endRelay() { relayToList = false }

    fun beginTransfer(): Transfer? {
        if (!bounded || migrating) return null
        return Transfer().also { transfer = it }
    }

    inner class Transfer internal constructor() {
        private var unwrapped = false
        private var committed = false
        val owns get() = transfer === this

        fun unwrap(): Boolean {
            if (!owns || !bounded || unwrapped) return false
            bounded = false
            unwrapped = true
            return true
        }

        fun placed(payBoundary: Boolean): Boolean {
            if (!owns || !unwrapped || committed) return false
            if (payBoundary) boundaryDelta = 0f
            committed = true
            return true
        }

        fun close() {
            if (!owns) return
            if (unwrapped && !committed) bounded = true
            transfer = null
        }
    }
}

// Before: y + viewportOffset - innerOffset. After: y - delta.
// Only a stopped handoff pays a signed remainder; settling pays exactly zero extra.
internal fun tailTransferDelta(innerOffset: Int, viewportOffset: Int, remainder: Int = 0) =
    innerOffset - viewportOffset - remainder
