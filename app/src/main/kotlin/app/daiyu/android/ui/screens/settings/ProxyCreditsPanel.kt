package app.daiyu.android.ui.screens.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.daiyu.android.proxy.CreditStatus
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun ProxyCreditsPanel(auto: CreditStatus?, busy: Boolean, submit: (String, String) -> Unit) {
    var editing by remember { mutableStateOf(false) }
    val ready = auto != null && !busy && !auto.running
    Column(Modifier.fillMaxWidth().testTag("proxy-credits")) {
        SettingsCard {
            SettingsSwitchRow("自动签到", auto?.enabled == true, auto != null, "proxy-auto", busy = !ready,
                summary = auto?.status ?: "反代未开启") { submit("credits_enabled", it.toString()) }
            auto?.channels?.forEach { channel ->
                SettingsRow(channel.provider.name,
                    summary = if (channel.provider.id == "buddy") "签到 · 猫猫旅行 · 成长任务" else "每日签到",
                    trailing = { Text("${channel.count} 个账号", color = MiuixTheme.colorScheme.onSurfaceVariantSummary) })
            }
            if (auto == null) SettingsRow("开启反代后可查看签到渠道")
            Row(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp)) {
                ProxyAction(if (auto?.running == true) "执行中" else "立即跑一轮", ready && (auto?.count ?: 0) > 0) {
                    submit("credits_run", "")
                }
            }
        }
        SettingsSectionTitle("托管设置")
        SettingsCard {
            SettingsRow("轮询间隔", onClick = if (ready) ({ editing = true }) else null,
                summary = auto?.let { "${it.minutes} 分钟 · 冷启动时先检查一次" } ?: "—")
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
        var interval by remember { mutableStateOf(auto.minutes.toString()) }
        var error by remember { mutableStateOf("") }
        SettingsValueSheet("轮询间隔", "间隔", interval, "credits-value", "分钟",
            keyboardType = KeyboardType.Number, enabled = ready, error = error, onDismiss = { editing = false },
            onValueChange = { text ->
                if (text.length <= 4 && text.all(Char::isDigit)) interval = text
                error = ""
            }, onSave = {
                val minutes = interval.toIntOrNull()
                if (minutes == null || minutes !in 5..1440) error = "间隔需在 5–1440 分钟之间"
                else {
                    editing = false
                    submit("credits_interval", minutes.toString())
                }
            })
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
