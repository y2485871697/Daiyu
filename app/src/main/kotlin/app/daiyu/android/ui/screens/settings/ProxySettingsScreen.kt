package app.daiyu.android.ui.screens.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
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
import app.daiyu.android.ui.components.WithoutPressRipple
import app.daiyu.android.ui.components.managedInput
import app.daiyu.android.ui.icons.DaiyuIcon
import app.daiyu.android.ui.icons.DaiyuIcons
import app.daiyu.android.ui.navigation.PageBackHandler
import app.daiyu.android.ui.navigation.PageBackStack
import app.daiyu.android.ui.screens.chat.conversation.ChatSelectionSheet
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

import androidx.compose.foundation.text.selection.SelectionContainer
import org.json.JSONArray

private enum class Panel(val title: String) {
    HOME("反代"), TRAE("TRAE 国服设置"), CHANNELS("渠道管理"), DETAIL("渠道详情"), ACCOUNTS("账号池"), MODELS("模型管理"),
    CREDITS("积分自动化"), POLICY("分配策略"), ACCESS("接入设置"), USAGE("用量统计"), LOGS("运行日志"), HEALTH("连接诊断")
}
private enum class Edit(val title: String, val op: String = "", val range: IntRange? = null, val unit: String = "积分") {
    WINDOW("临期范围", "policy_window_hours", 24..168, "小时"), MINIMUM("最低临期积分", "policy_minimum", 0..100000),
    COOLDOWN("切换冷却", "policy_cooldown", 5..120, "分钟"), AHEAD("提前续期", "trae_ahead_days", 1..7, "天"),
    ADD("添加渠道"), PORT("监听端口", "port"), FLOOR("停用阈值", "floor"), THRESHOLD("降级阈值", "threshold"),
    SCOPE("仅本机访问"), DOCS("接口说明"), CLEAR("清空运行日志？"), ADDRESS("本机接口地址")
}
private val tint: Color @Composable get() = ProxyTone.Violet.color
private val muted: Color @Composable get() = MiuixTheme.colorScheme.onSurfaceVariantSummary

// A separate frame per visit: diagnostics, usage and channels can all lead to the same detail page.
private class Visit(val page: Panel, val id: String, initialQuery: String) {
    var query by mutableStateOf(initialQuery)
    var filter by mutableIntStateOf(0)
    var day by mutableIntStateOf(6)
    var position = 0 to 0
}

@Composable
internal fun ProxySettingsScreen(onBack: () -> Unit, modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    val state by ProxyRuntime.state.collectAsState()
    ProxyPages(state, onBack, modifier) { op, value -> ProxyRuntime.action(ctx, op, value) }
}

@Composable
internal fun ProxyPages(s: ProxyState, onBack: () -> Unit, modifier: Modifier = Modifier, submit: (String, String) -> Unit) {
    val ctx = LocalContext.current
    val stack = remember { mutableStateListOf(Visit(Panel.HOME, "", "")) }
    val visit = stack.last()
    val page = visit.page
    val list = remember(visit) { LazyListState(visit.position.first, visit.position.second) }
    val channel = s.channels.find { it.provider.id == visit.id }
    var edit by remember { mutableStateOf<Edit?>(null) }
    var info by remember { mutableStateOf<ProxyInfo?>(null) }
    fun open(next: Panel, id: String = "", query: String = "") {
        if (stack.last() !== visit) return
        visit.position = list.firstVisibleItemIndex to list.firstVisibleItemScrollOffset
        stack.add(Visit(next, id, query))
    }
    val back: () -> Unit = {
        if (stack.last() === visit) {
            if (stack.size == 1) onBack() else stack.removeAt(stack.lastIndex)
        }
    }
    fun act(name: String, value: String = "") { if (!s.busy) submit(name, value) }
    fun notify(message: String) = Toast.makeText(ctx, message, Toast.LENGTH_SHORT).show()
    fun refresh() { if (s.enabled) act("refresh") else notify(s.status) }
    fun copyAddress() {
        runCatching { checkNotNull(ctx.getSystemService(ClipboardManager::class.java)).setPrimaryClip(ClipData.newPlainText("反代", s.address)) }
            .onSuccess { notify("已复制接口地址") }.onFailure { edit = Edit.ADDRESS }
    }
    fun port() { if (s.running) notify("请先关闭反代") else if (!s.busy) edit = Edit.PORT }
    fun add() {
        when {
            !s.running -> notify("请先开启反代")
            s.pending != null -> notify("已有授权进行中")
            page == Panel.CHANNELS -> edit = Edit.ADD
            channel != null -> act("add", visit.id)
        }
    }
    val title = if (page == Panel.ACCOUNTS && channel != null) "账号池 · ${channel.name}" else page.title
    PageBackStack(visit.takeUnless { page == Panel.HOME }, stack.getOrNull(stack.size - 2)?.takeUnless { it.page == Panel.HOME }) {
        if (page != Panel.HOME) PageBackHandler(onBack = back)
        WithoutPressRipple {
            key(visit) {
                SettingsScaffoldPage(title, back, modifier, listState = list, actions = {
                    when (page) {
                        Panel.CHANNELS, Panel.ACCOUNTS, Panel.DETAIL -> ProxyToolbarIcon(DaiyuIcons.Add,
                            if (page == Panel.CHANNELS) "添加渠道" else "添加账号", "proxy-add", !s.busy, ::add)
                        Panel.HOME, Panel.HEALTH -> ProxyToolbarIcon(ProxyArt.refresh, "刷新", "proxy-refresh", !s.busy, ::refresh)
                        else -> Unit
                    }
                }) {
                    when (page) {
                        Panel.HOME -> item(key = "proxy-home") { ProxyHome(s, { act("toggle") }, { open(it) }, ::copyAddress) { act("key") } }
                        Panel.CHANNELS -> item { ProxyChannels(s, { open(Panel.TRAE) }) { open(Panel.DETAIL, it) } }
                        Panel.TRAE -> item {
                            PoolOptions(s, true, { if (!s.busy) edit = it }, ::act)
                        }
                        Panel.DETAIL -> item {
                            ProxyDetail(s, channel, { act("channel", visit.id) }, ::add,
                                { if (channel?.enabled == true) open(Panel.MODELS, query = channel.name) else notify("请先启用此渠道") },
                                { open(Panel.ACCOUNTS, visit.id) }, { open(Panel.HEALTH) }, { open(Panel.TRAE) })
                        }
                        Panel.ACCOUNTS -> item { ProxyAccounts(channel, s.poolSettings) { info = it } }
                        Panel.MODELS -> {
                            val catalog = s.channels.filter { it.ready }.flatMap { c -> c.models.map { c to it } }
                            val rows = catalog.filter { (c, model) ->
                                "${c.name} $model".contains(visit.query.trim(), true) &&
                                    (visit.filter == 0 || (visit.filter == 2) == (model in c.closed))
                            }
                            item {
                                Column {
                                    SettingsSearch(visit.query, { visit.query = it }, "搜索模型或渠道", "proxy-search")
                                    ProxyTabs(listOf("全部", "已开放", "已关闭"), visit.filter) { visit.filter = it }
                                    ProxyHeading("模型列表", "${rows.size} 个")
                                }
                            }
                            if (rows.isEmpty()) item { ProxyBlank(if (catalog.isEmpty()) "请先启用一个可用渠道" else "没有符合条件的模型", ProxyArt.model) }
                            items(rows.size, key = { i -> "model:${rows[i].first.provider.id}:${rows[i].second}" }) { index ->
                                val (c, model) = rows[index]
                                ProxyListCell(index, rows.size) {
                                    SettingsSwitchRow(model, model !in c.closed, tag = "proxy-model:${c.provider.id}:$model", busy = s.busy,
                                        summary = c.name, leading = { ProxyIcon(ProxyArt.model, c.provider.tone()) }) { on ->
                                        act("model", JSONArray().put(c.provider.id).put(model).put(on).toString())
                                    }
                                }
                            }
                        }
                        Panel.CREDITS -> item { ProxyCreditsPanel(s.automation, s.busy, submit) }
                        Panel.POLICY -> item {
                            Column {
                                ProxyPolicy(s, { act("strategy", it) }, { edit = Edit.FLOOR }, { edit = Edit.THRESHOLD })
                                if (s.running && s.poolSettings != null) PoolOptions(s, false, { if (!s.busy) edit = it }, ::act)
                            }
                        }
                        Panel.ACCESS -> item {
                            ProxyAccess(s, ::copyAddress, ::port, { edit = Edit.SCOPE }, { edit = Edit.DOCS })
                        }
                        Panel.USAGE -> item { ProxyUsage(s, visit.day, { visit.day = it }) { open(Panel.DETAIL, it) } }
                        Panel.LOGS -> item { ProxyLogs(s, visit.filter, { visit.filter = it }, { edit = Edit.CLEAR }) { info = it } }
                        Panel.HEALTH -> item {
                            ProxyHealth(s, ::refresh, { edit = Edit.SCOPE }, ::port, { open(Panel.CHANNELS) }) { open(Panel.DETAIL, it) }
                        }
                    }
                }
            }
        }
    }
    val dismiss = { edit = null }
    s.pending?.let { login ->
        ProxyLoginSheet(
            login, s.busy,
            paste = if (login.pasteable) ({ link -> act("paste", link) }) else null,
            cancel = { act("cancel") }
        )
    }
    info?.let { ProxyInfoSheet(it, dismiss = { info = null }) }
    edit?.let { e ->
        when (e) {
            Edit.ADD -> ProxyProviderSheet(s.providers, dismiss) { id -> dismiss(); act("add", id) }
            Edit.SCOPE -> ProxyInfoSheet(ProxyInfo(e.title, "监听地址为 127.0.0.1，仅供本机应用访问；不开放局域网和公网。"), dismiss)
            Edit.DOCS -> ProxyInfoSheet(ProxyInfo(e.title, "在客户端填入接口地址和访问密钥，选择 Chat Completions 兼容模式。",
                listOf("GET" to "/v1/models", "POST" to "/v1/chat/completions")), dismiss,
                if (s.running) "复制访问密钥" else null, !s.busy) { act("key") }
            Edit.CLEAR -> ProxyInfoSheet(ProxyInfo(e.title, "清空运行日志，不会更改用量统计或渠道配置。"), dismiss,
                "确认清空", s.running && !s.busy) { dismiss(); act("clear") }
            Edit.ADDRESS -> ChatSelectionSheet(e.title, onDismiss = dismiss, showCloseButton = false,
                titleTextAlign = TextAlign.Center, titleFontSize = 20.sp) {
                SelectionContainer { Text("长按下方地址复制\n${s.address}", Modifier.padding(18.dp)) }
            }
            else -> ProxyNumberSheet(e, s, dismiss) { dismiss(); act(e.op, it) }
        }
    }
}

@Composable
private fun PoolOptions(s: ProxyState, renewal: Boolean, edit: (Edit) -> Unit, act: (String, String) -> Unit) {
    val t = s.poolSettings ?: return ProxyBlank("请先开启反代", ProxyArt.channel)
    @Composable fun option(e: Edit, value: Int, summary: String? = null) {
        SettingsRow(e.title, { edit(e) }, summary, trailing = {
            Text("$value ${e.unit}", color = muted, fontSize = 14.sp)
            ProxyArrow()
        })
    }
    if (!renewal) {
        SettingsSectionTitle("额度到期")
        SettingsCard {
            SettingsSwitchRow("临期优先", t.expiryFirst, busy = s.busy,
                summary = "三种策略均适用。新分配时，负载相同则优先使用额度最早到期的账号。",
                leading = { ProxyIcon(ProxyArt.gear, ProxyTone.Gold) }) { act("policy_expiry_first", it.toString()) }
            if (t.expiryFirst) {
                option(Edit.WINDOW, t.hours)
                option(Edit.MINIMUM, t.minimum, "按各渠道最早到期的一批剩余额度计算")
                option(Edit.COOLDOWN, t.cooldown)
            }
        }
    } else {
        SettingsSectionTitle("登录凭证")
        SettingsCard {
            SettingsSwitchRow("Token 自动续期", t.autoRenew, busy = s.busy,
                summary = "反代运行时自动续期，不改变积分到期时间。",
                leading = { ProxyIcon(ProxyArt.lock, ProxyTone.Teal) }) { act("trae_auto_renew", it.toString()) }
            if (t.autoRenew) option(Edit.AHEAD, t.ahead)
        }
    }
}

@Composable
private fun ProxyNumberSheet(e: Edit, s: ProxyState, dismiss: () -> Unit, save: (String) -> Unit) {
    val port = e == Edit.PORT
    var number by remember(e) { mutableStateOf(when (e) {
        Edit.WINDOW -> s.poolSettings?.hours?.toString().orEmpty()
        Edit.MINIMUM -> s.poolSettings?.minimum?.toString().orEmpty()
        Edit.COOLDOWN -> s.poolSettings?.cooldown?.toString().orEmpty()
        Edit.AHEAD -> s.poolSettings?.ahead?.toString().orEmpty()
        Edit.PORT -> s.port.toString(); Edit.FLOOR -> s.floor; else -> s.threshold
    }) }
    var error by remember(e) { mutableStateOf("") }
    ChatSelectionSheet(e.title, onDismiss = dismiss, showCloseButton = false,
        titleTextAlign = TextAlign.Center, titleFontSize = 20.sp, footer = {
            ProxyAction("保存", !s.busy && (port != s.running)) {
                when {
                    e.range != null && (!number.matches(Regex("[0-9]{1,6}")) || (number.toIntOrNull() ?: -1) !in e.range) ->
                        error = "请输入 ${e.range.first} 至 ${e.range.last} 之间的整数"
                    port && (!number.matches(Regex("[0-9]{4,5}")) || (number.toIntOrNull() ?: 0) !in 1024..65535) -> error = "请输入 1024 至 65535 之间的整数"
                    !port && !number.matches(Regex("[0-9]+([.][0-9]{1,2})?")) -> error = "请填写非负数，最多两位小数"
                    else -> save(number)
                }
            }
        }) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(12.dp)) {
            Text(when (e) {
                Edit.WINDOW -> "未来 24 至 168 小时内到期的积分参与优先分配。"
                Edit.MINIMUM -> "按各渠道原有额度单位计算，不换算。范围 0 至 100000。"
                Edit.COOLDOWN -> "5 至 120 分钟内保持临期偏好。账号忙或不可用时仍会换号。"
                Edit.AHEAD -> "在 Token 到期前 1 至 7 天自动续期。不会延长积分有效期。"
                Edit.PORT -> "使用 1024 至 65535 的整数。修改后请重新复制接口地址。"
                Edit.FLOOR -> "余额小于或等于此值时视为耗尽。"
                else -> "仅优先级模式有效。余额低于此值时优先切换，填 0 关闭。"
            }, color = muted, fontSize = 14.sp)
            Text(if (port) "端口号" else e.unit, Modifier.padding(vertical = 10.dp), color = tint, fontSize = 13.sp)
            BasicTextField(number, { if (it.length <= 10) { number = it; error = "" } },
                modifier = Modifier.testTag("proxy-number").managedInput().fillMaxWidth().background(tint.copy(.09f), RoundedCornerShape(16.dp)).padding(18.dp),
                singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = if (port || e.range != null) KeyboardType.Number else KeyboardType.Decimal),
                textStyle = MiuixTheme.textStyles.body1.copy(color = MiuixTheme.colorScheme.onSurface))
            if (error.isNotEmpty()) Text(error, Modifier.padding(top = 8.dp), color = ProxyTone.Pink.color, fontSize = 13.sp)
        }
    }
}

@Composable
internal fun ProxyPowerRow(s: ProxyState, toggle: () -> Unit) {
    Row(Modifier.fillMaxWidth().testTag("proxy-power").toggleable(value = s.enabled, role = Role.Switch, enabled = !s.busy,
        onValueChange = { toggle() }).heightIn(min = 68.dp).padding(horizontal = 18.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("反代总开关", fontSize = 17.sp, fontWeight = FontWeight.Medium)
        Spacer(Modifier.width(10.dp))
        Box(Modifier.weight(1f).padding(end = 6.dp)) { ProxyStatus(s) }
        // The row blocks input while saving; the passive track keeps its confirmed colors.
        SettingsSwitch(s.enabled, null, colors = settingsRowSwitchColors())
    }
}

@Composable
internal fun ProxyStatus(s: ProxyState) {
    when {
        !s.running || s.status != "运行中" -> ProxyBadge(if (s.status == "未开启") "已关闭" else s.status, ProxyTone.Violet)
        s.models.isEmpty() -> ProxyBadge("暂无模型", ProxyTone.Gold)
        else -> ProxyBadge(s.status, ProxyTone.Green)
    }
}

@Composable
private fun ProxyHome(s: ProxyState, toggle: () -> Unit, open: (Panel) -> Unit, copy: () -> Unit, copyKey: () -> Unit) {
    val accent = tint
    val today = s.days.lastOrNull()
    Column {
        SettingsCard {
            ProxyPowerRow(s, toggle)
            Box(Modifier.padding(horizontal = 20.dp).fillMaxWidth().height(1.dp).background(tint.copy(.15f)))
            Column(Modifier.fillMaxWidth().padding(horizontal = 18.dp)) {
                Row(Modifier.fillMaxWidth().heightIn(min = 126.dp).spaceTap { open(Panel.USAGE) },
                    verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("今日请求", color = muted, fontSize = 14.sp)
                            Spacer(Modifier.width(6.dp))
                            DaiyuIcon(ProxyArt.info, null, tint = muted, size = 15.dp)
                        }
                        Row(verticalAlignment = Alignment.Bottom) {
                            Text(today?.let { "%,d".format(it) } ?: "—", fontSize = 38.sp, fontWeight = FontWeight.SemiBold)
                            if (today != null) Text("次", Modifier.padding(6.dp), color = muted, fontSize = 14.sp)
                        }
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
                ProxyCreditsOverview(s.channels)
            }
            ProxyAddress(s.address, copy, copyKey, s.running, s.busy)
        }
        Row(Modifier.fillMaxWidth().padding(end = 24.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.Bottom) {
            SettingsSectionTitle("服务管理")
            Row(Modifier.padding(bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                DaiyuIcon(ProxyArt.lock, null, tint = muted, size = 15.dp)
                Text(" 仅本机", color = muted, fontSize = 13.sp)
            }
        }
        SettingsCard {
            ProxyLink(Panel.CHANNELS, ProxyArt.channel, ProxyTone.Teal, if (s.running) "${s.channels.count { it.ready }} / ${s.channels.size} 可用" else "—", open)
            ProxyLink(Panel.MODELS, ProxyArt.model, ProxyTone.Blue, if (s.running) "${s.models.size} 个" else "—", open)
            ProxyLink(Panel.POLICY, ProxyArt.route, ProxyTone.Violet, s.strategy, open)
            ProxyLink(Panel.ACCESS, ProxyArt.gear, ProxyTone.Gold, "端口 ${s.port}", open)
            ProxyLink(Panel.CREDITS, DaiyuIcons.Balance, ProxyTone.Pink, s.automation?.status ?: "—", open)
        }
        SettingsSectionTitle("数据与诊断")
        SettingsCard {
            ProxyLink(Panel.USAGE, ProxyArt.chart, ProxyTone.Teal, if (s.running) "${compactCount(s.tokens)} Token" else "—", open)
            ProxyLink(Panel.LOGS, ProxyArt.log, ProxyTone.Blue, if (s.running) "记录中" else "—", open)
            ProxyLink(Panel.HEALTH, ProxyArt.pulse, ProxyTone.Pink, if (s.running) "${s.channels.count { it.needsAttention }} 项待处理" else "—", open)
        }
    }
}

@Composable
private fun ProxyLink(panel: Panel, icon: ImageVector, tone: ProxyTone, value: String, open: (Panel) -> Unit) {
    SettingsRow(panel.title, { open(panel) }, leading = { DaiyuIcon(icon, null, tint = tone.color, size = 22.dp) }, trailing = {
        Text(value, Modifier.widthIn(max = 92.dp), color = muted, fontSize = 13.sp)
        DaiyuIcon(DaiyuIcons.ChevronRight, null, tint = muted, size = 18.dp)
    })
}
