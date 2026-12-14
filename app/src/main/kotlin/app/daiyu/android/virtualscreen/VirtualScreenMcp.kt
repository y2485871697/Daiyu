package app.daiyu.android.virtualscreen

import app.daiyu.android.mcp.*
import app.daiyu.android.diagnostics.RuntimeDiagnostics
import app.daiyu.android.diagnostics.RuntimeDiagnostics.Code
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.Proxy
import java.util.UUID
import java.util.concurrent.TimeUnit

internal const val SCREEN_PACKAGE = "app.daiyu.virtualscreen"
internal const val LEGACY_SCREEN_PACKAGE = "io.github.lejw0925.virtualscreen"
internal const val SCREEN_ENDPOINT = "http://127.0.0.1:8732/mcp"

// Fixed labels only: never propagate exception messages, headers, response bodies or tool arguments.
internal enum class ScreenPhase(val label: String) {
    CONNECT("连接"), INITIALIZE("初始化"), READY("初始化确认"), TOOLS("工具列表"),
    CONTROL("申请控制"), APPS("应用列表"), STATUS("屏幕状态"), OBSERVE("读取界面"),
    OPERATION("操作回执"), CLEANUP("结束连接")
}
internal enum class ScreenIssue(val hint: String) {
    UNREACHABLE("无法连接本机服务，请检查虚拟屏 APP 的 MCP 开关"),
    TIMEOUT("本机服务响应超时"), AUTH("访问令牌未通过验证"), FORBIDDEN("本机服务拒绝访问"),
    NOT_FOUND("服务地址或会话不存在"), BUSY("本机服务暂不可用"), HTTP("请求被服务拒绝"),
    IO("通信中断"), RESPONSE("服务响应不符合预期")
}
internal class ScreenDiagnostic(val phase: ScreenPhase, val issue: ScreenIssue) : Exception() {
    val code get() = "VIRTUAL_SCREEN_${phase.name}_${issue.name}"
    val hint get() = "${phase.label}：${issue.hint}"
}
internal fun screenDiagnostic(phase: ScreenPhase, failure: Exception): ScreenDiagnostic {
    if (failure is ScreenDiagnostic) return failure
    return ScreenDiagnostic(phase, when (failure) {
        is java.net.ConnectException, is java.net.NoRouteToHostException -> ScreenIssue.UNREACHABLE
        is java.net.SocketTimeoutException -> ScreenIssue.TIMEOUT
        is McpHttpRejected -> when (failure.status) {
            401 -> ScreenIssue.AUTH
            403 -> ScreenIssue.FORBIDDEN
            404 -> ScreenIssue.NOT_FOUND
            429, 503 -> ScreenIssue.BUSY
            else -> ScreenIssue.HTTP
        }
        is java.io.IOException -> ScreenIssue.IO
        else -> ScreenIssue.RESPONSE
    })
}

// Only failures guaranteed to precede the first restart/launch are safe to classify as not executed.
internal val launchRejections = setOf("APP_RESTART_UNSUPPORTED", "APP_RESTART_DENIED", "APP_RESTART_CANCELLED",
    "APP_RESTART_TIMEOUT", "APP_LAUNCH_BUSY", "NOTIFICATION_PERMISSION_REQUIRED")

// Read the original request only. Each query also occupies a slot in the server's 32-entry cache.
// Use the original launch budget (150s server, 155s read); never start a second approval window.
internal fun recoverLaunchReceipt(id: String, elapsedMs: () -> Long, stopped: () -> Boolean,
    pause: (Long) -> Unit, read: () -> JSONObject): JSONObject? {
    repeat(28) {
        if (stopped()) return null
        val receipt = read()
        if (stopped() || receipt.opt("request_id") != id || receipt.opt("tool") != "launch_app") return null
        when (receipt.opt("phase")) {
            "completed" -> return receipt.takeIf { it.opt("ok") == true }
            "failed" -> return receipt.takeIf { it.opt("ok") == false && (it.opt("code") as? String).orEmpty() in launchRejections &&
                (!it.has("execution_status") || it.opt("execution_status") == "rejected") }
            "running" -> if (receipt.has("ok") || receipt.opt("execution_status") != "unknown") return null
            else -> return null
        }
        val remaining = 155_000L - elapsedMs()
        if (remaining <= 0) return null
        var delay = minOf(remaining, 6_000L)
        while (delay > 0) {
            if (stopped()) return null
            val step = minOf(delay, 200L)
            pause(step)
            delay -= step
        }
    }
    return null
}

internal class ScreenReply(val data: JSONObject, val jpeg: String? = null)
// Session-local response metadata only. Never store bodies, URLs or identifiers in this trace.
internal class ScreenCleanupHttp {
    private var lastResponseNs: Long? = null
    var releaseStatus = -1; private set
    var deleteStatus = -1; private set
    fun response(cleaning: Boolean, delete: Boolean, status: Int, nowNs: Long = System.nanoTime()) {
        when {
            !cleaning -> lastResponseNs = nowNs
            delete -> deleteStatus = status
            else -> releaseStatus = status
        }
    }
    fun ageAt(startNs: Long) = lastResponseNs?.let { TimeUnit.NANOSECONDS.toMillis(startNs - it) } ?: -1L
}
internal interface ScreenBackend : AutoCloseable {
    val cleanupHttp: ScreenCleanupHttp? get() = null
    fun connect()
    fun call(name: String, args: JSONObject, purpose: String, mutation: Boolean = false): ScreenReply
    fun abort()
    fun cleanup()
    fun redact(text: String): String
}

/** A single run owns this channel. No generic tool discovery, proxy, redirects, retries or event streams. */
internal class VirtualScreenMcp(private val server: McpServer) : ScreenBackend {
    init {
        require(server.endpoint == SCREEN_ENDPOINT && server.id == "virtual_screen" && server.bearer.isNotBlank())
    }
    private val client = McpHttpSession.createClient().newBuilder().proxy(Proxy.NO_PROXY)
        .connectTimeout(3, TimeUnit.SECONDS).readTimeout(12, TimeUnit.SECONDS).callTimeout(15, TimeUnit.SECONDS).build()
    private var session: String? = null
    @Volatile private var active: Call? = null
    @Volatile private var stopped = false
    private var cleaning = false
    override val cleanupHttp = ScreenCleanupHttp()
    private val required = setOf("acquire_control", "release_control", "get_status", "get_request_receipt",
        "create_screen", "list_apps", "launch_app", "observe", "node_action", "tap_at",
        "long_press_at", "swipe_path", "press_key", "wait")
    override fun redact(text: String) = text.replace(server.bearer, "[redacted]")
        .let { value -> session?.let { value.replace(it, "[redacted]") } ?: value }
    private inline fun <T> handshake(phase: ScreenPhase, block: () -> T): T = try { block() }
        catch (failure: Exception) { throw screenDiagnostic(phase, failure) }
    override fun connect() {
        handshake(ScreenPhase.INITIALIZE) {
            val init = rpc("initialize", JSONObject().put("protocolVersion", McpHttpSession.VERSION)
                .put("capabilities", JSONObject()).put("clientInfo", JSONObject().put("name", "Daiyu").put("version", "1")))
            require(init.getString("protocolVersion") == McpHttpSession.VERSION &&
                init.getJSONObject("serverInfo").getString("name") == "android-virtual-screen")
        }
        handshake(ScreenPhase.READY) {
            exchange(JSONObject().put("jsonrpc", "2.0").put("method", "notifications/initialized"), notify = true)
        }
        handshake(ScreenPhase.TOOLS) {
            val tools = rpc("tools/list", JSONObject()).getJSONArray("tools")
            require(tools.length() <= 64 && (0 until tools.length()).map { tools.getJSONObject(it).getString("name") }.containsAll(required))
        }
    }
    private fun exchange(body: JSONObject?, notify: Boolean = false, seconds: Long = 0): JSONObject {
        val request = Request.Builder().url(SCREEN_ENDPOINT).header("Authorization", "Bearer ${server.bearer}")
            .header("Accept", "application/json, text/event-stream").header("Accept-Encoding", "identity")
        val initial = body?.optString("method") == "initialize"
        if (!initial) request.header("Mcp-Session-Id", checkNotNull(session)).header("MCP-Protocol-Version", McpHttpSession.VERSION)
        if (body == null) request.delete() else request.post(body.toString().toRequestBody("application/json".toMediaType()))
        val transport = if (seconds == 0L) client else client.newBuilder().readTimeout(seconds, TimeUnit.SECONDS)
            .callTimeout(seconds + 5, TimeUnit.SECONDS).build()
        val call = transport.newCall(request.build())
        active = call
        try {
            check(!stopped || cleaning)
            call.execute().use { response ->
                cleanupHttp.response(cleaning, body == null, response.code)
                if (initial) session = response.headers.values("Mcp-Session-Id").single().also {
                    require(it.length in 1..200 && it.all { c -> c.code in 33..126 })
                }
                if (notify || body == null) {
                    require(response.code == if (notify) 202 else 204)
                    return JSONObject()
                }
                require(response.code == 200 && response.header("Content-Type")?.substringBefore(';') == "application/json")
                val bytes = McpHttpSession.boundedRead(checkNotNull(response.body).byteStream(), 8 * 1024 * 1024)
                return JSONObject(bytes.toString(Charsets.UTF_8))
            }
        } finally { active = null }
    }
    private fun rpc(method: String, params: JSONObject, id: String = UUID.randomUUID().toString(), seconds: Long = 0): JSONObject {
        val response = exchange(JSONObject().put("jsonrpc", "2.0").put("method", method).put("id", id).put("params", params), seconds = seconds)
        require(response.get("id") == id && response.get("jsonrpc") == "2.0" && !response.has("error"))
        return response.getJSONObject("result")
    }
    override fun call(name: String, args: JSONObject, purpose: String, mutation: Boolean): ScreenReply {
        require(name in required)
        val id = UUID.randomUUID().toString()
        val started = System.nanoTime()
        val trace = if (name == "launch_app") RuntimeDiagnostics.nextScreenTrace() else null
        fun elapsed() = (System.nanoTime() - started) / 1_000_000L
        try {
            val seconds = when (name) { "launch_app" -> 155L; "wait", "create_screen" -> 40L; else -> 0L }
            val result = rpc("tools/call", JSONObject().put("name", name).put("arguments", args.put("purpose", purpose)), id, seconds)
            val data = result.getJSONObject("structuredContent")
            require(data.get("request_id") == id && data.get("ok") == !result.getBoolean("isError"))
            val blocks = result.getJSONArray("content")
            val image = if (name == "observe" && args.optString("mode") == "both" && data.getBoolean("ok")) {
                val block = (0 until blocks.length()).map { blocks.getJSONObject(it) }.single { it.optString("type") == "image" }
                require(block.getString("mimeType") == "image/jpeg")
                block.getString("data")
            } else null
            return ScreenReply(data, image)
        } catch (failure: Exception) {
            if (!mutation || stopped || name == "create_screen") throw failure
            fun readReceipt(): JSONObject {
                val envelope = call("get_request_receipt", JSONObject().put("request_id", id), "核实上次操作是否送达").data
                require(envelope.opt("ok") == true && envelope.opt("receipt_found") == true)
                return envelope.getJSONObject("receipt")
            }
            if (name == "launch_app") {
                RuntimeDiagnostics.screenTrace(Code.SCREEN_LAUNCH_REPLY_LOST, trace, elapsed())
                val recovered = recoverLaunchReceipt(id, ::elapsed, { stopped }, { Thread.sleep(it) }) {
                    readReceipt().also {
                        if (it.opt("phase") == "running") RuntimeDiagnostics.screenTrace(Code.SCREEN_LAUNCH_PENDING, trace, elapsed())
                    }
                } ?: throw failure
                return ScreenReply(recovered)
            }
            val receipt = readReceipt()
            if (receipt.get("request_id") != id || receipt.get("tool") != name || receipt.get("phase") != "completed" ||
                receipt.get("ok") != true) throw failure
            return ScreenReply(receipt)
        }
    }
    override fun abort() { stopped = true; active?.cancel() }
    override fun cleanup() { cleaning = true }
    override fun close() {
        cleaning = true
        try { if (session != null) exchange(null) }
        finally { session = null; client.connectionPool.evictAll() }
    }
}
