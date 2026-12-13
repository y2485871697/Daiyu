package app.daiyu.android.ui.screens.chat.conversation

import android.os.SystemClock
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import app.daiyu.android.ui.app.DaiyuPalette
import app.daiyu.android.ui.app.LocalAppearanceDark
import app.daiyu.android.ui.icons.ChatPreviewIcons
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest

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
private const val MessageNavigationExitMillis = 220
internal val MessageNavigationEdgeInset = 8.dp

@Composable
internal fun ChatMessageNavigation(available: Boolean, onRight: Boolean,
    lastInteraction: () -> Long, keepingVisible: () -> Boolean,
    targets: () -> MessageNavigationTargets, onNavigate: (MessageNavigationAction) -> Unit,
    modifier: Modifier = Modifier) {
    val interaction by rememberUpdatedState(lastInteraction)
    val scrolling by rememberUpdatedState(keepingVisible)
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
    val show = available && visible && targets().let { it.canGoTop || it.canGoBottom }
    val edgeInset = with(LocalDensity.current) { MessageNavigationEdgeInset.roundToPx() }
    AnimatedVisibility(visible = show, modifier = modifier, enter = EnterTransition.None,
        exit = slideOutHorizontally(animationSpec = tween(MessageNavigationExitMillis)) { width ->
            val distance = width + edgeInset
            if (onRight) distance else -distance
        } + fadeOut(animationSpec = tween(MessageNavigationExitMillis))) {
        MessageNavigationRail(targets(), interactive = show, onNavigate = onNavigate)
    }
}

private val RailKeySize = 48.dp
private val RailDiscSize = 32.dp
private val RailIconSize = 22.dp
private val RailGap = 11.dp
private val RailHeight = RailKeySize * MessageNavigationAction.entries.size +
    RailGap * (MessageNavigationAction.entries.size - 1)

@Composable
private fun MessageNavigationRail(targets: MessageNavigationTargets, interactive: Boolean,
    onNavigate: (MessageNavigationAction) -> Unit) {
    val dark = LocalAppearanceDark.current
    val keyFill = Color(if (dark) 0xFF3A3B4C else 0xFFE5E5F1).copy(alpha = .65f)
    val keyInk = DaiyuPalette.switchTrack
    Box(Modifier.size(RailKeySize, RailHeight).testTag("chat-message-navigation")
        // Keep the gaps and disabled targets from activating links or workflow rows beneath the rail.
        .then(if (interactive) Modifier.pointerInput(Unit) {
            awaitPointerEventScope { while (true) awaitPointerEvent() }
        } else Modifier)) {
        // In short viewports the gaps collapse before the keys share the available height.
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.SpaceBetween) {
            MessageNavigationAction.entries.forEach { action ->
                val icon = when (action) {
                    MessageNavigationAction.TOP -> ChatPreviewIcons.NavigationTop
                    MessageNavigationAction.PREVIOUS -> ChatPreviewIcons.NavigationPrevious
                    MessageNavigationAction.NEXT -> ChatPreviewIcons.NavigationNext
                    MessageNavigationAction.BOTTOM -> ChatPreviewIcons.NavigationBottom
                }
                val enabled = targets.enabled(action)
                ChatIconButton(icon, action.label, { onNavigate(action) },
                    modifier = Modifier.weight(1f, fill = false).size(RailKeySize).testTag("chat-message-navigation:${action.tag}"),
                    enabled = interactive && enabled, containerColor = keyFill, containerSize = RailDiscSize,
                    tint = if (enabled) keyInk else keyInk.copy(alpha = .44f), visualEnabled = true,
                    iconSize = RailIconSize, animateChanges = true)
            }
        }
    }
}
