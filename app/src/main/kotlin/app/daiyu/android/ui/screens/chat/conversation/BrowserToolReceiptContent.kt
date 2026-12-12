package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun BrowserToolReceiptContent(receipt: BrowserToolReceipt) {
    when (receipt) {
        is BrowserToolReceipt.Navigation -> BrowserToolText(receipt.document)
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
    val canOpen = text.isNotBlank() && (preview.truncated || overflows)
    val click = if (canOpen) Modifier.conversationClickable(onClickLabel = "查看完整${document.title}") { opened = true }
        else Modifier
    Box(toolDocumentFrame().testTag("browser-tool-frame:${document.title}").then(click)) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(if (text.isBlank()) "本次未返回正文" else preview.text,
                Modifier.fillMaxWidth().testTag("browser-tool-preview:${document.title}"),
                style = MiuixTheme.textStyles.footnote1.copy(fontSize = 13.sp, lineHeight = 20.sp,
                    fontFamily = if (document.code) FontFamily.Monospace else FontFamily.Default),
                maxLines = 3, overflow = TextOverflow.Ellipsis,
                onTextLayout = { overflows = it.hasVisualOverflow || (it.lineCount > 0 && it.isLineEllipsized(it.lineCount - 1)) },
                color = if (text.isBlank()) colors.muted else colors.text)
            if (moreAvailable) {
                Text("仍有后续内容", style = MiuixTheme.textStyles.footnote1.copy(fontSize = 12.sp, lineHeight = 18.sp), color = colors.muted)
            }
        }
    }
    if (opened) ToolOutputDialog(document, onDismiss = { opened = false },
        titleOverride = document.title.takeIf { it.isNotBlank() }, plainText = !document.code)
}
