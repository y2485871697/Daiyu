package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import app.daiyu.android.diagnostics.ChatGeometryTrace
import app.daiyu.android.domain.BottomFollowMotion
import app.daiyu.android.domain.RunStatus
import kotlinx.coroutines.flow.collect

/** These are live reads, not an aggregate snapshot. Disabled followers do not
 * subscribe to geometry. A tick may not choose a new reader or a new return. */
internal interface FollowInputs {
    val epoch: Long
    val resumed: Boolean
    val active: Boolean
    val following: Boolean
    val pending: Boolean
    val currentVisit: FollowVisit
    val tailIndex: Int
    val tailKey: String?
    val viewport: FollowViewport
    val reply: ChatTurnUi.Assistant?
    val ownerKey: String?
    val pacedOwner: String?
    val headerPx: Int
    val occlusionPx: Int
    val clearancePx: Int
    val densityScale: Float
    fun canFollow(): Boolean
    fun owns(visit: FollowVisit): Boolean
    fun ready(tail: ChatTurnUi.Assistant): Boolean
    fun settled(tail: ChatTurnUi.Assistant): Boolean
    fun ownsSidebar(): Boolean
    fun received(visit: FollowVisit, tail: ChatTurnUi.Assistant?): Boolean
    fun observe(layout: LazyListLayoutInfo): Unit
    fun correct(): Unit
    fun finish(visit: FollowVisit, reason: String): Unit
    fun trace(phase: String): Unit
}

/** A matched, actually placed return may align once despite active typing. */
internal inline fun shouldAlignFollow(sidebar: Boolean, pending: Boolean, paced: () -> Boolean,
    received: () -> Boolean,
): Boolean = sidebar || pending && !paced() || received()

/** One motion clock per collector epoch. Recheck visit, index and geometry across
 * every suspension. Never pass a mutable request, gesture, workflow or list state. */
internal suspend fun FollowInputs.followList(track: FollowTrack, clearanceLayout: FollowClearanceLayout,
    collectorEpoch: Long,
) {
    if (collectorEpoch != epoch) return
    if (ChatGeometryTrace.active) ChatGeometryTrace.sample("chat_follow_collector_start",
        "epoch" to epoch, "following" to following,
        "resumed" to resumed, "active" to active)
    clearanceLayout.clearViewport()
    val motion = BottomFollowMotion()
    var motionOwner: String? = null
    var motionVisit: FollowVisit? = null
    // Process each measured target update through a frame; collectLatest would cancel a
    // pending motion step whenever the streaming item's size changes again.
    snapshotFlow {
        if (!canFollow()) return@snapshotFlow null
        val layout = track.layoutInfo
        val index = tailIndex
        val last = layout.visibleItemsInfo.lastOrNull { it.index == index && it.key == tailKey }
        val tail = reply
        val resumeReady = !pending || tail == null ||
            layout.visibleItemsInfo.none { it.key == tail.listKey } ||
            ready(tail)
        Triple(canFollow(), Triple(index, last?.offset ?: Int.MIN_VALUE, last?.size ?: 0),
            Triple(layout.viewportSize, Triple(layout.beforeContentPadding, layout.afterContentPadding,
                occlusionPx + clearancePx),
                Triple(resumeReady to ownsSidebar(), viewport.contentHeight,
                    Triple(tailKey, viewport, viewport.textClearance.typingPending)))) to
            Triple(track.canScrollForward, tail?.let(::settled) == true, currentVisit)
    }.collect { target ->
        if (collectorEpoch != epoch) return@collect
        if (target == null) {
            motion.reset()
            clearanceLayout.clearViewport()
            return@collect
        }
        while (canFollow()) {
            val visit = currentVisit
            if (visit.epoch != collectorEpoch || !owns(visit)) return@collect
            if (motionVisit !== visit) {
                motion.reset()
                motionOwner = tailKey
                motionVisit = visit
            }
            viewport.followDiagnostic = "target"
            val index = tailIndex
            // Re-read after every suspension. A numerical index is valid for
            // one measured step only, even within an unchanged visit.
            val owner = tailKey
            val frameViewport = viewport
            fun ownsFrame() = owns(visit) && tailIndex == index && tailKey == owner && viewport === frameViewport
            if (index < 0) { motion.reset(); return@collect }
            var layout = track.layoutInfo
            var last = layout.visibleItemsInfo.lastOrNull {
                it.index == index && it.key == tailKey
            }
            if (last == null) {
                trace("follow_missing_tail")
                track.scrollToItem(index)
                if (!ownsFrame()) continue
                layout = track.layoutInfo
                last = layout.visibleItemsInfo.lastOrNull {
                    it.index == index && it.key == tailKey
                }
                motion.reset()
                if (last == null) {
                    withFrameNanos { }
                    continue
                }
            }
            // Body growth can publish before LazyColumn's cached item measure.
            // Reconcile only that stale bounded tail, then use actual list geometry.
            if (viewport.bounded && tailKey == ownerKey &&
                viewport.contentHeight > 0 && last.size != viewport.contentHeight) {
                clearanceLayout.remeasurement?.forceRemeasure()
                if (!ownsFrame()) continue
                layout = track.layoutInfo
                last = layout.visibleItemsInfo.lastOrNull {
                    it.index == index && it.key == tailKey
                } ?: return@collect
            }
            observe(layout)
            if (clearanceLayout.pendingPx > 0f) {
                // The callback owns the current notices, reconnect cuts and
                // extras; don't retain the launch composition's maps here.
                correct()
                if (!ownsFrame()) continue
                layout = track.layoutInfo
                last = layout.visibleItemsInfo.lastOrNull {
                    it.index == index && it.key == tailKey
                } ?: return@collect
            }
            val tail = reply
            if (pending && tail != null && layout.visibleItemsInfo.any { it.key == tail.listKey } &&
                !ready(tail)) {
                viewport.followDiagnostic = "wait-resume-format"
                motion.reset()
                return@collect
            }
            val overflow = last.offset + last.size + layout.afterContentPadding - layout.viewportEndOffset
            val visibleBottom = layout.viewportEndOffset - occlusionPx - clearancePx
            val obscuredTail = (last.offset + last.size - visibleBottom).coerceAtLeast(0)
            val followDistance = maxOf(overflow.toFloat(), obscuredTail.toFloat())
            viewport.followDiagnostic = "distance=$followDistance"
            if (followDistance <= 0f) {
                if (viewport.followCatchup) {
                    clearanceLayout.remeasurement?.forceRemeasure()
                    if (!ownsFrame()) continue
                    val settledLayout = track.layoutInfo
                    val settledTail = settledLayout.visibleItemsInfo.lastOrNull {
                        it.index == index && it.key == tailKey
                    }
                    if (settledTail != null && (tailKey != ownerKey ||
                            settledTail.size == viewport.contentHeight) &&
                        settledTail.offset + settledTail.size + settledLayout.afterContentPadding <= settledLayout.viewportEndOffset &&
                        settledTail.offset + settledTail.size <= settledLayout.viewportEndOffset - occlusionPx - clearancePx) {
                        viewport.caughtUp()
                    }
                    if (viewport.followCatchup) {
                        withFrameNanos { }
                        continue
                    }
                }
                finish(visit, "aligned")
                if (viewport.textClearance.typingPending) {
                    // There is no measured scroll debt; geometry or typing completion will wake us.
                    motion.pauseFrameClock()
                    return@collect
                }
                viewport.textClearance.finishPacedFollow()
                motion.reset()
                return@collect
            }
            // Reveal may be waiting for this very movement to clear its next line.
            // A typing owner can straddle the stop. The matching, measured return belongs to
            // placement once; don't clear typing or change the speed of the next live step.
            val alignment = shouldAlignFollow(ownsSidebar(), pending,
                paced = { viewport.textClearance.pacedFollowing },
                received = { received(visit, tail) && visit.receivedLayout?.placementPending == false })
            val documentOverflow = tail?.listKey == tailKey && tail?.isStreaming == true &&
                pacedOwner != tailKey &&
                (tail.hasBodyTextActions() && tail.workProcess?.running != true || tail.hasLiveWorkflowReasoning()) &&
                last.size >= layout.viewportSize.height - headerPx - occlusionPx
            // At the physical end, settled output has no further scroll to pay. A viewport
            // or reveal change will wake the follower; repeatedly scrolling here cannot help.
            if (!track.canScrollForward && (documentOverflow ||
                    tail != null && tail.status != RunStatus.RUNNING && settled(tail) &&
                    !viewport.textClearance.typingPending)) {
                finish(visit, "physical_end")
                viewport.textClearance.finishPacedFollow()
                motion.reset()
                return@collect
            }
            var delta = if (alignment || documentOverflow) followDistance else 0f
            if (!alignment && !documentOverflow) {
                // Keep one cancellable frame loop alive while measured overflow remains.
                // A settled LazyColumn may not emit another layout snapshot after the first
                // zero-velocity sample, so the next frame must be sampled here directly.
                withFrameNanos { frameTimeNanos ->
                    if (motionOwner != tailKey) {
                        motion.reset()
                        return@withFrameNanos
                    }
                    if (ownsFrame()) {
                        val frameLayout = track.layoutInfo
                        val frameLast = frameLayout.visibleItemsInfo.lastOrNull {
                            it.index == index && it.key == tailKey
                        }
                        if (frameLast != null) {
                            val frameOverflow = frameLast.offset + frameLast.size +
                                frameLayout.afterContentPadding - frameLayout.viewportEndOffset
                            val frameVisibleBottom = frameLayout.viewportEndOffset - occlusionPx - clearancePx
                            val frameObscuredTail = (frameLast.offset + frameLast.size - frameVisibleBottom).coerceAtLeast(0)
                            val frameFollowDistance = maxOf(frameOverflow.toFloat(), frameObscuredTail.toFloat())
                            if (frameFollowDistance > 0f) {
                                delta = motion.step(frameFollowDistance, frameTimeNanos, densityScale,
                                    continuous = viewport.textClearance.typingPending)
                            } else {
                                motion.step(0f, frameTimeNanos, densityScale,
                                    continuous = viewport.textClearance.typingPending)
                            }
                        }
                    }
                }
            }
            if (!ownsFrame()) continue
            if (delta > 0f && canFollow()) {
                val scrollOwner = tailKey
                val consumed = track.scrollBy(delta)
                if (ChatGeometryTrace.active) clearanceLayout.tracedFollowPx += consumed
                if (!ownsFrame() || clearanceLayout.viewportVisit !== visit) continue
                clearanceLayout.consume(visit, scrollOwner, consumed)
                viewport.followDiagnostic = "distance=$followDistance,delta=$delta,consumed=$consumed"
                app.daiyu.android.diagnostics.ChatGeometryTrace.record("follow", "distance" to followDistance,
                    "delta" to delta, "consumed" to consumed, "overflow" to documentOverflow, "alignment" to alignment)
                if (documentOverflow && !alignment) {
                    motion.reset()
                    return@collect
                }
                if (consumed <= 0f) {
                    // A fractional step or pending item measure is not a settled boundary.
                    withFrameNanos { }
                    continue
                }
                if (alignment) {
                    motion.reset()
                    // A positive scroll is not proof of landing. The normal loop
                    // already re-reads this layout; do not post or force a frame.
                    if (pending) {
                        val placed = track.layoutInfo
                        val end = placed.visibleItemsInfo.lastOrNull { it.index == index && it.key == owner }
                            ?: continue
                        if (!returnEndPlaced(end.offset, end.size, placed.viewportEndOffset,
                                placed.afterContentPadding, occlusionPx, clearancePx)) continue
                        val current = reply
                        if (current != null && placed.visibleItemsInfo.any { it.key == current.listKey } &&
                            !ready(current)) continue
                    }
                    finish(visit, "alignment_scroll")
                }
            } else if (!canFollow()) {
                motion.reset()
                return@collect
            }
        }
        if (collectorEpoch != epoch) return@collect
        clearanceLayout.clearViewport()
        motion.reset()
    }
}
