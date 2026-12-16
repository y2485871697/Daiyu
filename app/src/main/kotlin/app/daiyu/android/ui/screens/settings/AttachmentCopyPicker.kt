package app.daiyu.android.ui.screens.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.daiyu.android.attachments.AttachmentCopy
import app.daiyu.android.spacemanagement.Space
import app.daiyu.android.spacemanagement.UsageSnapshot
import app.daiyu.android.spacemanagement.storageSize
import app.daiyu.android.ui.app.DaiyuPalette
import app.daiyu.android.ui.components.WithoutPressRipple
import app.daiyu.android.ui.components.settingsOptionCardSurface
import app.daiyu.android.ui.haptics.toggleable
import app.daiyu.android.ui.icons.DaiyuIcon
import app.daiyu.android.ui.icons.DaiyuIcons
import app.daiyu.android.ui.screens.chat.conversation.ChatSelectionSheet
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun StorageCheck(checked: Boolean, partial: Boolean = false) {
    val shape = RoundedCornerShape(8.dp)
    val tint = DaiyuPalette.switchTrack
    Box(Modifier.size(22.dp).then(if (checked || partial) Modifier.background(tint, shape)
        else Modifier.border(1.5.dp, MiuixTheme.colorScheme.onSurfaceVariantSummary, shape)),
        contentAlignment = Alignment.Center) {
        if (partial) Box(Modifier.size(12.dp, 2.dp).background(Color.White))
        else if (checked) DaiyuIcon(DaiyuIcons.Check, null, tint = Color.White, size = 17.dp)
    }
}

@Composable
internal fun CopySuggestion(data: UsageSnapshot, chosen: Set<AttachmentCopy>,
    select: (Set<AttachmentCopy>) -> Unit, open: () -> Unit) {
    val enabled = data.copies.isNotEmpty()
    val all = enabled && chosen.size == data.copies.size
    val partial = !all && chosen.isNotEmpty()
    val muted = MiuixTheme.colorScheme.onSurfaceVariantSummary
    Row(Modifier.fillMaxWidth().alpha(if (enabled) 1f else .68f), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.width(48.dp).heightIn(min = 55.dp).testTag("storage-check:COPIES")
            .semantics { contentDescription = "全选附件副本"; if (partial) stateDescription = "已选 ${chosen.size} 个" }
            .toggleable(all, enabled, Role.Checkbox, null, null) { select(if (it) data.copies.toSet() else emptySet()) },
            contentAlignment = Alignment.Center) { StorageCheck(all, partial) }
        Row(Modifier.weight(1f).testTag("storage-copy-picker").spaceTap(enabled, open)
            .heightIn(min = 55.dp).padding(start = 0.dp, end = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(Space.COPIES.title, Modifier.weight(1f), fontSize = 15.sp)
            DaiyuIcon(DaiyuIcons.ChevronRight, null, tint = muted, size = 18.dp)
            Spacer(Modifier.width(6.dp))
            Text(storageSize(data.copyBytes), fontSize = 14.sp, color = muted)
        }
    }
}

private fun AttachmentCopy.group(): String = when {
    mime.startsWith("image/") -> "图片"
    mime.startsWith("video/") || mime.startsWith("audio/") -> "音视频"
    name.substringAfterLast('.', "").lowercase() in setOf("zip", "rar", "7z", "tar", "gz", "xz", "bz2") -> "压缩包"
    mime.startsWith("text/") || name.substringAfterLast('.', "").lowercase() in
        setOf("pdf", "doc", "docx", "ppt", "pptx", "xls", "xlsx", "csv", "txt", "md", "epub") -> "文档"
    else -> "其他"
}

@Composable
internal fun CopyLine(copy: AttachmentCopy, checked: Boolean? = null, toggle: (Boolean) -> Unit = {}) {
    val date = remember(copy.content.modified) {
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT).format(Date(copy.content.modified))
    }
    val muted = MiuixTheme.colorScheme.onSurfaceVariantSummary
    Row(Modifier.fillMaxWidth().then(if (checked == null) Modifier else Modifier
        .testTag("storage-copy:${copy.id}").toggleable(checked, role = Role.Checkbox,
            interactionSource = null, indication = null, onValueChange = toggle))
        .heightIn(min = 60.dp).padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        if (checked != null) StorageCheck(checked)
        Column(Modifier.weight(1f)) {
            Text(copy.name, fontSize = 15.sp)
            Text("$date · ${copy.id.take(8)}", fontSize = 12.sp, color = muted)
        }
        Text(storageSize(copy.bytes), fontSize = 14.sp, color = muted)
    }
}

@Composable
internal fun CopyPicker(copies: List<AttachmentCopy>, chosen: Set<AttachmentCopy>, cancel: () -> Unit,
    apply: (Set<AttachmentCopy>) -> Unit) {
    var draft by remember(copies, chosen) { mutableStateOf(chosen) }
    var query by remember { mutableStateOf("") }
    var category by remember { mutableStateOf("全部") }
    var sort by remember { mutableIntStateOf(0) }
    val orders = listOf("从大到小", "从小到大", "最近导入", "最早导入")
    val shown = remember(copies, query, category, sort) {
        val rows = copies.filter { it.name.contains(query.trim(), ignoreCase = true) &&
            (category == "全部" || it.group() == category) }
        when (sort) {
            1 -> rows.asReversed()
            2 -> rows.sortedByDescending { it.content.modified }
            3 -> rows.sortedBy { it.content.modified }
            else -> rows
        }
    }
    val all = shown.isNotEmpty() && draft.containsAll(shown)
    val muted = MiuixTheme.colorScheme.onSurfaceVariantSummary
    val tint = DaiyuPalette.switchTrack
    ChatSelectionSheet(Space.COPIES.title, onDismiss = cancel, showCloseButton = false, titleFontSize = 20.sp,
        titleTextAlign = TextAlign.Start, titleEnd = {
            Text("已选 ${draft.size} 个 · ${storageSize(draft.sumOf { it.bytes })}", fontSize = 13.sp, color = muted)
        }, footer = {
            WithoutPressRipple {
                Action("取消", false, action = cancel)
                Action("完成", true) { apply(draft) }
            }
        }) {
        WithoutPressRipple {
            Column(Modifier.fillMaxWidth().testTag("storage-panel:COPIES")) {
                ProviderSearch(query, { query = it }, "搜索附件名称", "storage-copy-search", inset = 0.dp, inSheet = true)
                Row(Modifier.horizontalScroll(rememberScrollState()).padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (label in listOf("全部", "文档", "图片", "音视频", "压缩包", "其他")) {
                        val active = category == label
                        Text(label, Modifier.background(tint.copy(alpha = if (active) .20f else .06f), RoundedCornerShape(15.dp))
                            .spaceTap { category = label }.padding(horizontal = 11.dp, vertical = 7.dp),
                            fontSize = 13.sp, color = if (active) tint else muted)
                    }
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(if (all) "取消全选" else if (shown.size == copies.size) "全选" else "全选当前结果",
                        Modifier.spaceTap(shown.isNotEmpty()) {
                            draft = if (all) draft - shown.toSet() else draft + shown
                        }.padding(vertical = 12.dp), fontSize = 14.sp, color = tint)
                    Spacer(Modifier.weight(1f))
                    Row(Modifier.spaceTap { sort = (sort + 1) % orders.size }.padding(vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(orders[sort], fontSize = 13.sp, color = muted)
                        DaiyuIcon(DaiyuIcons.ChevronDown, null, tint = muted, size = 16.dp)
                    }
                }
                LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false).settingsOptionCardSurface()) {
                    if (shown.isEmpty()) item { Text(if (copies.isEmpty()) "暂无附件副本" else "没有匹配的附件",
                        Modifier.fillMaxWidth().padding(20.dp), fontSize = 14.sp, color = muted, textAlign = TextAlign.Center) }
                    items(shown, key = { it.id }) { copy ->
                        CopyLine(copy, copy in draft) { draft = if (it) draft + copy else draft - copy }
                    }
                }
            }
        }
    }
}
