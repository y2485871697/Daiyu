package app.daiyu.android.delegation

import app.daiyu.android.model.GptSpeedMode
import org.json.JSONArray
import org.json.JSONObject

/** Read-only validation of legacy backups. These records never configure a profile. */
internal object SubAgentModelDefaults {
    const val KEY = "agent_subagent_model_defaults_v1"
    private const val VERSION = 1
    fun validate(raw: String) {
        val json = JSONObject(raw)
        require(json.opt("version") is Int && json.getInt("version") == VERSION) { "Unsupported model defaults version" }
        require(json.opt("models") is JSONArray) { "Invalid model defaults entries" }
        val array = json.getJSONArray("models")
        val identities = mutableSetOf<Pair<String, String>>()
        for (index in 0 until array.length()) {
            val item = array.getJSONObject(index)
            val provider = string(item, "provider"); val model = string(item, "model")
            require(provider.isNotBlank() && model.isNotBlank() && '\u0000' !in provider && '\u0000' !in model)
            require(item.opt("enabled") is Boolean) { "Invalid model defaults enabled flag" }
            val role = string(item, "role")
            require(role in setOf("implementation", "review", "image_generation", "video_generation"))
            val tierWire = string(item, "tier")
            val tier = SubAgentTaskTier.fromWireValue(tierWire)
            require(tierWire.isEmpty() || (role == "implementation" && tier != null))
            val reasoningWire = string(item, "reasoning")
            val reasoning = ReasoningEffort.fromWireValue(reasoningWire)
            require(reasoningWire.isEmpty() || reasoning != null)
            val resolution = string(item, "image_resolution").takeIf { it.isNotEmpty() }
            require(resolution == null || (role == "image_generation" && resolution in ImageResolutionTier.values))
            val speedWire = string(item, "gpt_speed")
            require(GptSpeedMode.entries.any { it.name == speedWire }) { "Invalid model defaults GPT speed" }
            if (item.has("gpt_speed_inherited")) {
                require(item.opt("gpt_speed_inherited") is Boolean) { "Invalid inherited GPT speed flag" }
            }
            val api = if (item.isNull("api_model")) null else string(item, "api_model").also { require(it.isNotBlank()) }
            if (!item.isNull("parallel_limit")) {
                require(item.opt("parallel_limit") is Int) { "Invalid remembered parallel limit" }
                item.getInt("parallel_limit").also { require(it >= 0 && api != null) }
            }
            require(item.has("api_model") && item.has("parallel_limit"))
            require(identities.add(provider to model)) { "Duplicate model defaults identity" }
        }
    }
    private fun string(json: JSONObject, name: String): String {
        require(json.opt(name) is String) { "Invalid model defaults string: $name" }
        return json.getString(name)
    }
}
