package app.daiyu.android.delegation

import app.daiyu.android.model.GptSpeedMode
import org.json.JSONObject

internal data class SubAgentProfile(
    val id: String,
    val name: String,
    val role: String = "implementation",
    val providerId: String = "",
    val modelId: String = "",
    val tier: SubAgentTaskTier? = null,
    val reasoning: ReasoningEffort? = null,
    val imageResolution: String? = null,
    val gptSpeed: GptSpeedMode? = null,
    val parallelLimit: Int? = null,
) {
    init {
        require(id.isNotBlank() && name.isNotBlank() && name.length <= 80)
        require(parallelLimit == null || parallelLimit >= 0)
        require(role in setOf("implementation", "review", "image_generation", "video_generation", "peer"))
        if (role == "peer") require(tier == null && imageResolution == null)
    }
    val isPeer: Boolean get() = role == "peer"
    val supportsTaskTier: Boolean get() = role == "implementation"
    fun normalizedTaskTier(): SubAgentProfile = if (supportsTaskTier || tier == null) this else copy(tier = null)
    val isMedia: Boolean get() = role == "image_generation" || role == "video_generation"
    fun acceptsModel(image: Boolean, video: Boolean): Boolean = when (role) {
        "image_generation" -> image
        "video_generation" -> video
        else -> !image && !video
    }
    fun withRole(next: String): SubAgentProfile = (if (role == next ||
        (!isMedia && next in setOf("implementation", "review"))) copy(role = next)
        else copy(role = next, providerId = "", modelId = "", reasoning = null, imageResolution = null)).normalizedTaskTier()
    fun gptSpeedForModel(fallback: GptSpeedMode = GptSpeedMode.NORMAL): GptSpeedMode = gptSpeed ?: fallback
    val selection get() = ModelFeatureSelection(true, providerId, modelId)
    val roleLabel get() = when (role) {
        "peer" -> "成员"
        "implementation" -> "执行"
        "image_generation" -> "图片生成"
        "video_generation" -> "视频生成"
        else -> "审查／总结"
    }
    fun toJson() = JSONObject().put("id", id).put("name", name).put("role", role).put("enabled", true)
        .put("provider", providerId).put("model", modelId).put("tier", tier?.takeIf { supportsTaskTier }?.wireValue.orEmpty())
        .put("reasoning", reasoning?.wireValue.orEmpty())
        .put("image_resolution", imageResolution.orEmpty())
        .put("parallel_limit", parallelLimit ?: JSONObject.NULL)
        // Older v1 readers require this array. No model-specific settings are written.
        .put("reasoning_memory", org.json.JSONArray())
        .put("gpt_speed", gptSpeed?.name ?: JSONObject.NULL)
    companion object {
        fun fromJson(j: JSONObject) = SubAgentProfile(j.getString("id"), j.getString("name"),
            j.getString("role"), j.optString("provider"), j.optString("model"),
            SubAgentTaskTier.fromWireValue(j.optString("tier")), ReasoningEffort.fromWireValue(j.optString("reasoning")),
            j.optString("image_resolution").takeIf { it in ImageResolutionTier.values },
            readSpeed(j), parallelLimit(j)).normalizedTaskTier()
        private fun parallelLimit(j: JSONObject): Int? {
            if (!j.has("parallel_limit") || j.isNull("parallel_limit")) return null
            val value = j.opt("parallel_limit")
            require(value is Int && value >= 0) { "Invalid profile parallel limit" }
            return value
        }
        private fun readSpeed(j: JSONObject): GptSpeedMode? {
            if (j.has("gpt_speed")) return if (j.isNull("gpt_speed")) null else GptSpeedMode.valueOf(j.getString("gpt_speed"))
            // Migrate only the active selection's explicit override, never a sibling model's.
            val legacy = j.optJSONArray("gpt_speed_memory") ?: return null
            for (index in 0 until legacy.length()) {
                val item = legacy.optJSONObject(index) ?: continue
                if (item.opt("provider") == j.opt("provider") && item.opt("model") == j.opt("model"))
                    return GptSpeedMode.entries.firstOrNull { it.name == item.opt("speed") }
            }
            return null
        }
    }
}
