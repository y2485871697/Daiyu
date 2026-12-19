package app.daiyu.android.model.generation

import app.daiyu.android.model.MessagesRequest
import app.daiyu.android.model.ProviderProtocol
import app.daiyu.android.storage.ModelSettings
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONArray
import org.json.JSONObject

internal class MediaPlacement(private val values: Map<String, Any>) {
    val label = "按原厂格式发送，未实测中转兼容性"
    fun write(body: JSONObject) {
        for ((path, value) in values) {
            var node = body
            val parts = path.split('.')
            for (segment in parts.dropLast(1)) {
                if (!node.has(segment)) node.put(segment, JSONObject())
                node = node.getJSONObject(segment)
            }
            val key = parts.last()
            require(!node.has(key) || node.get(key) == value)
            node.put(key, value)
        }
    }
}

/** Memory only. No key, URL, schema or field paths are restored from the user's last selection. */
internal class MediaWirePlan private constructor(private val target: MediaTarget, private val option: MediaOption,
    private val endpoint: String, private val placement: MediaPlacement) {
    val label get() = placement.label
    fun matches(t: MediaTarget, o: MediaOption) = t == target && o == option
    fun newSend(settings: ModelSettings): MediaWireSend {
        require(settings.requestEndpoint() == endpoint && settings.protocol.wireName == target.protocol)
        checkCustom(settings.requestOptions.customBody, placement)
        return MediaWireSend(target, option, endpoint, placement)
    }
    companion object {
        const val UNAVAILABLE = "未识别该型号的参数格式，请核对型号和原厂参数。"
        const val CONFLICT = "自定义请求与本次参数冲突，未发送。请检查模型设置。"
        private fun checkCustom(raw: String, placement: MediaPlacement) {
            if (raw.isEmpty()) return
            val body = MessagesRequest.jsonObject(raw, 32, true)
            require(listOf("input", "messages", "contents", "tools", "prompt", "extra_body", "video", "image", "images",
                "width", "height", "video_params", "image_params").none(body::has))
            require(!body.has("n") || body.opt("n") == 1)
            placement.write(body)
        }
        fun resolve(t: MediaTarget, option: MediaOption, settings: ModelSettings, publisher: PublisherShape?): MediaWirePlan {
            require(!settings.requestOptions.codex && settings.oauth == null && !settings.requestOptions.voiceTextOnly)
            require(t.protocol == settings.protocol.wireName && t.video == (option.duration != null))
            require(option.ratio != MediaOption.FOLLOW_IMAGE || t.hasImage)
            val endpoint = settings.requestEndpoint()
            val placement = PublisherParameters.resolve(t, option, requireNotNull(publisher))
            try {
                checkCustom(settings.requestOptions.customBody, placement)
            }
            catch (_: Exception) { throw MediaConfigurationConflict() }
            return MediaWirePlan(t, option, endpoint, placement)
        }
    }
}

internal class MediaConfigurationConflict : Exception()

/** A new permit per explicit user send, shared by all sessions, continuations and reconnect paths. */
class MediaWireSend internal constructor(private val target: MediaTarget, private val option: MediaOption,
    private val endpoint: String, private val placement: MediaPlacement) {
    private val used = AtomicBoolean()
    internal val video get() = target.video
    internal fun apply(settings: ModelSettings, body: JSONObject, hosted: Boolean = false) {
        require(used.compareAndSet(false, true)) { "生成请求不允许重复提交" }
        require(settings.protocol.wireName == target.protocol && settings.requestEndpoint() == endpoint)
        require(!hosted)
        val gemini = settings.protocol == ProviderProtocol.GEMINI
        require((if (gemini) settings.model else body.opt("model")) == target.model)
        val key = when (settings.protocol) {
            ProviderProtocol.RESPONSES -> "input"
            ProviderProtocol.GEMINI -> "contents"
            else -> "messages"
        }
        val rows = body.getJSONArray(key)
        val last = (rows.length()-1 downTo 0).firstNotNullOfOrNull { i -> rows.optJSONObject(i)?.takeIf { it.opt("role") == "user" } }
        val content = requireNotNull(last).get(if (gemini) "parts" else "content")
        val parts = if (content is JSONArray) (0 until content.length()).mapNotNull { content.optJSONObject(it) } else emptyList()
        require((content as? String)?.contains(option.instruction) == true ||
            parts.any { (it.opt("text") as? String)?.contains(option.instruction) == true })
        val hasImage = parts.any { (it.opt("type") as? String) in setOf("input_image", "image", "image_url") ||
            it.has("inlineData") || it.has("inline_data") || it.has("fileData") }
        require(hasImage == target.hasImage)
        placement.write(body)
    }
}
