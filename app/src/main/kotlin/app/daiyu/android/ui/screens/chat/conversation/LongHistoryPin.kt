package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.layout.LocalPinnableContainer
import androidx.compose.ui.layout.PinnableContainer
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest

// A live reply may finish in the middle of a fling. Retain the same pin until that
// gesture ends, but never acquire a new one just because settled history scrolls.
@Composable
internal fun rememberReplyScrollPin(owner: String?, epoch: Long, live: Boolean,
    scrolling: () -> Boolean): LongHistoryPin? {
    val active = remember(owner, epoch) { mutableStateOf<LongHistoryPin?>(null) }
    val previous = active.value
    val pin = when {
        live -> previous ?: LongHistoryPin()
        previous != null && scrolling() -> previous
        else -> null
    }
    if (pin !== previous) SideEffect { active.value = pin }
    return pin
}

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

// A reversal over the preceding question can otherwise rebuild every revealed paragraph.
// Only keep a previously visible tail for the brief crossing, never precompose a new item.
internal enum class ReplyPinWindow { VISIBLE, NEAR, RELEASE }

internal fun replyPinWindow(visible: Boolean, lastVisible: Int, tail: Int): ReplyPinWindow = when {
    visible -> ReplyPinWindow.VISIBLE
    lastVisible >= 0 && tail - lastVisible in 1..2 -> ReplyPinWindow.NEAR
    else -> ReplyPinWindow.RELEASE
}

@Composable
internal fun RetainNearbyReply(list: LazyListState, key: String) {
    val container = LocalPinnableContainer.current ?: return
    LaunchedEffect(list, key, container) {
        var handle: PinnableContainer.PinnedHandle? = null
        try {
            snapshotFlow {
                val layout = list.layoutInfo
                val items = layout.visibleItemsInfo
                val row = items.lastOrNull { it.key == key }
                val visible = row != null && row.size > 0 && row.offset < layout.viewportEndOffset &&
                    row.offset.toLong() + row.size > layout.viewportStartOffset
                replyPinWindow(visible, items.lastOrNull()?.index ?: -1, layout.totalItemsCount - 1)
            }.collectLatest { window ->
                if (window == ReplyPinWindow.VISIBLE) {
                    if (handle == null) handle = container.pin()
                } else if (handle != null) {
                    if (window == ReplyPinWindow.NEAR) delay(400)
                    handle?.release()
                    handle = null
                }
            }
        } finally { handle?.release() }
    }
}
