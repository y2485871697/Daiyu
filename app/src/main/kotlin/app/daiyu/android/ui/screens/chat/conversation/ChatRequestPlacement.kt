package app.daiyu.android.ui.screens.chat.conversation

import android.view.View
import androidx.compose.foundation.MutatePriority
import androidx.compose.foundation.gestures.stopScroll
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.runtime.getValue
import androidx.compose.runtime.withFrameNanos
import app.daiyu.android.diagnostics.RuntimeDiagnostics
import app.daiyu.android.diagnostics.RuntimeDiagnostics.Code as HC
import app.daiyu.android.diagnostics.SidebarLandingWork
import app.daiyu.android.diagnostics.SidebarLandingWork.Position as LandingPosition
import app.daiyu.android.domain.RunStatus

/** A suspended request must re-read the applied rows and viewport. This bridge
 * contains getters over the visit's current cells, not its launch publication. */
internal interface PlacementInputs {
    val resumed: Boolean
    val active: Boolean
    val retaining: Boolean
    val serial: Long?
    val slot: ScrollSlot?
    val endIndex: Int
    val endKey: String?
    val viewport: StreamingTailViewport
    val historyReady: Boolean
    val prefix: Int
    val history: IndexedChatHistory?
    val rows: List<ChatTurnUi>
    val assistants: Map<String, ChatTurnUi.Assistant>
    val dragging: Boolean
    val allowsPending: Boolean
    val entrance: UserMessageEntranceMotion?
    val exiting: Boolean
    val attached: Boolean
    fun viewportFor(key: String): StreamingTailViewport?
    fun ownsSidebar(): Boolean
    fun sidebarAligned(layout: LazyListLayoutInfo): Boolean
    fun ready(row: ChatTurnUi.Assistant): Boolean
    fun trace(phase: String): Unit
}

/** One execution per keyed effect. A requested index is not proof of placement:
 * preserve the passive, archive, exact-hit and measured-bottom completion paths. */
internal suspend fun PlacementInputs.placeRequest(
    track: PlacementTrack, position: ChatPosition, scrollIntent: ChatScrollIntent,
    scrollRequest: ChatScrollRequest?, liveTarget: Int, archiveTarget: Int,
    requestSlot: ScrollSlot?, restoreOffset: Int, tailIndex: Int,
    placementTail: String?, placementViewport: StreamingTailViewport?,
    landingWork: SidebarLandingWork?, chatView: View,
) {
    val requestedIndex = if (liveTarget >= 0) liveTarget else archiveTarget
    val initialPositionPending by position.initial
    val consumedScrollSerial by position.consumed
    val followBottom by scrollIntent.following
    if (!resumed || !active || retaining) return
    val gesture = scrollIntent.gesture.value
    val target = PlacementTarget(scrollRequest?.serial, gesture, requestedIndex, requestSlot, tailIndex,
        placementTail, placementViewport, scrollIntent.epoch.value)
    fun ownsPlacement() = resumed && active && !retaining &&
        target.matches(scrollIntent.gesture.value, serial, consumedScrollSerial,
            slot, endIndex, endKey, viewport, scrollIntent.epoch.value)
    var request = scrollRequest?.takeIf { it.serial != consumedScrollSerial }
    val passive = request?.takeIf { it.viewportOffsetPx != null }
    if (passive != null) {
        if (!historyReady) return
        if (requestedIndex >= 0) {
            scrollIntent.restoreAnchor()
            withFrameNanos { }
            if (!resumed || !active || retaining) return
            if (!historyReady || !ownsPlacement()) return
            // The bookmark can arrive after the short live window has already pinned
            // its end. Release that offset in the same placement as the outer restore.
            val restoredTail = viewport
            if (restoredTail.bounded) {
                restoredTail.resetPosition()
            }
            track.scrollToItem(requestedIndex, restoreOffset)
            if (!historyReady || !ownsPlacement()) return
            position.placed(passive)
            return
        }
        // Removed or replaced anchor. Reuse ordinary bottom landing, never jump to a different owner.
        request = passive.copy(listKey = null, ownerMessageId = null, viewportOffsetPx = null, followBottom = true)
    }
    if (request != null || initialPositionPending && scrollRequest == null) {
        scrollIntent.beginPlacement(request)
        if (request != null) trace("request_intent")
        position.begin(followBottom)
        val probe = landingWork?.takeIf { followBottom && tailIndex >= 0 &&
            request?.messageId == null && request?.listKey == null }
        probe?.position(LandingPosition.START)
        var aligned = false
        try {
            // Subcomposition can start here during measurement. Only the paired replay
            // can sample the end of that traversal instead of the next clock tick.
            // A posted callback alone is NOT a placement, a draw, or a handoff.
            val replay = ChatPageHostProbe.observer
            val existing = replay?.inspectExisting?.invoke() == true
            val inspectPlaced = (existing || replay?.afterTraversal?.invoke() == true) && initialPositionPending &&
                ownsSidebar() && tailIndex >= 0 &&
                request != null && request.messageId == null && request.listKey == null && passive == null &&
                !request.snapToTarget && !request.bottomAlignRecentWindow && historyReady &&
                prefix == 0 && history?.preview != true && chatView.isAttachedToWindow
            // Never scroll reentrantly from a measure pass. A missing/stale measurement
            // still falls back to the original clock; don't count it as a hit.
            val inspected = if (existing) inspectPlaced && !chatView.isInLayout && !chatView.isLayoutRequested
            else inspectPlaced && kotlinx.coroutines.suspendCancellableCoroutine<Boolean> { resume ->
                val task = Runnable { resume.resumeWith(Result.success(true)) }
                if (chatView.post(task)) resume.invokeOnCancellation { chatView.removeCallbacks(task) }
                else resume.resumeWith(Result.success(false))
            }
            val afterLayout = inspected && attached &&
                chatView.isAttachedToWindow && historyReady && prefix == 0 &&
                history?.preview != true && ownsSidebar() && ownsPlacement() &&
                track.layoutInfo.let { info ->
                    val end = info.visibleItemsInfo.lastOrNull()
                    info.viewportSize.width > 0 && info.viewportSize.height > 0 &&
                        info.totalItemsCount == tailIndex + 1 && end != null && end.index == tailIndex &&
                        end.key == endKey && end.size > 0
                }
            if (inspectPlaced) replay?.onTraversal?.invoke(afterLayout)
            if (!afterLayout) withFrameNanos { }
            if (!resumed || !active || retaining) return
            if (!ownsPlacement()) return
            if (request != null && (request.messageId != null || request.listKey != null)) {
                if (request.snapToTarget) RuntimeDiagnostics.historySearchJump(when {
                    liveTarget >= 0 -> HC.HISTORY_HIT_TARGET_LIVE
                    archiveTarget >= 0 -> HC.HISTORY_HIT_TARGET_INDEXED
                    else -> HC.HISTORY_HIT_TARGET_MISSING
                }, request.serial, requestedIndex.toLong())
                if (liveTarget < 0 && archiveTarget >= 0) {
                    // Mount the exact owner's slot rather than animate through unrelated rows.
                    track.scrollToItem(archiveTarget)
                    return
                }
                if (liveTarget >= 0) {
                    val key = rows.getOrNull(liveTarget - prefix)?.listKey ?: return
                    if (key != requestSlot?.key) return
                    viewportFor(key)?.let { nestedTail ->
                        nestedTail.scroller?.stopScroll(MutatePriority.PreventUserInput)
                        if (!ownsPlacement() || viewportFor(key) !== nestedTail) return
                        // Only the explicit destination relinquishes its inner
                        // position. Other retained viewports keep their live anchor.
                        nestedTail.resetPosition()
                    }
                    if (request.snapToTarget) track.scrollToItem(liveTarget)
                    else track.animateScrollToItem(liveTarget)
                    if (!ownsPlacement()) return
                    position.placed(request)
                    if (request.snapToTarget) RuntimeDiagnostics.historySearchJump(HC.HISTORY_HIT_POSITIONED, request.serial)
                }
            } else if (followBottom && tailIndex >= 0) {
                val runningTail = presentationReply(rows)?.status == RunStatus.RUNNING
                val changedBounds = runningTail && (!viewport.bounded || viewport.boundaryDelta != 0f)
                if (runningTail) {
                    viewport.pinRunning()
                }
                trace("request_bottom")
                // The first frame has already measured the seed at the destination. Only
                // reuse an exact, stationary end of a complete sidebar window. Never infer
                // placement from the seed index, or from a previously saved viewport.
                // A full index may already have arrived even for a two-message chat.
                // With no prefix it contributes neither lazy items nor supplements.
                // Never treat a preview or a partial recent window as a complete list.
                // Separate paired probe. Only an attached, complete index
                // and its exact, already measured final item can participate.
                // No production observer, no change to the deferred-window path.
                val indexedSeed = if (replay == null || prefix <= 0 ||
                    scrollRequest?.bottomAlignRecentWindow != true || !scrollRequest.followBottom ||
                    scrollRequest.segmentIndex != null || scrollRequest.ownerMessageId != null ||
                    runningTail || history?.preview != false) false
                else replay.indexedSeedOwner() == history?.index?.conversation?.value &&
                    history != null && rows.lastOrNull().let { tail ->
                        tail is ChatTurnUi.Assistant && tail.status == RunStatus.COMPLETED &&
                            !tail.isStreaming && tail.error == null && !tail.stopRequested &&
                            !tail.cleanupUnconfirmed && tail.workProcess?.running != true && tail.reconnectSource == null
                    }
                var measuredOverflow = 0
                val blocked = when {
                    !initialPositionPending || !ownsSidebar() -> "ownership"
                    !historyReady || (prefix != 0 && !indexedSeed) || history?.preview == true -> "history"
                    changedBounds || viewport.migrating || dragging || track.isScrollInProgress -> "motion"
                    entrance?.request != null || exiting || passive != null -> "anchor"
                    scrollRequest == null || scrollRequest.snapToTarget || (scrollRequest.bottomAlignRecentWindow && !indexedSeed) -> "window"
                    endIndex != prefix + rows.lastIndex -> "not_tail"
                    else -> {
                        val measured = track.layoutInfo
                        val end = measured.visibleItemsInfo.lastOrNull()
                        when {
                            measured.viewportSize.width <= 0 || measured.viewportSize.height <= 0 -> "viewport"
                            measured.totalItemsCount != tailIndex + 1 || end == null || end.index != tailIndex ||
                                end.key != endKey -> "identity"
                            end.size <= 0 || end.offset >= measured.viewportEndOffset -> "size"
                            indexedSeed && (track.canScrollForward || end.offset.toLong() + end.size +
                                measured.afterContentPadding != measured.viewportEndOffset.toLong()) -> "indexed_alignment"
                            track.canScrollForward -> {
                                // A tall running item initially exposes its start. Use its *measured*
                                // remaining extent instead of seeking the same start a second time.
                                val excess = end.offset.toLong() + end.size + measured.afterContentPadding -
                                    measured.viewportEndOffset
                                if (!runningTail || excess !in 1L..16_777_216L ||
                                    viewport.scroller?.isScrollInProgress == true) "not_end"
                                else {
                                    measuredOverflow = excess.toInt() // exactly representable as Float
                                    null
                                }
                            }
                            end.offset.toLong() + end.size + measured.afterContentPadding > measured.viewportEndOffset ||
                                !sidebarAligned(measured) -> "alignment"
                            else -> null
                        }
                    }
                }
                val observer = ChatPageHostProbe.observer
                val reuse = blocked == null && observer?.repeatAlignedSeek?.invoke() != true
                observer?.onSeedDecision?.invoke(blocked, history != null, reuse, measuredOverflow)
                if (reuse && measuredOverflow > 0) {
                    // This is only a correction, not ALIGNED. Keep the first-draw mask
                    // through the next frame, and recheck identity, growth and projection.
                    probe?.position(LandingPosition.OVERFLOW)
                    val consumed = track.scrollBy(measuredOverflow.toFloat())
                    if (!ownsPlacement()) return
                    observer?.onSeedScroll?.invoke(consumed)
                } else if (reuse) {
                    // This only finishes positioning. The history, projection, late-growth
                    // alignment and authorized page handoff gates below are still mandatory.
                    position.aligned(followBottom)
                } else {
                    probe?.position(LandingPosition.SEEK)
                    track.scrollToItem(tailIndex)
                    if (!ownsPlacement()) return
                }
                if (initialPositionPending || entrance?.request?.claimed == false) {
                    // Restore and place a new send before revealing it; live output keeps its follower.
                    while (true) {
                        probe?.position(LandingPosition.FRAME)
                        withFrameNanos { }
                        if (!ownsPlacement()) return
                        val index = endIndex
                        val layout = track.layoutInfo
                        if (index < 0 || layout.viewportSize.height <= 0) {
                            probe?.position(LandingPosition.EMPTY)
                            continue
                        }
                        val last = layout.visibleItemsInfo.lastOrNull { it.index == index && it.key == endKey }
                        if (last == null) {
                            trace("request_retry")
                            probe?.position(LandingPosition.RETRY)
                            track.scrollToItem(index)
                            continue
                        }
                        val overflow = last.offset + last.size + layout.afterContentPadding - layout.viewportEndOffset
                        if (overflow > 0 && track.canScrollForward) {
                            trace("request_overflow")
                            probe?.position(LandingPosition.OVERFLOW)
                            track.scrollBy(overflow.toFloat())
                            continue
                        }
                        // Finish placement independently of the sidebar's bounded presentation
                        // check so the follower can realign late content before handoff.
                        if (!allowsPending) {
                            val replies = assistants
                            if (layout.visibleItemsInfo.any { item ->
                                val row = replies[item.key] ?: return@any false
                                row.status != RunStatus.RUNNING && !ready(row)
                            }) {
                                probe?.position(LandingPosition.PROJECTION)
                                continue
                            }
                        }
                        position.aligned(followBottom)
                        break
                    }
                }
                if (!ownsPlacement()) return
                if (request != null) position.placed(request)
                trace("request_complete")
                aligned = true
            }
        } finally {
            probe?.position(if (aligned) LandingPosition.ALIGNED else LandingPosition.ABORT)
        }
    }
}
