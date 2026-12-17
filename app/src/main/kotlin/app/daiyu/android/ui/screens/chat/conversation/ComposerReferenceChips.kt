package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import kotlinx.coroutines.launch
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import app.daiyu.android.diagnostics.RuntimeDiagnostics
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.key
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.FormatQuote
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.daiyu.android.ui.icons.DaiyuIcons
import top.yukonga.miuix.kmp.basic.Text

@Composable
internal fun ComposerReferenceChips(references: List<ComposerReferences.Reference>, enabled: Boolean, visualEnabled: Boolean = enabled,
    owner: String = "reference-chips", revision: Long = 0,
    imageLoader: MessageImageLoader? = null, quoteImage: (String) -> MessageImageUi? = { null },
    onRemove: (ComposerReferences.Reference) -> Unit) {
    ObserveComposerAttachmentVisual(references)
    val published = remember(owner) { arrayOf<List<ComposerReferences.Reference>?>(null) }
    SideEffect {
        if (published[0] != references) {
            RuntimeDiagnostics.composerAttachments(RuntimeDiagnostics.AttachmentKind.REFERENCE,
                RuntimeDiagnostics.AttachmentPhase.PUBLISHED, owner, revision,
                before = published[0].orEmpty().map { it.serialized }, after = references.map { it.serialized },
                visible = references.isNotEmpty())
            published[0] = references
        }
    }
    if (references.isEmpty()) return
    val colors = chatChromeColors()
    val scroll = rememberScrollState()
    val quoteCount = references.count { it.quote != null }
    androidx.compose.runtime.LaunchedEffect(owner, quoteCount) {
        if (quoteCount > 0 && references.last().quote != null) scroll.scrollTo(scroll.maxValue)
    }
    Row(Modifier.fillMaxWidth().testTag("chat-reference-chips").padding(horizontal = 13.dp, vertical = 6.dp)
        .horizontalScroll(scroll), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        references.forEachIndexed { index, reference ->
            key(reference.line, reference.serialized) {
                Row(Modifier.testTag("chat-reference:$index").widthIn(max = 220.dp)
                    .background(colors.accent.copy(alpha = .08f), RoundedCornerShape(10.dp))
                    .padding(start = 8.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    val quote = reference.quote
                    val image = if (quote != null && 'i' in quote.extras) quote.source?.let(quoteImage) else null
                    if (image != null && imageLoader != null) {
                        Box(Modifier.size(24.dp).clip(RoundedCornerShape(4.dp)).testTag("chat-quote-image:$index")) {
                            ComposerEditImageThumbnail(image, 1, imageLoader)
                        }
                    } else Icon(when (reference.kind) {
                        "消息" -> Icons.Rounded.FormatQuote
                        "目录" -> DaiyuIcons.Folder
                        "会话" -> DaiyuIcons.Context
                        else -> DaiyuIcons.File
                    },
                        null, Modifier.size(14.dp), tint = colors.accent)
                    Text("${reference.kind} · ${reference.label}", Modifier.weight(1f, fill = false),
                        fontSize = 10.sp, lineHeight = 14.sp, color = colors.text,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (reference.details?.startsWith("已导入 · ") == true && reference.value.contains("/导入文件/")) {
                        val context = androidx.compose.ui.platform.LocalContext.current.applicationContext
                        val scope = androidx.compose.runtime.rememberCoroutineScope()
                        val kept = remember { androidx.compose.runtime.mutableStateOf(false) }
                        Text(if (kept.value) "已保留" else "保留", Modifier.clickable(enabled = enabled && !kept.value) {
                            scope.launch {
                                val saved = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                    runCatching { app.daiyu.android.attachments.WorkspaceImports(context.filesDir).keep(reference.value) }
                                        .getOrDefault(false)
                                }
                                kept.value = saved
                                android.widget.Toast.makeText(context, if (saved) "已保留，删除会话不会清理此文件" else "文件已保留或不可用",
                                    android.widget.Toast.LENGTH_SHORT).show()
                            }
                        }.padding(4.dp), fontSize = 11.sp, color = colors.accent)
                    }
                    ChatIconButton(DaiyuIcons.Close, "移除${reference.kind}引用：${reference.label}", { onRemove(reference) },
                        Modifier.size(22.dp).testTag("chat-reference-remove:$index"), enabled = enabled, visualEnabled = visualEnabled,
                        iconSize = 11.dp, tint = colors.muted)
                }
            }
        }
    }
}
