package app.daiyu.android.virtualscreen

import app.daiyu.android.mcp.*
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.Proxy
import java.util.UUID
import java.util.concurrent.TimeUnit

internal const val SCREEN_PACKAGE = "io.github.lejw0925.virtualscreen"
internal const val SCREEN_ENDPOINT = "http://127.0.0.1:8732/mcp"
internal data class ScreenOptions(val screenshots: Boolean = true, val reuse: Boolean = false,
    val closeCreated: Boolean = false, val width: Int? = null, val height: Int? = null,
    val density: Int? = null, val screenOff: Boolean = false) {
    init {
        require(width == null || width in 320..4096)
        require(height == null || height in 480..4096)
        require(density == null || density in 120..640)
    }
    fun display() = JSONObject().put("width", width).put("height", height).put("density", density)
        .put("allow_screen_off", screenOff)
    fun encode() = display().put("screenshots", screenshots).put("reuse", reuse).put("close", closeCreated).toString()
    companion object {
        fun decode(saved: String?): ScreenOptions {
            val o = saved?.let { JSONObject(it) } ?: return ScreenOptions()
            fun number(key: String) = if (o.has(key)) o.getInt(key) else null
            return ScreenOptions(o.getBoolean("screenshots"), o.getBoolean("reuse"), o.getBoolean("close"),
                number("width"), number("height"), number("density"), o.getBoolean("allow_screen_off"))
        }
    }
}

internal class ScreenReply(val data: JSONObject, val jpeg: String? = null)
internal interface ScreenBackend : AutoCloseable {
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
    private val required = setOf("acquire_control", "release_control", "get_status", "get_request_receipt",
        "create_screen", "close_screen", "list_apps", "launch_app", "observe", "node_action", "tap_at",
        "long_press_at", "swipe_path", "press_key", "wait")
    override fun redact(text: String) = text.replace(server.bearer, "[redacted]")
        .let { value -> session?.let { value.replace(it, "[redacted]") } ?: value }
    override fun connect() {
        val init = rpc("initialize", JSONObject().put("protocolVersion", McpHttpSession.VERSION)
            .put("capabilities", JSONObject()).put("clientInfo", JSONObject().put("name", "Daiyu").put("version", "1")))
        require(init.getString("protocolVersion") == McpHttpSession.VERSION &&
            init.getJSONObject("serverInfo").getString("name") == "android-virtual-screen")
        exchange(JSONObject().put("jsonrpc", "2.0").put("method", "notifications/initialized"), notify = true)
        val tools = rpc("tools/list", JSONObject()).getJSONArray("tools")
        require(tools.length() <= 64 && (0 until tools.length()).map { tools.getJSONObject(it).getString("name") }.containsAll(required))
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
            // Only a matching positive final receipt can resolve a lost write reply. Never resend it.
            if (!mutation || stopped || name == "create_screen") throw failure
            val receipt = call("get_request_receipt", JSONObject().put("request_id", id), "核实上次操作是否送达").data.getJSONObject("receipt")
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
