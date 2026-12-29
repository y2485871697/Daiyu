package app.daiyu.android.ui.screens.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import app.daiyu.android.proxy.ProxyChannel
import app.daiyu.android.proxy.ProxyChannelCredits
import app.daiyu.android.proxy.ProxyCreditBreakdown
import java.math.BigDecimal
import java.math.RoundingMode
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

private val channelColors = mapOf(
    "buddy" to ProxyTone.Teal, "workbuddy" to ProxyTone.Blue, "qoder" to ProxyTone.Gold,
    "qodercn" to ProxyTone.Violet, "cline" to ProxyTone.Green, "zcode" to ProxyTone.Pink,
)
private val palette = channelColors.values.toList() + listOf(ProxyTone.Mint, ProxyTone.Button)
private fun BigDecimal.amountText(): String = stripTrailingZeros().toPlainString()

@Composable
internal fun ProxyCreditsOverview(channels: List<ProxyChannel>) {
    val credits = remember(channels) { ProxyCreditBreakdown(channels) }
    val segments = credits.segments
    var shownId by remember(segments.map { it.id }) { mutableStateOf<String?>(null) }
    val haptics = LocalHapticFeedback.current
    val muted = MiuixTheme.colorScheme.onSurfaceVariantSummary
    val shareLabel = if (credits.partial) "已知积分占比" else "积分占比"
    val reserved = segments.mapNotNull { channelColors[it.id] }.toSet()
    val unassigned = palette.filterNot { it in reserved }.iterator()
    Column(Modifier.fillMaxWidth().testTag("proxy-credit-overview")) {
        Box(Modifier.fillMaxWidth().height(30.dp), contentAlignment = Alignment.Center) {
            Spacer(Modifier.fillMaxWidth().height(12.dp).background(muted.copy(alpha = .14f), CircleShape))
            if (segments.isNotEmpty()) Row(Modifier.fillMaxSize().clip(RoundedCornerShape(6.dp))) {
                segments.forEachIndexed { index, channel ->
                    val tone = channelColors[channel.id] ?: if (unassigned.hasNext()) unassigned.next() else palette[index % palette.size]
                    key(channel.id) {
                        val fraction = credits.fraction(channel)
                        val rounded = fraction.movePointRight(2).setScale(1, RoundingMode.HALF_UP)
                        val share = if (rounded.signum() == 0) "<0.1%" else "${rounded.amountText()}%"
                        val amount = "${channel.balance.amountText()} 积分"
                        val color = tone.color
                        val show = {
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            shownId = channel.id
                        }
                        val currentShow by rememberUpdatedState(show)
                        Box(
                            Modifier.weight(fraction.toFloat().coerceAtLeast(Float.MIN_VALUE)).fillMaxHeight()
                                .testTag("proxy-credit:${channel.id}")
                                .semantics {
                                    contentDescription = "${channel.name}，$amount，$shareLabel $share"
                                    onLongClick("查看渠道积分") { currentShow(); true }
                                }
                                .pointerInput(channel.id) { detectTapGestures(onLongPress = { currentShow() }) },
                            contentAlignment = Alignment.Center,
                        ) {
                            Spacer(Modifier.fillMaxWidth().height(12.dp).background(color, segmentShape(index, segments.lastIndex)))
                            if (shownId == channel.id) ProxyCreditTooltip(channel, color, amount, shareLabel, share) { shownId = null }
                        }
                    }
                }
            }
        }
        Row(
            Modifier.fillMaxWidth().padding(top = 3.dp, bottom = 14.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(if (credits.partial && credits.total != null) "已知总积分" else "总积分", color = muted, fontSize = 13.sp)
            Text(credits.total?.amountText() ?: "—", Modifier.padding(start = 8.dp).testTag("proxy-credit-total"),
                fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
        }
    }
}

private fun segmentShape(index: Int, last: Int): RoundedCornerShape {
    val start = if (index == 0) 6.dp else 0.dp
    val end = if (index == last) 6.dp else 0.dp
    return RoundedCornerShape(topStart = start, topEnd = end, bottomEnd = end, bottomStart = start)
}

private class AboveCreditSegment(private val margin: Int, private val gap: Int) : PopupPositionProvider {
    override fun calculatePosition(anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection, popupContentSize: IntSize): IntOffset {
        val left = anchorBounds.center.x - popupContentSize.width / 2
        return IntOffset(
            left.coerceIn(margin, (windowSize.width - popupContentSize.width - margin).coerceAtLeast(margin)),
            (anchorBounds.top - popupContentSize.height - gap).coerceAtLeast(margin),
        )
    }
}

@Composable
private fun ProxyCreditTooltip(channel: ProxyChannelCredits, dot: Color, amount: String, shareLabel: String, share: String, dismiss: () -> Unit) {
    val density = LocalDensity.current
    val position = remember(density) { with(density) { AboveCreditSegment(8.dp.roundToPx(), 4.dp.roundToPx()) } }
    val text = Color(0xFFF9F6FD)
    val secondary = Color(0xFFDAD0E6)
    Popup(position, onDismissRequest = dismiss, properties = PopupProperties(focusable = true)) {
        Row(
            Modifier.widthIn(max = 280.dp).testTag("proxy-credit-tooltip")
                .background(Color(0xFF302A3C), RoundedCornerShape(14.dp)).padding(horizontal = 12.dp, vertical = 9.dp),
            horizontalArrangement = Arrangement.spacedBy(9.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Spacer(Modifier.size(9.dp).background(dot, CircleShape))
            Column(Modifier.weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(channel.name, color = text, fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(shareLabel, color = secondary, fontSize = 12.sp)
            }
            Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(amount, Modifier.widthIn(max = 120.dp), color = text, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                Text(share, color = secondary, fontSize = 12.sp)
            }
        }
    }
}
