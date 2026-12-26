package app.daiyu.android.virtualscreen

import app.daiyu.android.diagnostics.RuntimeDiagnostics
import app.daiyu.android.diagnostics.RuntimeDiagnostics.Code
import app.daiyu.android.diagnostics.RuntimeDiagnostics.CleanupStep
import app.daiyu.android.diagnostics.RuntimeDiagnostics.TreeLimit
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import app.daiyu.android.domain.tools.ExecutionReceipt
import app.daiyu.android.domain.tools.ToolExecutionContext
import app.daiyu.android.gui.*
import app.daiyu.android.integration.tools.RunCatalogCloseResult
import app.daiyu.android.mcp.McpSettingsStore
import app.daiyu.android.media.NativeScreenImage
import app.daiyu.android.media.ScreenToolImageStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean

internal fun interface ScreenHeartbeat {
    fun start(intervalMs: Long, tick: () -> Unit): AutoCloseable
}

private val runHeartbeat = ScreenHeartbeat { intervalMs, tick ->
    val job = CoroutineScope(Dispatchers.IO).launch {
        while (isActive) {
            delay(intervalMs)
            tick()
        }
    }
    AutoCloseable { job.cancel() }
}

/** Bound to one ordinary run. Only launch may create a display, never an observation. */
internal class VirtualScreenSession(private val backend: ScreenBackend,
    private val valid: () -> Boolean, private val ownPackage: String,
    private val scope: Pair<String, String>? = null,
    private val heartbeat: ScreenHeartbeat = runHeartbeat) : AutoCloseable {
    companion object {
        // A process-local match is only a hint. Never carry a lease or an observation to another run.
        @Volatile private var retained: Pair<Pair<String, String>, String>? = null
        fun configured(context: Context, conversation: String): VirtualScreenSession? = runCatching {
            if (android.os.Build.VERSION.SDK_INT < 33) return null
            val store = McpSettingsStore.virtualScreen(context)
            val snapshot = store.snapshot()
            val server = snapshot.servers.singleOrNull()?.takeIf { it.enabled && it.bearer.isNotBlank() } ?: return null
            VirtualScreenSession(VirtualScreenMcp(server),
                { store.isCurrent(snapshot) }, context.packageName, conversation to snapshot.revision)
        }.getOrNull()
    }
    private class Denied(val code: String) : Exception()
    private data class Frame(val local: String, val remote: String, val pkg: String?, val nodes: List<String>,
        val width: Int, val height: Int, val visual: Boolean)
    private var frame: Frame? = null
    // Only a successful create or explicit same-chat resume may bind a display, never get_status.
    private var display: String? = null
    private var controller: String? = null
    private var previewPending = false
    private var paired = false
    private var generation = -1L
    private var freshReadRequired = false
    private var returnNotice = false
    private var connected = false
    private var lease: String? = null
    private var uncertain = false
    private var stopped = false
    private var phase = ScreenPhase.CONNECT
    private var firstFailure: String? = null
    private var pulse: AutoCloseable? = null
    private val closing = AtomicBoolean()
    private val drained = CompletableFuture<RunCatalogCloseResult>()
    private var current: () -> Boolean = { false }
    private fun admit() {
        if (closing.get() || !current() || !valid()) throw Denied("VIRTUAL_SCREEN_STOPPED")
        if (stopped) throw Denied(firstFailure ?: "VIRTUAL_SCREEN_STOPPED")
    }
    private fun request(name: String, purpose: String, args: JSONObject = JSONObject(), write: Boolean = false): ScreenReply {
        admit()
        if (name !in setOf("get_status", "acquire_control")) args.put("lease_token", checkNotNull(lease))
        phase = when (name) {
            "acquire_control" -> ScreenPhase.CONTROL
            "list_apps" -> ScreenPhase.APPS
            "get_status" -> ScreenPhase.STATUS
            "observe" -> ScreenPhase.OBSERVE
            else -> ScreenPhase.OPERATION
        }
        uncertain = write
        val reply = backend.call(name, args, purpose, write)
        if (!reply.data.getBoolean("ok")) {
            val code = reply.data.optString("code")
            // A lease rejection occurs before dispatch. Never retry the intended write, even after handback.
            if (paired && display != null && code == "LEASE_REQUIRED") {
                uncertain = false
                frame = null
                freshReadRequired = true
                throw Denied("VIRTUAL_SCREEN_CONTROL_INTERRUPTED_OBSERVE_REQUIRED")
            }
            if (code in setOf("CONTROL_BUSY", "LEASE_REQUIRED", "CONTROL_CHANGED", "BACKEND_DIED")) {
                stopped = true; frame = null
            }
            if ((name == "launch_app" && code in launchRejections &&
                    (!reply.data.has("execution_status") || reply.data.opt("execution_status") == "rejected")) ||
                code in setOf("STALE_OBSERVATION", "LEASE_REQUIRED", "CONTROL_BUSY", "NO_RUNNING_APP",
                    "DISPLAY_ALREADY_ACTIVE", "NODE_NOT_FOUND", "NO_VIRTUAL_SCREEN", "RESUME_DENIED")) {
                uncertain = false
                throw Denied("VIRTUAL_SCREEN_$code")
            }
            throw Denied("VIRTUAL_SCREEN_REQUEST_FAILED")
        }
        uncertain = false
        return reply
    }
    // Serialize with execute and cleanup. Never retain a tool context, its cancellation callback,
    // the screenshot or a copy of the lease in the timer. Recheck run ownership before each RPC.
    @Synchronized private fun heartbeatTick(runLive: () -> Boolean) {
        if (closing.get() || stopped) { stopHeartbeat(); return }
        current = runLive
        try {
            val own = display ?: return
            val status = if (paired) {
                awaitControl(waitForViewer = false) ?: return
            } else {
                val snapshot = request("get_status", "确认当前任务的小窗归属").data
                if (snapshot.optInt("display_id", -1) <= 0) stopDisplay("VIRTUAL_SCREEN_CLOSED_BY_USER")
                if (snapshot.opt("session_id") != own) stopDisplay("VIRTUAL_SCREEN_CHANGED")
                checkController(snapshot)
                snapshot
            }
            // Companion .11: get_status maintains the transport, but does not touch the lease.
            // list_apps checks and touches only an existing token. Its own package is excluded by
            // the server, so this exact filter returns no apps and does not replace the observation.
            if (status.optLong("lease_remaining_ms", 0L) <= 180_000L) {
                request("list_apps", "维持当前任务已有的虚拟屏控制权", JSONObject().put("package", SCREEN_PACKAGE))
            }
        } catch (failure: Denied) {
            if (failure.code == "VIRTUAL_SCREEN_STOPPED") stopped = true
            if (stopped) firstFailure = failure.code
        } catch (failure: Exception) {
            val error = screenDiagnostic(phase, failure)
            // A missed read is not a user action. A later tick starts with fresh status, never
            // replays a write and never reconnects with an expired or rejected identity.
            if (error.issue !in setOf(ScreenIssue.TIMEOUT, ScreenIssue.IO, ScreenIssue.BUSY, ScreenIssue.UNREACHABLE)) {
                stopped = true
                firstFailure = error.code
            }
        } finally {
            current = { false }
            if (stopped || closing.get()) { frame = null; stopHeartbeat() }
        }
    }
    private fun stopHeartbeat() { pulse?.close(); pulse = null }
    @Synchronized fun execute(live: () -> Boolean, runLive: () -> Boolean = { true }, operation: VirtualScreenSession.() -> String): ExecutionReceipt {
        current = live
        try {
            admit()
            if (!connected) { backend.connect(); connected = true }
            if (lease == null) {
                val granted = request("acquire_control", "为代鱼本次后台任务申请独占控制").data
                lease = granted.getString("lease_token").also { require(it.isNotBlank()) }
                generation = granted.optLong("generation", -1L)
                controller = granted.getString("client_id").also { require(it.isNotBlank() && it != "phone") }
            }
            if (paired && display != null) awaitControl()
            val result = operation()
            admit()
            return ExecutionReceipt.Confirmed(backend.redact(result.replace(checkNotNull(lease), "[redacted]")))
        } catch (failure: Exception) {
            frame = null
            if (uncertain) {
                stopped = true
                return ExecutionReceipt.Unknown("VIRTUAL_SCREEN_UNKNOWN_NO_REPLAY")
            }
            if (failure is Denied) return ExecutionReceipt.NotExecuted(failure.code)
            stopped = true
            if (closing.get() || !runCatching { live() }.getOrDefault(false)) return ExecutionReceipt.NotExecuted("VIRTUAL_SCREEN_STOPPED")
            val diagnostic = screenDiagnostic(phase, failure)
            firstFailure = diagnostic.code
            return ExecutionReceipt.NotExecuted(diagnostic.code)
        } finally {
            current = { false }
            if (stopped || closing.get()) stopHeartbeat()
            else if (display != null && lease != null && pulse == null) {
                pulse = heartbeat.start(60_000L) { heartbeatTick(runLive) }
            }
        }
    }
    private fun checkController(status: JSONObject) {
        val owner = status.opt("controller")
        if (owner !is String || owner != controller) {
            stopped = true
            throw Denied(if (owner == "phone") "VIRTUAL_SCREEN_PHONE_TAKEOVER" else "VIRTUAL_SCREEN_CONTROL_CHANGED")
        }
    }
    private fun stopDisplay(code: String): Nothing {
        stopped = true
        frame = null
        throw Denied(code)
    }
    private fun sameScreen(status: JSONObject, own: String) {
        if (status.optInt("display_id", -1) <= 0) stopDisplay("VIRTUAL_SCREEN_CLOSED_BY_USER")
        if (status.opt("session_id") != own || !status.optBoolean("pip_handoff_v1"))
            stopDisplay("VIRTUAL_SCREEN_CHANGED")
    }
    // The server assigns a *new* lease to this same client only on actual PiP reentry.
    // This path never asks for a transfer, and never creates a display to replace a closed one.
    private fun refreshReturnedLease(status: JSONObject) {
        val next = status.getLong("control_generation")
        if (next == generation) return
        frame = null
        freshReadRequired = true
        returnNotice = true
        if (next <= generation || status.opt("controller") != controller || status.optString("handoff_state") != "remote")
            stopDisplay("VIRTUAL_SCREEN_CONTROL_CHANGED")
        admit()
        phase = ScreenPhase.CONTROL
        val granted = backend.call("acquire_control", JSONObject(), "确认本次任务的小窗交还").data
        if (!granted.optBoolean("ok") || granted.opt("client_id") != controller || granted.optLong("generation", -1L) != next)
            stopDisplay("VIRTUAL_SCREEN_CONTROL_CHANGED")
        lease = granted.getString("lease_token").also { require(it.isNotBlank()) }
        generation = next
    }
    private fun awaitControl(waitForViewer: Boolean = true): JSONObject? {
        val own = checkNotNull(display)
        var waiting = false
        var starting = 0
        while (true) {
            val args = JSONObject()
            if (waiting) args.put("wait_phone_session", own)
            val status = request("get_status", if (waiting) "用户接管中，等待返回小窗" else "确认虚拟屏控制状态", args).data
            sameScreen(status, own)
            when (status.optString("handoff_state")) {
                "phone" -> {
                    if (status.optString("controller") != "phone") stopDisplay("VIRTUAL_SCREEN_CONTROL_CHANGED")
                    frame = null
                    freshReadRequired = true
                    returnNotice = true
                    if (!waitForViewer) return null
                    waiting = true
                    starting = 0
                }
                "remote" -> {
                    checkController(status)
                    if (status.optString("preview_status") != "visible") throw Denied("VIRTUAL_SCREEN_PREVIEW_NOT_READY")
                    refreshReturnedLease(status)
                    previewPending = false
                    return status
                }
                "starting" -> {
                    if (!waitForViewer) return null
                    waiting = false
                    if (++starting > 32) throw Denied("VIRTUAL_SCREEN_PREVIEW_NOT_READY")
                    Thread.sleep(125L)
                }
                "unavailable" -> throw Denied("VIRTUAL_SCREEN_PIP_UNAVAILABLE")
                else -> stopDisplay("VIRTUAL_SCREEN_CONTROL_CHANGED")
            }
        }
    }
    private fun requireFreshRead() {
        if (freshReadRequired) throw Denied("VIRTUAL_SCREEN_HANDOFF_REOBSERVE_REQUIRED")
    }
    // create_screen returns before the independent viewer has finished entering PiP.
    // Do not let launch_app join that window transition or assume a first visible callback is final.
    private fun awaitPreview() {
        if (paired) {
            awaitControl()
            Thread.sleep(500L)
            awaitControl()
            return
        }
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
        if (paired && display != null) return // execute() has already checked the live session.
        val status = request("get_status", "检查当前虚拟屏归属").data
        checkController(status)
        if (status.optInt("display_id", -1) > 0) {
            if (display == null) {
                val sid = status.opt("session_id") as? String
                if (!create || sid.isNullOrBlank() || scope == null || retained != (scope to sid) ||
                    !status.optBoolean("pip_handoff_v1") || !status.optBoolean("retain_pip_v1") ||
                    status.optString("preview_status") != "visible" || generation < 0)
                    throw Denied("VIRTUAL_SCREEN_EXISTING_NOT_APPROVED")
                val reply = request("create_screen", "继续本会话保留的小窗，不新建屏幕",
                    JSONObject().put("pip_handoff", true).put("resume_session", sid), write = true).data
                if (reply.opt("session_id") != sid || !reply.optBoolean("resumed") ||
                    reply.optInt("display_id", -1) != status.getInt("display_id")) stopDisplay("VIRTUAL_SCREEN_CHANGED")
                paired = true
                display = sid
                awaitControl()
            }
            if (display != status.getString("session_id")) throw Denied("VIRTUAL_SCREEN_CHANGED")
        } else {
            if (!create || display != null) throw Denied("VIRTUAL_SCREEN_NEEDS_LAUNCH")
            // Omit display arguments so Android Virtual Screen uses its own saved configuration.
            paired = status.optBoolean("pip_handoff_v1") && generation >= 0
            val options = JSONObject()
            if (paired) options.put("pip_handoff", true)
            val made = request("create_screen", "为后台应用创建虚拟屏", options, write = true).data
            check(made.getInt("display_id") > 0)
            display = (made.get("session_id") as String).also { require(it.isNotBlank()) }
            if (paired && scope != null && status.optBoolean("retain_pip_v1")) retained = scope to checkNotNull(display)
            previewPending = true
        }
        if (create && previewPending) awaitPreview()
    }
    fun launch(pkg: String): String {
        requireFreshRead()
        if (pkg == ownPackage || pkg == SCREEN_PACKAGE || pkg == LEGACY_SCREEN_PACKAGE) throw Denied("VIRTUAL_SCREEN_TARGET_DENIED")
        val apps = request("list_apps", "核对 $pkg 的启动入口", JSONObject().put("package", pkg)).data.getJSONArray("applications")
        val candidates = (0 until apps.length()).map { apps.getJSONObject(it) }.filter { it.getString("package") == pkg }
            .map { it.getString("component") }.distinct()
        // This is package discovery, before display creation. Never select a different package or guess a component.
        fun reject(code: Code, reason: String): Nothing {
            RuntimeDiagnostics.screenTrace(code, RuntimeDiagnostics.nextScreenTrace(),
                count = candidates.size, size = apps.length().toLong())
            throw Denied(reason)
        }
        if (candidates.isEmpty()) reject(Code.SCREEN_LAUNCHER_MISSING, "VIRTUAL_SCREEN_LAUNCHER_NOT_FOUND")
        val component = candidates.singleOrNull()
            ?: reject(Code.SCREEN_LAUNCHER_AMBIGUOUS, "VIRTUAL_SCREEN_LAUNCHER_NOT_UNIQUE")
        if (!component.startsWith("$pkg/") || component.substringAfter('/').isBlank() || component.count { it == '/' } != 1)
            reject(Code.SCREEN_LAUNCHER_INVALID, "VIRTUAL_SCREEN_LAUNCHER_INVALID")
        ensureDisplay(true); frame = null
        requireFreshRead()
        val trace = RuntimeDiagnostics.nextScreenTrace()
        val started = System.nanoTime()
        var outcome = Code.SCREEN_LAUNCH_UNKNOWN
        try {
            request("launch_app", "在虚拟屏打开 $pkg", JSONObject().put("component", component).put("observe_after", "none"), true)
            outcome = Code.SCREEN_LAUNCH_ACCEPTED
        } catch (failure: Denied) {
            if (!uncertain) outcome = if (failure.code == "VIRTUAL_SCREEN_APP_RESTART_UNSUPPORTED")
                Code.SCREEN_RESTART_UNSUPPORTED else Code.SCREEN_LAUNCH_REJECTED
            throw failure
        } finally {
            RuntimeDiagnostics.screenTrace(outcome, trace, (System.nanoTime() - started) / 1_000_000L)
        }
        return JSONObject().put("surface", "virtual").put("package_name", pkg).put("launch_request_accepted", true)
            .put("verified_ui_result", false).put("next_action", "screen observe").toString()
    }
    fun observe(target: String?, prior: String?, screenshot: Boolean, max: Int, context: ToolExecutionContext,
        images: ScreenToolImageStore?): String {
        if (prior != null) requireFreshRead()
        val old = frame
        if (prior != null && (old?.local != prior || old.visual)) throw Denied("VIRTUAL_SCREEN_STALE_OBSERVATION")
        frame = null
        ensureDisplay(false)
        val trace = RuntimeDiagnostics.nextScreenTrace()
        val started = System.nanoTime()
        val result = request("observe", if (screenshot) "读取虚拟屏截图" else "读取虚拟屏节点",
            JSONObject().put("mode", if (screenshot) "both" else "tree").put("max_image_width", 1280))
        val data = result.data
        check(data.getString("session_id") == display)
        val pkg = (data.opt("package") as? String)?.takeIf { it.isNotBlank() }
        val expected = target ?: old?.pkg?.takeIf { prior != null }
        if (pkg == ownPackage || pkg == SCREEN_PACKAGE || pkg == LEGACY_SCREEN_PACKAGE || (expected != null && expected != pkg)) throw Denied("VIRTUAL_SCREEN_TARGET_MISMATCH")
        val width = data.getInt("width"); val height = data.getInt("height")
        require(width in 1..4096 && height in 1..4096)
        val id = UUID.randomUUID().toString()
        val remote = data.getString("observation_id")
        fun visual(reply: ScreenReply, failure: String? = null): String {
            val source = reply.data
            val captureRemote = source.getString("observation_id").also { require(it.isNotBlank()) }
            val png = image(checkNotNull(reply.jpeg), source, width, height)
            admit()
            val receipt = GuiScreenToolFactory.screenshotReceipt(GuiScreenshot(id, width, height, png,
                observationBound = false, visualPackage = pkg ?: "virtual-display"), failure, context, images,
                virtualPrior = if (screenshot) prior else null)
            RuntimeDiagnostics.screenTrace(Code.SCREEN_CAPTURE_READY, trace, (System.nanoTime() - started) / 1_000_000,
                size = png.size.toLong())
            frame = Frame(id, captureRemote, pkg, emptyList(), width, height, true)
            return afterRead(receipt)
        }
        if (screenshot) return visual(result)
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
        val limits = screenTreeLimits(data, nodes.length(), max, budget < 0)
        val truncated = limits.isNotEmpty() || ids.size < nodes.length()
        val stats = RuntimeDiagnostics.TreeStats(data.optInt("node_count", -1).coerceIn(-1, 100_000),
            nodes.length(), ids.size, max, data.optInt("time_budget_ms", -1).coerceIn(-1, 60_000), limits)
        RuntimeDiagnostics.screenTrace(if (truncated) Code.SCREEN_TREE_TRUNCATED else Code.SCREEN_TREE,
            trace, (System.nanoTime() - started) / 1_000_000, count = ids.size, tree = stats)
        if (TreeLimit.CYCLE_DETECTED in limits) {
            // Exactly one read, never a write or another call to observe(). The picture-only
            // MCP response has no package witness; "both" binds the picture to a fresh tree.
            if (pkg == null || !GuiUserActionRequest.validTargetPackage(pkg)) throw Denied("VIRTUAL_SCREEN_TARGET_MISMATCH")
            val capture = request("observe", "节点循环，读取一次同应用虚拟屏截图",
                JSONObject().put("mode", "both").put("max_image_width", 1280))
            val fresh = capture.data
            if (fresh.opt("session_id") != display || fresh.opt("generation") != data.opt("generation") ||
                fresh.opt("rotation") != data.opt("rotation") || fresh.optInt("width") != width || fresh.optInt("height") != height ||
                fresh.opt("observation_id") == remote || fresh.has("nodes_error")) throw Denied("VIRTUAL_SCREEN_CHANGED")
            if (fresh.opt("package") != pkg) throw Denied("VIRTUAL_SCREEN_TARGET_MISMATCH")
            return visual(capture, NativeScreenImage.VIRTUAL_CYCLE)
        }
        frame = Frame(id, remote, pkg, if (truncated) emptyList() else ids, width, height, false)
        return afterRead(JSONObject().put("surface", "virtual").put("observation_id", id).put("package_name", pkg)
            .put("width", width).put("height", height).put("truncated", truncated).put("nodes", output)
            .apply { if (truncated) put("truncation_reasons", JSONArray(limits.map { it.name.lowercase() })) }
            .put("next_action", when {
                !truncated -> "仅使用本次观察标识"
                limits == setOf(TreeLimit.LOCAL_MAX_NODES) && max < 512 -> "请增加 max_nodes 后重新观察"
                else -> "节点不完整，不能据此操作；请单独请求截图"
            }).toString())
    }
    private fun afterRead(payload: String): String {
        freshReadRequired = false
        if (!returnNotice) return payload
        returnNotice = false
        return JSONObject(payload).put("virtual_control", "returned_after_phone_takeover")
            .put("handoff", "用户已交还小窗。请按新画面继续，不重复用户已完成的步骤。").toString()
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
        requireFreshRead()
        val f = frame ?: throw Denied("VIRTUAL_SCREEN_OBSERVE_REQUIRED")
        if (command.observationId != f.local || command.visual != f.visual || (target != null && f.pkg != target))
            throw Denied("VIRTUAL_SCREEN_STALE_OBSERVATION")
        val (name, args) = mapAction(command, f.nodes, f.width, f.height) ?: throw Denied("VIRTUAL_SCREEN_UNSUPPORTED_ACTION")
        frame = null
        request(name, "在虚拟屏执行${command.operation.name.lowercase()}", args.put("observation_id", f.remote)
            .put("observe_after", "none"), true)
        return """{"surface":"virtual","status":"accepted","verified_ui_result":false,"next_action":"screen observe"}"""
    }
    private fun cleanupIssue(e: Exception) = when (e) {
        is java.net.SocketTimeoutException -> CleanupStep.TIMEOUT
        is java.net.ConnectException, is java.net.NoRouteToHostException -> CleanupStep.UNREACHABLE
        is java.io.IOException -> CleanupStep.IO
        else -> CleanupStep.RESPONSE
    }
    override fun close() {
        if (!closing.compareAndSet(false, true)) return
        backend.abort()
        CompletableFuture.runAsync {
            val result = synchronized(this) {
                stopHeartbeat()
                val startNs = System.nanoTime()
                var prepare = CleanupStep.SKIPPED
                var release = CleanupStep.SKIPPED
                var close = CleanupStep.SKIPPED
                try {
                    try {
                        try { backend.cleanup(); prepare = CleanupStep.OK }
                        catch (e: Exception) { prepare = cleanupIssue(e); throw e }
                        // A run owns its control lease, not the window. Only the user ends the display.
                        frame = null
                        lease?.let { token ->
                            try {
                                val reply = backend.call("release_control", JSONObject().put("lease_token", token), "释放本次控制，保留虚拟屏")
                                release = when {
                                    reply.data.optBoolean("ok") -> CleanupStep.OK
                                    reply.data.optString("code") == "LEASE_REQUIRED" -> CleanupStep.LEASE_REQUIRED
                                    else -> CleanupStep.REJECTED
                                }
                            } catch (e: Exception) { release = cleanupIssue(e); throw e }
                        }
                    } finally {
                        try { backend.close(); close = CleanupStep.OK }
                        catch (e: Exception) { close = cleanupIssue(e); throw e }
                    }
                    RunCatalogCloseResult.Drained
                } catch (_: Exception) {
                    // Record both outcomes even when the finally block supersedes the first failure.
                    runCatching {
                        val http = backend.cleanupHttp
                        RuntimeDiagnostics.virtualCleanup(RuntimeDiagnostics.VirtualCleanup(prepare, release, close,
                            http?.releaseStatus ?: -1, http?.deleteStatus ?: -1, http?.ageAt(startNs) ?: -1L))
                    }
                    RunCatalogCloseResult.Unknown("virtual_screen_cleanup_unknown")
                }
            }
            drained.complete(result)
        }
    }
    fun observeClose(done: (RunCatalogCloseResult) -> Unit) { drained.thenAccept { done(it) } }
}

// Do not copy arbitrary MCP strings into either the model receipt or diagnostics.
internal fun screenTreeLimits(data: JSONObject, received: Int, requested: Int, charLimit: Boolean): Set<TreeLimit> {
    val result = linkedSetOf<TreeLimit>()
    if (data.optBoolean("truncated")) {
        val reasons = data.optJSONArray("truncation_reasons")
        if (reasons != null) for (i in 0 until minOf(reasons.length(), 16)) {
            result += when (reasons.opt(i)) {
                "node_limit" -> TreeLimit.NODE_LIMIT
                "time_limit" -> TreeLimit.TIME_LIMIT
                "depth_limit" -> TreeLimit.DEPTH_LIMIT
                "cycle_detected" -> TreeLimit.CYCLE_DETECTED
                "child_limit" -> TreeLimit.CHILD_LIMIT
                "output_limit" -> TreeLimit.OUTPUT_LIMIT
                else -> TreeLimit.REMOTE_UNSPECIFIED
            }
        }
        if (result.isEmpty()) result += TreeLimit.REMOTE_UNSPECIFIED
    }
    if (received > requested) result += TreeLimit.LOCAL_MAX_NODES
    if (charLimit) result += TreeLimit.LOCAL_CHAR_BUDGET
    return result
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
