package app.daiyu.android.ui.screens.settings

import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.daiyu.android.attachments.AttachmentCopy
import app.daiyu.android.R
import app.daiyu.android.spacemanagement.*
import app.daiyu.android.ui.app.DaiyuPalette
import app.daiyu.android.ui.app.LocalAppearanceDark
import app.daiyu.android.ui.components.WithoutPressRipple
import app.daiyu.android.ui.haptics.clickable
import app.daiyu.android.ui.icons.DaiyuIcon
import app.daiyu.android.ui.icons.DaiyuIcons
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal enum class StoragePanel(val title: String) {
    STATS("占用统计"), DETAIL(""), SORT("明细排序"), DAYS("缓存保留时间"), REVIEW("清理建议"), COPIES("附件副本"), CONFIRM("清理预览")
}
internal val orderLabels = listOf("从大到小", "从小到大", "默认顺序")
internal fun Modifier.spaceTap(enabled: Boolean = true, action: () -> Unit): Modifier = clickable(
    enabled = enabled, interactionSource = null, indication = null, onClick = action)

@Composable
internal fun StorageSettingsScreen(onBack: () -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var snapshot by remember { mutableStateOf<UsageSnapshot?>(null) }
    var busy by remember { mutableStateOf(false) }
    var days by remember { mutableIntStateOf(0) }
    var order by remember { mutableIntStateOf(0) }
    var panel by remember { mutableStateOf<StoragePanel?>(null) }
    var detail by remember { mutableStateOf(Space.LINUX) }
    var chosen by remember { mutableStateOf(emptySet<Reclaim>()) }
    var fromDetails by remember { mutableStateOf(false) }
    var copies by remember { mutableStateOf(emptySet<AttachmentCopy>()) }
    fun notifyUser(message: String) = Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    fun update(review: Boolean = false, clean: Set<Reclaim> = emptySet(), remove: Set<AttachmentCopy> = emptySet()) {
        if (busy) return
        busy = true
        val source = snapshot
        scope.launch {
            try {
                if (clean.isNotEmpty() || remove.isNotEmpty()) {
                    val done = withContext(Dispatchers.IO) {
                        runCatching { StorageUsage.clean(context, checkNotNull(source), clean, remove) }.getOrDefault(false)
                    }
                    notifyUser(if (done) "清理完成" else "部分文件未清理，请重新检查")
                    snapshot = null
                }
                val result = withContext(Dispatchers.IO) { StorageUsage.scan(context) }
                snapshot = result
                if (review) {
                    fromDetails = false
                    chosen = emptySet()
                    copies = emptySet()
                    panel = StoragePanel.REVIEW
                }
                if (source != null && !review && result.linuxError != null && result.sizes.getValue(Space.LINUX) > 0) {
                    notifyUser("Linux：${result.linuxError}")
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { notifyUser("统计失败，请刷新重试") }
            finally { busy = false }
        }
    }
    fun setDays(value: Int) {
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { StorageCaches.schedule(context, value); StorageCaches.period(context) }
            }
            result.onSuccess { days = it }.onFailure { notifyUser("未能保存清理计划") }
        }
    }
    LaunchedEffect(context) {
        update()
        days = withContext(Dispatchers.IO) { runCatching { StorageCaches.period(context) }.getOrDefault(0) }
    }
    val data = snapshot
    val rows = when (order) {
        0 -> Space.entries.sortedByDescending { data?.sizes?.get(it) ?: 0L }
        1 -> Space.entries.sortedBy { data?.sizes?.get(it) ?: 0L }
        else -> Space.entries
    }
    WithoutPressRipple {
        SettingsScaffoldPage("存储管理", onBack, modifier, actions = {
            Box(Modifier.size(48.dp).testTag("storage-refresh").spaceTap(!busy) { update() },
                contentAlignment = Alignment.Center) { DaiyuIcon(DaiyuIcons.Refresh, "重新统计", size = 22.dp) }
        }) {
            item("storage-total") {
                StorageOverview(data, busy, { panel = StoragePanel.STATS }, { update(review = true) })
            }
            item("storage-order") {
                Row(Modifier.fillMaxWidth().padding(start = 24.dp, end = 16.dp, top = 8.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    val muted = MiuixTheme.colorScheme.onSurfaceVariantSummary
                    Text("占用明细", Modifier.weight(1f), color = muted, fontSize = 13.sp)
                    Row(Modifier.heightIn(min = 44.dp).testTag("storage-sort").spaceTap { panel = StoragePanel.SORT }
                        .padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(orderLabels[order], color = muted, fontSize = 13.sp)
                        DaiyuIcon(DaiyuIcons.ChevronDown, null, tint = muted, size = 16.dp)
                    }
                }
            }
            item("storage-parts") {
                SettingsCard {
                    rows.forEach { part ->
                        val icon = when (part) {
                            Space.LINUX -> DaiyuIcons.Terminal
                            Space.CHAT -> DaiyuIcons.NewChat
                            Space.CACHE -> DaiyuIcons.Compress
                            Space.WORK -> DaiyuIcons.Folder
                            Space.COPIES -> DaiyuIcons.File
                            Space.MEDIA -> DaiyuIcons.Image
                            Space.TERMINAL -> DaiyuIcons.Context
                            Space.OTHER -> DaiyuIcons.Device
                        }
                        SettingsRow(part.title, leading = { SettingsIcon(icon) },
                            modifier = Modifier.spaceTap(data != null && !busy) {
                                if (part == Space.COPIES) {
                                    fromDetails = true
                                    chosen = emptySet(); copies = emptySet(); panel = StoragePanel.COPIES
                                } else { detail = part; panel = StoragePanel.DETAIL }
                            },
                            trailing = { Amount(data?.sizes?.get(part)?.let(::storageSize) ?: "—") })
                    }
                }
            }
            item("storage-automatic") {
                SettingsSectionTitle("自动管理")
                SettingsCard {
                    SettingsSwitchRow("定期清理缩略图缓存", checked = days > 0,
                        onCheckedChange = { setDays(if (it) 30 else 0) })
                    if (days > 0) SettingsRow("缓存保留时间", modifier = Modifier.spaceTap { panel = StoragePanel.DAYS },
                        trailing = { Amount("$days 天") })
                }
            }
        }
        panel?.let { current ->
            StorageSheet(current, data, detail, order, days, chosen, copies,
                dismiss = {
                    panel = if (current == StoragePanel.COPIES && !fromDetails) StoragePanel.REVIEW else null
                }, change = { fromDetails = false; panel = it }, select = { chosen = it },
                sort = { order = it; panel = null }, period = { setDays(it); panel = null },
                selectCopies = { copies = it },
                confirm = {
                    if (panel == StoragePanel.CONFIRM && (chosen.isNotEmpty() || copies.isNotEmpty()) && data === snapshot && !busy) {
                        panel = null
                        update(clean = chosen, remove = copies)
                        copies = emptySet()
                        chosen = emptySet()
                    }
                })
        }
    }
}

@Composable
private fun Amount(value: String) {
    val muted = MiuixTheme.colorScheme.onSurfaceVariantSummary
    Text(value, color = muted, fontSize = 15.sp)
    Spacer(Modifier.width(4.dp))
    DaiyuIcon(DaiyuIcons.ChevronRight, null, tint = muted, size = 18.dp)
}

@Composable
private fun StorageOverview(data: UsageSnapshot?, busy: Boolean, stats: () -> Unit, review: () -> Unit) {
    val muted = MiuixTheme.colorScheme.onSurfaceVariantSummary
    val accent = DaiyuPalette.switchTrack
    val dark = LocalAppearanceDark.current
    val purple = if (dark) Color(0xFFAF96F2) else Color(0xFF9981DF)
    val mint = if (dark) Color(0xFF74CECA) else Color(0xFF67BDBB)
    val total = data?.total ?: 0L
    val system = data?.system
    val extra = system?.let { (total - it).coerceAtLeast(0L) }
    val ratio = if (total <= 0L || system == null) 0f else (system.toFloat() / total).coerceIn(0f, 1f)
    SettingsCard(Modifier.padding(top = 6.dp)) {
        Column(Modifier.fillMaxWidth().testTag("storage-total").spaceTap(data != null && !busy, stats).padding(20.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(when { busy -> "正在统计…"; data == null -> "统计失败"; data.partial -> "部分统计"; else -> "实际占用" },
                            color = muted, fontSize = 14.sp)
                        Spacer(Modifier.width(6.dp))
                        DaiyuIcon(DaiyuIcons.Info, "占用统计", tint = muted, size = 17.dp)
                    }
                    val value = if (data == null) "—" else storageSize(total)
                    Row {
                        Text(value.substringBefore(' '), Modifier.alignByBaseline(), fontSize = 36.sp, fontWeight = FontWeight.SemiBold)
                        Text(value.substringAfter(' ', ""), Modifier.padding(start = 6.dp).alignByBaseline(), fontSize = 18.sp)
                    }
                }
                Image(painterResource(R.drawable.storage_cat), null, Modifier.size(112.dp, 94.dp))
            }
            Row(Modifier.padding(top = 16.dp).fillMaxWidth().height(12.dp).clip(CircleShape),
                horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                if (ratio > 0) Spacer(Modifier.weight(ratio).fillMaxHeight().background(purple, RoundedCornerShape(3.dp)))
                if (ratio < 1) Spacer(Modifier.weight(1f - ratio).fillMaxHeight().background(if (system == null) muted.copy(alpha = .15f) else mint, RoundedCornerShape(3.dp)))
            }
            Row(Modifier.fillMaxWidth().padding(top = 12.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                Legend(purple, "系统显示", system)
                Legend(mint, "额外占用", extra)
            }
        }
        Row(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp).fillMaxWidth()
            .background(accent.copy(alpha = .12f), RoundedCornerShape(15.dp)).testTag("storage-review")
            .spaceTap(!busy && data != null, review).heightIn(min = 55.dp).padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Image(painterResource(R.drawable.storage_clean), null, Modifier.size(24.dp), colorFilter = androidx.compose.ui.graphics.ColorFilter.tint(accent))
            Text("清理建议", Modifier.weight(1f), color = accent, fontSize = 16.sp, fontWeight = FontWeight.Medium)
            val estimate = if (data == null) null else if (data.linux != null || data.sizes.getValue(Space.LINUX) == 0L)
                data.available else null
            Text(estimate?.let(::storageSize) ?: if (busy) "…" else "检查", color = accent, fontSize = 15.sp)
            DaiyuIcon(DaiyuIcons.ChevronRight, null, tint = accent, size = 18.dp)
        }
    }
}

@Composable
private fun Legend(color: Color, label: String, bytes: Long?) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        Spacer(Modifier.size(8.dp).background(color, CircleShape))
        Text(label, color = MiuixTheme.colorScheme.onSurfaceVariantSummary, fontSize = 12.sp)
        Text(bytes?.let(::storageSize) ?: "—", fontSize = 13.sp)
    }
}
