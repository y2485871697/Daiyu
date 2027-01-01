package app.daiyu.android.integration.tools

import android.content.Context
import app.daiyu.android.diagnostics.RuntimeDiagnostics
import app.daiyu.android.diagnostics.RuntimeDiagnostics.Code as TraceCode
import app.daiyu.android.domain.*
import app.daiyu.android.domain.runtime.RunExecutionOwner
import app.daiyu.android.domain.tools.*
import app.daiyu.android.media.video.VIDEO_FRAME_GUIDANCE
import app.daiyu.android.terminal.*
import app.daiyu.android.workspace.PrivateWorkspaceRecovery
import org.json.JSONObject
import java.security.MessageDigest
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

internal interface CommandTransport : AutoCloseable {
    fun execute(name: String, arguments: JSONObject): JSONObject
    fun read(id: String, offset: Long, limit: Int): JSONObject
    fun readLinuxTmpPng(path: String, cancelled: () -> Boolean): ByteArray =
        throw UnsupportedOperationException("linux_tmp_png_read_unsupported")
    fun awaitTermination(timeoutMillis: Long): Boolean
    // Non-null replaces the blocking wait. Only owned Android Root commands can defer it.
    fun observeRootDrain(timeoutMillis: Long): CompletableFuture<Boolean>? = null
}

/** A rejected metadata-only freeze must not remove the ordinary Android command tool. */
internal data class CommandLinuxBinding(val launch: TerminalPtyLaunch.Linux?, val state: TerminalLinuxState?) {
    companion object {
        fun freeze(state: TerminalLinuxState?, target: LinuxGenerationRef?,
            rejection: RuntimeDiagnostics.Code? = null,
            action: () -> TerminalPtyLaunch.Linux?): CommandLinuxBinding {
            val targetState = if (target == null || state?.selected == target) state else
                TerminalLinuxState("UNAVAILABLE", selected = target, error = "linux_workspace_generation_unavailable")
            return try {
                val launch = action()
                val reason = when (rejection) {
                    RuntimeDiagnostics.Code.LINUX_WORKSPACE_NOT_ADMITTED -> "linux_workspace_not_admitted"
                    RuntimeDiagnostics.Code.LINUX_WORKSPACE_INSPECTION_FAILED -> "linux_workspace_inspection_failed"
                    RuntimeDiagnostics.Code.LINUX_WORKSPACE_TRANSPORT_CHANGED -> "linux_workspace_transport_changed"
                    RuntimeDiagnostics.Code.LINUX_WORKSPACE_INSTALLATION_CHANGED -> "linux_workspace_installation_changed"
                    else -> null
                }
                if (launch == null && target != null && targetState?.state == "FILES_READY" && reason != null)
                    CommandLinuxBinding(null, targetState.copy(error = reason))
                else CommandLinuxBinding(launch, targetState)
            }
            catch (cancelled: java.util.concurrent.CancellationException) { throw cancelled }
            catch (failure: Exception) {
                val reason = when (failure.message) {
                    "linux_runner_generation_unknown" -> "linux_runner_generation_unknown"
                    "linux_root_mode_required" -> "linux_root_mode_required"
                    else -> "linux_environment_binding_rejected"
                }
                CommandLinuxBinding(null, TerminalLinuxState(
                    if (reason == "linux_runner_generation_unknown") "RUNNER_UNKNOWN" else "UNAVAILABLE",
                    selected = target, error = reason))
            }
        }
    }
}

/** Ordinary chat commands use the same central ledger as every other tool. Each command gets
 * one exact host grant for its frozen bytes/backend under the app consent policy, not OS authority.
 * Neither a capability nor model JSON is itself a write grant. */
internal class RunCommandTools(
    private val android: TerminalConfiguration,
    private val owner: RunExecutionOwner,
    private val authorization: TaskAuthorization,
    private val linux: TerminalPtyLaunch.Linux?,
    private val approve: (ToolExecutionContext, WriteEffect, String) -> Boolean,
    private val create: (String, TerminalConfiguration) -> CommandTransport,
    private val linuxState: TerminalLinuxState? = null,
    private val shizukuUid: Int? = null,
    private val imageReceipt: ((ToolExecutionContext, ByteArray) -> String)? = null,
    private val readPrevious: (String, Long, Int) -> JSONObject? = { _, _, _ -> null },
    private val deliveryFilesDir: java.io.File? = null,
    private val terminalBusy: () -> Boolean = { false },
    private val workspaceRead: ((String, Long, Int, () -> Boolean) -> JSONObject)? = null,
    private val deliveryRecovery: PrivateWorkspaceRecovery? = null,
) : AutoCloseable {
    companion object {
        const val CAPABILITY = "terminal.command.consent"
        const val WORKSPACE_READ = "terminal_workspace_read"
        private const val POLL_MILLIS = 250L
        private const val RECEIPT_GRACE_MILLIS = 1000L
        private const val MAX_VERIFIED_COMPLETIONS = 128
        internal fun androidConfiguration(context: Context, workingDirectory: java.io.File,
            mode: app.daiyu.android.runningmode.RunningMode = app.daiyu.android.runningmode.AndroidRunningModeStore.get(context).mode.value): TerminalConfiguration =
            androidConfiguration(mode,
                workingDirectory, mapOf("HOME" to context.filesDir.path, "TMPDIR" to context.cacheDir.path,
                    "PATH" to "/system/bin:/system/xbin"))

        internal fun androidConfiguration(mode: app.daiyu.android.runningmode.RunningMode,
            workingDirectory: java.io.File, environment: Map<String, String>,
            rootExecutable: () -> String? = app.daiyu.android.runningmode.AndroidRunningModeAuthorization::rootExecutable): TerminalConfiguration {
            val root = mode == app.daiyu.android.runningmode.RunningMode.ROOT
            return TerminalConfiguration(backend = if (mode == app.daiyu.android.runningmode.RunningMode.SHIZUKU) "shizuku" else "android", root = root, workingDirectory = workingDirectory, environment = environment.toMap(),
                rootExecutable = if (root) rootExecutable() ?: "/system/bin/su" else "/system/bin/su")
        }

        internal fun transport(configuration: TerminalConfiguration, shizukuUid: Int?,
            shizukuBackend: () -> app.daiyu.android.shizuku.ShizukuBackend?,
            terminal: () -> CommandTransport): CommandTransport = when (configuration.backend) {
            "shizuku" -> ShizukuCommandTransport(configuration, shizukuUid, shizukuBackend)
            "android", "linux" -> terminal()
            else -> error("terminal_backend_unsupported")
        }

        fun android(context: Context, owner: RunExecutionOwner, authorization: TaskAuthorization,
            linux: TerminalPtyLaunch.Linux?,
            workingDirectory: java.io.File = app.daiyu.android.workspace.PrivateWorkspacePaths(context.filesDir).ensureRoot(),
            linuxState: TerminalLinuxState? = null,
            privateWorkspace: Boolean = false,
            androidConfiguration: TerminalConfiguration = androidConfiguration(context, workingDirectory),
            shizukuUid: Int? = null,
            shizukuBackend: () -> app.daiyu.android.shizuku.ShizukuBackend? = { null },
            imageReceipt: ((ToolExecutionContext, ByteArray) -> String)? = null,
            terminalBusy: () -> Boolean = { false },
            approve: (ToolExecutionContext, WriteEffect, String) -> Boolean): RunCommandTools {
            val configuration = androidConfiguration
            require(configuration.backend in setOf("android", "shizuku") && configuration.linux == null && configuration.workingDirectory == workingDirectory)
            return RunCommandTools(configuration, owner, authorization, linux, approve, create = { environment, frozen ->
                transport(frozen, shizukuUid, shizukuBackend) {
                    val registry = TerminalRegistry(context)
                    try { registry.configure("${owner.runId.value}-$environment", frozen, owner.conversationId.value) }
                    catch (failure: Exception) { registry.close(); throw failure }
                    object : CommandTransport {
                        override fun execute(name: String, arguments: JSONObject) = registry.execute(name, arguments)
                        override fun read(id: String, offset: Long, limit: Int) = registry.inspectJob(id, offset, limit)
                        override fun readLinuxTmpPng(path: String, cancelled: () -> Boolean) =
                            registry.readLinuxTmpPng(path, cancelled)
                        override fun close() = registry.close()
                        override fun awaitTermination(timeoutMillis: Long) = registry.awaitCommandTermination(timeoutMillis)
                        override fun observeRootDrain(timeoutMillis: Long) =
                            if (environment == "android" && frozen.root) registry.observeRootDrain(timeoutMillis) else null
                    }
                }
            }, linuxState = linuxState, shizukuUid = shizukuUid, imageReceipt = imageReceipt, terminalBusy = terminalBusy,
                readPrevious = { id, offset, limit ->
                    TerminalJobHistoryReader(context).pageById(owner.conversationId.value, id, offset, limit)
                }, deliveryFilesDir = context.filesDir,
                deliveryRecovery = if (privateWorkspace && configuration.backend == "android" && configuration.root &&
                    workingDirectory.toPath().startsWith(context.filesDir.toPath().toRealPath().resolve("workspace")))
                    PrivateWorkspaceRecovery.delivery(context, configuration.rootExecutable) else null,
                workspaceRead = { path, offset, limit, cancelled ->
                    val paths = app.daiyu.android.workspace.PrivateWorkspacePaths.existingRoot(context.filesDir, workingDirectory)
                    app.daiyu.android.workspace.PrivateWorkspaceFiles(paths).readPage(path, offset, limit, cancelled)
                })
        }
    }
    private val lock = Any()
    private var closed = false
    private var unknown = false
    private data class AwaitingCompletion(val transport: CommandTransport,
        val record: TerminalJobHistoryReader.Record, val callId: ToolCallId)
    private val awaitingCompletion = mutableMapOf<String, AwaitingCompletion>()
    // A read may settle before the central ledger reports the original Unknown (or replays it).
    // Remember only verified job IDs in this live owner; old history never opens the gate.
    private val verifiedCompletions = linkedMapOf<String, ToolCallId>()
    private fun fenced(): Boolean = unknown || awaitingCompletion.isNotEmpty()
    private var linuxClaimed = false
    private val executionLock = Any()
    // Independent of transcript outcome. Read by the controller without taking a transport lock.
    @Volatile internal var drainPending = false
        private set
    private var creating = false
    private var creationUnconfirmed = false
    private var closeFailed = false
    private val registries = mutableMapOf<String, CommandTransport>()
    private val linuxConfiguration = linux?.commandConfiguration()
    private val linuxUnavailableReason = when (linuxState?.error) {
        "linux_runner_generation_unknown", "linux_root_mode_required", "linux_environment_binding_rejected",
        "linux_workspace_generation_unavailable", "linux_workspace_not_admitted", "linux_workspace_inspection_failed",
        "linux_workspace_transport_changed", "linux_workspace_installation_changed" -> checkNotNull(linuxState.error)
        else -> when (linuxState?.state) {
        "RUNNER_UNKNOWN" -> "linux_runner_generation_unknown"
        "NOT_SELECTED" -> "linux_environment_not_selected"
        "BROKEN" -> "linux_environment_unavailable"
        "FILES_READY" -> "linux_environment_not_bound_to_run"
            else -> "linux_environment_not_ready_select_installed_environment"
        }
    }
    private val linuxDescription = linuxConfiguration?.linux?.let { "Linux 工作目录：${it.guestWorkingDirectory}" }
        ?: when (linuxState?.state) {
            "RUNNER_UNKNOWN" -> "Linux 状态：RUNNER_UNKNOWN（环境运行状态待确认，linux_runner_generation_unknown）；安装选择仍需保留，本次不可执行，不重装、不自动重试或切换环境"
            "NOT_SELECTED" -> "Linux 状态：NOT_SELECTED（未选择环境），本次不可执行"
            "BROKEN" -> "Linux 状态：BROKEN（配置或安装身份校验失败），本次不可执行"
            "UNAVAILABLE" -> "Linux 状态：UNAVAILABLE（本次环境绑定不可用，$linuxUnavailableReason），本次不可执行"
            "FILES_READY" -> "Linux 状态：FILES_READY（环境文件已就绪，但本次运行未绑定可执行环境：$linuxUnavailableReason）"
            else -> "Linux 状态：尚未取得可执行配置，不能据此推断安装状态"
        }
    private fun rejection(raw: JSONObject, fallback: String): ExecutionReceipt.NotExecuted {
        val code = raw.optString("error", fallback)
        return ExecutionReceipt.NotExecuted(code, TerminalPathChange.parse(code,
            raw.opt("path_change") as? String, raw.opt("su_renewal") as? String))
    }
    private fun configuration(environment: String): TerminalConfiguration? =
        if (environment == "android") android else linuxConfiguration
    private fun target(environment: String, timeout: Long): String {
        val config = configuration(environment)
        val backend = config?.linux
        val frozen = JSONObject().put("conversation", owner.conversationId.value).put("run", owner.runId.value)
            .put("environment", environment).put("mode", "sync").put("timeout_ms", timeout)
            .put("backend", config?.backend).put("shizuku_uid", if (config?.backend == "shizuku") shizukuUid else null)
            .put("root", config?.root).put("root_executable", config?.rootExecutable)
            .put("cwd", config?.workingDirectory?.path)
            .put("env", JSONObject(config?.environment?.toSortedMap().orEmpty()))
            .put("argv", org.json.JSONArray(backend?.shellArgv ?: listOf("/system/bin/sh")))
            .put("linux_env", JSONObject(backend?.environment?.toSortedMap().orEmpty()))
            .put("guest_cwd", backend?.guestWorkingDirectory)
            .put("mounts", JSONObject(backend?.sharedMounts?.toSortedMap().orEmpty()))
            .put("root_scope", backend?.rootScope?.binding() ?: JSONObject.NULL)
            .put("generation", if (environment == "linux") linux?.expected?.generation else null)
        return MessageDigest.getInstance("SHA-256").digest(frozen.toString().toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 255) }
    }
    private fun denied(context: ToolExecutionContext): ExecutionReceipt.NotExecuted? = synchronized(lock) {
        when {
            closed -> ExecutionReceipt.NotExecuted("terminal_run_closed")
            context.owner !== owner -> ExecutionReceipt.NotExecuted("tool_run_owner_mismatch")
            context.authorization !== authorization -> ExecutionReceipt.NotExecuted("tool_run_authorization_mismatch")
            else -> null
        }
    }
    private fun settleCompletion(id: String, expected: AwaitingCompletion, result: JSONObject) {
        if (TerminalJobCompletionEvidence.observed(result, expected.record) == null) return
        val settled = synchronized(lock) {
            if (closed || awaitingCompletion[id] !== expected) false else {
                awaitingCompletion.remove(id)
                verifiedCompletions[id] = expected.callId
                if (verifiedCompletions.size > MAX_VERIFIED_COMPLETIONS)
                    verifiedCompletions.remove(verifiedCompletions.keys.first())
                true
            }
        }
        if (settled) app.daiyu.android.diagnostics.RuntimeDiagnostics.event(
            app.daiyu.android.diagnostics.RuntimeDiagnostics.Stage.TOOL_EXECUTION,
            app.daiyu.android.diagnostics.RuntimeDiagnostics.Code.COMMAND_COMPLETION_VERIFIED)
    }

    private fun refreshCompletionBeforeApproval(call: ToolExecutionContext): AwaitingCompletion? {
        if (denied(call) != null || call.cancelled()) return null
        val expected = synchronized(lock) {
            if (closed || unknown) null else awaitingCompletion.values.singleOrNull()
        } ?: return null
        val id = expected.record.jobId
        // One bounded status read from the original live transport, not a poll or a command.
        val result = try { expected.transport.read(id, 0, 1) }
        catch (cancelled: java.util.concurrent.CancellationException) { throw cancelled }
        catch (_: Exception) { return null }
        if (call.cancelled()) return null
        settleCompletion(id, expected, result)
        return expected.takeIf { TerminalJobCompletionEvidence.pending(result, it.record) != null }
    }

    fun tools(): List<RegisteredTool> = listOf(object : RegisteredTool {
        override val definition = app.daiyu.android.domain.tools.ToolDefinition("terminal_exec", 1,
            "在已选择的 Android ${if (android.backend == "shizuku") "Shizuku（仅真实授权服务，不回退应用 UID）" else if (android.root) "Root" else "应用 UID"} 身份或绑定 Linux 中执行命令。当前会话 Android 工作目录：${android.workingDirectory?.path}；$linuxDescription。已绑定时两者直通同一会话目录；Android 系统命令请选择 android，不在 Linux 内猜测执行。应用内默认许可按本次精确命令和环境放行，无需逐次确认；仍核验真实身份与系统权限，不自动提权、不自动安装、不切换环境。同步等待真实退出和完整输出；timeout_ms 是等待预算，另有最多约 1 秒的收尾查询。超出预算时，已核实在运行或输出收尾的命令返回 PENDING 和 job_id；无法核实才返回 UNKNOWN。两种情况都不得重发。凭 job_id 用 terminal_read 只读取进度和最终退出回执；后续新命令准入前也会对可核实的原任务只读确认一次，凭有效退出凭证才解除该任务的门禁。UNKNOWN 附有原因（reason）；未核实前不要用另一环境执行等价命令。无关的工作区文本读取请另行使用 terminal_workspace_read，不启动 shell。",
            CAPABILITY, ToolEffect.WRITE, ToolSchema(listOf(
                ArgumentField("command", ArgumentType.Text(maxLength = 32768, minimumLength = 1)),
                ArgumentField("environment", ArgumentType.Text(choices = setOf("android", "linux"))),
                ArgumentField("timeout_ms", ArgumentType.Integer(1, 120000), required = false))))
        override fun prepare(arguments: ToolArguments): PreparedTool {
            val command = arguments.text("command")
            require(command.isNotBlank() && '\u0000' !in command &&
                String(command.toByteArray(Charsets.UTF_8), Charsets.UTF_8) == command)
            val environment = arguments.text("environment")
            val timeout = if (arguments.contains("timeout_ms")) arguments.integer("timeout_ms") else 30000L
            val effect = WriteEffect("terminal.command", "exec", target(environment, timeout),
                java.util.Base64.getEncoder().encodeToString(command.toByteArray(Charsets.UTF_8)))
            val config = configuration(environment)
            val disclosure = "环境：$environment\n身份：${if (environment == "android") (if (android.backend == "shizuku") "Android Shizuku（预期 UID=$shizukuUid；连接失败不降级）" else if (android.root) "Android Root（实际 UID 必须为 0；失效不降级）" else "Android 应用 UID（非 Root）") else if (config?.linux?.rootScope != null) "chroot / Host Root（独立进程域，不回退 Android）" else "PRoot / Android 应用 UID（不回退 Android）"}\n" +
                "工作目录：${config?.linux?.guestWorkingDirectory ?: config?.workingDirectory?.path}\n" +
                "环境变量：${config?.linux?.environment.orEmpty() + config?.environment.orEmpty()}\n" +
                "共享映射：${config?.linux?.sharedMounts.orEmpty()}\n等待上限：${timeout}ms\n\n完整命令：\n$command"
            var previousPending: AwaitingCompletion? = null
            return PreparedTool.approvedWrite(effect,
                approve = { call ->
                    previousPending = if (config != null) refreshCompletionBeforeApproval(call) else null
                    val available = synchronized(lock) { !closed && !fenced() } && config != null
                    if (available && denied(call) == null && !call.cancelled() && approve(call, effect, disclosure) &&
                        !call.cancelled() && denied(call) == null)
                        TaskAuthorization(authorization.sessionId, authorization.taskId, setOf(effect)) else null
                },
                admit = { call -> denied(call) ?: when {
                    terminalBusy() -> ExecutionReceipt.NotExecuted("terminal_previous_outcome_unknown_no_resend")
                    config == null -> ExecutionReceipt.NotExecuted(linuxUnavailableReason)
                    else -> null
                } },
                approvalDeniedCode = { call ->
                    val pendingId = synchronized(lock) {
                        previousPending?.record?.jobId?.takeIf { !unknown && awaitingCompletion[it] === previousPending }
                    }
                    denied(call)?.code ?: if (call.cancelled()) "terminal_cancelled"
                    else if (pendingId != null) "terminal_previous_job_in_progress:job_id=$pendingId"
                    else if (synchronized(lock) { fenced() }) {
                        app.daiyu.android.diagnostics.RuntimeDiagnostics.event(
                            app.daiyu.android.diagnostics.RuntimeDiagnostics.Stage.TOOL_EXECUTION,
                            app.daiyu.android.diagnostics.RuntimeDiagnostics.Code.COMMAND_PREVIOUS_OUTCOME_UNKNOWN)
                        "terminal_previous_outcome_unknown_no_resend"
                    } else "write_approval_denied"
                },
                execute = { call -> execute(call, effect, environment, command, timeout) })
        }
    }, object : RegisteredTool {
        override val definition = app.daiyu.android.domain.tools.ToolDefinition("terminal_read", 1,
            "按 job_id 只读查询当前会话终端任务的状态和分页输出；旧轮次可读保留记录，不执行、不重放。只有本轮原任务完整退出并核验收尾，才解除该任务的等待门禁。",
            CAPABILITY, ToolEffect.READ_ONLY, ToolSchema(listOf(
                ArgumentField("job_id", ArgumentType.Text(maxLength = 36, minimumLength = 36)),
                ArgumentField("offset", ArgumentType.Integer(0, 2097152), required = false),
                ArgumentField("limit", ArgumentType.Integer(1, 65536), required = false))),
            observeAfterUnconfirmedEffect = true)
        override fun prepare(arguments: ToolArguments): PreparedTool {
            val id = arguments.text("job_id").also { require(it.matches(Regex("[a-f0-9-]{36}"))) }
            val offset = if (arguments.contains("offset")) arguments.integer("offset") else 0L
            val limit = (if (arguments.contains("limit")) arguments.integer("limit") else 16384L).toInt()
            return PreparedTool.contextual(admit = ::denied, execute = { call ->
                if (call.cancelled()) ExecutionReceipt.NotExecuted("terminal_cancelled")
                else {
                    val expected = synchronized(lock) { awaitingCompletion[id] }
                    val handles = synchronized(lock) { registries.values.toList() }
                    val result = if (expected != null) expected.transport.read(id, offset, limit)
                        else handles.asSequence().map { it.read(id, offset, limit) }
                            .firstOrNull { it.optBoolean("ok") }
                    if (expected != null && result != null) settleCompletion(id, expected, result)
                    val waiting = if (expected != null && result != null)
                        TerminalJobCompletionEvidence.pending(result, expected.record) else null
                    val readable = if (result != null && waiting != null)
                        TerminalJobCompletionEvidence.pendingSnapshot(result, waiting)
                    else result ?: (if (expected == null) readPrevious(id, offset, limit) else null)
                    if (call.cancelled()) ExecutionReceipt.NotExecuted("terminal_cancelled")
                    else {
                        // The next command can publish its target before the batch commits. Report
                        // this read's own verified metadata now, never its output or a guessed target.
                        if (readable?.opt("ok") == true && readable.opt("job_id") == id) {
                            TerminalTargetMetadata.publish(call, readable)
                        }
                        ExecutionReceipt.Confirmed((readable ?: JSONObject().put("ok", false)
                            .put("error", "job_not_owned_by_conversation")).toString())
                    }
                }
            })
        }
    }) + workspaceReadTools() + listOfNotNull(deliveryFilesDir?.let { dir ->
        DeliverFilesTool(dir, checkNotNull(android.workingDirectory), ::denied, deliveryRecovery, approve) {
            terminalBusy() || synchronized(lock) { closed || fenced() }
        }
    }) + if (imageReceipt == null) emptyList() else listOf(object : RegisteredTool {
        override val definition = app.daiyu.android.domain.tools.ToolDefinition("read_image", 1,
            "实际查看当前已绑定 Linux 的 /tmp 下 PNG 抽帧图片，并把画面交给视觉模型；不操作或观察手机屏幕。" +
                "请先用 terminal_exec 在当前 Linux 抽帧。" + VIDEO_FRAME_GUIDANCE +
                "图片仅随当次结果提供。继续调用工具前，先用简短文字说明与任务相关的可见内容。" +
                "历史中的 consumed_read_image 只表示本次不重发，不能据此认定之前读图失败或已看清画面。" +
                "这里只读取图片，不删除源文件。查看并完成分析后，用 Linux 命令删除本次临时目录及产物，保留原视频。",
            CAPABILITY, ToolEffect.READ_ONLY, ToolSchema(listOf(
                ArgumentField("path", ArgumentType.Text(maxLength = 2048, minimumLength = 10)))))
        override fun prepare(arguments: ToolArguments): PreparedTool {
            val path = arguments.text("path")
            require(path.startsWith("/tmp/") && path.endsWith(".png") && '\u0000' !in path &&
                path.removePrefix("/tmp/").split('/').all { it.isNotEmpty() && it != "." && it != ".." })
            return PreparedTool.contextual(admit = ::denied, execute = { call ->
                val trace = RuntimeDiagnostics.nextScreenTrace()
                var outcome = TraceCode.FILE_IMAGE_CANCELLED
                var bytes = -1L
                try {
                    if (call.cancelled()) ExecutionReceipt.NotExecuted("image_read_cancelled")
                    else {
                        outcome = TraceCode.FILE_IMAGE_SOURCE_FAILED
                        val png = readLinuxTmpPng(call, path)
                        bytes = png.size.toLong()
                        if (call.cancelled() || denied(call) != null) {
                            outcome = TraceCode.FILE_IMAGE_CANCELLED
                            ExecutionReceipt.NotExecuted("image_read_cancelled")
                        } else {
                            outcome = TraceCode.FILE_IMAGE_RECEIPT_FAILED
                            ExecutionReceipt.Confirmed(checkNotNull(imageReceipt)(call, png)).also {
                                outcome = TraceCode.FILE_IMAGE_READY
                            }
                        }
                    }
                } catch (failure: LinuxTmpPngReadException) {
                    if (failure.reason == "linux_tmp_png_too_large") outcome = TraceCode.FILE_IMAGE_TOO_LARGE
                    ExecutionReceipt.Confirmed(JSONObject().put("ok", false).put("error", failure.reason)
                        .put("message", failure.guidance).toString(), isError = true)
                } catch (failure: java.util.concurrent.CancellationException) {
                    outcome = TraceCode.FILE_IMAGE_CANCELLED
                    throw failure
                } finally {
                    RuntimeDiagnostics.screenTrace(outcome, trace, size = bytes)
                }
            })
        }
    })

    private fun workspaceReadTools(): List<RegisteredTool> {
        val read = workspaceRead ?: return emptyList()
        return listOf(object : RegisteredTool {
            override val definition = app.daiyu.android.domain.tools.ToolDefinition(WORKSPACE_READ, 1,
                "只读当前绑定的会话工作区（Linux 已绑定时和 /workspace 共享）。相对路径读取指定 UTF-8 文件的字节页；不启动 shell、不跟随符号链接、不提权。可在终端结果未知后用于无关源码等读取，不是原任务完成凭证；遇到并发写入不要把快照当作最终结果。",
                CAPABILITY, ToolEffect.READ_ONLY, ToolSchema(listOf(
                    ArgumentField("path", ArgumentType.Text(maxLength = 1024, minimumLength = 1)),
                    ArgumentField("offset", ArgumentType.Integer(0, 16777216), required = false),
                    ArgumentField("limit", ArgumentType.Integer(1, 8192), required = false))),
                observeAfterUnconfirmedEffect = true)
            override fun prepare(arguments: ToolArguments): PreparedTool {
                val path = arguments.text("path")
                require(path.split('/').let { parts -> parts.size <= 32 && parts.none {
                    it.isEmpty() || it == "." || it == ".." || '\\' in it || it.any(Char::isISOControl)
                } })
                val offset = if (arguments.contains("offset")) arguments.integer("offset") else 0L
                val limit = if (arguments.contains("limit")) arguments.integer("limit").toInt() else 8192
                return PreparedTool.contextual(admit = ::denied, execute = { call ->
                    if (call.cancelled()) ExecutionReceipt.NotExecuted("terminal_cancelled")
                    else {
                        val result = try { read(path, offset, limit) { call.cancelled() || denied(call) != null } }
                        catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            null
                        } catch (_: Exception) { JSONObject().put("ok", false).put("error", "workspace_text_unavailable") }
                        if (result == null || call.cancelled() || denied(call) != null)
                            ExecutionReceipt.NotExecuted("terminal_cancelled")
                        else ExecutionReceipt.Confirmed(result.toString(), isError = !result.optBoolean("ok"))
                    }
                })
            }
        })
    }

    internal fun readLinuxTmpPng(call: ToolExecutionContext, path: String): ByteArray =
        synchronized(executionLock) {
            check(denied(call) == null) { "terminal_read_image_context_denied" }
            if (call.cancelled()) throw java.util.concurrent.CancellationException("terminal_cancelled")
            val registry = synchronized(lock) {
                check(!closed && !fenced()) { "terminal_closed_or_unknown" }
                checkNotNull(registries["linux"]) { "linux_terminal_exec_required_before_read_image" }
            }
            checkNotNull(linux) { linuxUnavailableReason }.revalidate()
            val bytes = registry.readLinuxTmpPng(path) {
                call.cancelled() || synchronized(lock) { closed }
            }
            check(denied(call) == null) { "terminal_read_image_context_denied" }
            if (call.cancelled()) throw java.util.concurrent.CancellationException("terminal_cancelled")
            bytes
        }

    private fun execute(call: ToolExecutionContext, effect: WriteEffect, environment: String,
        command: String, timeout: Long): ExecutionReceipt = synchronized(executionLock) {
        try { executeSerial(call, effect, environment, command, timeout) }
        catch (failure: Exception) {
            synchronized(lock) { unknown = true }
            throw failure
        }
    }
    private fun executeSerial(call: ToolExecutionContext, effect: WriteEffect, environment: String,
        command: String, timeout: Long): ExecutionReceipt {
        if (call.cancelled()) return ExecutionReceipt.NotExecuted("terminal_cancelled")
        if (terminalBusy()) return ExecutionReceipt.NotExecuted("terminal_previous_outcome_unknown_no_resend")
        val registry = synchronized(lock) {
            if (closed || fenced()) return ExecutionReceipt.NotExecuted("terminal_closed_or_unknown")
            if (call.owner !== owner || call.authorization.allowedWrites != setOf(effect) ||
                call.authorization.sessionId != authorization.sessionId || call.authorization.taskId != authorization.taskId)
                return ExecutionReceipt.NotExecuted("terminal_exact_approval_required")
            drainPending = true
            registries[environment]
        } ?: run {
            synchronized(lock) {
                if (closed) return ExecutionReceipt.NotExecuted("terminal_run_closed")
                creating = true
            }
            var factoryEntered = false
            try {
                if (environment == "linux") {
                    val launch = checkNotNull(linux)
                    try { launch.revalidate() }
                    catch (failure: IllegalStateException) {
                        if (failure.message != "linux_installation_changed") throw failure
                        return ExecutionReceipt.NotExecuted("linux_installation_changed")
                    }
                    if (synchronized(lock) { closed }) return ExecutionReceipt.NotExecuted("terminal_run_closed")
                    if (!linuxClaimed) {
                        launch.claim()
                        linuxClaimed = true
                        launch.claimCommandExecution()
                    }
                }
                val config = checkNotNull(configuration(environment))
                factoryEntered = true
                val created = create(environment, config)
                val late = synchronized(lock) { registries[environment] = created; closed }
                if (late) { created.close(); return ExecutionReceipt.NotExecuted("terminal_run_closed") }
                created
            } catch (failure: Exception) {
                synchronized(lock) { creationUnconfirmed = factoryEntered }
                throw failure
            } finally { synchronized(lock) { creating = false } }
        }
        val request = call.invocation.id.value.let { id -> MessageDigest.getInstance("SHA-256")
            .digest(id.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 255) } }
        if (call.cancelled()) return ExecutionReceipt.NotExecuted("terminal_cancelled_before_open")
        val opened = registry.execute("terminal_open", JSONObject().put("request_id", "open-$environment"))
        if (!opened.optBoolean("ok")) return rejection(opened, "terminal_open_failed")
        if (call.cancelled() || synchronized(lock) { closed })
            return ExecutionReceipt.NotExecuted("terminal_cancelled_before_command")
        TerminalTargetMetadata.publish(call, opened)
        val waitStarted = System.nanoTime()
        val requestJson = JSONObject().put("request_id", "exec-$request")
            .put("session_id", opened.getString("session_id")).put("command", command)
            .put("mode", "sync").put("timeout_ms", timeout)
        var raw = try { registry.execute("terminal_exec", requestJson) }
        catch (failure: Exception) {
            if (failure is InterruptedException) Thread.currentThread().interrupt()
            synchronized(lock) { unknown = true }
            RuntimeDiagnostics.terminalCommandUnconfirmed("transport_receipt_lost", timeout,
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - waitStarted))
            return ExecutionReceipt.Unknown(TerminalUnknownDiagnostic.encode(null, "transport_receipt_lost"))
        }
        val waitNanos = TimeUnit.MILLISECONDS.toNanos(timeout + RECEIPT_GRACE_MILLIS)
        val jobId = raw.optString("job_id").takeIf { it.matches(Regex("[a-f0-9-]{36}")) }
        val backend = opened.opt("backend") as? String
        val session = opened.opt("session_id") as? String
        val record = if (jobId != null && backend in setOf("android", "linux:debian", "linux:alpine") &&
            !session.isNullOrBlank()) TerminalJobHistoryReader.Record(jobId, owner.conversationId.value,
            "${owner.runId.value}-$environment", session, "sync", checkNotNull(backend),
            scopeDrainRequired = TerminalJobCompletionEvidence.scopeDrainRequired(opened, checkNotNull(backend))) else null
        fun retainWait() = synchronized(lock) {
            if (record != null && !raw.has("error")) {
                awaitingCompletion[record.jobId] = AwaitingCompletion(registry, record, call.invocation.id)
            } else unknown = true
        }
        fun reason(value: JSONObject): String =
            TerminalUnknownDiagnostic.validatedReason(value.optString("unknown_reason"))
                ?: TerminalUnknownDiagnostic.validatedReason(value.optString("error"))
                ?: when {
                    value.optString("error") == "receipt_lost" -> "transport_receipt_lost"
                    value.optString("state") == "running" && !value.isNull("process_identity_failure") -> "running_identity_unconfirmed"
                    value.optString("state") == "exited" && value.opt("output_complete") == false -> "output_finalization_unconfirmed"
                    value.optString("state") == "exited" && value.isNull("exit_code") -> "exit_receipt_missing"
                    record?.scopeDrainRequired == true && value.opt("scope_drain_confirmed") != true -> "scope_drain_unconfirmed"
                    else -> "completion_unconfirmed"
                }
        fun unconfirmed(why: String = reason(raw)): ExecutionReceipt.Unknown {
            retainWait()
            RuntimeDiagnostics.terminalCommandUnconfirmed(why, timeout,
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - waitStarted))
            return ExecutionReceipt.Unknown(TerminalUnknownDiagnostic.encode(jobId, why))
        }
        while (record != null && TerminalJobCompletionEvidence.pending(raw, record) != null) {
            if (call.cancelled() || synchronized(lock) { closed }) return unconfirmed("cancelled_while_waiting")
            val remaining = waitNanos - (System.nanoTime() - waitStarted)
            if (remaining <= 0) break
            val next = try {
                TimeUnit.NANOSECONDS.sleep(minOf(remaining, TimeUnit.MILLISECONDS.toNanos(POLL_MILLIS)))
                if (call.cancelled() || synchronized(lock) { closed }) return unconfirmed("cancelled_while_waiting")
                registry.read(record.jobId, 0, 16384)
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                return unconfirmed("wait_interrupted")
            } catch (_: Exception) {
                return unconfirmed("status_read_failed")
            }
            // A failed or mismatched lookup cannot establish that the already dispatched job did not execute.
            if (!next.optBoolean("ok") || !TerminalJobCompletionEvidence.matchesLive(next, record) ||
                next.optString("execution") !in setOf("executed", "unknown"))
                return unconfirmed("status_receipt_invalid")
            raw = next
        }
        val waiting = record?.let { TerminalJobCompletionEvidence.pending(raw, it) }
        if (waiting != null && !call.cancelled() && !synchronized(lock) { closed }) {
            retainWait()
            app.daiyu.android.diagnostics.RuntimeDiagnostics.event(
                app.daiyu.android.diagnostics.RuntimeDiagnostics.Stage.TOOL_EXECUTION,
                app.daiyu.android.diagnostics.RuntimeDiagnostics.Code.COMMAND_COMPLETION_WAITING, count = timeout)
            // The tool returned a confirmed observation, NOT a completed command. Recording the
            // snapshot also prevents the original command from being replayed via the central ledger.
            return ExecutionReceipt.Confirmed(TerminalJobCompletionEvidence.pendingSnapshot(raw, waiting).toString())
        }
        return when (raw.optString("execution")) {
            "executed" -> {
                val exit = raw.opt("exit_code") as? Number
                if (exit == null || exit.toDouble() != exit.toInt().toDouble() ||
                    record != null && TerminalJobCompletionEvidence.observed(raw, record) == null) {
                    unconfirmed()
                } else ExecutionReceipt.Confirmed(raw.toString(), isError = !raw.optBoolean("ok") || exit.toInt() != 0)
            }
            "not_executed" -> rejection(raw, "terminal_not_executed")
            else -> unconfirmed()
        }
    }
    fun markUnknown() = synchronized(lock) { unknown = true }
    fun observeOutcomes(results: List<ToolDispatchResult>) {
        synchronized(lock) {
            for (result in results) {
                val outcome = result.outcome as? DispatchOutcome.Unknown ?: continue
                // The ledger refuses a retry of the same call without executing it. Do not
                // turn that refusal into a new hard fence for a locally tracked original call.
                if (outcome.code == "unknown_effect_protected" &&
                    (awaitingCompletion.values.any { it.callId == result.callId } || result.callId in verifiedCompletions.values)) continue
                val id = TerminalUnknownDiagnostic.parse(outcome.code)?.jobId
                if (id == null || awaitingCompletion[id]?.callId != result.callId && verifiedCompletions[id] != result.callId) unknown = true
            }
        }
    }
    override fun close() {
        val handles = synchronized(lock) { closed = true; registries.values.toList() }
        var failure: Exception? = null
        handles.forEach { handle ->
            try { handle.close() }
            catch (error: Exception) {
                synchronized(lock) { closeFailed = true }
                if (failure == null) failure = error else failure.addSuppressed(error)
            }
        }
        failure?.let { throw it }
    }
    fun observeClose(done: (RunCatalogCloseResult) -> Unit) {
        Thread({
            val (handles, admitted) = synchronized(lock) {
                registries.values.toList() to (closed && !creating && !creationUnconfirmed && !closeFailed)
            }
            val drains = mutableListOf<CompletableFuture<Boolean>>()
            val admittedAll = admitted && try {
                handles.all { transport ->
                    val deferred = transport.observeRootDrain(30000)
                    if (deferred != null) drains.add(deferred) else transport.awaitTermination(30000)
                }
            } catch (_: Exception) { false }
            if (!admittedAll) {
                done(RunCatalogCloseResult.Unknown("terminal_command_drain_unconfirmed"))
                return@Thread
            }
            CompletableFuture.allOf(*drains.toTypedArray()).whenComplete { _, failure ->
                val result = if (failure != null || drains.any { !it.getNow(false) }) {
                    RunCatalogCloseResult.Unknown("terminal_command_drain_unconfirmed")
                } else try {
                    if (linuxClaimed) linux?.release() else linux?.close()
                    drainPending = false
                    RunCatalogCloseResult.Drained
                } catch (_: Exception) { RunCatalogCloseResult.Unknown("terminal_command_lease_unconfirmed") }
                done(result)
            }
        }, "terminal-command-drain").apply { isDaemon = true; start() }
    }
}
