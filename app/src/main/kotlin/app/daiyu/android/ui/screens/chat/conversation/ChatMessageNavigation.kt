package app.daiyu.android.ui.screens.chat.conversation

import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import app.daiyu.android.ui.app.LocalAppearanceDark
import app.daiyu.android.ui.icons.ChatPreviewIcons
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import top.yukonga.miuix.kmp.blur.BlurColors
import top.yukonga.miuix.kmp.blur.LayerBackdrop
import top.yukonga.miuix.kmp.blur.textureBlur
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
    modifier: Modifier = Modifier, backdrop: LayerBackdrop? = null) {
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
    MoonRail(available, onNavigate, backdrop, modifier)
}

private val RailKeySize = 48.dp
private val RailGap = 14.dp
private val RailInset = 3.dp
private val RailHeight = RailKeySize * 4 + RailGap * 3 + RailInset * 2

@Composable
private fun MoonRail(targets: MessageNavigationTargets, onNavigate: (MessageNavigationAction) -> Unit,
    backdrop: LayerBackdrop?, modifier: Modifier) {
    val colors = MiuixTheme.colorScheme
    val dark = LocalAppearanceDark.current
    val accent = colors.primary
    val shade = if (dark) Color.Black else Color(0xFF493563)
    val rim = accent.copy(alpha = if (dark) .32f else .21f)
    val keyFill = accent.copy(alpha = if (dark) .25f else .14f).compositeOver(colors.surfaceVariant)
    val keyInk = accent.copy(alpha = if (dark) .92f else .82f)
    val disabledInk = colors.onSurface.copy(alpha = if (dark) .36f else .30f)
    Box(modifier.size(RailKeySize, RailHeight).testTag("chat-message-navigation")
        .shadow(7.dp, CircleShape, clip = false, ambientColor = shade.copy(alpha = .24f),
            spotColor = shade.copy(alpha = .30f))
        .clip(CircleShape).border(1.dp, rim, CircleShape)
        // The gaps and disabled keys must not activate links or workflow rows behind the glass.
        .pointerInput(Unit) { awaitPointerEventScope { while (true) awaitPointerEvent() } }) {
        MoonRailGlass(backdrop, dark, accent, Modifier.matchParentSize())
        // A full rail leaves 14dp between 48dp targets. In short viewports the gaps
        // collapse before the keys share the remaining height equally.
        Column(Modifier.fillMaxSize().padding(vertical = RailInset), verticalArrangement = Arrangement.SpaceBetween) {
            MessageNavigationAction.entries.forEach { action ->
                val icon = when (action) {
                    MessageNavigationAction.TOP -> ChatPreviewIcons.NavigationTop
                    MessageNavigationAction.PREVIOUS -> ChatPreviewIcons.NavigationPrevious
                    MessageNavigationAction.NEXT -> ChatPreviewIcons.NavigationNext
                    MessageNavigationAction.BOTTOM -> ChatPreviewIcons.NavigationBottom
                }
                val step = action == MessageNavigationAction.PREVIOUS || action == MessageNavigationAction.NEXT
                val enabled = targets.enabled(action)
                ChatIconButton(icon, action.label, { onNavigate(action) },
                    modifier = Modifier.weight(1f, fill = false).size(RailKeySize).testTag("chat-message-navigation:${action.tag}"),
                    enabled = enabled, containerColor = when {
                        !step -> null
                        enabled -> keyFill
                        else -> colors.onSurface.copy(alpha = .045f)
                    },
                    containerSize = 38.dp,
                    tint = if (enabled) {
                        if (step) keyInk else accent.copy(alpha = if (dark) .86f else .72f)
                    } else disabledInk,
                    iconSize = if (step) 23.dp else 21.dp, animateChanges = true)
            }
        }
    }
}

@Composable
private fun MoonRailGlass(backdrop: LayerBackdrop?, dark: Boolean, accent: Color, modifier: Modifier) {
    val surface = MiuixTheme.colorScheme.surface
    // With blur disabled or unsupported the same gradient is opaque, never raw text under icons.
    val opacity = if (backdrop == null) 1f else if (dark) .77f else .69f
    val edge = accent.copy(alpha = if (dark) .16f else .02f).compositeOver(surface).copy(alpha = opacity)
    val centerTint = accent.copy(alpha = .10f).compositeOver(surface).copy(alpha = opacity)
    val blur = if (backdrop == null) Modifier else Modifier.textureBlur(
        backdrop = backdrop, shape = CircleShape, blurRadius = 24f,
        colors = BlurColors(blendColors = emptyList(), saturation = 1.35f),
    )
    Box(modifier.then(blur).background(Brush.verticalGradient(listOf(edge, centerTint, edge)))
        .drawWithCache {
            val x = size.width / 2f
            val y = size.height / 2f
            val r = 5.dp.toPx()
            val k = r * .17f
            val star = Path().apply {
                moveTo(x, y - r)
                cubicTo(x + k, y - k, x + k, y - k, x + r, y)
                cubicTo(x + k, y + k, x + k, y + k, x, y + r)
                cubicTo(x - k, y + k, x - k, y + k, x - r, y)
                cubicTo(x - k, y - k, x - k, y - k, x, y - r)
                close()
            }
            val line = accent.copy(alpha = .24f)
            onDrawBehind {
                if (size.height >= 210.dp.toPx()) {
                    drawLine(line, Offset(x - 15.dp.toPx(), y), Offset(x - 8.dp.toPx(), y), 1.dp.toPx())
                    drawLine(line, Offset(x + 8.dp.toPx(), y), Offset(x + 15.dp.toPx(), y), 1.dp.toPx())
                    drawPath(star, accent.copy(alpha = .70f))
                }
            }
        })
}
