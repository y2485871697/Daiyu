package app.daiyu.android.integration.tools

import app.daiyu.android.delegation.SubAgentDescriptor

import app.daiyu.android.domain.delegation.ChildModelBatch
import app.daiyu.android.domain.runtime.RunExecutionOwner
import app.daiyu.android.domain.tools.*

/** One parent-owned batch. Backend policy limits execution tools; no recursive delegation. */
internal class RunChildModels(private val batch: ChildModelBatch, profiles: Set<String>,
    private val currentProfiles: (() -> Set<String>)? = null,
    private val initialProfiles: List<SubAgentDescriptor> = emptyList()) : AutoCloseable {
    private val profiles = profiles.toSet()
    init { require(this.profiles.isNotEmpty() || currentProfiles != null) }

    fun bind(owner: RunExecutionOwner, capabilities: SessionCapabilities, authorization: TaskAuthorization) =
        batch.bind(owner, capabilities, authorization)

    fun tool(): RegisteredTool = object : RegisteredTool {
        override val definition = ToolDefinition(TOOL_NAME, 1,
            (if (SubAgentDescriptor.peers(initialProfiles)) "按成员ID同步组队，等待结果，可能产生模型费用。" else
                "运行一批独立子任务，可能产生模型费用。执行角色可使用父任务已开放的可委派工具，审查角色仅文本审查。tool_names可收窄工具，空数组禁用；review收到非空tool_names或显式启用浏览器时，以child_tools_require_implementation拒绝整批，不启动子任务；browser_access可收窄浏览器，默认full但不超过父权限。子任务不能递归委派，模型连接按设置恢复，重试当前模型请求可能计费，不自动重派任务。") + SubAgentDescriptor.initialDescription(initialProfiles),
            CAPABILITY, ToolEffect.READ_ONLY,
            ToolSchema(listOf(ArgumentField("tasks", ArgumentType.ArrayValue(
                ArgumentType.ObjectValue(ToolSchema(listOf(
                    ArgumentField("profile_id", ArgumentType.Text(200, minimumLength = 1)),
                    ArgumentField("prompt", ArgumentType.Text(4096, minimumLength = 1))
                ) + ChildToolAccessArguments.fields)), minimumItems = 1, maximumItems = null)))))

        override fun prepare(arguments: ToolArguments): PreparedTool {
            val tasks = arguments.array("tasks").map {
                val task = it as ToolArguments
                ChildToolAccessArguments.task(task)
            }
            val available = currentProfiles?.invoke() ?: profiles
            require(tasks.all { it.prompt.isNotBlank() && it.profileId in available }) { "invalid_arguments" }
            return PreparedTool.contextual { context -> batch.execute(context, tasks) }
        }
    }

    override fun close() = batch.close()
    fun closeWhenIdle(onClosed: () -> Unit) = batch.closeWhenIdle(onClosed)

    companion object {
        const val TOOL_NAME = "run_child_models"
        const val CAPABILITY = "delegation.text.review"
    }
}
