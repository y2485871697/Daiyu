package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.foundation.MutatePriority
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.layout.Remeasurement
import app.daiyu.android.domain.RunStatus
import kotlin.math.abs
import kotlin.math.roundToInt

/** Values from the composition that launched the work, not from its first dispatch. */
internal data class TailHandoffEpoch(val gesture: Long, val visit: Long, val serial: Long?)

/** Live reads over one physical list. Neither a launch-time reply nor a layout receipt
 * is authority to place the current row. The synchronous relay never stops a gesture. */
internal abstract class ChatTailHandoff<V : ChatTailTransfer>(
    private val track: TailHandoffTrack,
    private val pointer: ChatHandoffPointer,
) {
    protected abstract val active: Boolean
    protected abstract val resumed: Boolean
    protected abstract val presented: Boolean
    protected abstract val retaining: Boolean
    protected abstract val following: Boolean
    protected abstract val gesture: Long
    protected abstract val visit: Long
    protected abstract val serial: Long?
    protected abstract val consumed: Long?
    protected abstract val exactNavigation: Boolean
    protected abstract val anchored: Boolean
    protected abstract val physicalKey: String?
    protected abstract val assistantKey: String?
    protected abstract val tail: V
    protected abstract fun viewportFor(key: String): V?
    protected abstract fun assistantFor(key: String): ChatTurnUi.Assistant?
    protected abstract fun receiptFor(viewport: V): ReplyRowReceipt
    protected abstract val remeasurement: Remeasurement?
    protected abstract fun rowOffset(key: String): Int?
    protected abstract suspend fun stopInner(viewport: V, priority: MutatePriority)
    protected open suspend fun nextFrame() { withFrameNanos { } }

    protected abstract val tracing: Boolean
    protected abstract fun traceTransfer(stage: String, viewport: V, key: String)
    protected abstract fun traceRelay(viewport: V, key: String, remainder: Float, anchorCorrection: Int, rowBefore: Int)
    protected abstract fun traceEdge(viewport: V, key: String, epoch: Long, remainder: Int,
        delta: Int, originBefore: Int?, index: Int, offset: Int)

    private fun available() = active && resumed && !retaining && serial == consumed

    private fun owns(epoch: TailHandoffEpoch) = available() && gesture == epoch.gesture &&
        visit == epoch.visit && serial == epoch.serial

    // A new drag may hit the list gutter rather than the capped reply. The list
    // then owns the scroll from the first delta; the inner edge callback never
    // runs. Rebase the painted origin before the list applies that delta, not
    // after the clip travels off screen. The outer gesture never needs a relay.
    fun takeOuterDrag(innerMoving: Boolean): Boolean {
        if (innerMoving || !track.isScrollInProgress || !available() || !presented || following ||
            anchored || exactNavigation || pointer.epoch != gesture) return false
        val viewport = tail
        if (!viewport.bounded || viewport.migrating || viewport.relayToList || viewport.boundaryDelta != 0f) return false
        val key = assistantKey ?: return false
        if (physicalKey != key || viewportFor(key) !== viewport) return false
        val delta = tailTransferDelta(viewport.scrollOffset.roundToInt(), viewport.viewportOffset)
        if (delta >= 0) return false
        val measure = remeasurement ?: return false
        val row = rowOffset(key) ?: return false
        // Stay inside the measured row. No seeking across unmeasured history.
        if (row > delta) return false
        if (tracing) traceTransfer("outer_drag_before", viewport, key)
        viewport.resetPosition()
        track.dispatchRawDelta(delta.toFloat())
        measure.forceRemeasure()
        if (tracing) traceTransfer("outer_drag_after", viewport, key)
        return true
    }

    fun relayTopEdge(key: String, viewport: V, remainder: Float): Boolean {
        if (!available() || !presented || following || viewport.migrating || viewport.boundaryDelta != 0f ||
            key != assistantKey || viewportFor(key) !== viewport || track.isScrollInProgress) return false
        val measure = remeasurement ?: return false
        val rowBefore = rowOffset(key) ?: return false
        // The full reply is already measured. Only pay the hidden origin; nested scroll
        // keeps the unconsumed delta, the original finger and every subsequent fling step.
        val anchorCorrection = -viewport.viewportOffset
        val trace = tracing
        if (trace) traceTransfer("edge_relay_before", viewport, key)
        viewport.startRelay()
        if (anchorCorrection != 0) track.dispatchRawDelta(anchorCorrection.toFloat())
        measure.forceRemeasure()
        if (trace) traceRelay(viewport, key, remainder, anchorCorrection, rowBefore)
        return true
    }

    private suspend inline fun stopBoth(viewport: V, stillOwns: () -> Boolean): Boolean {
        stopInner(viewport, MutatePriority.PreventUserInput)
        if (!stillOwns()) return false
        track.stopScroll(MutatePriority.PreventUserInput)
        return stillOwns()
    }

    suspend fun transferEdges(requests: List<Pair<String, Float>>, epoch: TailHandoffEpoch) {
        if (!owns(epoch) || following) return
        for ((key, _) in requests) {
            val viewport = viewportFor(key) ?: continue
            fun current() = owns(epoch) && !following && viewportFor(key) === viewport
            if (!current() || viewport.boundaryDelta == 0f) continue
            val move = viewport.beginTransfer() ?: continue
            try {
                traceTransfer("edge_stop", viewport, key)
                if (!stopBoth(viewport) { move.owns && viewport.bounded && current() }) return
                // The request is a wake-up, not a sample. Either fling may have moved
                // the anchor or changed the signed debt while being stopped.
                val remainder = viewport.boundaryDelta.roundToInt()
                val innerOffset = viewport.scrollOffset.roundToInt()
                val viewportOffset = viewport.viewportOffset
                val delta = tailTransferDelta(innerOffset, viewportOffset, remainder)
                val index = track.firstVisibleItemIndex
                val offset = track.firstVisibleItemScrollOffset
                val trace = tracing
                val originBefore = if (trace) rowOffset(key)?.let { it + viewportOffset - innerOffset } else null
                if (!move.unwrap()) return
                track.scrollToItem(index, offset + delta)
                if (!move.owns || !current()) return
                if (tail === viewport) pointer.arm(epoch.gesture)
                if (trace) traceEdge(viewport, key, epoch.gesture, remainder, delta, originBefore, index, offset)
                move.placed(payBoundary = true)
            } finally {
                move.close()
            }
        }
    }

    suspend fun settleTerminal(key: String, viewport: V, epoch: TailHandoffEpoch) {
        fun current() = owns(epoch) && !exactNavigation && tail === viewport && physicalKey == key &&
            assistantKey == key && viewportFor(key) === viewport
        fun terminalRow() = assistantFor(key)?.takeIf { it.listKey == key && it.status != RunStatus.RUNNING }
        fun ready(row: ChatTurnUi.Assistant): Boolean {
            val receipt = receiptFor(viewport)
            return receipt.readyFor(row) && receipt.revealedFor(row)
        }
        suspend fun awaitSettled(): Boolean {
            while (current() && viewport.bounded) {
                // Re-read both receipts against the same current publication on each frame.
                // A follower must also catch the virtual origin before unwrapping.
                if (ready(terminalRow() ?: return false) && (!following || !anchored &&
                        abs(viewport.scrollOffset - viewport.viewportOffset) <= 1f)) return true
                nextFrame()
            }
            return false
        }
        if (!awaitSettled()) return
        traceTransfer("settled_stop", viewport, key)
        if (!stopBoth(viewport) { current() && viewport.bounded && terminalRow() != null }) return
        nextFrame()
        if (!awaitSettled()) return
        val move = viewport.beginTransfer() ?: return
        try {
            val delta = tailTransferDelta(viewport.scrollOffset.roundToInt(), viewport.viewportOffset)
            val index = track.firstVisibleItemIndex
            val offset = track.firstVisibleItemScrollOffset
            // scrollToItem forces the expanded measure in this same transaction. Never
            // wait for a frame or another receipt with an unwrapped, unplaced viewport.
            if (!move.unwrap()) return
            track.scrollToItem(index, offset + delta)
            if (!move.owns || !current() || !ready(terminalRow() ?: return)) return
            if (move.placed(payBoundary = false)) traceTransfer("settled_placed", viewport, key)
        } finally {
            move.close()
        }
    }
}
