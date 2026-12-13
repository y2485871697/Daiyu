package app.daiyu.android.ui.screens.chat.conversation

import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.offset
import app.daiyu.android.timeline.ChatTimelineEntry
import app.daiyu.android.timeline.CompressionActivity
import app.daiyu.android.ui.components.LocalConversationDrawerBounds
import kotlin.math.roundToInt
import app.daiyu.android.ui.haptics.clickable
import kotlinx.coroutines.delay
import top.yukonga.miuix.kmp.basic.CircularProgressIndicator
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun CompressionProgressNotice(activity: CompressionActivity, modifier: Modifier = Modifier,
    externalGapDelta: Dp = 0.dp) {
    val status = if (activity.waiting) "等待压缩" else "正在压缩上下文"
    val label = "${activity.agentLabel} • $status"
    // Keep stacked notices compact and only add the padding needed to balance the outside gaps.
    val top = (4.dp + externalGapDelta / 2f).coerceAtLeast(externalGapDelta.coerceAtLeast(0.dp))
    val bottom = top - externalGapDelta
    val trace = app.daiyu.android.diagnostics.ChatGeometryTrace
    val diagnostic = if (!trace.active) Modifier else {
        val owner = remember(activity.id) { trace.newId() }
        val coordinates = remember(activity.id) { arrayOfNulls<LayoutCoordinates>(1) }
        Modifier.onGloballyPositioned { coordinates[0] = it }.drawWithContent {
            drawContent()
            if (trace.active) {
                val placed = coordinates[0]?.takeIf { it.isAttached }
                val visible = placed?.boundsInWindow()
                trace.record("compression_progress_draw", "owner" to owner, "waiting" to activity.waiting,
                    "anchored" to (activity.anchor != null), "top_px" to placed?.positionInWindow()?.y,
                    "height_px" to size.height, "visible_top_px" to visible?.top, "visible_bottom_px" to visible?.bottom)
            }
        }
    }
    Row(modifier.fillMaxWidth().testTag("chat-context-compressing").then(diagnostic)
        .padding(start = 20.dp, end = 20.dp, top = top, bottom = bottom), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center) {
        CircularProgressIndicator(size = 18.dp, strokeWidth = 2.dp)
        Text(label, Modifier.padding(start = 8.dp), style = MiuixTheme.textStyles.body2,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
    }
}

internal fun formatReconnectElapsed(elapsedMs: Long): String {
    val seconds = elapsedMs.coerceAtLeast(0L) / 1000L
    val minutes = seconds / 60L
    val remainder = (seconds % 60L).toString().padStart(2, '0')
    return if (minutes < 60L) "$minutes:$remainder"
        else "${minutes / 60L}:${(minutes % 60L).toString().padStart(2, '0')}:$remainder"
}

internal fun reconnectLabel(status: String, elapsedMs: Long): String = when (status) {
    "running" -> "正在重连：${formatReconnectElapsed(elapsedMs)}"
    "succeeded" -> "已重连"
    "stopped" -> "已停止重连"
    else -> "重连失败"
}

internal fun ChatTimelineEntry.showsDivider(): Boolean = when (this) {
    is ChatTimelineEntry.Reconnect -> noticeVisible
    is ChatTimelineEntry.Compression -> !countIsPerCompression || messages > 0 || failure != null
    else -> true
}

@Composable
internal fun ChatTimelineDivider(entry: ChatTimelineEntry, trailingGap: Dp = 0.dp,
    nowMs: () -> Long = SystemClock::elapsedRealtime) {
    if (!entry.showsDivider()) return
    val supplied = (entry as? ChatTimelineEntry.Reconnect)?.elapsedMs ?: 0L
    var elapsed by remember(entry.id) { mutableLongStateOf(supplied) }
    val status = (entry as? ChatTimelineEntry.Reconnect)?.status
    LaunchedEffect(entry.id, status, supplied) {
        elapsed = if (status == "running") maxOf(elapsed, supplied) else supplied
        if (status == "running") {
            val base = elapsed
            val started = nowMs()
            while (true) {
                delay(1000)
                val delta = (nowMs() - started).coerceAtLeast(0)
                elapsed = maxOf(elapsed, base + delta.coerceAtMost(Long.MAX_VALUE - base))
            }
        }
    }
    val label = when (entry) {
        is ChatTimelineEntry.Compression -> when {
            entry.failure != null -> "${entry.agentLabel} · 压缩失败"
            entry.countIsPerCompression -> "${entry.agentLabel} · 已压缩 ${entry.messages} 条消息"
            else -> "${entry.agentLabel} · 压缩完成"
        }
        is ChatTimelineEntry.Reconnect -> reconnectLabel(entry.status, elapsed)
        is ChatTimelineEntry.ContextLimit -> "上下文超限"
        is ChatTimelineEntry.Stopped -> "已停止"
    }
    val hasDetails = entry !is ChatTimelineEntry.ContextLimit && entry !is ChatTimelineEntry.Stopped
    val title = if (entry is ChatTimelineEntry.Compression && entry.failure == null) "压缩摘要" else "错误详情"
    val summary = {
        when (entry) {
            is ChatTimelineEntry.Compression -> entry.failure ?: entry.summary
            is ChatTimelineEntry.ContextLimit, is ChatTimelineEntry.Stopped -> ""
            is ChatTimelineEntry.Reconnect -> {
                val legacy = app.daiyu.android.domain.ModelFailure.entries.firstOrNull { it.name == entry.reason }
                app.daiyu.android.model.reconnect.reconnectErrorDetailsForDisplay(
                    legacy?.let { app.daiyu.android.model.reconnect.reconnectErrorDetails(it) } ?: entry.reason)
            }
        }
    }
    val model = (entry as? ChatTimelineEntry.Compression)?.model
    TimelineNotice(entry.id, label, title, hasDetails, entry is ChatTimelineEntry.Compression, summary,
        if (entry is ChatTimelineEntry.Compression) model?.displayLabel ?: "压缩模型：未记录" else "", trailingGap)
}

@Composable
internal fun ChatFailureDivider(id: String, details: String) {
    TimelineNotice("request-error:$id", "请求失败", "错误详情", true, false,
        { app.daiyu.android.model.reconnect.reconnectErrorDetailsForDisplay(details) },
        centerOutsideDrawer = true)
}

@Composable
private fun TimelineNotice(id: String, label: String, title: String, hasDetails: Boolean,
    compression: Boolean, summary: () -> String, compressorLabel: String = "", trailingGap: Dp = 0.dp,
    centerOutsideDrawer: Boolean = false) {
    var showDetails by remember(id) { mutableStateOf(false) }
    val line = MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = .5f)
    val color = MiuixTheme.colorScheme.onSurfaceVariantSummary
    val traceOwner = remember(id) { app.daiyu.android.diagnostics.ChatGeometryTrace.newId() }
    val coordinates = remember(id) { arrayOfNulls<LayoutCoordinates>(1) }
    val drawer = if (centerOutsideDrawer) LocalConversationDrawerBounds.current else null
    val visibleWidth = if (drawer == null) Modifier else {
        var rowLeft by remember(id) { mutableFloatStateOf(Float.NaN) }
        // Measure the two lines at equal widths inside the uncovered portion of this row.
        // Read the drawer bounds during layout so swiping it doesn't recompose the chat.
        Modifier.onGloballyPositioned { rowLeft = it.positionInRoot().x }.layout { measurable, constraints ->
            val bounds = drawer.value
            val covered = if (bounds.width <= 0f || !rowLeft.isFinite() || !constraints.hasBoundedWidth) 0
                else (if (layoutDirection == LayoutDirection.Ltr) bounds.right - rowLeft
                    else rowLeft + constraints.maxWidth - bounds.left).roundToInt().coerceIn(0, constraints.maxWidth)
            val placeable = measurable.measure(constraints.offset(horizontal = -covered))
            layout(placeable.width + covered, placeable.height) { placeable.placeRelative(covered, 0) }
        }
    }
    // The following list spacing (or composer clearance) is already outside this row.
    // Rebalance it without shrinking the existing gap or moving the click target independently.
    val bottom = (10.dp - trailingGap / 2f).coerceAtLeast(0.dp)
    val top = bottom + trailingGap
    Row(Modifier.fillMaxWidth().onGloballyPositioned { coordinates[0] = it }
        .drawWithContent {
            drawContent()
            if (app.daiyu.android.diagnostics.ChatGeometryTrace.active) {
                val placed = coordinates[0]?.takeIf { it.isAttached }
                app.daiyu.android.diagnostics.ChatGeometryTrace.record("timeline_notice_draw",
                    "owner" to traceOwner, "compression" to compression, "details" to hasDetails,
                    "top_px" to placed?.positionInWindow()?.y, "height_px" to size.height,
                    "visible_top_px" to placed?.boundsInWindow()?.top,
                    "visible_bottom_px" to placed?.boundsInWindow()?.bottom)
            }
        }.testTag("timeline:$id").padding(top = top, bottom = bottom).then(visibleWidth),
        verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f).height(.5.dp).background(line).testTag("timeline-line-left:$id"))
        Row(Modifier.clip(RoundedCornerShape(8.dp)).then(if (!hasDetails) Modifier else Modifier.clickable(
            interactionSource = remember { MutableInteractionSource() }, indication = null, enabled = hasDetails, onClick = { showDetails = true }))
            .semantics { contentDescription = if (hasDetails) "$label. $title" else label }.padding(horizontal = if (centerOutsideDrawer) 4.dp else 8.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically) {
            if (compression) {
                Icon(Icons.Rounded.AutoAwesome, null, Modifier.size(12.dp), tint = color)
                Spacer(Modifier.width(4.dp))
            }
            Text(label, style = MiuixTheme.textStyles.footnote2, color = color, maxLines = 1,
                overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
        }
        Box(Modifier.weight(1f).height(.5.dp).background(line).testTag("timeline-line-right:$id"))
    }
    if (showDetails && hasDetails) {
        TimelineDetailsSheet(summary(), { showDetails = false }, title, compressorLabel)
    }
}
