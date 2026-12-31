package app.daiyu.android.proxy

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PersistableBundle
import android.widget.Toast
import app.daiyu.android.ChatApplication
import app.daiyu.android.terminal.ProxyGuest
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Application lifetime. Persist the switch preference, never the guest or its running state. */
internal object ProxyRuntime {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Mutex()
    private var guest: ProxyGuest? = null
    private val current = MutableStateFlow(ProxyState())
    val state = current.asStateFlow()
    const val PACKAGES = "正在补齐 Python 和 venv…"
    private const val NEED = "需要 Linux 环境"
    private const val PREFS = "local_proxy"
    private const val ENABLED = "enabled"
    private fun toast(context: Context, text: String) {
        scope.launch(Dispatchers.Main) { Toast.makeText(context, text, Toast.LENGTH_SHORT).show() }
    }
    private fun prefs(app: Context) = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private fun saveEnabled(app: Context, enabled: Boolean): Boolean {
        val store = prefs(app)
        if (store.edit().putBoolean(ENABLED, enabled).commit()) return true
        // SharedPreferences updates its in-memory value even when commit fails.
        store.edit().putBoolean(ENABLED, !enabled).commit()
        return false
    }

    fun restore(app: ChatApplication) {
        current.update { it.copy(busy = true) }
        scope.launch {
            lock.withLock {
                try {
                    val store = prefs(app)
                    val enabled = store.getBoolean(ENABLED, false)
                    current.update { it.copy(port = store.getInt("port", 8178), enabled = enabled) }
                    if (enabled) start(app, restoring = true, coldStart = true)
                } finally { current.update { it.copy(busy = false) } }
            }
        }
    }

    fun action(context: Context, name: String, value: String = "") {
        val app = context.applicationContext as ChatApplication
        val before = current.value
        if (before.busy || !current.compareAndSet(before, before.copy(busy = true))) return
        scope.launch {
            lock.withLock {
                try {
                    val g = guest
                    when {
                        name == "toggle" && before.enabled -> {
                            if (saveEnabled(app, false)) {
                                current.update { it.copy(enabled = false) }
                                if (g != null) stop(g, "未开启")
                                else current.update { it.copy(status = "未开启") }
                            } else toast(app, "保存反代开关失败")
                        }
                        name == "toggle" && g == null -> start(app, restoring = false)
                        name == "refresh" && before.enabled && g == null -> start(app, restoring = true)
                        name == "port" && g == null -> {
                            val number = value.toIntOrNull()
                            if (number == null || number !in 1024..65535) toast(app, "端口范围为 1024–65535")
                            else if (prefs(app).edit().putInt("port", number).commit())
                                current.update { it.copy(port = number) }
                            else toast(app, "保存失败")
                        }
                        g == null -> toast(app, "请先开启反代")
                        name in setOf("policy_expiry_first", "policy_window_hours", "policy_minimum", "policy_cooldown",
                            "credits_enabled", "credits_interval", "credits_restart", "credits_run",
                            "refresh", "add", "cancel", "paste", "clear", "model", "model_power", "channel", "key", "strategy", "floor", "threshold") ->
                            exchange(app, g, name, value)
                    }
                } catch (_: Exception) {
                    guest?.let { stop(it, "网关连接已断开") }
                    toast(app, "操作未完成，请检查连接诊断")
                } finally { current.update { it.copy(busy = false) } }
            }
        }
    }

    private suspend fun start(app: ChatApplication, restoring: Boolean, coldStart: Boolean = false) {
        current.value = ProxyState(port = current.value.port, enabled = restoring, busy = true, status = "检查 Linux 环境…")
        var failure = NEED
        val g = ProxyGuest(app) { stage ->
            val labels = when (stage) {
                "python" -> "检查 Python 环境…" to "无法检查 Python 环境"
                "index" -> "更新软件包索引…" to "索引更新失败，请检查 Linux 网络和软件源"
                "packages" -> PACKAGES to "安装失败，请检查 Linux 软件源、权限和空间"
                "unsupported" -> "检查软件源…" to "当前 Linux 不支持自动补齐 Python 环境"
                "verify_python" -> "验证 Python 环境…" to "Python、虚拟环境组件或证书不可用"
                "python_ok" -> "准备运行目录…" to "无法准备反代运行目录"
                "venv" -> "创建虚拟环境…" to "虚拟环境创建失败，请检查 Linux 目录权限和空间"
                "pip" -> "准备依赖安装工具…" to "虚拟环境内的 pip 初始化失败"
                "download" -> "下载网关…" to "网关下载失败"
                "integrity" -> "校验源码…" to "源码校验未通过"
                "dependencies" -> "安装依赖…" to "依赖安装失败"
                "loading" -> "加载网关…" to "无法加载网关"
                "bind" -> "启动本机服务…" to "网关启动失败，请检查端口"
                "drain" -> "等待 Linux 进程退出…" to failure
                else -> "准备运行环境…" to "反代启动失败"
            }
            failure = labels.second
            current.update { it.copy(status = labels.first) }
        }
        guest = g
        try {
            g.start(current.value.port, scope)
            // Only Application.onCreate restoration may request the immediate first poll.
            val ready = current.value.snapshot(g.request("snapshot", if (coldStart) "cold" else ""))
            if (!restoring && !saveEnabled(app, true)) {
                failure = "保存反代开关失败"
                error("proxy_preference_write")
            }
            current.value = ready.copy(enabled = true)
        } catch (_: Exception) {
            stop(g, failure)
            if (!restoring) toast(app, failure)
            return
        }
        scope.launch {
            var ticks = 0
            while (true) {
                delay(3000)
                lock.withLock {
                    if (guest !== g) return@launch
                    try {
                        if (current.value.pending != null) exchange(app, g, "poll", "")
                        else if (current.subscriptionCount.value > 0) exchange(app, g, "snapshot", "")
                        else if (++ticks % 8 == 0) check(g.request("ping").getBoolean("ok"))
                    } catch (_: Exception) { stop(g, "网关连接已断开"); return@launch }
                }
            }
        }
    }

    private suspend fun stop(g: ProxyGuest, status: String) {
        current.update { it.copy(busy = true, status = "正在关闭…") }
        g.drain()
        guest = null
        current.update { ProxyState(port = it.port, enabled = it.enabled, busy = it.busy, status = status) }
    }

    private suspend fun exchange(app: ChatApplication, g: ProxyGuest, action: String, value: String) {
        val data = g.request(action, value)
        val issue = authIssueLabel(data.optString("auth_issue"), data.optInt("auth_http"))
        if (issue != null) android.util.Log.w("DaiyuProxyAuth", "TRAE: $issue")
        if (data.optBoolean("error")) {
            if (action == "snapshot") error("snapshot")
            if (action == "poll" || action == "add") {
                g.request("cancel")
                current.update { it.copy(pending = null) }
            }
            toast(app, issue ?: when {
                action.startsWith("credits_") -> "积分操作未完成，请检查账号和托管状态"
                action == "add" -> "未能发起授权，请检查渠道服务和网络"
                action == "paste" -> "回调链接无效，请粘贴浏览器地址栏的完整链接"
                else -> "网关操作失败"
            })
            return
        }
        val next = current.value.snapshot(data)
        current.update { next.copy(busy = it.busy) }
        when (action) {
            "key" -> withContext(Dispatchers.Main) {
                val clip = ClipData.newPlainText("本机网关", data.getString("key"))
                clip.description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
                runCatching { checkNotNull(app.getSystemService(ClipboardManager::class.java)).setPrimaryClip(clip) }
                    .onSuccess { toast(app, "已复制访问密钥") }.onFailure { toast(app, "复制失败") }
            }
            "add" -> {
                val provider = next.providers.first { it.id == value }
                val hint = data.optString("hint")
                val uri = Uri.parse(data.getString("url"))
                val opened = withContext(Dispatchers.Main) {
                    runCatching {
                        require(uri.scheme == "https" && !uri.host.isNullOrBlank() && uri.userInfo == null)
                        app.startActivity(Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    }.isSuccess
                }
                if (opened) current.update { it.copy(pending = ProxyLogin(provider.name, hint, provider.id == "trae")) }
                else { g.request("cancel"); toast(app, "无法打开授权页") }
            }
            "cancel" -> current.update { it.copy(pending = null) }
            "poll" -> {
                val status = data.getString("authorization")
                if (status != "pending") {
                    current.update { it.copy(pending = null) }
                    toast(app, issue ?: when (status) { "success" -> "已授权"; "expired" -> "授权已过期"; else -> "授权失败" })
                }
            }
        }
    }
}
