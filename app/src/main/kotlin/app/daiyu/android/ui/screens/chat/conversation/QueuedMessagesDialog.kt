package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.daiyu.android.ui.screens.assistants.AssistantPreviewButton
import app.daiyu.android.ui.screens.assistants.AssistantPreviewDialog
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun QueuedMessagesDialog(messages: List<QueuedMessageUi>, onCancel: (String) -> Unit,
    onDismiss: () -> Unit) {
    val colors = MiuixTheme.colorScheme
    val actions = app.daiyu.android.ui.app.resolveAppearanceActions(app.daiyu.android.ui.app.LocalAppearanceDark.current)
    AssistantPreviewDialog(true, "排队消息", onDismiss, showCloseButton = false, footer = {
        AssistantPreviewButton("完成", onDismiss, Modifier.weight(1f).testTag("queued-messages-done"), primary = true)
    }) {
        LazyColumn(Modifier.fillMaxWidth().weight(1f).testTag("queued-messages-list"),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (messages.isEmpty()) item {
                Box(Modifier.fillParentMaxSize(), contentAlignment = Alignment.Center) {
                    Text("暂无排队消息", color = colors.onSurfaceVariantSummary,
                        style = MiuixTheme.textStyles.body2, textAlign = TextAlign.Center)
                }
            }
            items(messages, key = { it.id }) { message ->
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
                    .background(colors.surfaceContainerHighest).testTag("queued-message:${message.id}").padding(12.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (message.text.isNotBlank()) Text(message.text, color = colors.onSurface,
                            style = MiuixTheme.textStyles.body2, maxLines = 6, overflow = TextOverflow.Ellipsis)
                        message.attachments.forEach { label ->
                            Text(label, Modifier.clip(RoundedCornerShape(8.dp)).background(actions.secondaryContainer)
                                .padding(horizontal = 8.dp, vertical = 5.dp), color = actions.onSecondary,
                                style = MiuixTheme.textStyles.footnote1, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                        message.status?.let { status ->
                            Text(status, color = colors.onSurfaceVariantSummary, style = MiuixTheme.textStyles.footnote1)
                        }
                    }
                    ComposerHeaderButton("取消", "queued-message-cancel:${message.id}", message.cancellable) { onCancel(message.id) }
                }
            }
        }
    }
}
