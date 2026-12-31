package app.daiyu.android.ui.screens.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.TextAutoSize
import java.math.BigDecimal
import java.math.RoundingMode
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.daiyu.android.proxy.*
import app.daiyu.android.ui.app.LocalAppearanceDark
import app.daiyu.android.ui.icons.DaiyuIcon
import app.daiyu.android.ui.icons.DaiyuIcons
import app.daiyu.android.ui.screens.chat.conversation.ChatSelectionSheet
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

private val ink: Color @Composable get() = ProxyTone.Violet.color
private val sub: Color @Composable get() = MiuixTheme.colorScheme.onSurfaceVariantSummary
internal val ProxyChannel.needsAttention get() = enabled && !ready
internal fun ProxyProvider.tone() = when (id) {
    "buddy", "cline" -> ProxyTone.Teal
    "workbuddy", "qodercn" -> ProxyTone.Blue
    "qoder" -> ProxyTone.Gold
    "zcode" -> ProxyTone.Pink
    else -> ProxyTone.Violet
}
internal fun compactCount(count: Long) = if (count >= 10000) "%.1f 万".format(count / 10000.0) else "%,d".format(count)
internal data class ProxyInfo(val title: String, val description: String, val values: List<Pair<String, String>> = emptyList(),
    val notice: String? = null, val urgent: Boolean = false)

@Composable
internal fun ProxyInfoSheet(info: ProxyInfo, dismiss: () -> Unit, label: String? = null, enabled: Boolean = true, action: () -> Unit = {}) {
    ChatSelectionSheet(info.title, onDismiss = dismiss, showCloseButton = false, titleTextAlign = TextAlign.Center, titleFontSize = 20.sp) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 12.dp)) {
            info.notice?.let { text ->
                val tone = if (info.urgent) ProxyTone.Pink.color else ProxyTone.Gold.color
                Text(text, Modifier.fillMaxWidth().padding(vertical = 8.dp)
                    .background(tone.copy(.10f), RoundedCornerShape(16.dp)).padding(horizontal = 16.dp, vertical = 12.dp),
                    color = tone, textAlign = TextAlign.Center, fontSize = 14.sp, fontWeight = FontWeight.Medium)
            }
            if (info.description.isNotEmpty()) Text(info.description, Modifier.padding(vertical = 12.dp), color = sub, fontSize = 14.sp)
            info.values.forEachIndexed { i, (name, value) ->
                if (i > 0) Box(Modifier.fillMaxWidth().height(1.dp).background(ink.copy(.12f)))
                Row(Modifier.fillMaxWidth().heightIn(min = 54.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(name, fontSize = 14.sp)
                    Text(value, Modifier.weight(1f).padding(start = 12.dp), textAlign = TextAlign.End, fontSize = 14.sp, color = sub)
                }
            }
            if (label != null) Row(Modifier.fillMaxWidth().padding(vertical = 12.dp)) { ProxyAction(label, enabled, action) }
        }
    }
}

@Composable
internal fun ProxyToolbarIcon(icon: ImageVector, name: String, tag: String, enabled: Boolean, action: () -> Unit) {
    Box(Modifier.size(48.dp).testTag(tag).spaceTap(enabled, action), contentAlignment = Alignment.Center) {
        DaiyuIcon(icon, name, tint = ink, size = 23.dp)
    }
}

@Composable
internal fun ProxyIcon(icon: ImageVector, tone: ProxyTone) = DaiyuIcon(icon, null, tint = tone.color, size = 23.dp)

@Composable
internal fun ProxyArrow() = DaiyuIcon(DaiyuIcons.ChevronRight, null, tint = sub, size = 17.dp)

@Composable
private fun Link(name: String, icon: ImageVector, tone: ProxyTone, value: String = "", summary: String? = null, click: () -> Unit) {
    SettingsRow(name, click, summary, leading = { ProxyIcon(icon, tone) }, trailing = {
        if (value.isNotEmpty()) Text(value, Modifier.widthIn(max = 94.dp), color = sub, fontSize = 14.sp)
        ProxyArrow()
    })
}

@Composable
internal fun ProxyTiles(vararg values: Pair<String, String>) {
    Row(Modifier.fillMaxWidth().padding(vertical = 20.dp, horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        values.forEachIndexed { i, (value, label) ->
            if (i > 0) Box(Modifier.size(1.dp, 42.dp).background(ink.copy(.15f)))
            Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                if (values.size == 4) {
                    Text(value, maxLines = 1, fontSize = 20.sp, lineHeight = 25.sp, fontWeight = FontWeight.SemiBold,
                        textAlign = TextAlign.Center, autoSize = TextAutoSize.StepBased(minFontSize = 10.sp, maxFontSize = 20.sp))
                } else Text(value, fontSize = if (value.length > 7) 16.sp else 20.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
                Text(label, Modifier.padding(top = 4.dp), color = sub, fontSize = 12.sp)
            }
        }
    }
}

@Composable
internal fun ProxyTabs(labels: List<String>, current: Int, pick: (Int) -> Unit) {
    val bg = if (LocalAppearanceDark.current) Color(0xFF32313D) else Color(0xFFF1EEF4)
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(top = 8.dp).background(bg, RoundedCornerShape(16.dp)).padding(4.dp)) {
        labels.forEachIndexed { index, label ->
            val active = current == index
            Box(Modifier.weight(1f).background(if (active) settingsCardColor() else Color.Transparent, RoundedCornerShape(12.dp))
                .testTag("proxy-tab:$index").semantics { selected = active }.spaceTap { pick(index) }.heightIn(min = 38.dp), contentAlignment = Alignment.Center) {
                Text(label, fontSize = 14.sp, color = if (active) ink else sub, fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal)
            }
        }
    }
}

@Composable
internal fun ProxyHeading(title: String, value: String, click: (() -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().padding(start = 25.dp, end = 25.dp, top = 14.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f), color = sub, fontSize = 13.sp)
        Box(Modifier.heightIn(min = 38.dp).then(if (click != null) Modifier.spaceTap(action = click) else Modifier), contentAlignment = Alignment.Center) {
            Text(value, color = if (click == null) sub else ink, fontSize = 13.sp)
        }
    }
}

@Composable
internal fun ProxyListCell(index: Int, size: Int, content: @Composable () -> Unit) {
    val top = if (index == 0) 24.dp else 0.dp
    val end = if (index == size - 1) 24.dp else 0.dp
    Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp).clip(RoundedCornerShape(top, top, end, end)).background(settingsCardColor())) { content() }
}

@Composable
internal fun ProxyBlank(message: String, icon: ImageVector, hint: String? = null) {
    SettingsCard {
        Column(Modifier.fillMaxWidth().padding(vertical = 30.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            ProxyIcon(icon, ProxyTone.Violet)
            Text(message, Modifier.padding(top = 10.dp), color = sub, fontSize = 15.sp)
            if (hint != null) Text(hint, Modifier.padding(top = 4.dp), color = sub, fontSize = 13.sp)
        }
    }
}

@Composable
private fun ChannelStatus(c: ProxyChannel) = ProxyBadge(c.status, when {
    c.ready -> ProxyTone.Green
    c.needsAttention -> ProxyTone.Gold
    else -> ProxyTone.Violet
})

private fun ProxyChannel.hits(s: ProxyState): String {
    val today = s.week.lastOrNull()?.channels?.get(provider.id)
    return today?.let { "%,d".format(it) } ?: if (s.days.lastOrNull() == 0L) "0" else "—"
}

@Composable
internal fun ProxyChannels(s: ProxyState, detail: (String) -> Unit) {
    Column {
        if (s.running) ProxyTotals("${s.channels.count { it.ready }}" to "可用渠道", "${s.models.size}" to "开放模型",
            "${s.channels.count { it.needsAttention }}" to "待配置")
        SettingsSectionTitle("已添加渠道")
        if (s.channels.isEmpty()) ProxyBlank(if (s.running) "暂无渠道" else "反代未开启", ProxyArt.channel,
            if (s.running) "点右上角加号添加渠道" else null)
        else SettingsCard {
            s.channels.forEach { c ->
                SettingsRow(c.name, { detail(c.provider.id) }, if (c.status == "待授权") "尚未完成授权" else "${c.models.size} 个模型 · 今日 ${c.hits(s)} 次",
                    leading = { ProxyIcon(ProxyArt.channel, c.provider.tone()) }, trailing = { ChannelStatus(c); ProxyArrow() })
            }
        }
    }
}

@Composable
internal fun ProxyDetail(s: ProxyState, c: ProxyChannel?, toggle: () -> Unit, login: () -> Unit, models: () -> Unit,
                         accounts: () -> Unit, health: () -> Unit) {
    if (c == null) return ProxyBlank("暂无渠道数据", ProxyArt.channel)
    val latency = s.week.lastOrNull()?.latency?.get(c.provider.id)
    Column {
        SettingsCard {
            Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 20.dp), verticalAlignment = Alignment.CenterVertically) {
                ProxyIcon(ProxyArt.channel, c.provider.tone())
                Text(c.name, Modifier.weight(1f).padding(horizontal = 8.dp), color = c.provider.tone().color, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                ChannelStatus(c)
            }
            ProxyTiles(c.hits(s) to "今日请求", (if (c.ready) c.models.size.toString() else "—") to "模型数量", (latency?.let { "$it ms" } ?: "—") to "平均延迟")
        }
        SettingsSectionTitle("渠道设置")
        SettingsCard {
            SettingsSwitchRow("启用渠道", c.enabled, busy = s.busy, leading = { ProxyIcon(ProxyArt.gateway, ProxyTone.Teal) }) { toggle() }
            if (c.accounts.none { it.status == "可用" }) Link("登录账号", ProxyArt.lock, ProxyTone.Gold, "立即登录", click = login)
            else Link("管理模型", ProxyArt.model, ProxyTone.Blue, "${c.models.size} 个", click = models)
            Link("账号池", ProxyArt.account, ProxyTone.Blue, "${c.accounts.size} 个账号", "查看账号、积分与可用状态", accounts)
            Link("连接诊断", ProxyArt.pulse, ProxyTone.Pink, click = health)
        }
    }
}

private const val HOUR = 3_600_000L
private fun creditDate(ms: Long) = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.CHINA).format(java.util.Date(ms))

private fun AccountUsage.warning(now: Long, unit: String): String? {
    val left = expiry - now
    if (left !in 1L..(168 * HOUR) || amount == "—") return null
    val time = when {
        left < 60_000L -> "不足 1 分钟"
        left < HOUR -> "${left / 60_000L} 分钟后"
        left < 24 * HOUR -> "约 ${left / HOUR} 小时后"
        else -> java.text.SimpleDateFormat("M 月 d 日", java.util.Locale.CHINA).format(java.util.Date(expiry))
    }
    return "$amount $unit · ${time}到期"
}

private fun ProxyAccount.info(channel: String, unit: String, balance: String, t: PoolSettings?): ProxyInfo {
    val now = System.currentTimeMillis()
    val u = usage
    val warning = u.warning(now, unit)
    val rows = buildList {
        add("渠道" to channel); add("账号" to name)
        add("剩余$unit" to balance); add("累计已用$unit" to u.used)
        if (u.expiry > now) {
            if (u.weekAmount != "—" && u.weekAmount != "0" && u.weekAmount != u.amount)
                add("7 天内到期" to "${u.weekAmount} $unit")
            add("最早到期" to if (warning != null) creditDate(u.expiry) else "${u.amount} $unit · ${creditDate(u.expiry)}")
        }
        if (u.sampled > 0L) add("额度更新" to creditDate(u.sampled))
        add("状态" to status)
        if (t != null) {
            add("Token 到期" to if (u.tokenExpiry > 0L) creditDate(u.tokenExpiry) else "未知")
            add("自动续期" to when {
                !t.autoRenew -> "已关闭"
                !u.renewable -> "需重新授权"
                else -> "提前 ${t.ahead} 天"
            })
            if (u.renewed > 0L) add("上次续期" to creditDate(u.renewed))
        }
    }
    return ProxyInfo("账号信息", "", rows, warning, u.expiry - now <= 24 * HOUR)
}

@Composable
internal fun ProxyAccounts(c: ProxyChannel?, trae: PoolSettings?, details: (ProxyInfo) -> Unit) {
    val accounts = c?.accounts.orEmpty()
    val unit = when (c?.provider?.unit) { "tokens" -> "Token"; "dollars" -> "美元"; else -> "积分" }
    val balances = accounts.mapNotNull { it.credits.toBigDecimalOrNull() }
    val total = if (balances.isNotEmpty() && balances.size == accounts.size) balances.reduce { a, b -> a + b }.stripTrailingZeros().toPlainString() else "—"
    Column {
        ProxyTotals("${accounts.size}" to "账号数量", "${accounts.count { it.status == "可用" }}" to "可用账号", total to "剩余$unit")
        SettingsSectionTitle("账号列表")
        if (c == null || accounts.isEmpty()) ProxyBlank("该渠道还没有账号", ProxyArt.account, "点右上角加号添加账号")
        else SettingsCard {
            accounts.forEach { a ->
                val balance = if (a.status == "待授权" && a.credits == "—") "待授权" else a.credits
                Row(Modifier.fillMaxWidth().testTag("proxy-account:${a.name}").spaceTap {
                    details(a.info(c.name, unit, balance, trae.takeIf { c.provider.id == "trae" }))
                }.padding(horizontal = 15.dp, vertical = 13.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.background(c.provider.tone().color.copy(.09f), RoundedCornerShape(14.dp)).padding(10.dp)) {
                        ProxyIcon(ProxyArt.account, c.provider.tone())
                    }
                    Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                        Text(a.name, fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        val now = System.currentTimeMillis()
                        a.usage.warning(now, unit)?.let { warning ->
                            Text(warning, Modifier.padding(top = 4.dp), fontSize = 12.sp,
                                color = if (a.usage.expiry - now <= 24 * HOUR) ProxyTone.Pink.color else ProxyTone.Gold.color)
                        }
                    }
                    Column(Modifier.widthIn(max = 100.dp), horizontalAlignment = Alignment.End) {
                        Text(balance, fontSize = 18.sp, color = ink, fontWeight = FontWeight.SemiBold)
                        Text(unit, fontSize = 11.sp, color = sub)
                    }
                }
            }
        }
    }
}

@Composable
internal fun ProxyPolicy(s: ProxyState, choose: (String) -> Unit, floor: () -> Unit, lower: () -> Unit) {
    Column {
        SettingsSectionTitle(if (s.running) "同一模型 · 全部已启用渠道" else "反代未开启")
        SettingsCard {
            listOf("均衡分配", "优先级", "顺序轮换").forEachIndexed { i, policy ->
                val description = listOf("优先使用正在处理请求较少的账号", "同等负载下按优先级选择，余额偏低时切换", "同等负载下在可用账号间依次轮换")[i]
                SettingsRow(policy, if (s.running && !s.busy) ({ choose(policy) }) else null, description,
                    leading = { ProxyIcon(listOf(ProxyArt.channel, ProxyArt.route, ProxyArt.refresh)[i], listOf(ProxyTone.Teal, ProxyTone.Violet, ProxyTone.Blue)[i]) },
                    trailing = { if (s.strategy == policy) DaiyuIcon(ProxyArt.check, "已选", tint = ink, size = 20.dp) })
            }
        }
        SettingsSectionTitle("额度控制")
        SettingsCard {
            if (s.running) Link("停用阈值", ProxyArt.gear, ProxyTone.Gold, "${s.floor} 积分", click = floor)
            else SettingsRow("停用阈值", leading = { ProxyIcon(ProxyArt.gear, ProxyTone.Gold) }, trailing = { Text("—", color = sub) })
            if (s.strategy == "优先级") Link("降级阈值", ProxyArt.route, ProxyTone.Violet,
                if (s.threshold == "0") "已关闭" else "${s.threshold} 积分", click = lower)
        }
    }
}

@Composable
internal fun ProxyAccess(s: ProxyState, copy: () -> Unit, port: () -> Unit, scope: () -> Unit, docs: () -> Unit) {
    Column {
        SettingsCard {
            SettingsRow("接口地址", trailing = { ProxyStatus(s) })
            ProxyAddress(s.address, copy)
            Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, bottom = 20.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("本机应用", fontSize = 13.sp, color = sub)
                Box(Modifier.weight(1f).padding(horizontal = 10.dp).height(1.dp).background(ink.copy(.3f)))
                ProxyIcon(ProxyArt.gateway, ProxyTone.Violet)
                Box(Modifier.weight(1f).padding(horizontal = 10.dp).height(1.dp).background(ink.copy(.3f)))
                Text("模型渠道", fontSize = 13.sp, color = sub)
            }
        }
        SettingsSectionTitle("网络与安全")
        SettingsCard {
            Link("监听端口", ProxyArt.gear, ProxyTone.Blue, s.port.toString(), click = port)
            Link("访问范围", ProxyArt.lock, ProxyTone.Teal, "仅本机", click = scope)
            Link("接口说明", ProxyArt.info, ProxyTone.Violet, "2 个接口", click = docs)
        }
        SettingsSectionTitle("日志")
        SettingsCard {
            SettingsRow("运行日志", summary = "反代运行时始终记录时间、渠道、状态和耗时，最多保留 80 条。",
                leading = { ProxyIcon(ProxyArt.log, ProxyTone.Blue) })
        }
    }
}

internal fun usedCredits(value: BigDecimal?, partial: Boolean = false): String {
    if (value == null) return "—"
    val large = value >= BigDecimal(10000)
    val amount = if (large) value.movePointLeft(4) else value
    val rounded = amount.setScale(if (large) 1 else 2, if (partial) RoundingMode.DOWN else RoundingMode.HALF_UP)
    if (!partial && value.signum() > 0 && rounded.signum() == 0) return "<0.01"
    return (if (partial) "≥" else "") + rounded.stripTrailingZeros().toPlainString() + if (large) " 万" else ""
}

@Composable
internal fun ProxyUsage(s: ProxyState, day: Int, select: (Int) -> Unit, detail: (String) -> Unit) {
    val labels = listOf("6 天前", "5 天前", "4 天前", "3 天前", "前天", "昨天", "今天")
    val count = s.days.getOrNull(day)
    val record = s.week.getOrNull(day)
    val line = ink.copy(.13f)
    Column {
        if (count == null || s.days.none { it > 0 }) ProxyBlank("暂无用量数据", ProxyArt.chart)
        else SettingsCard {
            Column(Modifier.fillMaxWidth().padding(start = 18.dp, end = 18.dp, top = 20.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(labels[day], Modifier.weight(1f), color = sub, fontSize = 13.sp)
                    ProxyBadge("近 7 天", ProxyTone.Violet)
                }
                Row(verticalAlignment = Alignment.Bottom) {
                    Text("%,d".format(count), fontSize = 38.sp, fontWeight = FontWeight.SemiBold)
                    Text("次", Modifier.padding(6.dp), color = sub, fontSize = 16.sp)
                }
                Row(Modifier.fillMaxWidth().padding(top = 16.dp).drawBehind {
                    for (i in 1..4) {
                        val y = size.height * i / 4
                        drawLine(line, Offset(0f, y), Offset(size.width, y))
                    }
                }) {
                    val peak = s.days.max().coerceAtLeast(1)
                    s.days.forEachIndexed { i, value ->
                        Column(Modifier.weight(1f).testTag("proxy-day:$i").heightIn(min = 139.dp).semantics { selected = day == i }
                            .spaceTap { select(i) }, verticalArrangement = Arrangement.Bottom, horizontalAlignment = Alignment.CenterHorizontally) {
                            Box(Modifier.widthIn(max = 26.dp).fillMaxWidth(.6f).height((106f * value / peak).dp)
                                .background(ProxyTone.Button.color.copy(if (day == i) 1f else .42f), RoundedCornerShape(6.dp, 6.dp, 2.dp, 2.dp)))
                            Text(labels[i], Modifier.padding(top = 7.dp), color = if (day == i) ink else sub, fontSize = 11.sp, textAlign = TextAlign.Center)
                        }
                    }
                }
            }
            val streams = record?.stream?.takeIf { it in 0..count }
            ProxyTiles((record?.let { compactCount(it.tokens) } ?: "—") to "Token",
                usedCredits(record?.totalCredits, record?.partialCredits == true) to "积分",
                (streams?.let(::compactCount) ?: "—") to "流式",
                (streams?.let { compactCount(count - it) } ?: "—") to "非流式")
        }
        SettingsSectionTitle("渠道用量")
        val channels = s.channels.filter { (record?.channels?.get(it.provider.id) ?: 0L) > 0L }
        if (channels.isEmpty()) ProxyBlank("暂无渠道用量", ProxyArt.channel)
        else SettingsCard {
            channels.forEach { c ->
                val id = c.provider.id
                val value = "${record?.channels?.get(id)} 次 · ${usedCredits(record?.credits?.get(id))} 积分"
                Row(Modifier.fillMaxWidth().testTag("settings-row:${c.name}").spaceTap { detail(id) }
                    .heightIn(min = 64.dp).padding(horizontal = 12.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    ProxyIcon(ProxyArt.channel, c.provider.tone())
                    Spacer(Modifier.width(8.dp))
                    Text(c.name, Modifier.weight(1.1f), fontSize = 16.sp, fontWeight = FontWeight.Medium, maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        autoSize = TextAutoSize.StepBased(minFontSize = 12.sp, maxFontSize = 16.sp))
                    Spacer(Modifier.width(4.dp))
                    Text(value, Modifier.weight(1.05f), color = sub, fontSize = 14.sp, textAlign = TextAlign.End,
                        maxLines = if (value.length <= 16) 1 else 2,
                        autoSize = TextAutoSize.StepBased(minFontSize = 10.sp, maxFontSize = 14.sp))
                    ProxyArrow()
                }
            }
        }
    }
}

@Composable
internal fun ProxyLogs(s: ProxyState, filter: Int, pick: (Int) -> Unit, clear: () -> Unit, info: (ProxyInfo) -> Unit) {
    val rows = s.logs.filter { filter == 0 || (filter == 1) == it.success }
    Column {
        ProxyTabs(listOf("全部", "成功", "异常"), filter, pick)
        ProxyHeading("今天", "清空记录", if (s.logs.isEmpty() || s.busy) null else clear)
        if (rows.isEmpty()) ProxyBlank("暂无匹配记录", ProxyArt.log)
        else SettingsCard {
            rows.forEachIndexed { i, event ->
                val status = if (event.success) "成功" else "异常"
                val kind = if (event.authIssue == null) "HTTP ${event.code}" else "网页授权"
                SettingsRow(event.source, {
                    info(ProxyInfo("记录详情", event.authIssue.orEmpty(), listOf("时间" to event.time, "来源" to event.source,
                        "事件" to kind, "状态" to status, "耗时" to "${event.ms} ms")))
                }, "${event.time} · $kind", tag = "proxy-log:$i", leading = {
                    if (event.success) ProxyIcon(ProxyArt.check, ProxyTone.Teal) else ProxyIcon(ProxyArt.info, ProxyTone.Pink)
                }, trailing = {
                    if (event.success) Text("${event.ms} ms", color = sub, fontSize = 14.sp) else ProxyBadge(status, ProxyTone.Gold)
                    ProxyArrow()
                })
            }
        }
    }
}

@Composable
internal fun ProxyHealth(s: ProxyState, refresh: () -> Unit, scope: () -> Unit, port: () -> Unit, channels: () -> Unit, detail: (String) -> Unit) {
    val pending = s.channels.filter { it.needsAttention }
    Column {
        SettingsCard {
            Column(Modifier.fillMaxWidth().padding(20.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("本机网关", fontSize = 13.sp, color = sub)
                        Text(when {
                            !s.running -> if (s.status == "未开启") "已关闭" else s.status
                            s.models.isEmpty() -> "暂无模型"
                            else -> "可用"
                        }, fontSize = 25.sp, fontWeight = FontWeight.SemiBold)
                    }
                    Box(Modifier.background(ink.copy(.09f), RoundedCornerShape(16.dp)).padding(12.dp)) { ProxyIcon(ProxyArt.pulse, ProxyTone.Violet) }
                }
                Row(Modifier.fillMaxWidth().padding(top = 15.dp).background(ink.copy(.07f), RoundedCornerShape(16.dp))
                    .border(1.dp, ink.copy(.15f), RoundedCornerShape(16.dp)).spaceTap(!s.busy, refresh).heightIn(min = 49.dp),
                    horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                    DaiyuIcon(ProxyArt.refresh, null, tint = ink, size = 17.dp)
                    Text("  重新检查", color = ink, fontSize = 15.sp)
                }
            }
        }
        SettingsSectionTitle("检查结果")
        SettingsCard {
            Link("本机访问", ProxyArt.lock, ProxyTone.Teal, "仅本机", click = scope)
            Link("监听端口", ProxyArt.plug, ProxyTone.Blue, if (s.running) "${s.port} · 正常" else "未监听", click = port)
            Link("可用渠道", ProxyArt.channel, ProxyTone.Violet, if (s.running) "${s.channels.count { it.ready }} / ${s.channels.size}" else "—", click = channels)
        }
        SettingsSectionTitle("待处理")
        if (pending.isEmpty()) ProxyBlank(if (s.running) "没有待处理项" else "反代未开启", ProxyArt.info)
        else SettingsCard {
            pending.forEach { c -> Link(c.name, ProxyArt.info, ProxyTone.Gold, "查看",
                if (c.status == "待授权") "尚未完成渠道授权" else "未获取到模型") { detail(c.provider.id) } }
        }
    }
}
