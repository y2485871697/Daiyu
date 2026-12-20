@file:Suppress("DEPRECATION") // Need per-reply control without replacing the saved LazyListState.

package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.LazyListPrefetchScope
import androidx.compose.foundation.lazy.LazyListPrefetchStrategy
import androidx.compose.foundation.lazy.layout.LazyLayoutPrefetchState
import androidx.compose.foundation.lazy.layout.NestedPrefetchScope

/** A single adjacent row when idle. During live output don't start an offscreen row composition
 * on the same thread as the visible Markdown, input and rendering. Data lookahead is independent. */
@OptIn(ExperimentalFoundationApi::class)
internal class ChatRowPrefetchStrategy : LazyListPrefetchStrategy {
    val motion = ArchiveMotionSample()
    private var liveReply = false
    private var forward = false
    private var index = -1
    private var request: LazyLayoutPrefetchState.PrefetchHandle? = null

    fun setLiveReply(value: Boolean) {
        if (liveReply == value) return
        liveReply = value
        if (value) cancel()
    }

    private fun cancel() {
        request?.cancel()
        request = null
        index = -1
    }

    private fun adjacent(layout: LazyListLayoutInfo, forward: Boolean): Int =
        (if (forward) layout.visibleItemsInfo.lastOrNull()?.let { it.index + 1 }
        else layout.visibleItemsInfo.firstOrNull()?.let { it.index - 1 })
            ?.takeIf { it in 0 until layout.totalItemsCount } ?: -1

    override fun LazyListPrefetchScope.onScroll(delta: Float, layoutInfo: LazyListLayoutInfo) {
        if (liveReply || delta == 0f) return
        motion.move(delta, System.nanoTime())
        val trace = app.daiyu.android.diagnostics.ChatGeometryTrace
        if (trace.active) trace.sample("archive_scroll_delta", "pixels" to delta,
            "speed_px_s" to motion.pixelsPerSecond, "viewport_px" to layoutInfo.viewportEndOffset - layoutInfo.viewportStartOffset)
        val nextForward = delta < 0f
        val next = adjacent(layoutInfo, nextForward)
        if (next != index || nextForward != forward) {
            cancel()
            forward = nextForward
            if (next >= 0) {
                index = next
                request = schedulePrefetch(next)
            }
        }
        val handle = request ?: return
        val distance = if (forward) {
            val last = layoutInfo.visibleItemsInfo.last()
            last.offset + last.size + layoutInfo.mainAxisItemSpacing - layoutInfo.viewportEndOffset
        } else layoutInfo.viewportStartOffset - layoutInfo.visibleItemsInfo.first().offset
        if (distance < kotlin.math.abs(delta)) handle.markAsUrgent()
    }

    override fun LazyListPrefetchScope.onVisibleItemsUpdated(layoutInfo: LazyListLayoutInfo) {
        if (request != null && index != adjacent(layoutInfo, forward)) cancel()
    }

    override fun NestedPrefetchScope.onNestedPrefetch(firstVisibleItemIndex: Int) = Unit
}
