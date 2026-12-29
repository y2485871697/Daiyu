package app.daiyu.android.ui.screens.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.daiyu.android.proxy.*
import app.daiyu.android.ui.app.LocalAppearanceDark
import app.daiyu.android.ui.components.WithoutPressRipple
import app.daiyu.android.ui.components.managedInput
import app.daiyu.android.ui.icons.DaiyuIcon
import app.daiyu.android.ui.icons.DaiyuIcons
import app.daiyu.android.ui.navigation.PageBackHandler
import app.daiyu.android.ui.navigation.PageBackStack
import app.daiyu.android.ui.screens.chat.conversation.ChatSelectionSheet
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

private enum class Panel(val title: String) {
    HOME("反代"), CHANNELS("渠道管理"), DETAIL("渠道详情"), ACCOUNTS("账号池"), MODELS("模型管理"),
    CREDITS("积分自动化"), POLICY("分配策略"), ACCESS("接入设置"), USAGE("用量统计"), LOGS("运行日志"), HEALTH("连接诊断")
}
private enum class Edit(val title: String, val op: String) {
    ADD("添加渠道", "add"), PORT("监听端口", "port"), FLOOR("停用阈值", "floor"), THRESHOLD("降级阈值", "threshold")
}
private val tint: Color @Composable get() = if (LocalAppearanceDark.current) Color(0xFFC6B7D5) else Color(0xFF756980)
private val muted: Color @Composable get() = MiuixTheme.colorScheme.onSurfaceVariantSummary

private fun Context.copyProxyText(value: String) {
    runCatching { checkNotNull(getSystemService(ClipboardManager::class.java)).setPrimaryClip(ClipData.newPlainText("反代", value)) }
        .also { Toast.makeText(this, if (it.isSuccess) "已复制" else "复制失败", Toast.LENGTH_SHORT).show() }
}

@Composable
internal fun ProxySettingsScreen(onBack: () -> Unit, modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    val s by ProxyRuntime.state.collectAsState()
    LaunchedEffect(Unit) { ProxyRuntime.load(ctx) }
    // Freeze the route for this composition, including the deferred LazyColumn content.
    var destination by remember { mutableStateOf(Panel.HOME) }
    val page = destination
    val positions = remember { mutableMapOf<Panel, Pair<Int, Int>>() }
    val list = remember(page) {
        val (index, offset) = positions[page] ?: (0 to 0)
        LazyListState(index, offset)
    }
    // Snapshot before navigation, not on disposal after the child has been measured.
    val open: (Panel) -> Unit = { next ->
        positions[page] = list.firstVisibleItemIndex to list.firstVisibleItemScrollOffset
        destination = next
    }
    var edit by remember { mutableStateOf<Edit?>(null) }
    var selected by remember { mutableStateOf("") }
    var query by remember { mutableStateOf("") }
    val channel = s.channels.find { it.name == selected }
    val parent = when (page) {
        Panel.ACCOUNTS -> Panel.DETAIL
        Panel.DETAIL -> Panel.CHANNELS
        Panel.HOME -> null
        else -> Panel.HOME
    }
    val back: () -> Unit = { if (parent == null) onBack() else destination = parent }
    fun act(name: String, value: String = "") = ProxyRuntime.action(ctx, name, value)
    fun notify(message: String) = Toast.makeText(ctx, message, Toast.LENGTH_SHORT).show()
    fun add() {
        when {
            !s.running -> notify("请先开启反代")
            s.pending != null -> notify("已有授权进行中")
            page == Panel.CHANNELS -> edit = Edit.ADD
            else -> act("add", selected)
        }
    }
    val title = when (page) {
        Panel.ACCOUNTS -> "账号池 · $selected"
        Panel.DETAIL -> selected
        else -> page.title
    }
    PageBackStack(page.takeUnless { it == Panel.HOME }, parent?.takeUnless { it == Panel.HOME }) {
        if (parent != null) PageBackHandler(onBack = back)
        WithoutPressRipple {
            key(page) {
                SettingsScaffoldPage(title, back, modifier, listState = list, actions = {
                    if (page in listOf(Panel.CHANNELS, Panel.ACCOUNTS, Panel.DETAIL)) {
                        Box(Modifier.size(48.dp).testTag("proxy-add").spaceTap(!s.busy) { add() }, contentAlignment = Alignment.Center) {
                            DaiyuIcon(DaiyuIcons.Add, if (page == Panel.CHANNELS) "添加渠道" else "添加账号", tint = tint, size = 23.dp)
                        }
                    } else if (s.running) {
                        Box(Modifier.size(48.dp).spaceTap(!s.busy) { act("refresh") }, contentAlignment = Alignment.Center) {
                            DaiyuIcon(DaiyuIcons.Refresh, "刷新", tint = tint, size = 21.dp)
                        }
                    }
                }) {
                    if (s.pending != null) item { SettingsCard { SettingsRow("${s.pending} · 等待授权", { act("cancel") }, trailing = { Text("停止等待", color = tint) }) } }
                    when (page) {
                        Panel.HOME -> item(key = "proxy-home") {
                            ProxyHome(s, { act("toggle") }, open, { ctx.copyProxyText(s.address) })
                        }
                        Panel.CHANNELS -> item {
                            SettingsCard {
                                if (s.channels.isEmpty()) SettingsRow(if (s.running) "暂无渠道" else "反代未开启")
                                s.channels.forEach { ch ->
                                    SettingsRow(ch.name, { selected = ch.name; open(Panel.DETAIL) },
                                        "${ch.accounts.size} 个账号 · ${ch.models.size} 个模型", trailing = { Text(if (ch.enabled) "已启用" else "已停用", color = tint) })
                                }
                            }
                        }
                        Panel.DETAIL -> item {
                            SettingsCard {
                                if (channel == null) SettingsRow("暂无渠道数据") else {
                                    SettingsSwitchRow("启用渠道", channel.enabled, !s.busy) { act("channel", selected) }
                                    SettingsRow("账号池", { open(Panel.ACCOUNTS) }, "${channel.accounts.size} 个账号")
                                    SettingsRow("模型目录", { query = selected; open(Panel.MODELS) }, "${channel.models.size} 个模型")
                                }
                            }
                        }
                        Panel.ACCOUNTS -> item {
                            SettingsCard {
                                if (channel == null) SettingsRow("暂无账号")
                                channel?.accounts?.forEach { a -> SettingsRow(a.name, summary = a.status,
                                    trailing = { Text("${a.credits} 积分", color = tint, fontSize = 14.sp) }) }
                            }
                        }
                        Panel.MODELS -> {
                            item { SettingsSearch(query, { query = it }, "搜索模型或渠道", "proxy-search") }
                            val rows = s.channels.flatMap { c -> c.models.map { c to it } }
                                .filter { (c, model) -> "${c.name} $model".contains(query.trim(), true) }
                            if (rows.isEmpty()) item { SettingsCard { SettingsRow("暂无匹配模型") } }
                            items(rows) { (c, model) -> SettingsCard { SettingsRow(model, { ctx.copyProxyText(model) },
                                c.name + if (c.enabled) "" else " · 已停用", showChevron = false) } }
                        }
                        Panel.CREDITS -> item { ProxyCreditsPanel(s.automation, s.busy) { op, value -> act(op, value) } }
                        Panel.POLICY -> item {
                            if (!s.running) SettingsCard { SettingsRow("反代未开启") } else Column {
                                SettingsCard {
                                    listOf("顺序轮换", "优先级", "均衡分配").forEach { policy ->
                                        SettingsRow(policy, { act("strategy", policy) }, trailing = { if (s.strategy == policy) Text("已选", color = tint) })
                                    }
                                }
                                SettingsSectionTitle("额度控制")
                                SettingsCard {
                                    SettingsRow("停用阈值", { edit = Edit.FLOOR }, trailing = { Text("${s.floor} 积分", color = tint) })
                                    if (s.strategy == "优先级") SettingsRow("降级阈值", { edit = Edit.THRESHOLD },
                                        trailing = { Text(if (s.threshold == 0) "已关闭" else "${s.threshold} 积分", color = tint) })
                                }
                            }
                        }
                        Panel.ACCESS -> item {
                            SettingsCard {
                                SettingsRow("接口地址", { ctx.copyProxyText(s.address) }, s.address, trailing = { Text("复制", color = tint) })
                                SettingsRow("访问密钥", { act("key") }, trailing = { Text("复制", color = tint) })
                                SettingsRow("监听端口", { if (s.running) notify("请先关闭反代") else edit = Edit.PORT }, trailing = { Text(s.port.toString(), color = tint) })
                            }
                        }
                        Panel.USAGE -> item { ProxyUsage(s) }
                        Panel.LOGS -> {
                            item { SettingsCard {
                                SettingsSwitchRow("记录运行日志", s.trace, s.running && !s.busy) { act("trace") }
                                if (s.logs.isNotEmpty()) SettingsRow("清空记录", { act("clear") }) else SettingsRow("暂无运行日志")
                            } }
                            items(s.logs) { line -> SettingsCard { SettingsRow(line) } }
                        }
                        Panel.HEALTH -> item { SettingsCard {
                            SettingsRow("本机网关", summary = s.status)
                            SettingsRow("监听地址", summary = s.address)
                            if (s.running) {
                                SettingsRow("控制连接", summary = "已连接")
                                if (s.channels.isEmpty()) SettingsRow("暂无已授权渠道")
                                s.channels.forEach { ch -> SettingsRow(ch.name, summary = when {
                                    !ch.enabled -> "已停用"
                                    ch.models.isEmpty() -> "未获取到模型"
                                    else -> "已获取 ${ch.models.size} 个模型"
                                }) }
                            }
                        } }
                    }
                }
            }
        }
    }
    edit?.let { e ->
        var number by remember(e) { mutableStateOf(when (e) {
            Edit.PORT -> s.port; Edit.FLOOR -> s.floor; else -> s.threshold
        }.toString()) }
        ChatSelectionSheet(e.title, onDismiss = { edit = null }, showCloseButton = false,
            titleTextAlign = TextAlign.Start, titleFontSize = 20.sp, footer = {
                if (e != Edit.ADD) ProxyAction("保存", !s.busy) {
                    val range = if (e == Edit.PORT) 1024..65535 else 0..99999999
                    if ((number.toIntOrNull() ?: -1) !in range) notify("请输入 ${range.first}–${range.last} 的整数")
                    else { edit = null; act(e.op, number) }
                }
            }) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                if (e == Edit.ADD) s.providers.forEach { provider ->
                    SettingsRow(provider, { edit = null; selected = provider; act("add", provider) })
                } else BasicTextField(number, { if (it.length <= 8 && it.all(Char::isDigit)) number = it },
                    modifier = Modifier.managedInput().fillMaxWidth().background(tint.copy(.09f), RoundedCornerShape(16.dp)).padding(18.dp),
                    singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    textStyle = MiuixTheme.textStyles.body1.copy(color = MiuixTheme.colorScheme.onSurface))
            }
        }
    }
}

@Composable
internal fun ProxyPowerRow(s: ProxyState, toggle: () -> Unit) {
    SettingsSwitchRow("反代总开关", s.running, !s.busy, "proxy-power", summary = s.status) { toggle() }
}

@Composable
private fun ProxyHome(s: ProxyState, toggle: () -> Unit, open: (Panel) -> Unit, copy: () -> Unit) {
    val accent = tint
    val today = s.days.lastOrNull()
    val fraction = if (today != null && today > 0) (s.stream.toFloat() / today).coerceIn(0f, 1f) else 0f
    Column {
        SettingsCard {
            ProxyPowerRow(s, toggle)
            Column(Modifier.fillMaxWidth().spaceTap { open(Panel.USAGE) }.padding(horizontal = 18.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("今日请求", color = muted, fontSize = 14.sp)
                        Text(today?.let { "$it 次" } ?: "—", fontSize = 32.sp, fontWeight = FontWeight.SemiBold)
                    }
                    Canvas(Modifier.size(96.dp, 62.dp)) {
                        val center = Offset(size.width * .5f, size.height * .5f)
                        for (i in 0..3) {
                            val point = Offset(size.width * (if (i < 2) .14f else .86f), size.height * (if (i % 2 == 0) .24f else .76f))
                            drawLine(accent.copy(.45f), center, point, 2.dp.toPx())
                            drawCircle(accent, 5.dp.toPx(), point)
                        }
                        drawCircle(accent.copy(.16f), 21.dp.toPx(), center)
                        drawCircle(accent, 13.dp.toPx(), center)
                        drawCircle(Color.White, 4.dp.toPx(), center)
                    }
                }
                Spacer(Modifier.height(12.dp))
                Box(Modifier.fillMaxWidth().height(8.dp).background(accent.copy(.18f), RoundedCornerShape(6.dp))) {
                    Box(Modifier.fillMaxHeight().fillMaxWidth(fraction).background(accent, RoundedCornerShape(6.dp)))
                }
                Row(Modifier.fillMaxWidth().padding(vertical = 14.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("流式  ${if (today == null) "—" else s.stream}", color = muted, fontSize = 13.sp)
                    Text("非流式  ${today?.let { (it - s.stream).coerceAtLeast(0) } ?: "—"}", color = muted, fontSize = 13.sp)
                }
            }
            Row(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp)) { ProxyAction("复制接口地址", true, copy) }
        }
        SettingsSectionTitle("服务管理 · 仅本机")
        SettingsCard {
            ProxyLink(Panel.CHANNELS, DaiyuIcons.Gateway, if (s.running) "${s.channels.count { it.enabled }} / ${s.channels.size}" else "—", open)
            ProxyLink(Panel.CREDITS, DaiyuIcons.Balance, s.automation?.status ?: "—", open)
            ProxyLink(Panel.MODELS, DaiyuIcons.Provider, if (s.running) "${s.models.size} 个" else "—", open)
            ProxyLink(Panel.POLICY, DaiyuIcons.SubAgent, s.strategy, open)
            ProxyLink(Panel.ACCESS, DaiyuIcons.Terminal, "端口 ${s.port}", open)
        }
        SettingsSectionTitle("数据与诊断")
        SettingsCard {
            ProxyLink(Panel.USAGE, DaiyuIcons.Chart, if (s.running) "${s.tokens} Token" else "—", open)
            ProxyLink(Panel.LOGS, DaiyuIcons.File, if (s.trace) "记录中" else "已暂停", open)
            ProxyLink(Panel.HEALTH, DaiyuIcons.Shield, "", open)
        }
    }
}

@Composable
private fun ProxyLink(panel: Panel, icon: ImageVector, value: String, open: (Panel) -> Unit) {
    SettingsRow(panel.title, { open(panel) }, leading = { DaiyuIcon(icon, null, tint = tint, size = 22.dp) }, trailing = {
        Text(value, Modifier.widthIn(max = 92.dp), color = muted, fontSize = 13.sp)
        DaiyuIcon(DaiyuIcons.ChevronRight, null, tint = muted, size = 18.dp)
    })
}

@Composable
private fun ProxyUsage(s: ProxyState) {
    var index by remember { mutableIntStateOf(6) }
    SettingsCard {
        if (s.days.none { it > 0 }) SettingsRow("暂无用量数据") else {
            SettingsRow(if (index == 6) "今天" else "${6 - index} 天前", trailing = { Text("${s.days[index]} 次", color = tint) })
            Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.Bottom) {
                s.days.forEachIndexed { day, count ->
                    Column(Modifier.weight(1f).spaceTap { index = day }, horizontalAlignment = Alignment.CenterHorizontally) {
                        Box(Modifier.width(18.dp).height((124f * count / s.days.max()).dp)
                            .background(tint.copy(if (day == index) 1f else .28f), RoundedCornerShape(9.dp)))
                        Text(if (day == 6) "今天" else "-${6 - day}", Modifier.padding(vertical = 8.dp), color = muted, fontSize = 12.sp)
                    }
                }
            }
            SettingsRow("今日 Token", trailing = { Text(s.tokens.toString(), color = tint) })
        }
    }
}
