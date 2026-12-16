package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import app.daiyu.android.diagnostics.ChatGeometryTrace
import app.daiyu.android.diagnostics.RuntimeDiagnostics
import app.daiyu.android.ui.icons.DaiyuIcons
import app.daiyu.android.ui.screens.settings.settingsDisclosureRotation
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun ChildTaskFrame(modifier: Modifier = Modifier, spacing: Dp = 5.dp, content: @Composable ColumnScope.() -> Unit) {
    val colors = conversationColors()
    val shape = RoundedCornerShape(8.dp)
    Column(modifier.fillMaxWidth().clip(shape).background(colors.soft).border(1.dp, colors.line, shape)
        .padding(horizontal = 9.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(spacing), content = content)
}

@Composable
internal fun ChildTaskProgressContent(text: String?, status: String, tag: String, agentName: String) {
    val body = text ?: when (status) {
        "进行中" -> "正在处理任务…"
        "排队中" -> "等待开始任务"
        "已完成" -> "任务已完成，暂无结果正文"
        "状态未确认" -> "暂时无法确认任务状态"
        "失败" -> "任务未完成"
        "未执行" -> "任务未执行"
        else -> "暂无新的任务进度"
    }
    var opened by remember(tag) { mutableStateOf(false) }
    var truncated by remember(body) { mutableStateOf(false) }
    val click = if (truncated) Modifier.conversationClickable(onClickLabel = "查看${agentName}的任务内容") {
        opened = true
    } else Modifier
    BasicText(body, Modifier.fillMaxWidth().heightIn(min = 20.dp)
        .testTag("tool-child-progress:$tag").then(click),
        style = MiuixTheme.textStyles.footnote1.copy(color = conversationColors().text),
        maxLines = 6, overflow = TextOverflow.Ellipsis,
        onTextLayout = { truncated = it.hasVisualOverflow })
    // Observe the intent outside the overflow gate so a relayout is distinguishable from
    // disposal of the whole card. Only compare anonymous tokens across committed layouts.
    val trace = if (opened) {
        val row = LocalWorkflowDisclosureContext.current?.itemKey
        remember(tag) {
            if (RuntimeDiagnostics.enabled) RuntimeDiagnostics.ChildPreviewTrace(
                ChatGeometryTrace.replayOwnerId(row), tag.startsWith("receipt-")) else null
        }
    } else null
    if (trace != null) {
        val showing = truncated
        val revision = remember(body) { Any() }
        val previous = remember(trace) { java.util.concurrent.atomic.AtomicReference(revision) }
        DisposableEffect(trace) { onDispose { trace.dispose() } }
        SideEffect { trace.visibility(showing, previous.getAndSet(revision) !== revision) }
    }
    if (opened && truncated) CompositionLocalProvider(LocalToolOutputContext provides ToolOutputContext(agentName, status)) {
        ToolOutputDialog(ToolDisclosureUi(agentName, body), onDismiss = {
            trace?.dismiss(outside = false)
            opened = false
        }, titleOverride = agentName, plainText = true, onOutsideDismiss = {
            trace?.dismiss(outside = true)
            opened = false
        })
    }
}

@Composable
internal fun ChildTaskReceiptContent(details: ToolCategoryDetailsUi) {
    val rich = details.rich
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(7.dp)) {
        if (rich.bodyRestricted) {
            ChildTaskFrame { Text(rich.prose?.text ?: "任务暂不可查看", style = MiuixTheme.textStyles.footnote1) }
            return@Column
        }
        rich.entries.forEachIndexed { index, entry ->
            var expanded by rememberSaveable(index, entry.title) { mutableStateOf(false) }
            val visibility = remember(index, entry.title) { MutableTransitionState(expanded) }
            visibility.targetState = expanded
            val disclosure = rememberWorkflowDisclosureMotion("receipt:$index:${entry.title}", visibility)
            ChildTaskFrame(Modifier.testTag("tool-child-receipt:$index").then(disclosure.containerModifier), spacing = 0.dp) {
                val status = entry.fields.firstOrNull { it.label == "状态" }?.value ?: "状态未确认"
                Row(Modifier.fillMaxWidth().heightIn(min = 28.dp).testTag("tool-child-receipt-header:$index").then(disclosure.headerModifier)
                    .conversationClickable(onClickLabel = if (expanded) "收起子任务" else "展开子任务") {
                        disclosure.toggle(opening = !expanded); expanded = !expanded
                    }
                    .semantics { stateDescription = if (expanded) "已展开" else "已折叠" }, verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(entry.title, Modifier.weight(1f), style = MiuixTheme.textStyles.footnote1,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(status, style = MiuixTheme.textStyles.footnote1,
                        color = if (status in setOf("状态未确认", "失败", "未执行")) conversationColors().error else conversationColors().muted)
                    Icon(DaiyuIcons.ChevronDown, null, Modifier.size(14.dp)
                        .settingsDisclosureRotation(expanded, expandedDegrees = 180f).testTag("tool-child-receipt-arrow:$index"),
                        tint = conversationColors().muted)
                }
                WorkflowExpandableContent(visibility, disclosure, leadingSpace = 5.dp) {
                    ChildTaskProgressContent(entry.documents.firstOrNull()?.text, status, "receipt-$index", entry.title)
                }
            }
        }
        if (rich.entries.isEmpty()) rich.prose?.let { notice ->
            ChildTaskFrame { Text(notice.text, style = MiuixTheme.textStyles.footnote1, color = conversationColors().text) }
        }
    }
}
