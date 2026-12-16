package app.daiyu.android.ui.screens.settings

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import app.daiyu.android.mcp.*
import app.daiyu.android.virtualscreen.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

// Serialize accepted edits and the next page's initial read. Only local persistence may outlive the page.
private val connectionQueue = Mutex()
private val connectionWrites = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

internal class ScreenConnection(private val context: Context, private val scope: CoroutineScope,
    suppliedStore: McpSettingsStore? = null) {
    private val store by lazy { suppliedStore ?: McpSettingsStore.virtualScreen(context) }
    private var snapshot: McpSettings? = null
    private var dirty = false
    private var revision = 0L
    private var probe: Job? = null
    var enabled by mutableStateOf(false)
        private set
    var token by mutableStateOf("")
        private set
    var ready by mutableStateOf(false)
        private set
    var testing by mutableStateOf(false)
        private set

    fun notice(message: String) = Toast.makeText(context, message, Toast.LENGTH_SHORT).show()

    private fun show(value: McpSettings?) {
        val server = value?.servers?.singleOrNull()
        enabled = server?.enabled == true
        token = server?.bearer.orEmpty()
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
        dirty = true
        revision++
    }

    fun toggle(value: Boolean) {
        if (ready && enabled != value) {
            enabled = value
            commit(force = true)
        }
    }

    // Capture drafts on the UI thread, not after a dispatcher hop. A newer edit must never be
    // wiped by the completion of an earlier save. Blank drafts retain the encrypted bearer.
    fun commit(force: Boolean = false) {
        if (!ready || (!dirty && !force)) return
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
                        val expected = checkNotNull(before)
                        val previous = expected.servers.singleOrNull()
                        val bearer = text.ifBlank { previous?.bearer.orEmpty() }
                        if (previous != null && previous.enabled == checked && previous.bearer == bearer) expected else {
                            val server = McpServer("virtual_screen", "Android Virtual Screen", SCREEN_ENDPOINT, bearer, checked)
                            store.save(listOf(server), owner, expected)
                        }
                    }
                    if (revision == submitted) show(snapshot)
                } catch (failure: Exception) {
                    if (revision == submitted) {
                        enabled = before?.servers?.singleOrNull()?.enabled == true
                        dirty = true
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
                if (requested != revision || dirty) return@launch
                if (server == null || server.bearer.isBlank()) {
                    notice("请先填写访问令牌")
                    return@launch
                }
                withContext(Dispatchers.IO) {
                    var phase = ScreenPhase.CONNECT
                    try {
                        VirtualScreenMcp(server).use { client ->
                            client.connect()
                            phase = ScreenPhase.STATUS
                            check(client.call("get_status", JSONObject(), "测试代鱼与虚拟屏的本机连接").data.getBoolean("ok"))
                            phase = ScreenPhase.CLEANUP
                        }
                    } catch (cancel: CancellationException) { throw cancel }
                    catch (failure: Exception) { throw screenDiagnostic(phase, failure) }
                }
                if (revision == requested) notice("连接成功")
            } catch (cancel: CancellationException) { throw cancel }
            catch (failure: ScreenDiagnostic) { if (revision == requested) notice(failure.hint) }
            catch (_: Exception) { if (revision == requested) notice("连接测试失败") }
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

@Composable internal fun ScreenConnectionPanel(state: ScreenConnection,
    release: ScreenReleaseUi = rememberScreenRelease(remember { ReleaseDialogs() }, state::notice),
) = with(state) {
    val activity = LocalContext.current
    val focus = LocalFocusManager.current
    val editable = android.os.Build.VERSION.SDK_INT >= 33 && ready
    Column {
        SettingsSectionTitle("本机连接")
        SettingsCard {
            SettingsRow("打开虚拟屏APP", onClick = {
                focus.clearFocus()
                runCatching {
                    val launch = checkNotNull(activity.packageManager.getLaunchIntentForPackage(SCREEN_PACKAGE))
                    activity.startActivity(launch)
                }.onFailure { notice("未找到代鱼虚拟屏，请先安装新版") }
            })
            val openRelease = { focus.clearFocus(); release.open() }
            if (release.installed) {
                SettingsRow("检查虚拟屏更新", onClick = openRelease, trailing = release.trailing)
            } else {
                SettingsRow("安装虚拟屏APP", onClick = openRelease, trailing = release.trailing)
            }
            SettingsSwitchRow("启用虚拟屏", enabled, editable) {
                toggle(it)
                focus.clearFocus()
            }
            SettingsTextField(
                label = "访问令牌",
                value = token,
                onValueChange = state::edit,
                password = true,
                compact = true,
                enabled = editable,
                tag = "virtual-screen-token",
                onBlur = { state.commit() },
            )
            SettingsRow(if (testing) "测试中…" else "测试连接", onClick = if (editable && !testing) ({
                focus.clearFocus()
                test()
            }) else null)
        }
    }
}
