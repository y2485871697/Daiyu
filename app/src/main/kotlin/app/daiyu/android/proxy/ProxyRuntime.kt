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

/** Application lifetime, never restored as enabled. One writer for control traffic. */
internal object ProxyRuntime {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Mutex()
    private var guest: ProxyGuest? = null
    private val current = MutableStateFlow(ProxyState())
    val state = current.asStateFlow()
    private const val NEED = "需要 Linux 环境"
    private const val PREFS = "local_proxy"
    private fun toast(context: Context, text: String) {
        scope.launch(Dispatchers.Main) { Toast.makeText(context, text, Toast.LENGTH_SHORT).show() }
    }
    private fun port(app: Context) = app.getSharedPreferences(PREFS, 0).getInt("port", 8178)
    fun load(context: Context) {
        val app = context.applicationContext
        scope.launch { lock.withLock { if (guest == null) current.update { it.copy(port = port(app)) } } }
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
                        name == "toggle" && before.running && g != null -> stop(g, "未开启")
                        name == "toggle" && !before.running && g == null -> start(app)
                        name == "port" && g == null -> {
                            val number = value.toIntOrNull()
                            if (number == null || number !in 1024..65535) toast(app, "端口范围为 1024–65535")
                            else if (app.getSharedPreferences(PREFS, 0).edit().putInt("port", number).commit())
                                current.update { it.copy(port = number) }
                            else toast(app, "保存失败")
                        }
                        g == null -> toast(app, "请先开启反代")
                        name in setOf("credits_enabled", "credits_interval", "credits_daily", "credits_restart", "credits_run",
                            "refresh", "add", "cancel", "trace", "clear", "channel", "key", "strategy", "floor", "threshold") ->
                            exchange(app, g, name, value)
                    }
                } catch (_: Exception) {
                    guest?.let { stop(it, "网关连接已断开") }
                    toast(app, "操作未完成，请检查连接诊断")
                } finally { current.update { it.copy(busy = false) } }
            }
        }
    }

    private suspend fun start(app: ChatApplication) {
        current.value = ProxyState(port = port(app), busy = true, status = "检查 Linux 环境…")
        var failure = NEED
        val g = ProxyGuest(app) { stage ->
            val labels = when (stage) {
                "venv" -> "准备 Python 环境…" to "需要 Python 3 和 venv"
                "download" -> "下载网关…" to "网关下载失败"
                "integrity" -> "校验源码…" to "源码校验未通过"
                "dependencies" -> "安装依赖…" to "依赖安装失败"
                "loading" -> "加载网关…" to "无法加载网关"
                "bind" -> "启动本机服务…" to "网关启动失败，请检查端口"
                "drain" -> "等待 Linux 进程退出…" to failure
                else -> "准备运行环境…" to "需要 Python 3.9 或更高版本"
            }
            failure = labels.second
            current.update { it.copy(status = labels.first) }
        }
        guest = g
        try {
            g.start(current.value.port, scope)
            val first = g.request("snapshot")
            current.update { it.snapshot(first) }
        } catch (_: Exception) {
            stop(g, failure)
            toast(app, failure)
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
        current.value = ProxyState(port = current.value.port, status = status)
    }

    private suspend fun exchange(app: ChatApplication, g: ProxyGuest, action: String, value: String) {
        val data = g.request(action, value)
        if (data.optBoolean("error")) {
            if (action == "snapshot") error("snapshot")
            if (action == "poll" || action == "add") {
                g.request("cancel")
                current.update { it.copy(pending = null) }
            }
            toast(app, if (action.startsWith("credits_")) "积分操作未完成，请检查账号和托管状态" else "网关操作失败")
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
                val uri = Uri.parse(data.getString("url"))
                val opened = withContext(Dispatchers.Main) {
                    runCatching {
                        require(uri.scheme == "https" && !uri.host.isNullOrBlank() && uri.userInfo == null)
                        app.startActivity(Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    }.isSuccess
                }
                if (opened) current.update { it.copy(pending = value) }
                else { g.request("cancel"); toast(app, "无法打开授权页") }
            }
            "cancel" -> current.update { it.copy(pending = null) }
            "poll" -> {
                val status = data.getString("authorization")
                if (status != "pending") {
                    current.update { it.copy(pending = null) }
                    toast(app, when (status) { "success" -> "已授权"; "expired" -> "授权已过期"; else -> "授权失败" })
                }
            }
        }
    }
}
