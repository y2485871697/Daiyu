package app.daiyu.android.ui.screens.stats

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.daiyu.android.data.repository.ModelUsageSnapshot
import app.daiyu.android.data.repository.formatTokenCount
import java.util.Locale

internal data class ShareSegment(val index: Int, val provider: String, val model: String,
    val amount: Long, val start: Double, val end: Double)

// This runs on the report worker. Keep original color indices even when zero rows are skipped.
internal fun ModelUsageSnapshot.shares(total: Long?): List<ShareSegment> {
    if (total == null || total <= 0L) return emptyList()
    val segments = mutableListOf<ShareSegment>()
    var index = 0
    var sum = 0L
    for (provider in providers) for (model in provider.models) {
        val color = index++
        if (!model.totalAvailable) return emptyList()
        val count = model.totalTokens
        if (count == 0L) continue
        if (count < 0L || count > total - sum) return emptyList()
        val start = sum.toDouble() / total
        sum += count
        segments.add(ShareSegment(color, provider.name, model.displayName, count, start, sum.toDouble() / total))
    }
    return if (sum == total) segments else emptyList()
}

private fun List<ShareSegment>.atFraction(fraction: Double): Int {
    var low = 0
    var high = lastIndex
    while (low < high) {
        val mid = (low + high) ushr 1
        if (fraction < this[mid].end) high = mid else low = mid + 1
    }
    return low
}

@Composable
internal fun ModelShareScrubber(segments: List<ShareSegment>, total: Long) {
    if (segments.isEmpty() || total <= 0L) return
    val colors = statsColors()
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    var selected by remember(segments, rtl) { mutableIntStateOf(-1) }
    // Only take over after a long press. Short vertical swipes stay with the page's lazy list.
    Box(Modifier.fillMaxWidth().height(40.dp).testTag("usage-model-shares")
        .pointerInput(segments, rtl) {
            fun select(position: Offset) {
                val x = (position.x.toDouble() / size.width.coerceAtLeast(1)).coerceIn(0.0, 1.0)
                selected = segments.atFraction(if (rtl) 1.0 - x else x)
            }
            try {
                detectDragGesturesAfterLongPress(
                    onDragStart = { select(it) }, onDragEnd = { selected = -1 }, onDragCancel = { selected = -1 },
                    onDrag = { change, _ -> select(change.position) },
                )
            } finally { selected = -1 }
        }, contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxWidth().height(12.dp)) {
            segments.forEachIndexed { i, segment ->
                val width = size.width * (segment.end - segment.start).toFloat()
                val left = size.width * (if (rtl) 1.0 - segment.end else segment.start).toFloat()
                val inset = minOf(1.5.dp.toPx(), width * .1f)
                val height = if (selected == i) size.height else 8.dp.toPx()
                val tint = colors.modelTint(segment.index)
                drawRoundRect(if (selected >= 0 && selected != i) tint.copy(alpha = .36f) else tint,
                    Offset(left + inset, (size.height - height) / 2f), Size(width - 2 * inset, height),
                    CornerRadius(3.dp.toPx()))
            }
        }
        // Overlay the header instead of inserting a row, so the bar never moves under the finger.
        segments.getOrNull(selected)?.let { part ->
            val percent = part.amount.toDouble() / total * 100.0
            val ratio = if (percent < .1) "<0.1%" else String.format(Locale.ROOT, "%.1f%%", percent)
            Row(Modifier.align(Alignment.BottomCenter).offset(y = (-32).dp)
                .wrapContentHeight(unbounded = true, align = Alignment.Bottom).testTag("usage-share-hint")
                .background(Color(0xff30293c), RoundedCornerShape(12.dp)).padding(horizontal = 10.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(7.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(9.dp).background(colors.modelTint(part.index), CircleShape))
                Column(Modifier.weight(1f, fill = false)) {
                    Text(part.provider, color = Color(0xffe1d9ea), fontSize = 11.sp, lineHeight = 14.sp,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(part.model, color = Color.White, fontWeight = FontWeight.Medium, fontSize = 13.sp,
                        lineHeight = 17.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Column(horizontalAlignment = Alignment.End) {
                    Text(formatTokenCount(part.amount), color = Color.White, fontSize = 13.sp, lineHeight = 17.sp)
                    Text(ratio, color = Color(0xffe1d9ea), fontSize = 11.sp, lineHeight = 14.sp)
                }
            }
        }
    }
}
