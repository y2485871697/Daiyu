package app.daiyu.android.ui.screens.settings

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import app.daiyu.android.ui.haptics.selectable
import app.daiyu.android.ui.components.rememberBottomSheetAction
import app.daiyu.android.ui.haptics.clickable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.Icon
import app.daiyu.android.ui.app.LocalAppearanceDark
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.unit.em
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.daiyu.android.R
import app.daiyu.android.diagnostics.RuntimeDiagnostics
import app.daiyu.android.diagnostics.RuntimeDiagnostics.StBalanceEvent
import app.daiyu.android.stapi.StAccountInfo
import app.daiyu.android.stapi.StBalanceIssue
import app.daiyu.android.stapi.StQuotaEvidence
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import app.daiyu.android.stapi.StPickerAccounts
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.daiyu.android.stapi.StAccountService
import app.daiyu.android.ui.components.StVisibleGroup
import app.daiyu.android.ui.screens.chat.conversation.ChatSelectionSheet
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal fun isStApi(value: String): Boolean = app.daiyu.android.model.catalog.isStModelEndpoint(value)

/** The artwork is 740:320; keep the overlay in its left half on compact as well as wide screens. */
@Composable
private fun StInvitation(ready: Boolean, onRegister: () -> Unit) {
    val capsule = RoundedCornerShape(50)
    BoxWithConstraints(Modifier.widthIn(max = 380.dp).fillMaxWidth().aspectRatio(740f / 320f)
        .clip(RoundedCornerShape(20.dp)).background(Color(0xff192654)).testTag("st-invitation")
        .clickable(enabled = ready, role = Role.Button, onClick = onRegister)) {
        Image(painterResource(R.drawable.st_invite), null, Modifier.matchParentSize(), contentScale = ContentScale.Crop)
        val w = maxWidth
        val density = LocalDensity.current
        fun type(fraction: Float) = with(density) { (w * fraction).toSp() }
        Column(Modifier.fillMaxSize().padding(start = w * .06f, top = w * .065f, bottom = w * .06f),
            verticalArrangement = Arrangement.SpaceBetween) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("ST API", fontSize = type(.037f), lineHeight = type(.048f), fontWeight = FontWeight.Bold,
                    letterSpacing = .035.em, color = Color.White)
                Text("推广", Modifier.padding(start = 8.dp).border(1.dp, Color(0x63c9d6ff), RoundedCornerShape(5.dp))
                    .padding(horizontal = 6.dp, vertical = 1.dp), color = Color(0xffdde7ff),
                    fontSize = type(.0265f), lineHeight = type(.036f))
            }
            Text("一个 Key，多种模型", color = Color.White, fontWeight = FontWeight.Bold, maxLines = 1,
                letterSpacing = (-.03).em, fontSize = type(.0535f), lineHeight = type(.072f))
            Row(Modifier.height(w * .089f).background(Brush.linearGradient(listOf(Color(0x3bc2eaff),
                Color(0x2e77b1ff), Color(0x4094d9ff))), capsule).border(1.dp, Brush.verticalGradient(
                    listOf(Color(0xabd6f4ff), Color(0x75b6e3ff))), capsule)
                .padding(start = w * .041f, end = w * .036f), verticalAlignment = Alignment.CenterVertically) {
                Text("邀请注册", fontSize = type(.035f), lineHeight = type(.046f), color = Color.White,
                    letterSpacing = .025.em, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.width(w * .0195f))
                Image(painterResource(R.drawable.st_signup_plane), null, Modifier.size(w * .0455f))
            }
        }
    }
}

@Composable
internal fun StConnectSheet(enabled: Boolean, saving: Boolean, error: String?, onDismiss: () -> Unit,
    onVerified: (String) -> Unit) {
    val colors = MiuixTheme.colorScheme
    val context = LocalContext.current
    // Never put credentials in saved instance state, intent extras, tags or exception text.
    var input by remember { mutableStateOf("") }
    var visible by remember { mutableStateOf(false) }
    var checking by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    val dark = LocalAppearanceDark.current
    val accent = if (dark) colors.primary else Color(0xff82718f)
    val keyTint = if (dark) colors.onSurfaceVariantSummary else Color(0xff827694)
    var focused by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val submit by rememberUpdatedState(onVerified)
    val active by rememberUpdatedState(enabled)
    val ready = enabled && !saving && !checking
    LaunchedEffect(enabled) { if (!enabled) visible = false }
    ChatSelectionSheet("接入 ST API", onDismiss, showCloseButton = false, dismissEnabled = !saving,
        titleStart = {
            val finishSignup = rememberBottomSheetAction()
            val close by rememberUpdatedState(onDismiss)
            Row(Modifier.width(62.dp).height(31.dp).testTag("st-back-to-templates")
                .clickable(enabled = !saving, role = Role.Button) { finishSignup { close() } }, verticalAlignment = Alignment.CenterVertically) {
                Icon(painterResource(R.drawable.st_signup_back), null, Modifier.padding(start = 3.dp).size(21.dp), tint = accent)
                Spacer(Modifier.width(3.dp))
                Text("模板", color = accent, fontSize = 14.sp, fontWeight = FontWeight.Medium)
            }
        }, titleEnd = { Spacer(Modifier.width(62.dp)) }) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 3.dp).verticalScroll(rememberScrollState()).imePadding(),
            horizontalAlignment = Alignment.CenterHorizontally) {
            StInvitation(ready) { openRetainedSettingsLink(context, "st_invite") }
            Row(Modifier.fillMaxWidth().padding(top = 5.dp).heightIn(min = 38.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("API Key", Modifier.weight(1f), fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = colors.onSurface)
                Text("清除", Modifier.testTag("st-key-clear").clickable(enabled = ready && input.isNotEmpty()) {
                    input = ""; visible = false; problem = null
                }.padding(vertical = 8.dp), fontSize = 13.sp, lineHeight = 19.sp, fontWeight = FontWeight.Medium, color = accent)
            }
            val fieldShape = RoundedCornerShape(16.dp)
            Row(Modifier.fillMaxWidth().heightIn(min = 51.dp)
                .background(if (dark) colors.surfaceVariant else Color(0xfff1eef8), fieldShape)
                .border(1.dp, when { focused -> colors.primary; dark -> keyTint.copy(alpha = .33f)
                    else -> Color(0xffe9e4f2) }, fieldShape).padding(start = 14.dp, end = 7.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Icon(painterResource(R.drawable.st_signup_key), null, Modifier.size(20.dp), tint = keyTint)
                Spacer(Modifier.width(10.dp))
                BasicTextField(value = input, onValueChange = { value ->
                    if (value.length <= 8192) { input = value; problem = null }
                }, modifier = Modifier.weight(1f).onFocusChanged { focused = it.isFocused }.testTag("st-api-key"), enabled = ready, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
                    textStyle = TextStyle(fontSize = 15.sp, letterSpacing = if (visible) .02.em else .13.em, color = colors.onSurface), cursorBrush = SolidColor(colors.primary),
                    decorationBox = { field -> Box(Modifier.padding(vertical = 14.dp)) {
                        if (input.isEmpty()) Text("sk-", fontSize = 14.sp, lineHeight = 20.sp, color = keyTint)
                        field()
                    } })
                Box(Modifier.size(48.dp).clickable(enabled = ready && input.isNotEmpty(), role = Role.Button) {
                    visible = !visible
                }, contentAlignment = Alignment.Center) {
                    if (visible) Icon(Icons.Rounded.VisibilityOff, "隐藏密钥", Modifier.size(21.dp), tint = keyTint)
                    else Icon(painterResource(R.drawable.st_signup_eye), "显示密钥", Modifier.size(21.dp), tint = keyTint)
                }
            }
            (problem ?: error)?.let { Text(it, Modifier.padding(top = 8.dp), color = colors.onSurfaceVariantSummary, fontSize = 13.sp) }
            val canConnect = ready && input.isNotBlank()
            val actionShape = RoundedCornerShape(17.dp)
            Row(Modifier.padding(top = 14.dp, bottom = 1.dp).fillMaxWidth().heightIn(min = 56.dp).clip(actionShape)
                .background(if (dark) colors.primary.copy(alpha = .13f) else Color(0xffefeaf3))
                .border(1.dp, if (dark) accent.copy(alpha = .25f) else Color(0xffe4dcec), actionShape).testTag("st-connect")
                .clickable(enabled = canConnect, role = Role.Button) {
                    val key = input.trim()
                    if (checking || !active) return@clickable
                    if (!key.startsWith("sk-") || key.length < 4 || key.any { it.code !in 33..126 }) {
                        problem = "请输入完整的 sk- 密钥"; return@clickable
                    }
                    visible = false; checking = true; problem = null
                    scope.launch {
                        try {
                            StAccountService.lookup(key)
                            if (active && input.trim() == key) submit(key)
                        } catch (e: CancellationException) { throw e }
                        catch (_: Exception) { problem = "暂时无法确认分组，请检查密钥、网络或稍后再试。" }
                        finally { checking = false }
                    }
                }.padding(horizontal = 15.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(32.dp).background(if (dark) Color(0xff78688b) else Color(0xff8e7c9e),
                    RoundedCornerShape(11.dp)), contentAlignment = Alignment.Center) {
                    Icon(painterResource(R.drawable.st_signup_link), null, Modifier.size(19.dp), tint = Color.White)
                }
                Text(when { saving -> "正在保存"; checking -> "正在连接"; else -> "连接并管理模型" },
                    Modifier.padding(start = 11.dp), fontWeight = FontWeight.Medium,
                    color = if (dark) colors.onSurface else Color(0xff645670), fontSize = 15.sp, lineHeight = 22.sp)
                Box(Modifier.weight(1f).padding(start = 8.dp, end = 12.dp), contentAlignment = Alignment.Center) {
                    Image(painterResource(R.drawable.st_signup_orbit), null, Modifier.size(100.dp, 54.dp), contentScale = ContentScale.Fit)
                }
                Icon(painterResource(R.drawable.st_signup_next), null, Modifier.size(19.dp),
                    tint = if (dark) accent else Color(0xff75647f))
            }
        }
    }
}

private data class StScene(val art: Int, val ink: Color)
private val scenes = listOf(
    StScene(R.drawable.st_scene_1, Color(0xff143e3b)), StScene(R.drawable.st_scene_2, Color(0xff142f69)),
    StScene(R.drawable.st_scene_3, Color(0xfffff5d6)), StScene(R.drawable.st_scene_4, Color(0xff30212b)),
    StScene(R.drawable.st_scene_5, Color(0xff302b61)), StScene(R.drawable.st_scene_6, Color(0xffffebba)),
)

@Composable
internal fun StAccountCard(apiKey: String, identity: String, enabled: Boolean, endpoint: String,
    balanceFlow: kotlinx.coroutines.flow.StateFlow<app.daiyu.android.balance.BalanceState>?, list: LazyListState) {
    val saved = balanceFlow?.collectAsStateWithLifecycle()?.value
    val independent = StPickerAccounts.independent(saved)
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("st_account_ui", 0) }
    var account by remember(identity, apiKey) { mutableStateOf<StAccountInfo?>(null) }
    var showBalance by remember(identity) { mutableStateOf(prefs.getBoolean("show:$identity", true)) }
    var show by remember(identity, apiKey) { mutableStateOf(false) }
    var unavailable by remember(identity, apiKey) { mutableStateOf(false) }
    if (enabled) StVisibleGroup(list, "st-account", apiKey, sheetOpen = show) {
        StAccountService.followGroup(apiKey)
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle, identity, apiKey, enabled, showBalance, independent) {
        if (!enabled) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            val updates = StAccountService.observe(apiKey)
            if (updates == null) {
                unavailable = true
                return@repeatOnLifecycle
            }
            // The foreground worker and this card share the same key-scoped state and request lock.
            launch { updates.collect { account = it } }
            val automatic = showBalance && !independent
            try {
                val first = StAccountService.refresh(apiKey, automatic)
                unavailable = false
                // A single automatic recheck per visible session, still gated by the service (including 429).
                if (automatic && first.balance == null) {
                    StAccountService.recheckDelay(apiKey)?.let { remaining ->
                        delay(remaining)
                        StAccountService.refresh(apiKey)
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { unavailable = true }
        }
    }
    val info = account
    val amount = StPickerAccounts.amount(info, saved)
    LaunchedEffect(identity, info, independent, amount != null, showBalance) {
        if (info != null) RuntimeDiagnostics.stBalance(RuntimeDiagnostics.currentEpoch(), when {
            !showBalance -> StBalanceEvent.CARD_HIDDEN
            independent && amount == null -> StBalanceEvent.CARD_INDEPENDENT_EMPTY
            independent -> StBalanceEvent.CARD_INDEPENDENT_AVAILABLE
            amount == null -> when (info.balanceIssue) {
                StBalanceIssue.NOT_ENABLED -> StBalanceEvent.CARD_AUTO_NOT_ENABLED
                StBalanceIssue.MISSING -> StBalanceEvent.CARD_AUTO_MISSING
                StBalanceIssue.EMPTY -> StBalanceEvent.CARD_AUTO_NULL_QUOTA
                StBalanceIssue.BAD_FORMAT -> StBalanceEvent.CARD_AUTO_FORMAT
                StBalanceIssue.DENIED -> StBalanceEvent.CARD_AUTO_DENIED
                StBalanceIssue.LIMITED -> StBalanceEvent.CARD_AUTO_LIMITED
                else -> StBalanceEvent.CARD_AUTO_EMPTY
            }
            else -> StBalanceEvent.CARD_AUTO_AVAILABLE
        })
    }
    val caption = info?.group ?: if (unavailable) "分组暂不可用" else "ST API"
    Row(Modifier.padding(start = 16.dp, end = 16.dp, top = 10.dp).fillMaxWidth().clip(RoundedCornerShape(20.dp))
        .background(Brush.horizontalGradient(listOf(Color(0xffe4edff), Color(0xffeee8f8))))
        .testTag("st-account").clickable(enabled = enabled, role = Role.Button) { show = true }.padding(13.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(11.dp)) {
        Image(painterResource(R.drawable.dy_mark_st), null, Modifier.size(43.dp).background(Color.White, RoundedCornerShape(14.dp)).padding(7.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(caption, Modifier.weight(1f, fill = false), fontWeight = FontWeight.Medium, fontSize = 15.sp, color = Color(0xff33354e), maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (info != null) Text(info.ratio, Modifier.padding(start = 6.dp).background(Color(0xaaffffff), RoundedCornerShape(7.dp))
                    .padding(horizontal = 6.dp, vertical = 2.dp), fontSize = 11.sp, color = Color(0xff586084))
            }
            Text(info?.desc.orEmpty().ifBlank { "ST API" }, fontSize = 12.sp, color = Color(0xff696b83), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (showBalance) Column(horizontalAlignment = Alignment.End) {
            Text("账户余额", fontSize = 11.sp, color = Color(0xff696b83))
            val missing = !independent && amount == null && info?.balanceIssue != null
            val status = when {
                !missing -> "—"
                info?.balanceIssue == StBalanceIssue.NOT_ENABLED -> "未开启查询"
                else -> "查看原因"
            }
            Text(amount ?: status, color = Color(0xff35374d),
                fontSize = if (missing) 12.sp else 17.sp, fontWeight = FontWeight.SemiBold)
        }
        Text("›", color = Color(0xff696b83), fontSize = 20.sp)
    }
    if (show) StAccountSheet(info, caption, endpoint.substringAfter("://").substringBefore('/'), showBalance,
        onBalanceChange = { value ->
            showBalance = value
            prefs.edit().putBoolean("show:$identity", value).apply()
        }, onDismiss = { show = false }, amount = amount, independent = independent)
}

@Composable
internal fun StAccountSheet(info: StAccountInfo?, caption: String, host: String, showBalance: Boolean,
    onBalanceChange: (Boolean) -> Unit, onDismiss: () -> Unit, amount: String? = info?.balance,
    independent: Boolean = false) {
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("st_account_ui", 0) }
    val scope = rememberCoroutineScope()
    val subtitle = when {
        !showBalance || amount != null -> "ST API · $host"
        !independent && info?.balanceIssue == StBalanceIssue.NOT_ENABLED -> "未开启账户余额查询"
        else -> "余额暂不可用"
    }
    ChatSelectionSheet("账户信息", onDismiss, showCloseButton = false) {
        val pager = rememberPagerState(initialPage = prefs.getInt("scene", 0).coerceIn(scenes.indices)) { scenes.size }
        LaunchedEffect(pager.settledPage) { prefs.edit().putInt("scene", pager.settledPage).apply() }
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
            HorizontalPager(state = pager, modifier = Modifier.fillMaxWidth().aspectRatio(320f / 134f).clip(RoundedCornerShape(20.dp))) { i ->
                val scene = scenes[i]
                Box(Modifier.fillMaxSize()) {
                    Image(painterResource(scene.art), null, Modifier.matchParentSize(), contentScale = ContentScale.FillBounds)
                    Column(Modifier.align(Alignment.CenterStart).fillMaxWidth(.54f).padding(start = 18.dp),
                        verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        Text("账户余额（元）", color = scene.ink.copy(alpha = .84f), fontSize = 13.sp)
                        Text(if (showBalance) amount ?: "—" else "—", color = scene.ink, fontSize = 27.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(subtitle, color = scene.ink.copy(alpha = .85f), fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
            Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                scenes.forEachIndexed { index, scene ->
                    val selected = index == pager.currentPage
                    Box(Modifier.weight(1f).height(44.dp).testTag("st-scene-$index")
                        .selectable(selected, role = Role.RadioButton) { scope.launch { pager.scrollToPage(index) } },
                        contentAlignment = Alignment.Center) {
                        val frame = if (selected) Modifier.border(2.dp, MiuixTheme.colorScheme.primary,
                            RoundedCornerShape(10.dp)) else Modifier
                        Image(painterResource(scene.art), listOf("烟雨山水", "海岸灯塔", "像素夜车", "猫咪咖啡馆", "琉璃绳结", "月相星盘")[index],
                            modifier = Modifier.fillMaxWidth().height(36.dp).then(frame).padding(3.dp).clip(RoundedCornerShape(7.dp)),
                            alignment = Alignment.CenterEnd, contentScale = ContentScale.Crop)
                    }
                }
            }
            Column(Modifier.padding(top = 6.dp, bottom = 12.dp).clip(RoundedCornerShape(18.dp)).background(MiuixTheme.colorScheme.surface)) {
                StAccountRow("令牌分组", caption)
                StAccountRow("分组倍率", info?.ratio)
                StAccountRow("分组介绍", info?.desc)
                StAccountRow("令牌额度", info?.quota)
                if (showBalance && !independent && amount == null && info?.balanceIssue != null) {
                    val detail = when (info.balanceIssue) {
                        StBalanceIssue.NOT_ENABLED -> "接口提示未开启账户余额查询。若这把密钥已开启「允许查询用户额度」并保存，请向 ST 反馈：/api/usage/token/ 返回成功，但缺少 data.user_quota。"
                        StBalanceIssue.MISSING -> stMissingQuotaDetail(info.quotaEvidence)
                        StBalanceIssue.EMPTY -> "ST 返回的账户额度为空，不能据此判断余额为零。"
                        StBalanceIssue.BAD_FORMAT -> "ST 返回的账户余额格式无法识别。"
                        StBalanceIssue.DENIED -> "ST 拒绝了本次余额查询。"
                        StBalanceIssue.LIMITED -> "ST 已限制查询频率，稍后会自动重试。"
                        else -> "暂时无法读取 ST 账户余额。"
                    }
                    if (info.balanceIssue == StBalanceIssue.MISSING || info.balanceIssue == StBalanceIssue.NOT_ENABLED) {
                        LaunchedEffect(info.balanceIssue, info.quotaEvidence) {
                            RuntimeDiagnostics.stBalance(RuntimeDiagnostics.currentEpoch(), when (info.quotaEvidence) {
                                StQuotaEvidence.TOKEN_ONLY -> StBalanceEvent.SHEET_TOKEN_ONLY
                                StQuotaEvidence.CACHE_HINT -> StBalanceEvent.SHEET_CACHE_HINT
                                StQuotaEvidence.ALLOWED -> StBalanceEvent.SHEET_QUOTA_ALLOWED
                                StQuotaEvidence.DISABLED -> StBalanceEvent.SHEET_QUOTA_DISABLED
                                StQuotaEvidence.OTHER_SHAPE -> StBalanceEvent.SHEET_OTHER_SHAPE
                                StQuotaEvidence.PARSER_MISMATCH -> StBalanceEvent.SHEET_PARSER_MISMATCH
                                StQuotaEvidence.UNVERIFIED -> StBalanceEvent.SHEET_UNVERIFIED
                                null -> StBalanceEvent.SHEET_NO_SAMPLE
                            })
                        }
                    }
                    Text(detail, Modifier.testTag("st-account-balance-reason").padding(horizontal = 16.dp, vertical = 8.dp),
                        color = MiuixTheme.colorScheme.onSurface, fontSize = 13.sp, lineHeight = 19.sp)
                }
                SettingsSwitchRow("显示账户余额", showBalance, onCheckedChange = onBalanceChange)
            }
            ProviderActionButton("完成", onDismiss, Modifier.fillMaxWidth())
        }
    }
}

private fun stMissingQuotaDetail(evidence: StQuotaEvidence?): String = when (evidence) {
    StQuotaEvidence.TOKEN_ONLY -> "ST 只返回了令牌额度，未返回账户余额。若当前密钥已开启「允许查询用户额度」，请向 ST 反馈 token_usage 缺少 user_quota。"
    StQuotaEvidence.CACHE_HINT -> "ST 返回的令牌信息带有缓存标记，缺少账户余额。"
    StQuotaEvidence.ALLOWED -> "ST 已标记允许查询，但响应中缺少账户余额（user_quota）。"
    StQuotaEvidence.DISABLED -> "ST 返回的查询权限为关闭。请核对当前密钥的「允许查询用户额度」。"
    StQuotaEvidence.OTHER_SHAPE -> "ST 响应不符合预期的令牌格式，未找到账户余额。"
    StQuotaEvidence.PARSER_MISMATCH -> "代鱼对账户余额字段的两次解析结果不一致。"
    StQuotaEvidence.UNVERIFIED -> "未能核对 ST 返回的账户余额字段。"
    null -> "ST 未返回账户余额。等待自动复查。"
}

@Composable
private fun StAccountRow(label: String, value: String?) {
    val colors = MiuixTheme.colorScheme
    Row(Modifier.fillMaxWidth().heightIn(min = 45.dp).padding(horizontal = 15.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(15.dp)) {
        Text(label, color = colors.onSurface, fontSize = 14.sp)
        Text(value.orEmpty().ifBlank { "—" }, Modifier.weight(1f), color = colors.onSurfaceVariantSummary,
            textAlign = androidx.compose.ui.text.style.TextAlign.End, fontSize = 14.sp, maxLines = 3, overflow = TextOverflow.Ellipsis)
    }
}
