package app.daiyu.android.ui.screens.settings

import androidx.compose.foundation.border
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.daiyu.android.spacemanagement.*
import app.daiyu.android.ui.app.DaiyuPalette
import app.daiyu.android.ui.components.UsageDivider
import app.daiyu.android.ui.components.WithoutPressRipple
import app.daiyu.android.ui.components.settingsOptionCardSurface
import app.daiyu.android.ui.haptics.selectable
import app.daiyu.android.ui.haptics.toggleable
import app.daiyu.android.ui.icons.DaiyuIcon
import app.daiyu.android.ui.icons.DaiyuIcons
import app.daiyu.android.ui.screens.chat.conversation.ChatSelectionSheet
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun StorageSheet(panel: StoragePanel, data: UsageSnapshot?, detail: Space, order: Int, days: Int,
    chosen: Set<Reclaim>, dismiss: () -> Unit, change: (StoragePanel) -> Unit, select: (Set<Reclaim>) -> Unit,
    sort: (Int) -> Unit, period: (Int) -> Unit, confirm: () -> Unit) {
    val bytes = chosen.sumOf { data?.suggestions?.get(it) ?: 0L }
    val title = if (panel == StoragePanel.DETAIL) detail.title else panel.title
    ChatSelectionSheet(title, onDismiss = dismiss, showCloseButton = false, titleFontSize = 20.sp,
        titleTextAlign = TextAlign.Start, titleEnd = {
            if (panel == StoragePanel.REVIEW) Text("已选 ${storageSize(bytes)}", fontSize = 15.sp,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
        }, footer = {
            WithoutPressRipple {
                when (panel) {
                    StoragePanel.REVIEW -> {
                        Action("取消", false, action = dismiss)
                        Action("预览清理", true, bytes > 0) { change(StoragePanel.CONFIRM) }
                    }
                    StoragePanel.CONFIRM -> {
                        Action("重新选择", false) { change(StoragePanel.REVIEW) }
                        Action("确认", true, bytes > 0, confirm)
                    }
                    else -> Unit
                }
            }
        }) {
        key(panel) {
            WithoutPressRipple {
                if (panel == StoragePanel.CONFIRM && data != null) {
                    LazyColumn(Modifier.fillMaxWidth().testTag("storage-panel:CONFIRM")) {
                        item {
                            Details(listOf("当前占用" to data.total, "预计释放" to bytes,
                                "预计剩余占用" to (data.total - bytes).coerceAtLeast(0L)))
                            Spacer(Modifier.height(12.dp))
                            if (chosen.isNotEmpty()) Details(chosen.map { it.title to data.suggestions.getValue(it) })
                        }
                    }
                } else Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).testTag("storage-panel:${panel.name}"),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    when (panel) {
                        StoragePanel.DAYS -> Options(StorageCaches.days.map { "$it 天" }, StorageCaches.days.indexOf(days)) {
                            period(StorageCaches.days[it])
                        }
                        StoragePanel.SORT -> Options(orderLabels, order, sort)
                        StoragePanel.STATS -> if (data != null) {
                            Details(listOf("系统显示" to data.system, "目录扫描" to data.total,
                                "额外占用" to data.system?.let { (data.total - it).coerceAtLeast(0L) }))
                            if (data.partial) {
                                val missing = data.incomplete.joinToString("、") { it.title }
                                Text(if (missing.isEmpty()) "统计未完成" else "未完整统计：$missing", fontSize = 15.sp)
                            }
                        }
                        StoragePanel.DETAIL -> if (data != null) {
                            Text(storageSize(data.sizes.getValue(detail)), fontSize = 32.sp, fontWeight = FontWeight.SemiBold)
                            Details(data.parts.getValue(detail).toList().sortedByDescending { it.second })
                        }
                        StoragePanel.REVIEW -> if (data != null) {
                            Column(Modifier.fillMaxWidth().settingsOptionCardSurface()) {
                                Reclaim.entries.forEachIndexed { index, kind ->
                                    if (index > 0) UsageDivider()
                                    val checked = kind in chosen
                                    val value = data.suggestions.getValue(kind)
                                    val enabled = data.selectable(kind)
                                    val status = when {
                                        kind == Reclaim.DELIVERY -> null
                                        data.linux != null -> data.linux.blocked
                                        data.sizes.getValue(Space.LINUX) == 0L -> "未安装"
                                        else -> data.linuxError ?: "未统计"
                                    }
                                    Row(Modifier.fillMaxWidth().testTag("storage-check:${kind.name}")
                                        .toggleable(checked, enabled = enabled, role = Role.Checkbox,
                                            interactionSource = null, indication = null) {
                                            select(if (it) chosen + kind else chosen - kind)
                                        }.alpha(if (!enabled) .68f else 1f).heightIn(min = 55.dp).padding(horizontal = 14.dp),
                                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                        StorageCheck(checked)
                                        Text(kind.title, Modifier.weight(1f), fontSize = 15.sp)
                                        Column(horizontalAlignment = Alignment.End) {
                                            val muted = MiuixTheme.colorScheme.onSurfaceVariantSummary
                                            if (kind == Reclaim.DELIVERY || data.linux != null)
                                                Text(storageSize(value), fontSize = 14.sp, color = muted)
                                            if (status != null) Text(status, fontSize = 14.sp, color = muted)
                                        }
                                    }
                                }
                            }
                        }
                        StoragePanel.CONFIRM -> Unit
                    }
                }
            }
        }
    }
}

@Composable
internal fun RowScope.Action(label: String, primary: Boolean, enabled: Boolean = true, action: () -> Unit) {
    val tint = DaiyuPalette.switchTrack
    Box(Modifier.weight(1f).padding(top = 16.dp).alpha(if (enabled) 1f else .45f)
        .background(if (primary) tint else tint.copy(alpha = .12f), CircleShape)
        .spaceTap(enabled, action).heightIn(min = 48.dp), contentAlignment = Alignment.Center) {
        Text(label, color = if (primary) Color.White else tint, fontSize = 16.sp, fontWeight = FontWeight.Medium)
    }
}

@Composable
private fun Details(values: List<Pair<String, Long?>>) {
    Column(Modifier.fillMaxWidth().settingsOptionCardSurface()) {
        values.forEachIndexed { index, (name, value) ->
            if (index > 0) UsageDivider()
            Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(horizontal = 14.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(name, Modifier.weight(1f), fontSize = 15.sp)
                Text(value?.let(::storageSize) ?: "—", fontSize = 15.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
            }
        }
    }
}

@Composable
private fun Options(values: List<String>, index: Int, choose: (Int) -> Unit) {
    Column(Modifier.fillMaxWidth().settingsOptionCardSurface()) {
        values.forEachIndexed { i, label ->
            if (i > 0) UsageDivider()
            Row(Modifier.fillMaxWidth().selectable(selected = i == index, role = Role.RadioButton,
                interactionSource = null, indication = null) { choose(i) }
                .heightIn(min = 54.dp).padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(label, Modifier.weight(1f), fontSize = 15.sp)
                if (i == index) DaiyuIcon(DaiyuIcons.Check, null, size = 20.dp, tint = DaiyuPalette.switchTrack)
            }
        }
    }
}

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
