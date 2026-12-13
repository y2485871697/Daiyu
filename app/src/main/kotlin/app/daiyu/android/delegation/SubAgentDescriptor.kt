package app.daiyu.android.delegation

import org.json.JSONArray
import org.json.JSONObject

/** Frozen public route and a display name used only for exact user-directed lookup. */
internal data class SubAgentDescriptor(
    val profileId: String,
    val name: String,
    val role: String,
    val taskTier: SubAgentTaskTier?,
    val mediaModel: String? = null,
) {
    fun routingJson(): JSONObject = JSONObject().put("profile_id", profileId)
        .put("role", role).put("task_tier", taskTier?.wireValue ?: JSONObject.NULL)
        .put("task_tier_label", taskTier?.label ?: JSONObject.NULL)
        .put("routing_hint", taskTier?.routingHint ?: JSONObject.NULL)
        .apply {
            // Media tools own separate schemas; their labels still distinguish otherwise identical routes.
            if (role == "image_generation" || role == "video_generation") {
                put("name", name).put("model_id", mediaModel).put("model_name", mediaModel)
            }
        }
        .put("dispatch_tools", JSONArray(when (role) {
            "implementation", "review" -> listOf("run_child_models", "start_child_tasks")
            "image_generation" -> listOf("generate_images")
            "video_generation" -> listOf("generate_videos")
            else -> error("unsupported_child_role")
        }))
        .put("tool_policy", when (role) {
            "implementation" -> "parent_delegable_tools"
            "review" -> "text_only"
            else -> "media_generation_only"
        })

    companion object {
        fun initialDescription(profiles: List<SubAgentDescriptor>): String =
            "\n本轮初始派发数据：${JSONArray(profiles.map { it.routingJson() })}。" +
                "先按role与tool_policy筛选、再用profile_id派发，不根据名称、序号或模型猜测。读取仓库、浏览网页等用工具的任务只选implementation；review只审查主代理已提供的文本，不能读取工作区或使用工具。" +
                "image_generation=图片生成，video_generation=视频生成；媒体只用对应dispatch_tools，不能交给文本子任务工具。" +
                "task_tier是用户指定的简单/常规/复杂任务分工，不是模型能力评分，null表示未设置或不适用。" +
                "list_subagents仅查询当前可用子代理配置，inspect_child_tasks仅查询任务总数和状态汇总；具体任务的进度、结果和诊断详情使用get_child_task。文本配置热修改后先list_subagents读取最新配置；当前配置不能回填旧任务角色或等级。"
    }
}
