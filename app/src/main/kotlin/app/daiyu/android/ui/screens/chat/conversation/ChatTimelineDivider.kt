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
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.daiyu.android.timeline.ChatTimelineEntry
import app.daiyu.android.timeline.CompressionActivity
import app.daiyu.android.ui.haptics.clickable
import kotlinx.coroutines.delay
import top.yukonga.miuix.kmp.basic.CircularProgressIndicator
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

// Use the same clear space before, between and after visible notices. A parent
// may already supply part (or all) of a gap, e.g. LazyColumn or the composer.
internal val TimelineNoticeGap = 18.dp

internal fun noticePadding(leadingGap: Dp, trailingGap: Dp, last: Boolean = true): PaddingValues {
    val gap = maxOf(TimelineNoticeGap, leadingGap, trailingGap)
    return PaddingValues(top = gap - leadingGap, bottom = if (last) gap - trailingGap else 0.dp)
}

// Keep the line, label, icon and progress indicator on one common center. Long
// progress labels can still grow; never clip them to a fixed height.
@Composable
private fun Modifier.noticeSlot() = heightIn(min = with(LocalDensity.current) {
    22.sp.toDp().coerceAtLeast(20.dp)
})

@Composable
internal fun TurnTimelineNotices(
    entries: List<ChatTimelineEntry>, trailingGap: Dp,
    active: List<CompressionActivity> = emptyList(),
    firstCompression: ChatTimelineEntry? = null, boundary: CompressionBoundaryTrace? = null,
) {
    if (active.isEmpty() && entries.none { it.showsDivider() }) return
    Column(Modifier.fillMaxWidth().padding(noticePadding(0.dp, trailingGap)),
        verticalArrangement = Arrangement.spacedBy(maxOf(TimelineNoticeGap, trailingGap))) {
        entries.forEach { entry ->
            key(entry.id) { ChatTimelineDivider(entry, boundary = if (entry === firstCompression) boundary else null) }
        }
        active.forEach { activity ->
            key(activity.id) { CompressionProgressNotice(activity) }
        }
    }
}

@Composable
internal fun CompressionProgressNotice(activity: CompressionActivity, modifier: Modifier = Modifier) {
    val status = if (activity.waiting) "等待压缩" else "正在压缩上下文"
    val label = "${activity.agentLabel} • $status"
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
        .padding(horizontal = 20.dp).noticeSlot(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center) {
        CircularProgressIndicator(size = 18.dp, strokeWidth = 2.dp)
        Text(label, Modifier.padding(start = 8.dp).boundaryPaint(activity.id, label), style = MiuixTheme.textStyles.body2,
            textAlign = TextAlign.Center, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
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
internal fun ChatTimelineDivider(entry: ChatTimelineEntry, padding: PaddingValues = PaddingValues(0.dp),
    boundary: CompressionBoundaryTrace? = null, nowMs: () -> Long = SystemClock::elapsedRealtime) {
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
        if (entry is ChatTimelineEntry.Compression) model?.displayLabel ?: "压缩模型：未记录" else "", padding, boundary)
}

@Composable
internal fun ChatCleanupDivider(id: String) {
    TimelineNotice("cleanup-warning:$id", "清理未确认", "运行清理结果未确认", true, false,
        { "回复已完成，但部分工具的资源释放尚未确认。无需重新发送消息。" })
}

@Composable
internal fun ChatFailureDivider(id: String, details: String) {
    TimelineNotice("request-error:$id", "请求失败", "错误详情", true, false,
        { app.daiyu.android.model.reconnect.reconnectErrorDetailsForDisplay(details) })
}

@Composable
private fun TimelineNotice(id: String, label: String, title: String, hasDetails: Boolean,
    compression: Boolean, summary: () -> String, compressorLabel: String = "", padding: PaddingValues = PaddingValues(0.dp),
    boundary: CompressionBoundaryTrace? = null) {
    var showDetails by remember(id) { mutableStateOf(false) }
    val openDetails: () -> Unit = { showDetails = true }
    val line = MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = .5f)
    val color = MiuixTheme.colorScheme.onSurfaceVariantSummary
    val traceOwner = remember(id) { app.daiyu.android.diagnostics.ChatGeometryTrace.newId() }
    val coordinates = remember(id) { arrayOfNulls<LayoutCoordinates>(1) }
    Row(Modifier.fillMaxWidth().onGloballyPositioned { coordinates[0] = it; boundary?.divider = it }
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
        }.testTag("timeline:$id").padding(padding).noticeSlot(),
        verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f).height(.5.dp).background(line).testTag("timeline-line-left:$id"))
        Row(Modifier.clip(RoundedCornerShape(8.dp)).then(if (!hasDetails) Modifier else Modifier.clickable(
            interactionSource = remember { MutableInteractionSource() }, indication = null, enabled = hasDetails, onClick = openDetails))
            .semantics { contentDescription = if (hasDetails) "$label. $title" else label }.padding(horizontal = 8.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically) {
            if (compression) {
                Icon(Icons.Rounded.AutoAwesome, null, Modifier.size(12.dp), tint = color)
                Spacer(Modifier.width(4.dp))
            }
            Text(label, Modifier.boundaryPaint(id, label, action = openDetails), style = MiuixTheme.textStyles.footnote2, color = color, maxLines = 1,
                overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
        }
        Box(Modifier.weight(1f).height(.5.dp).background(line).testTag("timeline-line-right:$id"))
    }
    if (showDetails && hasDetails) {
        TimelineDetailsSheet(summary(), { showDetails = false }, title, compressorLabel, noticeId = id)
    }
}
