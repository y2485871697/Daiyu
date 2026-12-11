package app.daiyu.android.ui.screens.chat.conversation

import android.os.SystemClock
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import app.daiyu.android.ui.icons.ChatPreviewIcons
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal enum class MessageNavigationAction(val label: String, val tag: String) {
    TOP("回到顶部", "top"),
    PREVIOUS("上一条消息", "previous"),
    NEXT("下一条消息", "next"),
    BOTTOM("回到底部", "bottom"),
}

/** Index space includes the indexed prefix and live messages, not the list's trailing status items. */
internal data class MessageNavigationTargets(val lastMessageIndex: Int, val anchor: Int,
    val canGoTop: Boolean, val canGoBottom: Boolean) {
    fun enabled(action: MessageNavigationAction) = lastMessageIndex >= 0 && when (action) {
        MessageNavigationAction.TOP -> canGoTop
        MessageNavigationAction.PREVIOUS -> anchor > 0
        MessageNavigationAction.NEXT -> anchor < lastMessageIndex
        MessageNavigationAction.BOTTOM -> canGoBottom
    }
}

private const val MessageNavigationHideMillis = 1800L

@Composable
internal fun ChatMessageNavigation(lastInteraction: () -> Long, userScrolling: () -> Boolean,
    targets: () -> MessageNavigationTargets, onNavigate: (MessageNavigationAction) -> Unit,
    modifier: Modifier = Modifier) {
    val interaction by rememberUpdatedState(lastInteraction)
    val scrolling by rememberUpdatedState(userScrolling)
    var visible by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        var wasMoving = false
        snapshotFlow { interaction() to scrolling() }.collectLatest { (at, moving) ->
            val now = SystemClock.uptimeMillis()
            val remaining = if (wasMoving && !moving && at > 0) MessageNavigationHideMillis
                else (at + MessageNavigationHideMillis - now).coerceAtMost(MessageNavigationHideMillis)
            wasMoving = moving
            visible = at > 0 && (moving || remaining > 0)
            if (visible && !moving) {
                // A fling keeps the controls available, then leaves time for a tap at rest.
                delay(remaining)
                visible = false
            }
        }
    }
    if (!visible) return
    val available = targets()
    if (!available.canGoTop && !available.canGoBottom) return
    val colors = MiuixTheme.colorScheme
    Column(modifier.testTag("chat-message-navigation"), verticalArrangement = Arrangement.spacedBy(7.dp)) {
        MessageNavigationAction.entries.forEach { action ->
            val icon = when (action) {
                MessageNavigationAction.TOP -> ChatPreviewIcons.DoubleChevronUp
                MessageNavigationAction.PREVIOUS -> ChatPreviewIcons.ChevronUp
                MessageNavigationAction.NEXT -> ChatPreviewIcons.Chevron
                MessageNavigationAction.BOTTOM -> ChatPreviewIcons.DoubleChevronDown
            }
            val enabled = available.enabled(action)
            ChatIconButton(icon, action.label, { onNavigate(action) },
                modifier = Modifier.size(40.dp).testTag("chat-message-navigation:${action.tag}"),
                enabled = enabled, containerColor = colors.surfaceVariant.copy(alpha = .90f),
                containerSize = 38.dp, tint = colors.onSurface,
                iconSize = 25.dp, animateChanges = true)
        }
    }
}
