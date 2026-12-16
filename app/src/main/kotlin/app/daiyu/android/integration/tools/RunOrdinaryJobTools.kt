package app.daiyu.android.integration.tools

import android.content.Context
import app.daiyu.android.domain.runtime.RunExecutionOwner
import app.daiyu.android.domain.tools.*
import app.daiyu.android.terminal.TerminalConfiguration

internal class RunOrdinaryJobTools(private val context: Context, owner: RunExecutionOwner,
    authorization: TaskAuthorization, private val capabilities: SessionCapabilities,
    private val configurations: Map<String, TerminalConfiguration>,
    private val launch: (String) -> TerminalPtyLaunch?,
    private val pinWorkspace: () -> AutoCloseable,
    private val retainJob: (TerminalJobSession) -> Boolean,
    private val readPrevious: (String) -> org.json.JSONObject? = { null },
    private val terminalBusy: () -> Boolean = { false },
    private val managedJobDrained: (TerminalJobSession) -> Unit = {},
    private val approveJob: (Context, TerminalJobPlan, TaskAuthorization) -> TerminalJobSession =
        { app, plan, token -> TerminalJobSession.approve(app, plan, token) }) : RunOwnedToolScope(owner, authorization) {
    private val jobs = linkedMapOf<String, TerminalJobSession>()
    override val tools = listOf(object : RegisteredTool {
        override val definition = ToolDefinition(TerminalJobSession.START, 1,
            "启动当前工作区的一条async/daemon命令。job派发不等于完成，UNKNOWN不重发，使用原job_id诊断。async 由原会话保留，回复结束不停止；daemon 生命周期独立。Android Shizuku不支持async/daemon，明确拒绝且不降级；Android root 和不支持 daemon 的 Linux 后端请对有限时长命令使用 async；不会自动切换模式。显式Linux保持绑定后端。",
            TerminalJobSession.CAPABILITY, ToolEffect.WRITE, ToolSchema(listOf(
                ArgumentField("command", ArgumentType.Text(32768, minimumLength = 1)),
                ArgumentField("environment", ArgumentType.Text(choices = configurations.keys)),
                ArgumentField("mode", ArgumentType.Text(choices = setOf("async", "daemon"))))))
        override fun prepare(arguments: ToolArguments): PreparedTool {
            val environment = arguments.text("environment")
            val command = arguments.text("command")
            val mode = arguments.text("mode")
            require(command.isNotBlank() && '\u0000' !in command)
            // A launch is captured by the trusted host before advertisement, never by model paths.
            val frozen = configurations.getValue(environment)
            val unsupported = when {
                frozen.backend == "shizuku" -> "android_shizuku_jobs_not_supported"
                mode == "daemon" && frozen.root -> "android_root_daemon_not_supported"
                mode == "daemon" && environment != "android" && frozen.linux?.rootScope == null -> "linux_daemon_not_supported"
                else -> null
            }
            if (unsupported != null) {
                val refused = ExecutionReceipt.NotExecuted(unsupported)
                return PreparedTool.approvedWrite(
                    TerminalJobPlan.effectFor(owner.conversationId, owner.runId, frozen, command, mode),
                    approve = { null }, admit = { denial(it) ?: refused }, execute = { refused })
            }
            val effect = TerminalJobPlan.effectFor(owner.conversationId, owner.runId, frozen, command, mode)
            return write(effect) { context ->
                if (terminalBusy()) return@write ExecutionReceipt.NotExecuted("terminal_previous_outcome_unknown_no_resend")
                val real = launch(environment) ?: return@write ExecutionReceipt.NotExecuted("terminal_environment_unavailable")
                val pin = pinWorkspace()
                val plan = try {
                    TerminalJobPlan(owner.conversationId, owner.runId, real, command, mode, pin,
                        androidConfiguration = frozen.takeIf { environment == "android" }).also {
                        check(it.effect == effect) { "terminal_launch_changed" }
                    }
                } catch (failure: Throwable) {
                    pin.close(); (real as? TerminalPtyLaunch.Linux)?.close(); throw failure
                }
                val session = try { approveJob(this@RunOrdinaryJobTools.context, plan, context.authorization) }
                catch (failure: Throwable) { plan.releaseWorkspace(); (real as? TerminalPtyLaunch.Linux)?.close(); throw failure }
                val managed = mode == "async"
                if (!managed) retain(session, session::observeClose)
                session.bind(owner, capabilities, context.authorization)
                if (!retainJob(session)) {
                    session.close()
                    if (managed) session.observeManagedAsyncCompletion {}
                    return@write ExecutionReceipt.NotExecuted("terminal_job_limit_or_run_closed")
                }
                // The catalog still owns dispatch/receipt settlement; the registered session owns
                // the one process and its workspace pin, not the enclosing model turn.
                try {
                    val result = session.start(context)
                    session.jobId?.let { synchronized(jobs) { jobs[it] = session } }
                    result
                } finally {
                    if (managed) session.observeManagedAsyncCompletion { managedJobDrained(session) }
                }
            }
        }
    }, object : RegisteredTool {
        override val definition = ToolDefinition(TerminalJobSession.READ, 1,
            "凭 job_id 只读查询当前会话（包括上一轮）后台任务的首个16KiB日志和状态；没有可靠退出凭证时保持未知，不重放命令。",
            TerminalJobSession.CAPABILITY, ToolEffect.READ_ONLY, ToolSchema(listOf(
                ArgumentField("job_id", ArgumentType.Text(36, minimumLength = 36)))))
        override fun prepare(arguments: ToolArguments): PreparedTool {
            val id = arguments.text("job_id")
            require(id.matches(Regex("[a-f0-9-]{36}")))
            return diagnosticRead {
                val result = synchronized(jobs) { jobs[id] }?.inspectOnWorker() ?: readPrevious(id)
                result?.let { ExecutionReceipt.Confirmed(it.toString()) }
                    ?: ExecutionReceipt.NotExecuted("terminal_job_not_owned")
            }
        }
    })
}
