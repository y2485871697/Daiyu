package app.daiyu.android.ui.screens.settings

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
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
import app.daiyu.android.stapi.StAccountInfo
import app.daiyu.android.stapi.StAccountService
import app.daiyu.android.ui.screens.chat.conversation.ChatSelectionSheet
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal fun isStApi(value: String): Boolean = app.daiyu.android.model.catalog.isStModelEndpoint(value)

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
    val scope = rememberCoroutineScope()
    val submit by rememberUpdatedState(onVerified)
    val active by rememberUpdatedState(enabled)
    val ready = enabled && !saving && !checking
    LaunchedEffect(enabled) { if (!enabled) visible = false }
    ChatSelectionSheet("ST API", onDismiss, showCloseButton = false, dismissEnabled = !saving) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).imePadding()) {
            Box(Modifier.fillMaxWidth().aspectRatio(740f / 320f).clip(RoundedCornerShape(19.dp))
                .background(Color(0xff192654)).testTag("st-invitation")
                .clickable(enabled = ready, role = Role.Button) { openRetainedSettingsLink(context, "st_invite") }) {
                Image(painterResource(R.drawable.st_invite), null, Modifier.matchParentSize(), contentScale = ContentScale.Crop)
                Column(Modifier.align(Alignment.CenterStart).padding(start = 17.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("ST API", fontSize = 20.sp, color = Color.White, fontWeight = FontWeight.Bold)
                        Text("推广", Modifier.padding(start = 8.dp).background(Color(0x30ffffff), RoundedCornerShape(6.dp))
                            .padding(horizontal = 5.dp, vertical = 2.dp), color = Color.White, fontSize = 10.sp)
                    }
                    Text("一个 Key，多种模型", color = Color(0xffe2eaff), fontSize = 13.sp)
                    Text("邀请注册  ↗", Modifier.padding(top = 4.dp), color = Color(0xffffda82), fontWeight = FontWeight.Medium, fontSize = 13.sp)
                }
            }
            Text("API Key", Modifier.padding(top = 18.dp, bottom = 9.dp), fontSize = 15.sp, fontWeight = FontWeight.Medium, color = colors.onSurface)
            Row(Modifier.fillMaxWidth().background(colors.surfaceVariant, RoundedCornerShape(15.dp)).padding(start = 14.dp),
                verticalAlignment = Alignment.CenterVertically) {
                BasicTextField(value = input, onValueChange = { value ->
                    if (value.length <= 8192) { input = value; problem = null }
                }, modifier = Modifier.weight(1f).testTag("st-api-key"), enabled = ready, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
                    textStyle = TextStyle(fontSize = 15.sp, color = colors.onSurface), cursorBrush = SolidColor(colors.primary),
                    decorationBox = { field -> Box(Modifier.padding(vertical = 14.dp)) {
                        if (input.isEmpty()) Text("sk-", fontSize = 15.sp, color = colors.onSurfaceVariantSummary)
                        field()
                    } })
                Text(if (visible) "隐藏" else "显示", Modifier.clickable(enabled = ready && input.isNotEmpty()) { visible = !visible }
                    .padding(15.dp), color = colors.primary, fontSize = 13.sp)
            }
            (problem ?: error)?.let { Text(it, Modifier.padding(top = 8.dp), color = colors.onSurfaceVariantSummary, fontSize = 13.sp) }
            val canConnect = ready && input.isNotBlank()
            Row(Modifier.padding(top = 16.dp).fillMaxWidth().clip(RoundedCornerShape(17.dp))
                .background(colors.primary.copy(alpha = .13f)).testTag("st-connect")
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
                }.padding(horizontal = 15.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Image(painterResource(R.drawable.dy_mark_st), null, Modifier.size(29.dp).background(Color.White, RoundedCornerShape(9.dp)).padding(5.dp))
                Text(when { saving -> "正在保存"; checking -> "正在连接"; else -> "连接并管理模型" },
                    Modifier.padding(start = 10.dp), fontWeight = FontWeight.Medium, color = colors.onSurface, fontSize = 15.sp)
                Spacer(Modifier.weight(1f)); Text("·  ✧  ·     →", color = colors.primary, fontSize = 15.sp)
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
internal fun StAccountCard(apiKey: String, identity: String, enabled: Boolean) {
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("st_account_ui", 0) }
    var account by remember(identity, apiKey) { mutableStateOf<StAccountInfo?>(null) }
    var showBalance by remember(identity) { mutableStateOf(prefs.getBoolean("show:$identity", true)) }
    var show by remember(identity, apiKey) { mutableStateOf(false) }
    var unavailable by remember(identity, apiKey) { mutableStateOf(false) }
    LaunchedEffect(identity, apiKey, enabled, show, showBalance) {
        if (enabled) try {
            account = StAccountService.refresh(apiKey, showBalance)
            unavailable = false
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { unavailable = true }
    }
    val info = account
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
            Text(info?.balance ?: "—", color = Color(0xff35374d), fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
        }
        Text("›", color = Color(0xff696b83), fontSize = 20.sp)
    }
    if (show) ChatSelectionSheet("账户信息", { show = false }, showCloseButton = false) {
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
                        Text(if (showBalance) info?.balance ?: "—" else "••••", color = scene.ink, fontSize = 27.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(if (showBalance && info?.balance == null) "余额暂不可用" else "ST API", color = scene.ink.copy(alpha = .85f), fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
            Column(Modifier.padding(vertical = 15.dp).clip(RoundedCornerShape(18.dp)).background(MiuixTheme.colorScheme.surface)) {
                StAccountRow("令牌分组", caption)
                StAccountRow("分组倍率", info?.ratio)
                StAccountRow("分组介绍", info?.desc)
                StAccountRow("令牌额度", info?.quota)
                SettingsSwitchRow("显示账户余额", showBalance) { value ->
                    showBalance = value
                    prefs.edit().putBoolean("show:$identity", value).apply()
                }
            }
            ProviderActionButton("完成", { show = false }, Modifier.fillMaxWidth())
        }
    }
}

@Composable
private fun StAccountRow(label: String, value: String?) {
    val colors = MiuixTheme.colorScheme
    Row(Modifier.fillMaxWidth().heightIn(min = 53.dp).padding(horizontal = 15.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(15.dp)) {
        Text(label, color = colors.onSurface, fontSize = 14.sp)
        Text(value.orEmpty().ifBlank { "—" }, Modifier.weight(1f), color = colors.onSurfaceVariantSummary,
            textAlign = androidx.compose.ui.text.style.TextAlign.End, fontSize = 14.sp, maxLines = 3, overflow = TextOverflow.Ellipsis)
    }
}
