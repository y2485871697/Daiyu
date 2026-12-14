package app.daiyu.android.ui.screens.settings

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import app.daiyu.android.mcp.*
import app.daiyu.android.ui.components.imeCursorBrush
import app.daiyu.android.ui.components.managedInput
import app.daiyu.android.virtualscreen.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import top.yukonga.miuix.kmp.theme.MiuixTheme

// Serialize accepted edits and the next page's initial read. Only local persistence may outlive the page.
private val connectionQueue = Mutex()
private val connectionWrites = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

internal class ScreenConnection(private val context: Context, private val scope: CoroutineScope,
    suppliedStore: McpSettingsStore? = null) {
    private val store by lazy { suppliedStore ?: McpSettingsStore.virtualScreen(context) }
    private var snapshot: McpSettings? = null
    private var focused = false
    private var dirty = false
    private var revision = 0L
    private var probe: Job? = null
    var enabled by mutableStateOf(false)
        private set
    var token by mutableStateOf("")
        private set
    var hasToken by mutableStateOf(false)
        private set
    var ready by mutableStateOf(false)
        private set
    var canClear by mutableStateOf(false)
        private set
    var testing by mutableStateOf(false)
        private set

    fun notice(message: String) = Toast.makeText(context, message, Toast.LENGTH_SHORT).show()

    private fun show(value: McpSettings?) {
        val server = value?.servers?.singleOrNull()
        enabled = server?.enabled == true
        hasToken = !server?.bearer.isNullOrBlank()
        canClear = server != null || value == null
        ready = value != null
    }

    suspend fun load() = connectionQueue.withLock {
        try {
            snapshot = withContext(Dispatchers.IO) { store.snapshot() }
            show(snapshot)
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { show(null); notice("连接配置读取失败") }
    }

    fun edit(text: String) {
        if (!ready || text.length > 4103) return
        token = text
        dirty = text.isNotBlank()
        revision++
    }

    fun focusChanged(now: Boolean) {
        val blur = focused && !now
        focused = now
        if (blur) commit()
    }

    fun toggle(value: Boolean) {
        if (ready && enabled != value) {
            enabled = value
            commit(force = true)
        }
    }

    fun clear() {
        if (!canClear) return
        token = ""; dirty = false; ready = false; canClear = false; enabled = false
        commit(clear = true)
    }

    // Capture drafts on the UI thread, not after a dispatcher hop. A newer edit must never be
    // wiped by the completion of an earlier save. Blank drafts retain the encrypted bearer.
    fun commit(force: Boolean = false, clear: Boolean = false) {
        if (!clear && (!ready || (!dirty && !force))) return
        val text = token.trim().removePrefix("Bearer ").trim()
        val checked = enabled
        val submitted = ++revision
        dirty = false
        probe?.cancel()
        connectionWrites.launch(start = CoroutineStart.UNDISPATCHED) {
            connectionQueue.withLock {
                val before = snapshot
                val owner = McpSettingsOwner()
                try {
                    snapshot = withContext(Dispatchers.IO) {
                        if (clear) store.clear(owner) else {
                            val expected = checkNotNull(before)
                            val previous = expected.servers.singleOrNull()
                            val bearer = text.ifBlank { previous?.bearer.orEmpty() }
                            if (previous != null && previous.enabled == checked && previous.bearer == bearer) expected else {
                                val server = McpServer("virtual_screen", "Android Virtual Screen", SCREEN_ENDPOINT, bearer, checked)
                                store.save(listOf(server), owner, expected)
                            }
                        }
                    }
                    hasToken = !snapshot?.servers?.singleOrNull()?.bearer.isNullOrBlank()
                    canClear = snapshot?.servers?.isNotEmpty() == true
                    if (revision == submitted) {
                        show(snapshot)
                        token = ""
                    }
                } catch (failure: Exception) {
                    if (revision == submitted) {
                        show(before)
                        notice(if (failure is IllegalArgumentException) "访问令牌格式不正确" else "保存失败，请重新打开虚拟屏设置")
                    }
                } finally { owner.revoke() }
            }
        }
    }

    fun test() {
        if (!ready || testing) return
        commit()
        testing = true
        val requested = revision
        probe = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val server = connectionQueue.withLock { snapshot?.servers?.singleOrNull() }
                if (requested != revision || token.isNotBlank()) return@launch
                if (server == null || server.bearer.isBlank()) {
                    notice("请先填写访问令牌")
                    return@launch
                }
                withContext(Dispatchers.IO) {
                    VirtualScreenMcp(server).use { client ->
                        client.connect()
                        check(client.call("get_status", JSONObject(), "测试代鱼与虚拟屏的本机连接").data.getBoolean("ok"))
                    }
                }
                if (revision == requested) notice("连接成功")
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { if (revision == requested) notice("连接失败，请检查服务和令牌") }
            finally { testing = false }
        }
    }
}

@Composable internal fun rememberScreenConnection(store: McpSettingsStore? = null): ScreenConnection {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val state = remember(context, store) { ScreenConnection(context, scope, store) }
    DisposableEffect(state) { onDispose { state.commit() } }
    LaunchedEffect(state) { state.load() }
    return state
}

@Composable internal fun ScreenConnectionPanel(state: ScreenConnection) = with(state) {
    val activity = LocalContext.current
    val focus = LocalFocusManager.current
    val editable = android.os.Build.VERSION.SDK_INT >= 33 && ready
    Column {
        SettingsSectionTitle("本机连接")
        SettingsCard {
            SettingsRow("打开代鱼虚拟屏（优先联动版）", onClick = {
                focus.clearFocus()
                runCatching { activity.startActivity(checkNotNull(activity.packageManager.getLaunchIntentForPackage(SCREEN_PACKAGE)
                    ?: activity.packageManager.getLaunchIntentForPackage(LEGACY_SCREEN_PACKAGE))) }
                    .onFailure { notice("未找到虚拟屏应用") }
            })
            SettingsRow("获取代鱼虚拟屏联动版（CI）", onClick = {
                focus.clearFocus()
                runCatching { activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/y2485871697/android-virtual-screen/actions/workflows/build.yml"))) }
                    .onFailure { notice("没有可用的浏览器") }
            })
            SettingsSwitchRow("启用虚拟屏", enabled, editable) {
                toggle(it)
                focus.clearFocus()
            }
            McpConnectionField(
                value = token,
                onValueChange = state::edit,
                hint = if (hasToken) "访问令牌 · 已设置" else "访问令牌",
                enabled = editable,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp).managedInput()
                    .onFocusChanged { state.focusChanged(it.isFocused) }.testTag("virtual-screen-token"),
                cursorBrush = imeCursorBrush(MiuixTheme.colorScheme.onSurface),
                visualTransformation = PasswordVisualTransformation()
            )
            SettingsRow(if (testing) "测试中…" else "测试连接", onClick = if (editable && !testing) ({
                focus.clearFocus()
                test()
            }) else null)
            if (canClear) SettingsRow("清除连接配置", onClick = { state.clear(); focus.clearFocus() })
        }
    }
}
