package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.layout.onPlaced
import app.daiyu.android.diagnostics.ChatGeometryTrace
import kotlin.math.roundToInt

internal val LocalCompressionBoundary = staticCompositionLocalOf<CompressionBoundaryTrace?> { null }

/** Read existing coordinates together after scroll corrections. A cached layer need not redraw
 * when its parent moves, so joining separate draw callbacks by timestamp is not sufficient. */
internal class CompressionBoundaryTrace(private val rowKey: String) {
    class Card(val id: Long, val surface: () -> LayoutCoordinates?) {
        var title: LayoutCoordinates? = null
        var titleDraws = 0L
        val titleProbe = Modifier.onPlaced { title = it }.drawWithContent {
            drawContent()
            titleDraws++ // Draw callback only, not proof that pixels reached the display.
        }
    }

    val cards = mutableSetOf<Card>()
    var divider: LayoutCoordinates? = null
    private val owner = ChatGeometryTrace.newId()
    private var last: Frame? = null
    private data class Frame(val top: Int, val height: Int, val rowBottom: Int, val nextTop: Int?,
        val nextShift: Int?, val shift: Int?, val card: Long?, val cardTop: Int?, val cardHeight: Int?,
        val previousBottom: Int?, val titleTop: Int?, val titleWidth: Int?, val titleHeight: Int?,
        val titleDrawn: Boolean, val following: Boolean, val gesture: Long)

    private fun LayoutCoordinates.top() = positionInWindow().y.roundToInt()

    fun sample(list: LayoutCoordinates, layout: LazyListLayoutInfo, states: Map<String, StreamingTailViewport>,
        traversal: Long, gesture: Long, following: Boolean) {
        val line = divider?.takeIf { it.isAttached } ?: return
        val top = line.top()
        val origin = list.top()
        if (top + line.size.height <= origin || top >= origin + list.size.height) {
            last = null
            return
        }
        val row = layout.visibleItemsInfo.firstOrNull { it.key == rowKey } ?: return
        val next = layout.visibleItemsInfo.firstOrNull { it.index == row.index + 1 }
        val rowBottom = origin + row.offset - layout.viewportStartOffset + row.size
        val nextTop = next?.let { origin + it.offset - layout.viewportStartOffset }
        fun shift(key: Any?) = (key as? String)?.let { states[it] }?.let {
            it.viewportOffset - it.scrollOffset.roundToInt()
        }
        // Compare the two lowest mounted cards even if the last one extends past the notice.
        var previous: LayoutCoordinates? = null
        var lowest: LayoutCoordinates? = null
        var card: Card? = null
        for (candidate in cards) {
            val bounds = candidate.surface()?.takeIf { it.isAttached } ?: continue
            if (lowest == null || bounds.top() >= lowest.top()) {
                previous = lowest
                lowest = bounds
                card = candidate
            } else if (previous == null || bounds.top() > previous.top()) previous = bounds
        }
        val title = card?.title?.takeIf { it.isAttached }
        val frame = Frame(top, line.size.height, rowBottom, nextTop, shift(next?.key), shift(rowKey),
            card?.id, lowest?.top(), lowest?.size?.height, previous?.let { it.top() + it.size.height },
            title?.top(), title?.size?.width, title?.size?.height, (card?.titleDraws ?: 0L) > 0, following, gesture)
        if (last == frame) return
        last = frame
        ChatGeometryTrace.sample("compression_boundary", "owner" to owner, "traversal" to traversal,
            "gesture" to gesture, "following" to following, "row_bottom_px" to rowBottom,
            "shift_px" to frame.shift, "next_top_px" to nextTop, "next_shift_px" to frame.nextShift,
            "divider_top_px" to top, "divider_height_px" to frame.height,
            "card" to frame.card, "card_top_px" to frame.cardTop, "card_height_px" to frame.cardHeight,
            "previous_bottom_px" to frame.previousBottom,
            "card_gap_px" to frame.previousBottom?.let { bottom -> frame.cardTop?.minus(bottom) },
            "divider_gap_px" to lowest?.let { top - it.top() - it.size.height },
            "next_gap_px" to nextTop?.let { it + (frame.nextShift ?: 0) - top - frame.height },
            "title_top_px" to frame.titleTop, "title_width_px" to frame.titleWidth,
            "title_height_px" to frame.titleHeight, "prior_title_draws" to card?.titleDraws)
    }
}
