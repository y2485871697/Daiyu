package app.daiyu.android.ui.screens.chat.context

import app.daiyu.android.ui.app.DaiyuPalette
import androidx.compose.foundation.background
import app.daiyu.android.ui.haptics.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import app.daiyu.android.ui.haptics.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import app.daiyu.android.ui.haptics.material.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.daiyu.android.model.ProviderProtocol
import app.daiyu.android.context.ContextManagementOperation
import app.daiyu.android.context.SummaryPriority
import app.daiyu.android.ui.components.UsageBody as Text
import app.daiyu.android.ui.components.UsageGlassDialog
import app.daiyu.android.ui.components.CompressionProtocolHelp
import app.daiyu.android.ui.icons.DaiyuIcons
import app.daiyu.android.ui.screens.assistants.AssistantPreviewButton
import app.daiyu.android.ui.screens.assistants.AssistantPreviewSwitch
import app.daiyu.android.ui.screens.assistants.assistantPreviewPalette

internal data class CompressionDialogDraft(
    val customModel: Boolean,
    val modelLabel: String?,
    val modelKey: String?,
    val protocol: ProviderProtocol,
    val priorities: List<SummaryPriority> = emptyList(),
)

@Composable
internal fun CompressionConversationDialog(
    draft: CompressionDialogDraft?,
    onChange: (CompressionDialogDraft) -> Unit,
    onChooseModel: () -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    enabled: Boolean = true,
    notice: String? = null,
    requiresRefresh: Boolean = false,
    onRefresh: () -> Unit = {},
    operation: ContextManagementOperation? = null,
    onImportQueue: (() -> Unit)? = null,
) {
    val colors = assistantPreviewPalette()
    var showHelp by remember { mutableStateOf(false) }
    UsageGlassDialog(title = "压缩会话", onDismiss = onDismiss) {
        LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false).heightIn(max = 430.dp)
            .testTag(if (draft != null) "context-management" else "context-management-unavailable"), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (draft != null) {
                item("custom-model") {
                    Row(Modifier.fillMaxWidth().heightIn(min = 44.dp),
                        horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("自定义压缩模型", fontSize = 14.sp)
                        AssistantPreviewSwitch(draft.customModel, enabled, "",
                            Modifier.testTag("compression-dialog-custom").semantics { contentDescription = "自定义压缩模型" },
                            onToggle = { onChange(draft.copy(customModel = it)) })
                    }
                }
                if (draft.customModel) item("model") {
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("compression-dialog-model")
                        .clip(RoundedCornerShape(12.dp)).background(colors.fieldBackground)
                        .clickable(enabled = enabled, interactionSource = remember { MutableInteractionSource() }, indication = null,
                            onClick = onChooseModel).padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(draft.modelLabel ?: "选择模型", Modifier.weight(1f), fontSize = 14.sp,
                            maxLines = 2)
                        Icon(DaiyuIcons.ChevronRight, null, Modifier.size(18.dp), tint = colors.muted)
                    }
                }
                if (draft.customModel && onImportQueue != null) item("import-queue") {
                    AssistantPreviewButton("从设置导入模型优先级", onImportQueue,
                        Modifier.fillMaxWidth().testTag("compression-dialog-import"), enabled = enabled)
                }
                if (draft.customModel && draft.priorities.isNotEmpty()) {
                    items(draft.priorities.size) { index ->
                        val model = draft.priorities[index]
                        val protocol = when (model.endpoint) {
                            ProviderProtocol.CHAT_COMPLETIONS -> " · Chat Completions"
                            ProviderProtocol.RESPONSES -> " · Responses"
                            else -> ""
                        }
                        Text("${index + 1}. ${model.provider} / ${model.name}$protocol", fontSize = 13.sp)
                    }
                }
                if (draft.customModel && draft.priorities.isEmpty()) item("protocol-title") {
                    Text("请求接口", modifier = Modifier.padding(top = 6.dp), fontSize = 14.sp)
                }
                if (draft.customModel && draft.priorities.isEmpty()) item("protocols") {
                    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(colors.soft)) {
                        listOf(ProviderProtocol.CHAT_COMPLETIONS to "Chat Completions API",
                            ProviderProtocol.RESPONSES to "Responses API").forEach { (protocol, label) ->
                            val selected = draft.protocol == protocol
                            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                .testTag("compression-dialog-api:${protocol.wireName}")
                                .background(if (selected) colors.fieldBackground else Color.Transparent)
                                .selectable(selected, enabled = enabled, role = Role.RadioButton,
                                    interactionSource = remember { MutableInteractionSource() }, indication = null,
                                    onClick = { onChange(draft.copy(protocol = protocol)) })
                                .padding(start = 14.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
                                verticalAlignment = Alignment.CenterVertically) {
                                Text(label, Modifier.weight(1f), fontSize = 14.sp)
                                RadioButton(selected, onClick = null, colors = RadioButtonDefaults.colors(
                                    selectedColor = DaiyuPalette.selectionAccent, unselectedColor = colors.muted))
                            }
                        }
                    }
                }
            }
            if (notice != null) item("notice") {
                Text(notice, Modifier.testTag("context-notice"), color = colors.muted, fontSize = 12.sp)
            }
            if (requiresRefresh) item("refresh") {
                AssistantPreviewButton("刷新后重新选择", onRefresh,
                    Modifier.fillMaxWidth().testTag("compression-dialog-refresh"), enabled = operation == null)
            }
            if (draft != null && draft.customModel && draft.priorities.isEmpty()) item("help") {
                CompressionProtocolHelp(expanded = showHelp, onToggle = { showHelp = !showHelp },
                    tag = "compression-dialog-help")
            }
        }
        Row(Modifier.fillMaxWidth().padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            AssistantPreviewButton("取消", onDismiss, Modifier.weight(1f).testTag("context-close"))
            if (draft != null) AssistantPreviewButton("确定", onConfirm, Modifier.weight(1f).testTag("context-compress"),
                primary = true, enabled = enabled && !requiresRefresh && operation == null)
        }
    }
}
