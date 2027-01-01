package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.foundation.lazy.LazyListLayoutInfo

/** One baseline per list. Even a blocked commit replaces the prefix: a later
 * gesture or request completion must not replay a prepend from another layout. */
internal class ArchivePrefixPlacement(private var appliedArchivePrefix: Int) {
    inline fun attach(
        listMotion: MeasureTrack, indexedPrefixSize: Int, indexedHistory: IndexedChatHistory?, turns: List<ChatTurnUi>,
        initialPositionPending: Boolean, currentRetainingRows: Boolean, currentScrollSerial: Long?, consumedScrollSerial: Long?,
        archiveKeyStep: Int, movingArchive: () -> Boolean, firstVisibleIndex: () -> Int,
        layoutInfo: () -> LazyListLayoutInfo, firstVisibleOffset: () -> Int,
        trace: (firstIndex: Int, target: Int) -> Unit,
    ) {
        val previousPrefix = appliedArchivePrefix
        appliedArchivePrefix = indexedPrefixSize
        if (indexedPrefixSize > previousPrefix && !initialPositionPending && !currentRetainingRows &&
            (currentScrollSerial == null || currentScrollSerial == consumedScrollSerial)) {
            val firstIndex = firstVisibleIndex()
            val anchor = layoutInfo().visibleItemsInfo.firstOrNull { it.index == firstIndex }
            val archived = relocatedArchiveIndex(previousPrefix, indexedPrefixSize, firstIndex, anchor?.key, indexedHistory)
            val target = if (archived >= 0) archived else anchor?.let { row ->
                turns.indexOfFirst { it.listKey == row.key }.takeIf { it >= 0 }?.plus(indexedPrefixSize)
            } ?: -1
            // An explicit request stops a fling. Let the local stable-key lookup
            // preserve velocity and offset unless the key moved beyond its reach.
            val movingByKey = movingArchive() && target - firstIndex in 1..archiveKeyStep
            if (target >= 0 && target != firstIndex && !movingByKey) {
                trace(firstIndex, target)
                listMotion.requestScrollToItem(target, firstVisibleOffset())
            }
        }
    }
}

/** Scoped to one eligible sidebar request. Splitting an indexed slot into live
 * rows can invalidate the first key's offset. Only carry an already aligned tail
 * into this measure; never repair it after draw or reclaim a reader's gesture. */
internal class RecentWindowPlacement(private var appliedTurnCount: Int) {
    inline fun expand(
        listMotion: MeasureTrack, turns: List<ChatTurnUi>, tailIndex: Int, currentTailKey: String?,
        touchEpoch: Long, requestTouchEpoch: Long, exactNavigationOwnsScroll: Boolean,
        canFollowBottom: () -> Boolean, scrolling: () -> Boolean, layoutInfo: () -> LazyListLayoutInfo,
        trace: () -> Unit,
    ) {
        val expanded = turns.size > appliedTurnCount
        appliedTurnCount = turns.size
        if (expanded && touchEpoch == requestTouchEpoch && !exactNavigationOwnsScroll &&
            canFollowBottom() && !scrolling() && currentTailKey == turns.lastOrNull()?.listKey) {
            val layout = layoutInfo()
            val last = layout.visibleItemsInfo.lastOrNull()
            if (last != null && last.index == layout.totalItemsCount - 1 && last.key == currentTailKey &&
                last.offset + last.size + layout.afterContentPadding == layout.viewportEndOffset) {
                trace()
                listMotion.requestScrollToItem(tailIndex, Int.MAX_VALUE / 4)
            }
        }
    }
}
