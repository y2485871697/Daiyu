package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun BrowserToolReceiptContent(receipt: BrowserToolReceipt) {
    when (receipt) {
        is BrowserToolReceipt.Navigation -> {
            var opened by remember(receipt.details) { mutableStateOf(false) }
            val colors = conversationColors()
            Column(Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("browser-tool-page")
                .conversationClickable(onClickLabel = "查看页面信息") { opened = true },
                verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterVertically)) {
                Text(receipt.title ?: receipt.site, Modifier.fillMaxWidth(),
                    style = MiuixTheme.textStyles.footnote1.copy(fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium),
                    maxLines = 2, overflow = TextOverflow.Ellipsis, color = colors.text)
                Text(if (receipt.title == null) "查看页面信息" else "${receipt.site} · 页面信息", Modifier.fillMaxWidth(),
                    style = MiuixTheme.textStyles.footnote1.copy(fontSize = 12.sp, lineHeight = 18.sp),
                    maxLines = 1, overflow = TextOverflow.Ellipsis, color = colors.muted)
            }
            if (opened) ToolOutputDialog(receipt.details, onDismiss = { opened = false }, titleOverride = "页面信息", plainText = true)
        }
        is BrowserToolReceipt.Body -> BrowserToolText(receipt.document, receipt.moreAvailable)
    }
}

@Composable
internal fun BrowserToolText(document: ToolDisclosureUi, moreAvailable: Boolean = false) {
    val colors = conversationColors()
    val text = document.text
    var opened by remember(document) { mutableStateOf(false) }
    var overflows by remember(text) { mutableStateOf(false) }
    val preview = remember(text) { toolOutputPreview(text) }
    val canOpen = preview.truncated || overflows
    val viewLabel = if (document.title == "网页正文") "查看本次正文" else "查看详情"
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(if (text.isBlank()) "本次未返回正文" else preview.text,
            Modifier.fillMaxWidth().testTag("browser-tool-preview:${document.title}"),
            style = MiuixTheme.textStyles.footnote1.copy(fontSize = 14.sp, lineHeight = 21.sp),
            maxLines = 3, overflow = TextOverflow.Ellipsis,
            onTextLayout = { overflows = it.hasVisualOverflow }, color = if (text.isBlank()) colors.muted else colors.text)
        if (moreAvailable) {
            Text("仍有后续内容", style = MiuixTheme.textStyles.footnote1.copy(fontSize = 12.sp, lineHeight = 18.sp), color = colors.muted)
        }
        if (canOpen) ConversationTextButton(viewLabel, onClick = { opened = true })
    }
    if (opened) ToolOutputDialog(document, onDismiss = { opened = false }, titleOverride = document.title, plainText = true)
}
