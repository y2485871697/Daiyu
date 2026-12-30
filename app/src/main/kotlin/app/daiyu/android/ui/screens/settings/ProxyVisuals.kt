package app.daiyu.android.ui.screens.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.daiyu.android.proxy.*
import app.daiyu.android.ui.app.LocalAppearanceDark
import app.daiyu.android.ui.components.managedInput
import app.daiyu.android.ui.icons.DaiyuIcon
import app.daiyu.android.ui.screens.chat.conversation.ChatSelectionSheet
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal object ProxyArt {
    private fun icon(name: String, path: String) = ImageVector.Builder("proxy-$name", 24.dp, 24.dp, 24f, 24f)
        .addPath(PathParser().parsePathString(path).toNodes(), fill = null, stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.8f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round).build()
    val gateway = icon("gateway", "M3 6h16l-4-4m4 4-4 4M21 18H5l4-4m-4 4 4 4")
    val channel = icon("channel", "M9 4H5a2 2 0 0 0-2 2v3a2 2 0 0 0 2 2h4Zm12 9h-6v7h4a2 2 0 0 0 2-2zM9 7.5h6a3 3 0 0 1 3 3V13m-3 4H9a3 3 0 0 1-3-3v-3")
    val model = icon("model", "m12 2 10 5-10 5L2 7zm-10 10 10 5 10-5M2 17l10 5 10-5")
    val route = icon("route", "M5 9V4m0 0L2 7m3-3 3 3M5 9v6a4 4 0 0 0 8 0V9a3 3 0 1 1 6 0v11m0 0-3-3m3 3 3-3")
    val gear = icon("gear", "M3 6h5m4 0h9M3 12h10m4 0h4M3 18h4m4 0h10M10 4a2 2 0 1 0 .01 0M15 10a2 2 0 1 0 .01 0M9 16a2 2 0 1 0 .01 0")
    val pulse = icon("pulse", "M2 12h5l3-8 4 16 3-8h5")
    val chart = icon("chart", "M3 3v18h18M8 16v-5m5 5V5m5 11V8")
    val log = icon("log", "M6 3h12q2 0 2 2v14q0 2-2 2H6q-2 0-2-2V5q0-2 2-2M8 8h8M8 12h8M8 16h4")
    val lock = icon("lock", "M6 10h12a2 2 0 0 1 2 2v7q0 2-2 2H6q-2 0-2-2v-7q0-2 2-2m1 0V7a5 5 0 0 1 10 0v3m-5 4v3")
    val plug = icon("plug", "M5 7h14v4a7 7 0 0 1-14 0zM8 7V2m8 5V2m-4 16v4")
    val info = icon("info", "M21 12a9 9 0 1 1-18 0 9 9 0 1 1 18 0M11 11h1v5m-1.5 0h3M12 7.5v.2")
    val copy = icon("copy", "M10 8h9q2 0 2 2v9q0 2-2 2h-9q-2 0-2-2v-9q0-2 2-2M15 5V4a1 1 0 0 0-1-1H5a2 2 0 0 0-2 2v9q0 1 1 1h1")
    val check = icon("check", "m4 12 5 5L20 6")
    val refresh = icon("refresh", "M20 10a8 8 0 1 0-.5 6M20 4v6h-6")
    val account = icon("account", "M3 7h18v14H3zM7 7V5q0-2 2-2h6q2 0 2 2v2m-9 5h.01M12 12h5m-5 4h5")
}

internal enum class ProxyTone(val light: Color, val dark: Color) {
    Teal(Color(0xFF117e84), Color(0xFF75cecf)),
    Blue(Color(0xFF2865cd), Color(0xFF88b7ff)),
    Violet(Color(0xFF756980), Color(0xFFc6b7d5)),
    Gold(Color(0xFFa36318), Color(0xFFebae69)),
    Pink(Color(0xFFbe4969), Color(0xFFfc95b0)),
    Green(Color(0xFF128475), Color(0xFF6ed7bd)),
    Mint(Color(0xFF66bfba), Color(0xFF72ccc6)),
    Button(Color(0xFF8e7c9e), Color(0xFFb6a4c7)),
    ;
    val color: Color @Composable get() = if (LocalAppearanceDark.current) dark else light
}

@Composable
internal fun ProxyBadge(label: String, tone: ProxyTone) {
    val ink = tone.color
    Text(label, Modifier.background(ink.copy(.10f), RoundedCornerShape(18.dp)).padding(horizontal = 9.dp, vertical = 4.dp),
        color = ink, fontSize = 12.sp, lineHeight = 17.sp)
}

@Composable
internal fun ProxyAddress(address: String, copy: () -> Unit, copyKey: (() -> Unit)? = null,
    running: Boolean = false, busy: Boolean = false) {
    val ink = ProxyTone.Violet.color
    val shape = RoundedCornerShape(15.dp)
    Column(Modifier.fillMaxWidth().padding(start = 17.dp, end = 17.dp, bottom = 17.dp)
        .clip(shape).background(ink.copy(.075f)).border(1.dp, ink.copy(.15f), shape)) {
        Row(Modifier.fillMaxWidth().spaceTap(action = copy).heightIn(min = 52.dp).padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically) {
            DaiyuIcon(ProxyArt.plug, null, tint = ink, size = 20.dp)
            Text(address, Modifier.weight(1f).padding(horizontal = 10.dp), fontSize = 14.sp, color = ink)
            DaiyuIcon(ProxyArt.copy, "复制本机接口地址", tint = ink, size = 19.dp)
        }
        if (copyKey != null) {
            Box(Modifier.padding(horizontal = 14.dp).fillMaxWidth().height(1.dp).background(ink.copy(.13f)))
            // Only the explicit copy action requests the secret. No key in Compose state or semantics.
            Row(Modifier.fillMaxWidth().testTag("proxy-copy-key").spaceTap(running && !busy, copyKey)
                .heightIn(min = 52.dp).padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                DaiyuIcon(ProxyArt.lock, null, tint = ink, size = 20.dp)
                Text("访问密钥", Modifier.padding(horizontal = 10.dp), fontSize = 14.sp, color = ink)
                Text(if (running) "••••••••" else "开启后可复制", Modifier.weight(1f), fontSize = 13.sp, color = ink)
                DaiyuIcon(ProxyArt.copy, "复制访问密钥", tint = if (running) ink else ink.copy(.38f), size = 19.dp)
            }
        }
    }
}

@Composable
internal fun ProxyProviderSheet(providers: List<ProxyProvider>, dismiss: () -> Unit, add: (String) -> Unit) {
    ChatSelectionSheet("添加渠道", onDismiss = dismiss, showCloseButton = false,
        titleTextAlign = TextAlign.Center, titleFontSize = 20.sp) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
            if (providers.isEmpty()) SettingsRow("暂无可添加渠道")
            providers.forEach { p ->
                val tone = p.tone()
                SettingsRow(p.name, if (p.method.isBlank()) null else ({ add(p.id) }),
                    leading = { DaiyuIcon(ProxyArt.channel, null, tint = tone.color, size = 22.dp) },
                    trailing = { ProxyBadge(p.label, ProxyTone.Violet); ProxyArrow() })
            }
        }
    }
}

@Composable
internal fun ProxyLoginSheet(login: ProxyLogin, busy: Boolean, paste: ((String) -> Unit)? = null, cancel: () -> Unit) {
    var link by androidx.compose.runtime.remember(login) { mutableStateOf("") }
    val pasteable = paste != null
    ChatSelectionSheet(login.name, onDismiss = cancel, showCloseButton = false,
        titleTextAlign = TextAlign.Center, titleFontSize = 20.sp, dismissEnabled = !busy,
        footer = {
            Row(Modifier.fillMaxWidth()) {
                if (pasteable) ProxyAction("提交回调", !busy && link.isNotBlank()) { paste(link.trim()) }
                ProxyAction("停止等待", !busy, cancel)
            }
        }) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(login.hint.ifBlank { "请在浏览器完成授权" }, Modifier.padding(12.dp), textAlign = TextAlign.Center,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary, fontSize = 15.sp)
            if (pasteable) BasicTextField(link, { if (it.length <= 8000) link = it }, singleLine = true,
                modifier = Modifier.testTag("proxy-login-callback").managedInput().fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 4.dp)
                    .background(ProxyTone.Violet.color.copy(.09f), RoundedCornerShape(16.dp)).padding(16.dp),
                textStyle = MiuixTheme.textStyles.body2.copy(color = MiuixTheme.colorScheme.onSurface),
                decorationBox = { inner ->
                    if (link.isEmpty()) Text("粘贴浏览器地址栏的完整链接", color = MiuixTheme.colorScheme.onSurfaceVariantSummary, fontSize = 14.sp)
                    inner()
                })
        }
    }
}

@Composable
internal fun ProxyTotals(vararg values: Pair<String, String>) {
    SettingsCard { ProxyTiles(*values) }
}
