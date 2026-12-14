package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.layout.LocalPinnableContainer
import androidx.compose.ui.layout.PinnableContainer
import kotlinx.coroutines.flow.collect

/** One already visible history row per live reply. Never request offscreen composition or
 * take ownership of a pin held by focus/selection. The lazy list still owns all placement. */
internal class LongHistoryPin {
    private var owner: Any? = null
    private var handle: PinnableContainer.PinnedHandle? = null

    fun visit(token: Any, container: PinnableContainer) {
        if (owner === token) return
        handle?.release()
        handle = container.pin()
        owner = token
    }

    fun leave(token: Any) {
        if (owner !== token) return
        owner = null
        handle?.release()
        handle = null
    }
}

@Composable
internal fun RetainVisitedLongHistory(pin: LongHistoryPin, list: LazyListState, key: String) {
    val container = LocalPinnableContainer.current ?: return
    LaunchedEffect(pin, list, key, container) {
        val token = Any()
        try {
            snapshotFlow {
                val layout = list.layoutInfo
                val height = layout.viewportSize.height
                val row = layout.visibleItemsInfo.firstOrNull { it.key == key }
                height > 0 && row != null && row.size > height && row.offset < layout.viewportEndOffset &&
                    row.offset.toLong() + row.size > layout.viewportStartOffset
            }.collect { visible ->
                // Keep this row across the boundary. A subsequent long row takes its place.
                if (visible) pin.visit(token, container)
            }
        } finally {
            pin.leave(token)
        }
    }
}
