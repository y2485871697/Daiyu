package app.daiyu.android.diagnostics

import app.daiyu.android.model.ProviderProtocol
import app.daiyu.android.model.generation.MediaOption
import org.json.JSONArray
import org.json.JSONObject

/** Local comparison only. A field match cannot establish that a relay supports or honors it. */
internal class VideoWireCheck private constructor(
    private val text: String, private val ratio: String, private val resolution: String, private val seconds: String,
) {
    fun writeTo(row: JSONObject) {
        row.put("last_user_instruction", text).put("ratio_field", ratio)
            .put("resolution_field", resolution).put("seconds_field", seconds)
    }

    companion object {
        fun read(protocol: ProviderProtocol, request: JSONObject, option: MediaOption): VideoWireCheck {
            val key = when (protocol) {
                ProviderProtocol.RESPONSES -> "input"
                ProviderProtocol.GEMINI -> "contents"
                ProviderProtocol.CHAT_COMPLETIONS, ProviderProtocol.MESSAGES -> "messages"
                else -> null
            }
            val rows = key?.let { request.optJSONArray(it) }
            val last = rows?.let { list -> (list.length() - 1 downTo 0).firstNotNullOfOrNull { i ->
                list.optJSONObject(i)?.takeIf { it.opt("role") == "user" }
            } }
            val content = last?.opt(if (protocol == ProviderProtocol.GEMINI) "parts" else "content")
            val instruction = option.instruction
            val matched = when (content) {
                is String -> content.contains(instruction)
                is JSONArray -> (0 until content.length()).any {
                    (content.optJSONObject(it)?.opt("text") as? String)?.contains(instruction) == true
                }
                else -> null
            }
            val configs = listOfNotNull(request, request.optJSONObject("video_config"),
                request.optJSONObject("videoConfig"), request.optJSONObject("parameters"),
                request.optJSONObject("generationConfig")?.optJSONObject("videoConfig"))
            fun compare(expected: String?, vararg names: String): String {
                var found = false
                for (config in configs) for (name in names) if (config.has(name)) {
                    val value = config.opt(name)
                    if (expected == null || (value !is String && value !is Number) || value.toString() != expected)
                        return "DIFFERENT"
                    found = true
                }
                return if (found) "MATCH" else "ABSENT"
            }
            return VideoWireCheck(when (matched) { true -> "PRESENT"; false -> "NOT_FOUND"; null -> "UNKNOWN" },
                compare(option.ratio, "aspect_ratio", "aspectRatio", "ratio"),
                compare(option.resolution, "resolution", "resolution_name"),
                compare(option.duration?.toString(), "duration", "duration_seconds", "durationSeconds", "seconds", "video_length"))
        }
    }
}
