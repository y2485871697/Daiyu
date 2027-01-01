package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import app.daiyu.android.diagnostics.ChatGeometryTrace
import app.daiyu.android.diagnostics.synchronousTrace
import app.daiyu.android.domain.RunStatus

/** One composition's projection, read only via the latest binding. The frame driver
 * never retains its notice maps. Geometry and ownership are read at callback time. */
internal abstract class ChatFollowCorrection(
    private val track: CorrectionTrack,
    private val clearanceLayout: FollowClearanceLayout,
    private val authority: FollowAuthority,
    private val density: Density,
    content: ChatFeedTimeline,
    private val hasTurnExtras: (ChatTurnUi.Assistant) -> Boolean,
) {
    private val reconnectPartsByKey = content.parts
    private val fallbackAfter = content.after
    private val compressionAfter = content.compressionAfter
    protected abstract val visitNow: FollowVisit
    protected abstract val viewportNow: FollowViewport
    protected abstract val replyNow: ChatTurnUi.Assistant?
    protected abstract val occlusionPx: Int
    protected abstract val clearancePx: Int
    protected abstract val headerPx: Int
    protected abstract val tailKey: String?
    protected abstract val assistantKey: String?
    protected abstract val reasoningKey: String?
    protected abstract val pacedKey: String?
    protected abstract val workflowKey: String?
    protected abstract val tailIndex: Int
    protected abstract val pending: Boolean
    protected abstract fun owns(visit: FollowVisit): Boolean
    protected abstract fun received(visit: FollowVisit, tail: ChatTurnUi.Assistant?): Boolean
    protected abstract fun projected(turn: ChatTurnUi.Assistant): Boolean
    protected abstract fun settled(turn: ChatTurnUi.Assistant): Boolean

    fun observeFollowViewport(layout: LazyListLayoutInfo) {
        val visit = visitNow
        val viewport = Triple(layout.viewportSize, layout.beforeContentPadding,
            occlusionPx + clearancePx)
        // Enabling the document's output spacer is follow debt, not a physical viewport resize.
        clearanceLayout.observe(visit, viewport, tailKey,
            viewport.first.height - viewport.second - occlusionPx, following = authority.canFollowBottom())
    }
    fun correctFollowClearance() {
        synchronousTrace("daiyu.chat.restore-clearance") {
            val nestedTail = viewportNow
            val activeTail = replyNow
            if (nestedTail.migrating || !clearanceLayout.active || clearanceLayout.correcting ||
                !authority.canFollowBottom()) {
                if (!authority.canFollowBottom()) {
                    clearanceLayout.clearViewport()
                }
                return
            }
            val visit = visitNow
            if (!owns(visit)) return
            val owner = tailKey
            val remeasurement = clearanceLayout.remeasurement ?: return
            var layout = track.layoutInfo
            if (layout.viewportSize.height <= 0) return
            observeFollowViewport(layout)
            if (occlusionPx <= 0) {
                clearanceLayout.correction(0f)
                return
            }
            val viewportCorrection = clearanceLayout.pendingPx > 0f
            // Don't spend the return on an intermediate section. Physical viewport loss is separate.
            if (!viewportCorrection && received(visit, activeTail)) return
            val sameFrameReasoning = tailKey == assistantKey && reasoningKey == tailKey
            if (sameFrameReasoning && nestedTail.followCatchup) return
            // Body text follows the frame budget even when its extent crosses the viewport.
            // Only physical viewport loss or an existing workflow anchor is paid before draw.
            val pacedLiveBody = pacedKey != null && pacedKey == tailKey
            val workflowTextGrowth = workflowKey != null && workflowKey == tailKey &&
                nestedTail.textClearance.pacedFollowing
            if (!viewportCorrection && !sameFrameReasoning && !workflowTextGrowth &&
                (pacedLiveBody || nestedTail.textClearance.pacedFollowing)) return
            val shortBoundedTail = nestedTail.bounded && tailKey == assistantKey &&
                nestedTail.contentHeight > 0 && nestedTail.contentHeight <= layout.viewportSize.height - headerPx -
                occlusionPx - with(density) { 11.dp.roundToPx() + clearancePx }
            val boundedTerminalReveal = nestedTail.bounded && tailKey == assistantKey &&
                activeTail != null && activeTail.status != RunStatus.RUNNING && !activeTail.isStreaming &&
                projected(activeTail) &&
                !settled(activeTail)
            val protectMeasuredTail = shortBoundedTail || boundedTerminalReveal || viewportCorrection || sameFrameReasoning ||
                workflowTextGrowth
            if (nestedTail.followCatchup && !viewportCorrection && !boundedTerminalReveal) return
            if (!protectMeasuredTail && (activeTail?.status == RunStatus.RUNNING || nestedTail.bounded)) return
            var last = layout.visibleItemsInfo.lastOrNull {
                it.index == tailIndex && it.key == tailKey
            } ?: return
            val tail = replyNow
            if (!protectMeasuredTail && pending && tail != null && !tail.isStreaming &&
                layout.visibleItemsInfo.any { it.key == tail.listKey } &&
                (!projected(tail) || !settled(tail))) return
            clearanceLayout.correcting = true
            try {
                if (protectMeasuredTail && last.size != nestedTail.contentHeight) {
                    remeasurement.forceRemeasure()
                    if (!owns(visit) || tailKey != owner || viewportNow !== nestedTail) return
                    layout = track.layoutInfo
                    last = layout.visibleItemsInfo.lastOrNull {
                        it.index == tailIndex && it.key == tailKey
                    } ?: return
                }
                // Ordinary live text uses the frame follower, not a line-sized layout correction.
                // Only a short, already-following tail can take this exit. During
                // resume or viewport repair don't walk the reply's text and steps
                // just to discard the classification. Extras remain a live read.
                if (shortBoundedTail && !pending && !nestedTail.followCatchup && !viewportCorrection) {
                    val liveTextTail = activeTail?.let {
                        it.status == RunStatus.RUNNING &&
                            (it.isStreaming && it.hasBodyTextActions() && !it.hasSourceWork() ||
                                it.hasPlainTextBody(allowEmpty = true) && !hasTurnExtras(it) &&
                                    reconnectPartsByKey[it.listKey]?.placedIds.isNullOrEmpty() &&
                                    fallbackAfter[it.listKey].isNullOrEmpty() && compressionAfter[it.listKey].isNullOrEmpty())
                    } == true
                    if (liveTextTail && clearanceLayout.followViewport == Triple(layout.viewportSize,
                            layout.beforeContentPadding, occlusionPx + clearancePx)) return
                }
                if (!track.canScrollForward) {
                    clearanceLayout.correction(0f)
                    return
                }
                // Keep measured text above the editor while terminal reveal is still advancing.
                // Move the outer list, not a header-clipping inner offset.
                val tailClearance = clearancePx
                val visibleBottom = layout.viewportEndOffset - occlusionPx - tailClearance
                val obscured = (last.offset + last.size - visibleBottom).coerceAtLeast(0)
                // A viewport change pays only its lost safe height, never queued text growth.
                val correction = if (viewportCorrection) clearanceLayout.correction(obscured.toFloat())
                    else obscured.toFloat()
                if (correction == 0f) return
                val consumed = track.dispatchRawDelta(correction)
                if (ChatGeometryTrace.active) clearanceLayout.tracedRestorePx += consumed
                if (!owns(visit) || tailKey != owner || viewportNow !== nestedTail ||
                    clearanceLayout.viewportVisit !== visit) return
                clearanceLayout.consume(visit, owner, consumed)
                nestedTail.clearanceDiagnostic = "delta=$correction,consumed=$consumed"
                app.daiyu.android.diagnostics.ChatGeometryTrace.record("restore", "delta" to correction, "consumed" to consumed,
                    "obscured" to obscured, "item" to (last.offset + last.size), "visible" to visibleBottom)
                if (consumed > 0f && clearanceLayout.active) {
                    // Raw delta may defer placement; finish it after the previous layout pass.
                    remeasurement.forceRemeasure()
                }
            } finally {
                clearanceLayout.correcting = false
            }
        }
    }
}
