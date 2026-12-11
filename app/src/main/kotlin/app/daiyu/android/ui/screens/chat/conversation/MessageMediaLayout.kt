package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.daiyu.android.ui.navigation.LocalPageInputOwned

/** Source ranges, not a filtered media list: even an empty text is a grouping barrier. */
internal fun messageContentRanges(media: List<Boolean>): List<IntRange> = buildList {
    var start = 0
    while (start < media.size) {
        var end = start
        if (media[start]) while (end + 1 < media.size && media[end + 1]) end++
        add(start..end)
        start = end + 1
    }
}

internal const val MESSAGE_MEDIA_WIDTH = 108
internal const val MESSAGE_MEDIA_HEIGHT = 144
internal const val MESSAGE_MEDIA_GAP = 8

internal fun messageMediaStripWidth(count: Int): Int =
    if (count <= 0) 0 else count * MESSAGE_MEDIA_WIDTH + (count - 1) * MESSAGE_MEDIA_GAP

internal fun Modifier.messageMediaFrame() = size(MESSAGE_MEDIA_WIDTH.dp, MESSAGE_MEDIA_HEIGHT.dp)

/** Cap the viewport at the content width: short strips wrap, long strips scroll without resizing cards. */
@Composable
internal fun MessageMediaStrip(itemKeys: List<String>, modifier: Modifier = Modifier,
    item: @Composable (Int) -> Unit,
) {
    if (itemKeys.isEmpty()) return
    LazyRow(modifier.widthIn(max = messageMediaStripWidth(itemKeys.size).dp),
        horizontalArrangement = Arrangement.spacedBy(MESSAGE_MEDIA_GAP.dp),
        userScrollEnabled = itemKeys.size > 1 && LocalPageInputOwned.current && LocalChatPresentationActive.current,
    ) {
        items(itemKeys.size, key = { index -> "${itemKeys[index]}:$index" }) { index ->
            Box(Modifier.messageMediaFrame(), propagateMinConstraints = true) { item(index) }
        }
    }
}
