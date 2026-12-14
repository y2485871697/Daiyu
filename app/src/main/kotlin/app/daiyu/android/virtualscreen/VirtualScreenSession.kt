package app.daiyu.android.virtualscreen

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import app.daiyu.android.domain.tools.ExecutionReceipt
import app.daiyu.android.domain.tools.ToolExecutionContext
import app.daiyu.android.gui.*
import app.daiyu.android.integration.tools.RunCatalogCloseResult
import app.daiyu.android.mcp.McpSettingsStore
import app.daiyu.android.media.ScreenToolImageStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean

/** Bound to one ordinary run. Only launch may create a display, never an observation. */
internal class VirtualScreenSession(private val backend: ScreenBackend,
    private val valid: () -> Boolean, private val ownPackage: String) : AutoCloseable {
    companion object {
        fun configured(context: Context): VirtualScreenSession? = runCatching {
            if (android.os.Build.VERSION.SDK_INT < 33) return null
            val store = McpSettingsStore.virtualScreen(context)
            val snapshot = store.snapshot()
            val server = snapshot.servers.singleOrNull()?.takeIf { it.enabled && it.bearer.isNotBlank() } ?: return null
            VirtualScreenSession(VirtualScreenMcp(server),
                { store.isCurrent(snapshot) }, context.packageName)
        }.getOrNull()
    }
    private class Denied(val code: String) : Exception()
    private data class Frame(val local: String, val remote: String, val pkg: String?, val nodes: List<String>,
        val width: Int, val height: Int, val visual: Boolean)
    private var frame: Frame? = null
    // Only a successful create_screen may establish ownership, never get_status.
    private var display: String? = null
    private var controller: String? = null
    private var previewPending = false
    private var connected = false
    private var lease: String? = null
    private var uncertain = false
    private var stopped = false
    private val closing = AtomicBoolean()
    private val drained = CompletableFuture<RunCatalogCloseResult>()
    private var current: () -> Boolean = { false }
    private fun admit() {
        if (closing.get() || stopped || !valid() || !current()) throw Denied("VIRTUAL_SCREEN_STOPPED")
    }
    private fun request(name: String, purpose: String, args: JSONObject = JSONObject(), write: Boolean = false): ScreenReply {
        admit()
        if (name !in setOf("get_status", "acquire_control")) args.put("lease_token", checkNotNull(lease))
        uncertain = write
        val reply = backend.call(name, args, purpose, write)
        if (!reply.data.getBoolean("ok")) {
            val code = reply.data.optString("code")
            if (code in setOf("CONTROL_BUSY", "LEASE_REQUIRED", "CONTROL_CHANGED", "BACKEND_DIED")) {
                stopped = true; frame = null
            }
            if (code in setOf("STALE_OBSERVATION", "LEASE_REQUIRED", "CONTROL_BUSY", "APP_RESTART_DENIED",
                    "APP_RESTART_TIMEOUT", "APP_LAUNCH_BUSY", "NO_RUNNING_APP", "NOTIFICATION_PERMISSION_REQUIRED",
                    "DISPLAY_ALREADY_ACTIVE", "NODE_NOT_FOUND", "NO_VIRTUAL_SCREEN")) {
                uncertain = false
                throw Denied("VIRTUAL_SCREEN_$code")
            }
            throw Denied("VIRTUAL_SCREEN_REQUEST_FAILED")
        }
        uncertain = false
        return reply
    }
    @Synchronized fun execute(live: () -> Boolean, operation: VirtualScreenSession.() -> String): ExecutionReceipt {
        current = live
        try {
            admit()
            if (!connected) { backend.connect(); connected = true }
            if (lease == null) {
                val granted = request("acquire_control", "为代鱼本次后台任务申请独占控制").data
                lease = granted.getString("lease_token").also { require(it.isNotBlank()) }
                controller = granted.getString("client_id").also { require(it.isNotBlank() && it != "phone") }
            }
            val result = operation()
            admit()
            return ExecutionReceipt.Confirmed(backend.redact(result.replace(checkNotNull(lease), "[redacted]")))
        } catch (failure: Exception) {
            frame = null
            if (uncertain) {
                stopped = true
                return ExecutionReceipt.Unknown("VIRTUAL_SCREEN_UNKNOWN_NO_REPLAY")
            }
            if (failure !is Denied) stopped = true
            return ExecutionReceipt.NotExecuted((failure as? Denied)?.code ?: "VIRTUAL_SCREEN_CONNECTION_OR_RESPONSE_FAILED")
        } finally { current = { false } }
    }
    private fun checkController(status: JSONObject) {
        val owner = status.opt("controller")
        if (owner !is String || owner != controller) {
            stopped = true
            throw Denied(if (owner == "phone") "VIRTUAL_SCREEN_PHONE_TAKEOVER" else "VIRTUAL_SCREEN_CONTROL_CHANGED")
        }
    }
    // create_screen returns before the independent viewer has finished entering PiP.
    // Do not let launch_app join that window transition or assume a first visible callback is final.
    private fun awaitPreview() {
        val start = System.nanoTime()
        val budget = 3_000_000_000L
        var confirming = false
        while (System.nanoTime() - start < budget) {
            val status = request("get_status", "确认虚拟屏预览切换完成及控制权").data
            checkController(status)
            if (status.optInt("display_id", -1) <= 0 || status.opt("session_id") != display) {
                stopped = true
                throw Denied("VIRTUAL_SCREEN_CHANGED")
            }
            if (System.nanoTime() - start >= budget) break
            val preview = status.optString("preview_status")
            if (preview == "unavailable" || (preview == "visible" && confirming)) {
                previewPending = false
                return
            }
            confirming = preview == "visible"
            admit()
            Thread.sleep(if (confirming) 500L else 125L)
        }
        throw Denied("VIRTUAL_SCREEN_PREVIEW_NOT_READY")
    }
    private fun ensureDisplay(create: Boolean) {
        val status = request("get_status", "检查当前虚拟屏归属").data
        checkController(status)
        if (status.optInt("display_id", -1) > 0) {
            if (display == null) throw Denied("VIRTUAL_SCREEN_EXISTING_NOT_APPROVED")
            if (display != status.getString("session_id")) throw Denied("VIRTUAL_SCREEN_CHANGED")
        } else {
            if (!create || display != null) throw Denied("VIRTUAL_SCREEN_NEEDS_LAUNCH")
            // Omit display arguments so Android Virtual Screen uses its own saved configuration.
            val made = request("create_screen", "为后台应用创建虚拟屏", write = true).data
            check(made.getInt("display_id") > 0)
            display = (made.get("session_id") as String).also { require(it.isNotBlank()) }
            previewPending = true
        }
        if (create && previewPending) awaitPreview()
    }
    fun launch(pkg: String): String {
        if (pkg == ownPackage || pkg == SCREEN_PACKAGE) throw Denied("VIRTUAL_SCREEN_TARGET_DENIED")
        val apps = request("list_apps", "核对 $pkg 的启动入口", JSONObject().put("package", pkg)).data.getJSONArray("applications")
        val component = (0 until apps.length()).map { apps.getJSONObject(it) }.filter { it.getString("package") == pkg }
            .map { it.getString("component") }.distinct().singleOrNull()?.takeIf { it.startsWith("$pkg/") }
            ?: throw Denied("VIRTUAL_SCREEN_LAUNCHER_NOT_UNIQUE")
        ensureDisplay(true); frame = null
        request("launch_app", "在虚拟屏打开 $pkg", JSONObject().put("component", component).put("observe_after", "none"), true)
        return JSONObject().put("surface", "virtual").put("package_name", pkg).put("launch_request_accepted", true)
            .put("verified_ui_result", false).put("next_action", "screen observe").toString()
    }
    fun observe(target: String?, prior: String?, screenshot: Boolean, max: Int, context: ToolExecutionContext,
        images: ScreenToolImageStore?): String {
        val old = frame
        if (prior != null && (old?.local != prior || old.visual)) throw Denied("VIRTUAL_SCREEN_STALE_OBSERVATION")
        frame = null
        ensureDisplay(false)
        val result = request("observe", if (screenshot) "读取虚拟屏截图" else "读取虚拟屏节点",
            JSONObject().put("mode", if (screenshot) "both" else "tree").put("max_image_width", 1280))
        val data = result.data
        check(data.getString("session_id") == display)
        val pkg = (data.opt("package") as? String)?.takeIf { it.isNotBlank() }
        val expected = target ?: old?.pkg?.takeIf { prior != null }
        if (pkg == ownPackage || pkg == SCREEN_PACKAGE || (expected != null && expected != pkg)) throw Denied("VIRTUAL_SCREEN_TARGET_MISMATCH")
        val width = data.getInt("width"); val height = data.getInt("height")
        require(width in 1..4096 && height in 1..4096)
        val id = UUID.randomUUID().toString()
        val remote = data.getString("observation_id")
        if (screenshot) {
            val png = image(checkNotNull(result.jpeg), data, width, height)
            val receipt = GuiScreenToolFactory.screenshotReceipt(GuiScreenshot(id, width, height, png,
                observationBound = false, visualPackage = pkg ?: "virtual-display"), null, context, images)
            frame = Frame(id, remote, pkg, emptyList(), width, height, true)
            return receipt
        }
        val nodes = data.getJSONArray("nodes")
        val ids = mutableListOf<String>(); val output = JSONArray()
        var budget = 48000
        for (i in 0 until minOf(max, nodes.length())) {
            val node = nodes.getJSONObject(i)
            val key = node.getString("id")
            node.put("id", i); node.remove("parent_id")
            budget -= node.toString().length
            if (budget < 0) break
            ids.add(key); output.put(node)
        }
        val truncated = data.optBoolean("truncated") || ids.size < nodes.length()
        frame = Frame(id, remote, pkg, if (truncated) emptyList() else ids, width, height, false)
        return JSONObject().put("surface", "virtual").put("observation_id", id).put("package_name", pkg)
            .put("width", width).put("height", height).put("truncated", truncated).put("nodes", output)
            .put("next_action", if (truncated) "请增加 max_nodes，仍截断时可单独请求截图" else "仅使用本次观察标识").toString()
    }
    private fun image(encoded: String, data: JSONObject, width: Int, height: Int): ByteArray {
        val bytes = java.util.Base64.getDecoder().decode(encoded)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        require(bounds.outMimeType == "image/jpeg" && bounds.outWidth == data.getInt("image_width") &&
            bounds.outHeight == data.getInt("image_height") && bounds.outWidth in 1..width && bounds.outHeight in 1..height &&
            width * height <= 8_000_000)
        val original = checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
        try {
            // Restore display coordinates before handing pixels to the existing screen image pipeline.
            val scaled = Bitmap.createScaledBitmap(original, width, height, true)
            try { return ByteArrayOutputStream().also { check(scaled.compress(Bitmap.CompressFormat.PNG, 100, it)) }.toByteArray() }
            finally { if (scaled !== original) scaled.recycle() }
        } finally { original.recycle() }
    }
    fun action(target: String?, command: GuiAction): String {
        val f = frame ?: throw Denied("VIRTUAL_SCREEN_OBSERVE_REQUIRED")
        if (command.observationId != f.local || command.visual != f.visual || (target != null && f.pkg != target))
            throw Denied("VIRTUAL_SCREEN_STALE_OBSERVATION")
        val (name, args) = mapAction(command, f.nodes, f.width, f.height) ?: throw Denied("VIRTUAL_SCREEN_UNSUPPORTED_ACTION")
        frame = null
        request(name, "在虚拟屏执行${command.operation.name.lowercase()}", args.put("observation_id", f.remote)
            .put("observe_after", "none"), true)
        return """{"surface":"virtual","status":"accepted","verified_ui_result":false,"next_action":"screen observe"}"""
    }
    override fun close() {
        if (!closing.compareAndSet(false, true)) return
        backend.abort()
        CompletableFuture.runAsync {
            val result = synchronized(this) {
                try {
                    try {
                        backend.cleanup()
                        lease?.let { token ->
                            fun leased() = JSONObject().put("lease_token", token)
                            try {
                                val own = display
                                if (own != null && !stopped && valid()) {
                                    val status = backend.call("get_status", JSONObject(), "核对本任务创建的虚拟屏").data
                                    check(status.getBoolean("ok"))
                                    if (status.optInt("display_id", -1) > 0 && status.opt("session_id") == own &&
                                        status.opt("controller") == controller && valid()) {
                                        check(backend.call("close_screen", leased(), "关闭本任务创建的虚拟屏", true).data.getBoolean("ok"))
                                    }
                                }
                            } finally {
                                backend.call("release_control", leased(), "结束本次后台控制")
                            }
                        }
                    } finally { backend.close() }
                    RunCatalogCloseResult.Drained
                } catch (_: Exception) { RunCatalogCloseResult.Unknown("virtual_screen_cleanup_unknown") }
            }
            drained.complete(result)
        }
    }
    fun observeClose(done: (RunCatalogCloseResult) -> Unit) { drained.thenAccept { done(it) } }
}

internal fun mapAction(command: GuiAction, nodes: List<String>, width: Int, height: Int): Pair<String, JSONObject>? {
    val a = JSONObject()
    val gesture = command.gesture
    if (gesture != null) {
        if (listOf(gesture.x, gesture.endX).any { it !in 0 until width } ||
            listOf(gesture.y, gesture.endY).any { it !in 0 until height }) return null
        if (command.operation == GuiOperation.SWIPE) return "swipe_path" to a.put("duration_ms", gesture.durationMillis)
            .put("points", JSONArray(listOf(listOf(gesture.x, gesture.y), listOf(gesture.endX, gesture.endY))))
        a.put("x", gesture.x).put("y", gesture.y)
        if (command.operation == GuiOperation.COORDINATE_TAP) return "tap_at" to a
        if (gesture.durationMillis > 2000) return null
        return "long_press_at" to a.put("duration_ms", gesture.durationMillis)
    }
    if (command.operation == GuiOperation.BACK) return "press_key" to a.put("key_code", 4)
    val key = nodes.getOrNull(command.nodeId ?: return null) ?: return null
    val action = when (command.operation) {
        GuiOperation.TAP -> "click"
        GuiOperation.LONG_PRESS -> "long_click"
        GuiOperation.SCROLL_FORWARD -> "scroll_forward"
        GuiOperation.SCROLL_BACKWARD -> "scroll_backward"
        GuiOperation.INPUT -> { a.put("value", command.text); "set_text" }
        else -> return null
    }
    return "node_action" to a.put("node_id", key).put("action", action)
}
