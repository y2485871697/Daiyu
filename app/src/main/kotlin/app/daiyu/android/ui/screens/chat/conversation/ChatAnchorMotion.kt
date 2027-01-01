package app.daiyu.android.ui.screens.chat.conversation

import kotlin.math.abs

/** Restore only a retained, currently unmeasured row. An older frame may not
 * reclaim the viewport after an unrelated request, press or page return. */
internal suspend fun restoreReadingAnchor(track: FollowTrack, intent: ChatScrollIntent, origin: ScrollOrigin,
    serial: Long?, active: Boolean, scrolling: Boolean, target: Pair<String, Int>, retained: String?,
    rows: List<ChatTurnUi>, prefix: Int,
) {
    if (!active || scrolling || !origin.matches(intent, serial)) return
    val (key, offset) = target
    if (retained != key) return
    val anchor = rows.indexOfFirst { it.listKey == key }
    if (anchor >= 0 && track.layoutInfo.visibleItemsInfo.none { it.key == key })
        track.scrollToItem(anchor + prefix, -offset)
}

internal fun correctReadingAnchor(track: CorrectionTrack, measured: Int?, offset: Int?) {
    if (measured != null && offset != null && abs(measured - offset) > 1)
        track.dispatchRawDelta((measured - offset).toFloat())
}

/** Synchronous pre-draw repair. The expansion owns the anchor, not the list's
 * follow choice. Clear the reentrancy fence even if a native measure fails. */
internal inline fun correctDisclosureAnchor(listMotion: AnchorTrack, clearanceLayout: FollowClearanceLayout,
    viewport: StreamingTailViewport?, itemKey: String, remaining: () -> Float,
    trace: Boolean, correctionId: Long, correctionStarted: Long, stillOwned: () -> Boolean,
): Float {
    var consumed = 0f
    clearanceLayout.correcting = true
    try {
        val beforeMeasureStarted = if (trace) System.nanoTime() else 0L
        // Finish pending item measurement before sampling its physical anchor.
        clearanceLayout.remeasurement?.forceRemeasure()
        val measuredItem = listMotion.layoutInfo.visibleItemsInfo.firstOrNull { it.key == itemKey }
        if (viewport != null && measuredItem != null && measuredItem.size != viewport.contentHeight) {
            androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
            viewport.remeasurement?.forceRemeasure()
            listMotion.requestScrollToItem(listMotion.firstVisibleItemIndex, listMotion.firstVisibleItemScrollOffset)
            androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
            clearanceLayout.remeasurement?.forceRemeasure()
        }
        val beforeMeasureNs = if (trace) System.nanoTime() - beforeMeasureStarted else 0L

        val remainingStarted = if (trace) System.nanoTime() else 0L
        val delta = remaining()
        val remainingNs = if (trace) System.nanoTime() - remainingStarted else 0L
        // Move the reading window with its content; an inner offset would clip the headers at its old top.
        val beforeLayout = listMotion.layoutInfo
        val before = beforeLayout.visibleItemsInfo.firstOrNull { it.key == itemKey }
        val canScrollForwardBefore = if (trace) listMotion.canScrollForward else false
        val canScrollBackwardBefore = if (trace) listMotion.canScrollBackward else false

        val dispatchStarted = if (trace) System.nanoTime() else 0L
        if (abs(delta) > .5f && stillOwned()) consumed = listMotion.dispatchRawDelta(delta)
        val dispatchNs = if (trace) System.nanoTime() - dispatchStarted else 0L
        // Snapshot immediately after dispatch: the next forced remeasure may change these values.
        val canScrollForwardAfterDispatch = if (trace) listMotion.canScrollForward else false
        val canScrollBackwardAfterDispatch = if (trace) listMotion.canScrollBackward else false

        val afterMeasureStarted = if (trace) System.nanoTime() else 0L
        if (abs(consumed) > .5f) clearanceLayout.remeasurement?.forceRemeasure()
        val afterMeasureNs = if (trace) System.nanoTime() - afterMeasureStarted else 0L
        val afterLayout = listMotion.layoutInfo
        val after = afterLayout.visibleItemsInfo.firstOrNull { it.key == itemKey }
        val canScrollForwardAfterMeasure = if (trace) listMotion.canScrollForward else false
        val canScrollBackwardAfterMeasure = if (trace) listMotion.canScrollBackward else false
        viewport?.anchorCorrection = "delta=$delta consumed=$consumed before=${before?.offset}/${before?.size} after=${after?.offset}/${after?.size}"
        if (trace) app.daiyu.android.diagnostics.ChatGeometryTrace.sample("list_anchor_correction",
            "phase" to "complete", "correction" to correctionId,
            "elapsed_ns" to (System.nanoTime() - correctionStarted),
            "force_remeasure_before_ns" to beforeMeasureNs, "remaining_geometry_ns" to remainingNs,
            "dispatch_raw_delta_ns" to dispatchNs, "force_remeasure_after_ns" to afterMeasureNs,
            "requested_delta_px" to delta, "consumed_delta_px" to consumed,
            "unconsumed_delta_px" to (delta - consumed),
            "before_item_offset_px" to before?.offset, "before_item_size_px" to before?.size,
            "after_item_offset_px" to after?.offset, "after_item_size_px" to after?.size,
            "item_offset_change_px" to if (before != null && after != null) after.offset - before.offset else null,
            "item_size_change_px" to if (before != null && after != null) after.size - before.size else null,
            "before_viewport_start_px" to beforeLayout.viewportStartOffset,
            "before_viewport_end_px" to beforeLayout.viewportEndOffset,
            "after_viewport_start_px" to afterLayout.viewportStartOffset,
            "after_viewport_end_px" to afterLayout.viewportEndOffset,
            "before_can_scroll_forward" to canScrollForwardBefore,
            "before_can_scroll_backward" to canScrollBackwardBefore,
            "after_dispatch_can_scroll_forward" to canScrollForwardAfterDispatch,
            "after_dispatch_can_scroll_backward" to canScrollBackwardAfterDispatch,
            "after_measure_can_scroll_forward" to canScrollForwardAfterMeasure,
            "after_measure_can_scroll_backward" to canScrollBackwardAfterMeasure,
            "nested_scroll_offset_px" to viewport?.scrollOffset,
            "nested_viewport_offset_px" to viewport?.viewportOffset,
            "nested_content_height_px" to viewport?.contentHeight,
            "nested_max_offset_px" to viewport?.maxOffset)
    } finally {
        clearanceLayout.correcting = false
    }
    return consumed
}
