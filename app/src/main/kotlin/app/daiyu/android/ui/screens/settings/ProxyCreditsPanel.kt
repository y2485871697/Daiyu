package app.daiyu.android.ui.screens.settings

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.daiyu.android.proxy.CreditStatus
import app.daiyu.android.ui.app.DaiyuPalette
import app.daiyu.android.ui.components.managedInput
import app.daiyu.android.ui.screens.chat.conversation.ChatSelectionSheet
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun ProxyCreditsPanel(auto: CreditStatus?, busy: Boolean, submit: (String, String) -> Unit) {
    var editing by remember { mutableStateOf(false) }
    val ready = auto != null && !busy && !auto.running
    val accent = DaiyuPalette.switchTrack
    Column(Modifier.fillMaxWidth().testTag("proxy-credits")) {
        SettingsCard {
            SettingsSwitchRow("自动签到", auto?.enabled == true, auto != null, "proxy-auto", busy = !ready,
                summary = auto?.status ?: "反代未开启") { submit("credits_enabled", it.toString()) }
            SettingsRow("WorkBuddy 国内版", summary = "签到 · 猫猫旅行 · 成长任务",
                trailing = { Text(auto?.let { "${it.count} 个账号" } ?: "—", color = MiuixTheme.colorScheme.onSurfaceVariantSummary) })
            Row(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp)) {
                ProxyAction(if (auto?.running == true) "执行中" else "立即跑一轮", ready && (auto?.count ?: 0) > 0) {
                    submit("credits_run", "")
                }
            }
        }
        SettingsSectionTitle("托管设置")
        SettingsCard {
            SettingsRow("托管节奏", onClick = if (ready) ({ editing = true }) else null,
                summary = when (auto?.mode) {
                    "daily" -> "每日定点 · ${auto.daily} ${auto.zone}"
                    "interval" -> "固定间隔轮询 · ${auto.minutes} 分钟"
                    else -> "—"
                })
            if (auto?.alive == true && !auto.running && auto.next.isNotBlank()) {
                SettingsRow("下次检查", summary = "${auto.next} ${auto.zone}")
            }
            if (auto?.enabled == true) SettingsRow("重启托管服务", if (ready) ({ submit("credits_restart", "") }) else null)
            if (auto != null && auto.notice.isNotBlank()) SettingsRow(auto.notice)
        }
        SettingsSectionTitle("执行记录")
        SettingsCard {
            if (auto == null || auto.history.isEmpty()) SettingsRow("暂无执行记录")
            else auto.history.forEach { row -> SettingsRow(row.title, summary = row.detail) }
        }
    }
    if (editing && auto != null) {
        val context = LocalContext.current
        var daily by remember { mutableStateOf(auto.mode == "daily") }
        var interval by remember { mutableStateOf(auto.minutes.toString()) }
        var time by remember { mutableStateOf(auto.daily) }
        ChatSelectionSheet("托管节奏", onDismiss = { editing = false }, showCloseButton = false,
            titleTextAlign = TextAlign.Center, titleFontSize = 20.sp, footer = {
                ProxyAction("保存", ready) {
                    val error = when {
                        daily && !Regex("([01][0-9]|2[0-3]):[0-5][0-9]").matches(time) -> "请输入 00:00–23:59 的时间"
                        !daily && (interval.toIntOrNull() ?: 0) !in 5..1440 -> "间隔需在 5–1440 分钟之间"
                        else -> null
                    }
                    if (error != null) Toast.makeText(context, error, Toast.LENGTH_SHORT).show()
                    else {
                        editing = false
                        if (daily) submit("credits_daily", time) else submit("credits_interval", interval)
                    }
                }
            }) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                listOf("固定间隔轮询", "每日定点").forEachIndexed { index, name ->
                    SettingsRow(name, { daily = index == 1 }, trailing = { StorageCheck(daily == (index == 1)) })
                }
                Text(if (daily) "执行时间 · ${auto.zone}（HH:mm）" else "轮询间隔（分钟）",
                    Modifier.padding(12.dp), color = MiuixTheme.colorScheme.onSurfaceVariantSummary, fontSize = 14.sp)
                BasicTextField(if (daily) time else interval, { text ->
                    if (daily && text.length <= 5 && text.all { it.isDigit() || it == ':' }) time = text
                    if (!daily && text.length <= 4 && text.all(Char::isDigit)) interval = text
                }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = if (daily) KeyboardType.Text else KeyboardType.Number),
                    modifier = Modifier.managedInput().fillMaxWidth().testTag("credits-value")
                        .background(accent.copy(.1f), RoundedCornerShape(14.dp)).padding(16.dp),
                    textStyle = MiuixTheme.textStyles.body1.copy(color = MiuixTheme.colorScheme.onSurface))
            }
        }
    }
}

@Composable
internal fun RowScope.ProxyAction(label: String, enabled: Boolean, action: () -> Unit) {
    val colors = app.daiyu.android.ui.app.resolveAppearanceActions(app.daiyu.android.ui.app.LocalAppearanceDark.current)
    Box(Modifier.weight(1f).padding(top = 12.dp).background(colors.primary.copy(alpha = if (enabled) 1f else .38f),
        RoundedCornerShape(24.dp)).spaceTap(enabled, action).heightIn(min = 48.dp),
        contentAlignment = androidx.compose.ui.Alignment.Center) {
        Text(label, color = colors.onPrimary, fontSize = 16.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.Medium)
    }
}
