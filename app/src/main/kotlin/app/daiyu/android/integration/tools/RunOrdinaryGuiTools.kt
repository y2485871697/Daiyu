package app.daiyu.android.integration.tools

import android.os.Looper
import app.daiyu.android.virtualscreen.VirtualScreenSession
import app.daiyu.android.RunScreenLocation
import app.daiyu.android.domain.runtime.RunExecutionOwner
import app.daiyu.android.domain.tools.*
import app.daiyu.android.gui.*
import app.daiyu.android.tasksurface.*
import org.json.JSONObject
import java.util.concurrent.CompletableFuture

internal class RunOrdinaryGuiTools(owner: RunExecutionOwner, authorization: TaskAuthorization,
    private val location: RunScreenLocation,
    private val screenImages: app.daiyu.android.media.ScreenToolImageStore? = null,
    private val virtual: VirtualScreenSession? = null,
    private val screenControl: app.daiyu.android.config.ScreenControlPreference? = null,
) : RunOwnedToolScope(owner, authorization) {
    @Volatile private var current: GuiRunSession? = null
    private var observation: GuiObservation? = null
    private var target: String? = null
    private var capture: Pair<String, String>? = null
    init {
        retain(location)
        if (virtual != null) retain(virtual, virtual::observeClose)
        if (screenControl != null) retain(screenControl.watch(owner.conversationId.value, this))
    }
    private val targetField = ArgumentField("target_package", ArgumentType.Text(256, minimumLength = 1), required = false)
    // Definitions stay identical to the finite GUI leaf, plus an explicit target routing parameter.
    override val tools: List<RegisteredTool> = listOf(false, true).map { action -> object : RegisteredTool {
        override val definition = (if (action) GuiScreenToolFactory.actionDefinition(allowVisualCapture = true) else GuiScreenToolFactory.readDefinition(allowImplicitObservation = true))
            .let { original -> ToolDefinition(original.name, original.version, original.description +
                (if (virtual == null) "" else " 后台仅操作虚拟屏。先 launch_app，再 observe；节点循环时自动尝试一次同应用截图。visual_fallback 只使用新 capture_id 和画面决定坐标操作，不复用节点、不重放动作。后续观察仍先读节点。截图始终生成新的 capture_id，旧观察失效。后台不支持全局按键和 ime_submit，禁止改用主屏。联动版全屏接管期间运行时自动等待，无需轮询。HANDOFF_REOBSERVE_REQUIRED 表示已交还且原操作未执行，先无参数 observe 确认现状再决策，不复用旧坐标或标识；CLOSED_BY_USER 后停止。STATUS_NOT_FOUND 是控制连接失效，不代表小窗关闭；同轮停止，勿要求关闭小窗。任务结束只释放控制，保留虚拟屏；由用户把小窗拖到❌关闭。"),
                original.capability, original.effect, ToolSchema(original.schema.fields + targetField)) }
        override fun prepare(arguments: ToolArguments): PreparedTool {
            val requestedTarget = if (arguments.contains("target_package")) arguments.text("target_package") else null
            require(requestedTarget == null || GuiUserActionRequest.validTargetPackage(requestedTarget)) { "invalid_target_package" }
            if (!action) {
                val operation = arguments.text("operation")
                if (operation == "status") {
                    require(requestedTarget == null && !arguments.contains("observation_id") && !arguments.contains("max_nodes")) { "invalid_screen_status_arguments" }
                    return read(::readForegroundOccupancy)
                }
                val screenshot = operation == "screenshot"
                require((screenshot || !arguments.contains("observation_id")) && (!screenshot || !arguments.contains("max_nodes"))) { "observation_id_not_allowed_for_observe" }
                val observationId = if (arguments.contains("observation_id")) arguments.text("observation_id") else null
                return read { context -> withSession(if (screenshot && observationId == null) requestedTarget ?: target else requestedTarget, context, observationId,
                    background = { observe(requestedTarget, observationId, screenshot, GuiScreenToolFactory.maxNodes(arguments), context, screenImages) }) { session ->
                    if (observationId == null) { observation = null; capture = null }
                    if (screenshot) encode(session.dynamicScreenshot(observationId, context.cancelled)) { image ->
                        capture = image.visualPackage?.let { image.observationId to it }
                        GuiScreenToolFactory.screenshotReceipt(image, null, context, screenImages)
                    }
                    else encode(session.dynamicScreen(context.cancelled, GuiScreenToolFactory.maxNodes(arguments))) { result ->
                        when (result) {
                            is GuiScreenRead.Nodes -> {
                                observation = result.observation
                                GuiScreenToolFactory.observationJson(result.observation)
                            }
                            is GuiScreenRead.Visual -> {
                                capture = result.image.visualPackage?.let { result.image.observationId to it }
                                GuiScreenToolFactory.screenshotReceipt(result.image, result.nodeFailureCode, context, screenImages)
                            }
                        }
                    }
                } }
            }
            val command = GuiScreenToolFactory.parseAction(arguments)
            val effect = command.effect(GuiOwner(authorization.sessionId, owner.runId.value))
            return this@RunOrdinaryGuiTools.write(effect) { context -> withSession(requestedTarget, context, command.observationId, command.visual,
                background = { this.action(requestedTarget, command) }) { session ->
                encode(session.dynamicAction(command, context.authorization, context.cancelled)) { status ->
                    JSONObject().put(if (command.visual) "capture_id" else "observation_id", command.observationId).put("status", status).put("verified_ui_result", false).toString()
                }
            } }
        }
    } } + object : RegisteredTool {
        override val definition = ToolDefinition("launch_app", 1,
            "打开一个精确包名的已安装应用。不确定包名时先用search_apps搜索，不猜包名。" +
                "从助手页面操作其它应用时直接调用本工具，不需要先观察助手或返回桌面。" +
                "遵守本次前后台位置、原owner和屏幕占用；不使用shell、不更改权限。" +
                "启动受理不等于目标页面已显示；需要操作页面时重新screen observe。UNKNOWN不得重发。" +
                "后台 LAUNCHER_NOT_FOUND 表示虚拟屏未列出该精确包名的启动入口，核对 search_apps 的包名大小写；" +
                "LAUNCHER_NOT_UNIQUE 表示目标应用有多个入口。不要将代鱼或虚拟屏服务本身作为启动目标。",
            GuiScreenToolFactory.CAPABILITY, ToolEffect.WRITE, ToolSchema(listOf(
                ArgumentField("package_name", ArgumentType.Text(256, minimumLength = 1)))))
        override fun prepare(arguments: ToolArguments): PreparedTool {
            val request = GuiAppLaunch(arguments.text("package_name"))
            return write(request.effect(GuiOwner(authorization.sessionId, owner.runId.value)), repeatConfirmed = true) { context ->
                withSession(request.packageName, context, background = { launch(request.packageName) }) { session ->
                    observation = null; capture = null
                    encode(session.dynamicLaunch(request, context.authorization, context.cancelled)) { status ->
                        JSONObject().put("package_name", request.packageName).put("status", status)
                            .put("launch_request_accepted", true).put("target_window_state", "NOT_VERIFIED")
                            .put("verification_required", true).put("verified_ui_result", false)
                            .put("next_action", "仅确认启动请求已提交，不代表应用界面或目标页面已显示。需要节点操作时必须取得成功的screen观察；节点树不可读时screen observe会自动尝试一次受保护视觉读取；返回screen_read_mode=visual_fallback时按图像和capture_id继续，仅在visual_actions_available=true时执行其支持的视觉坐标动作，不要重试节点观察或编造节点ID。截图或窗口见证仍失败时停止屏幕操作，不要据此要求点亮、解锁或重授普通应用权限。")
                            .toString()
                    }
                }
            }
        }
    }
    private fun foregroundOccupancy(): GuiForegroundOccupancy? {
        val guiOwner = GuiOwner(authorization.sessionId, owner.runId.value)
        if (Looper.myLooper() === GuiRuntime.main.looper) return GuiRuntime.foregroundOccupancy(guiOwner)
        val future = CompletableFuture<GuiForegroundOccupancy>()
        if (!GuiRuntime.main.post { future.complete(GuiRuntime.foregroundOccupancy(guiOwner)) }) return null
        return try { future.get(2, java.util.concurrent.TimeUnit.SECONDS) }
        catch (failure: Exception) {
            if (failure is InterruptedException) Thread.currentThread().interrupt()
            null
        }
    }

    private fun readForegroundOccupancy(context: ToolExecutionContext): ExecutionReceipt {
        val state = foregroundOccupancy()
            ?: return ExecutionReceipt.NotExecuted("SCREEN_CONTROL_STATUS_UNAVAILABLE_NOT_EXECUTED")
        denial(context)?.let { return it }
        return ExecutionReceipt.Confirmed(JSONObject().put("screen_control", state.wire)
            .put("grants_screen_access", false).toString())
    }

    private fun withSession(requested: String?, context: ToolExecutionContext, observationId: String? = null, visual: Boolean = false,
        background: VirtualScreenSession.() -> String,
        execute: (GuiRunSession) -> ExecutionReceipt): ExecutionReceipt {
        if (screenControl?.enabled(owner.conversationId.value) == false)
            return ExecutionReceipt.NotExecuted("SCREEN_CONTROL_DISABLED_NOT_EXECUTED")
        denial(context, original = false)?.let { return it }
        val routeTarget = if (observationId != null && (observation?.observationId == observationId ||
            capture?.first == observationId)) target else requested
        val route = location.route(routeTarget, backgroundSupported = virtual != null) { !live() || context.cancelled() }
        if (route !is TaskSurfaceDecision.Ready) return ExecutionReceipt.NotExecuted(
            (route as? TaskSurfaceDecision.NotExecuted)?.code ?: "TASK_SURFACE_NOT_READY")
        if (route.surface == TaskSurface.BACKGROUND) {
            val screen = virtual ?: return ExecutionReceipt.NotExecuted("TASK_SURFACE_BACKGROUND_UNSUPPORTED")
            return screen.execute({ live() && !context.cancelled() },
                runLive = { live() && location.isRunCurrent() }, operation = background)
        }
        current?.replacementRejection(owner, authorization)?.let { return ExecutionReceipt.NotExecuted(it.code) }
        val selectedTarget = if (observationId != null) {
            val observed = observation
            val visualTarget = capture?.takeIf { visual && it.first == observationId }?.second
            if (visual) {
                if (visualTarget == null) return ExecutionReceipt.NotExecuted("CAPTURE_ID_MISMATCH_NOT_EXECUTED")
                if (requested != null && requested != visualTarget) return ExecutionReceipt.NotExecuted("OBSERVATION_TARGET_MISMATCH_NOT_EXECUTED")
            } else if (observed == null || observed.observationId != observationId)
                return ExecutionReceipt.NotExecuted("OBSERVATION_ID_MISMATCH")
            if (!visual && requested != null && requested != observed!!.packageName)
                return ExecutionReceipt.NotExecuted("OBSERVATION_TARGET_MISMATCH_NOT_EXECUTED")
            target
        } else requested
        if (observationId != null) current?.admission(owner, authorization)?.let { return ExecutionReceipt.NotExecuted(it.code) }
        // Fail only this GUI tool before asking where to run. Re-check atomically at acquisition:
        // a status snapshot cannot reserve the phone or authorize using an old observation.
        when (foregroundOccupancy()) {
            GuiForegroundOccupancy.HELD_BY_OTHER_RUN -> return ExecutionReceipt.NotExecuted("FOREGROUND_BUSY")
            GuiForegroundOccupancy.DRAIN_PENDING -> if (current == null)
                return ExecutionReceipt.NotExecuted("FOREGROUND_DRAIN_PENDING_NOT_EXECUTED")
            else -> Unit
        }
        val future = CompletableFuture<GuiResult<GuiRunSession>>()
        val abandoned = java.util.concurrent.atomic.AtomicBoolean(false)
        beginCreation()
        if (!GuiRuntime.main.post {
            try {
            if (abandoned.get() || !live() || context.cancelled()) future.complete(GuiResult.Rejected("CANCELLED_NOT_EXECUTED"))
            else {
                val session = current
                val admission = session?.admission(owner, authorization)
                val replacementDenied = session?.replacementRejection(owner, authorization)
                if (replacementDenied != null) future.complete(replacementDenied)
                else if (admission != null && observationId != null) future.complete(admission)
                else if (session != null && admission == null && selectedTarget == target) future.complete(GuiResult.Value(session))
                else {
                    current = null; observation = null; capture = null
                    session?.close()
                    if (session != null && !session.releaseConfirmed) future.complete(GuiResult.Rejected("FOREGROUND_DRAIN_PENDING_NOT_EXECUTED"))
                    else {
                        val opened = GuiRuntime.openForUser(GuiOwner(authorization.sessionId, owner.runId.value), selectedTarget,
                            route.selfTarget, owner)
                        if (opened is GuiResult.Value) {
                            val held = opened.value
                            retain(held) { done -> observeGuiDrain(held, done) }
                            current = held; target = selectedTarget
                            held.bindDynamic(owner, authorization)
                            if (abandoned.get() || !live() || context.cancelled()) {
                                held.close(); current = null
                            }
                        }
                        future.complete(opened)
                    }
                }
            }
            } catch (_: Exception) { future.complete(GuiResult.Unknown("GUI_OPERATION_UNCONFIRMED")) }
            finally { endCreation() }
        }) { endCreation(); return ExecutionReceipt.NotExecuted("GUI_HOST_UNAVAILABLE") }
        val opened = try { future.get(5, java.util.concurrent.TimeUnit.SECONDS) }
        catch (failure: Exception) {
            abandoned.set(true)
            if (failure is InterruptedException) Thread.currentThread().interrupt()
            return ExecutionReceipt.NotExecuted("GUI_SESSION_PREPARATION_UNAVAILABLE_NOT_EXECUTED")
        }
        return when (opened) {
            is GuiResult.Rejected -> ExecutionReceipt.NotExecuted(opened.code)
            is GuiResult.Unknown -> ExecutionReceipt.Unknown(opened.code)
            is GuiResult.Value -> if (!live() || context.cancelled()) ExecutionReceipt.NotExecuted("CANCELLED_NOT_EXECUTED")
                else opened.value.admission(owner, authorization)?.let { ExecutionReceipt.NotExecuted(it.code) } ?: execute(opened.value)
        }
    }
    override fun markUnknown() { super.markUnknown(); current?.onCentralUnknown() }
    private fun <T> encode(result: GuiResult<T>, body: (T) -> String): ExecutionReceipt = when (result) {
        is GuiResult.Rejected -> ExecutionReceipt.NotExecuted(result.code)
        is GuiResult.Unknown -> ExecutionReceipt.Unknown(result.code)
        is GuiResult.Value -> ExecutionReceipt.Confirmed(body(result.value))
    }
}
