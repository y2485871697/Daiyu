package app.daiyu.android.ui.screens.settings

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import app.daiyu.android.mcp.*
import app.daiyu.android.virtualscreen.*
import kotlinx.coroutines.*
import org.json.JSONObject
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** Lives with the page, not the lazy item. Neither drafts nor bearer are saveable UI state. */
internal class ScreenConnection(private val context: Context, private val scope: CoroutineScope) {
    val owner = McpSettingsOwner()
    private val store by lazy { McpSettingsStore.virtualScreen(context) }
    private var snapshot: McpSettings? = null
    var enabled by mutableStateOf(false)
    var configured by mutableStateOf(false)
    var token by mutableStateOf("")
    var options by mutableStateOf(ScreenOptions())
    var busy by mutableStateOf(true)
    var status by mutableStateOf("")
    private fun apply(value: McpSettings) {
        val saved = ScreenOptions.decode(value.options)
        snapshot = value
        val server = value.servers.singleOrNull()
        configured = server != null; enabled = server?.enabled == true; token = ""
        options = saved
    }
    suspend fun load() {
        try { apply(withContext(Dispatchers.IO) { store.snapshot() }) }
        catch (_: Exception) { status = "连接配置读取失败，可清除后重新设置。" }
        finally { busy = false }
    }
    private fun server(): McpServer {
        val bearer = token.trim().removePrefix("Bearer ").trim().ifBlank { snapshot?.servers?.singleOrNull()?.bearer.orEmpty() }
        require(bearer.isNotBlank())
        return McpServer("virtual_screen", "Android Virtual Screen", SCREEN_ENDPOINT, bearer, enabled)
    }
    fun submit(test: Boolean = false, clear: Boolean = false) {
        if (busy || !owner.current()) return
        busy = true; status = if (test) "正在测试本机服务…" else "正在保存…"
        scope.launch {
            try {
                val before = snapshot
                if (clear) {
                    apply(withContext(Dispatchers.IO) { store.clear(owner) })
                    status = "已清除连接配置和令牌。"
                } else {
                    val server = server()
                    if (test) {
                        withContext(Dispatchers.IO) {
                            VirtualScreenMcp(server).use { client ->
                                client.connect()
                                check(client.call("get_status", JSONObject(), "测试代鱼与虚拟屏的本机连接").data.getBoolean("ok"))
                            }
                        }
                        status = "连接成功。测试未申请控制权，也未创建虚拟屏。"
                    } else {
                        val saved = options.encode()
                        apply(withContext(Dispatchers.IO) { store.save(listOf(server), owner, checkNotNull(before), saved)) })
                        status = if (enabled) "已保存，选择后台执行后生效。" else "已保存，虚拟屏连接未启用。"
                    }
                }
            } catch (_: IllegalArgumentException) { status = "请检查访问令牌。" }
            catch (_: Exception) { status = if (test) "连接失败，请检查本机 MCP 服务、版本和令牌。" else "保存未确认，请重新进入设置。" }
            finally { busy = false }
        }
    }
}

@Composable internal fun rememberScreenConnection(): ScreenConnection {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val state = remember(context) { ScreenConnection(context, scope) }
    DisposableEffect(state) { onDispose { state.owner.revoke() } }
    LaunchedEffect(state) { state.load() }
    return state
}

@Composable internal fun ScreenConnectionPanel(state: ScreenConnection) = with(state) {
    val activity = LocalContext.current
    val supported = android.os.Build.VERSION.SDK_INT >= 33
    val editable = supported && !busy
    val cursor = SolidColor(MiuixTheme.colorScheme.onSurface)
    Column {
        SettingsNote("后台执行使用独立虚拟屏，连接不可用时不会改用实体屏。执行位置自动保存，修改下方设置后请点「保存虚拟屏设置」。")
        SettingsSectionTitle("本机连接")
        SettingsCard {
            SettingsRow("打开 Android Virtual Screen", summary = "在应用内开启 MCP 服务并复制访问令牌。分辨率、DPI 和熄屏运行也在该应用内设置。", onClick = {
                runCatching { activity.startActivity(checkNotNull(activity.packageManager.getLaunchIntentForPackage(SCREEN_PACKAGE))) }
                    .onFailure { status = "未找到虚拟屏应用，请先安装。" }
            })
            SettingsRow("安装或更新虚拟屏应用", summary = "GitHub Releases · Android 13 及以上", onClick = {
                runCatching { activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/lejw0925/android-virtual-screen/releases/latest"))) }
                    .onFailure { status = "没有可用的浏览器。" }
            })
            SettingsSwitchRow("启用虚拟屏", enabled, editable, summary = SCREEN_ENDPOINT) { enabled = it; status = "" }
            McpConnectionField(
                value = token,
                onValueChange = { if (it.length <= 4103) { token = it; status = "" } },
                hint = if (configured) "访问令牌（留空保留）" else "访问令牌（Bearer Token）",
                enabled = editable,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp).testTag("virtual-screen-token"),
                cursorBrush = cursor,
                visualTransformation = PasswordVisualTransformation()
            )
            SettingsRow("测试连接", onClick = if (editable) ({ submit(test = true) }) else null)
        }
        if (!supported) SettingsNote("当前系统低于 Android 13，无法使用后台虚拟屏。", error = true)
        if (status.isNotEmpty()) SettingsNote(status)
        SettingsSectionTitle("任务与隐私")
        SettingsCard {
            SettingsSwitchRow("允许读取截图", options.screenshots, editable, summary = "默认读取节点，仅在明确请求截图时向模型发送画面。") { options = options.copy(screenshots = it) }
            SettingsSwitchRow("允许使用已有虚拟屏", options.reuse, editable, summary = "可能读到上个任务的画面。关闭时需先在虚拟屏应用中关闭已有屏幕。") { options = options.copy(reuse = it) }
            SettingsSwitchRow("结束时关闭本次新建的屏幕", options.closeCreated, editable, summary = "关闭此选项时仅释放控制权。人工接管后不会自动抢回。") { options = options.copy(closeCreated = it) }
            SettingsRow("保存虚拟屏设置", onClick = if (editable) ({ submit() }) else null)
            if (configured || status.contains("读取失败")) SettingsRow("清除连接配置", onClick = if (!busy) ({ submit(clear = true) }) else null)
        }
    }
}
