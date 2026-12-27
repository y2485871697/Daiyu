package app.daiyu.android.model.generation

import app.daiyu.android.model.MessagesRequest
import app.daiyu.android.model.ProviderProtocol
import app.daiyu.android.storage.ModelSettings
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONArray
import org.json.JSONObject

internal class MediaPlacement(private val values: Map<String, Any>,
    val label: String = "按原厂格式发送，未实测中转兼容性", private val registry: Boolean = false,
    val toolSize: String? = null) {
    fun write(body: JSONObject) {
        if (registry) {
            for (prefix in listOf("", "parameters.", "video_config.", "image_config.", "generationConfig.imageConfig.")) {
                var node: JSONObject? = body
                if (prefix.isNotEmpty()) for (name in prefix.dropLast(1).split('.')) node = node?.optJSONObject(name)
                for (name in listOf("aspect_ratio","ratio","aspectRatio","resolution","imageSize","duration","seconds",
                    "duration_seconds","durationSeconds","image_size","size","width","height")) {
                    require(node?.has(name) != true || prefix + name in values)
                }
            }
        }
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
    private val endpoint: String, private val placement: MediaPlacement,
    private val registry: MediaRegistryWire?) {
    val label get() = placement.label
    fun matches(t: MediaTarget, o: MediaOption) = t == target && o == option
    fun newSend(settings: ModelSettings): MediaWireSend {
        require(settings.requestEndpoint() == endpoint && settings.protocol.wireName == target.protocol)
        if (registry != null) require(settings.model == target.model && registry.current(settings))
        if (target.video && StVideoSpec.applies(settings)) validateSt(settings)
        checkCustom(settings.requestOptions.customBody, placement)
        val responsesImage = registry != null && !target.video && settings.protocol == ProviderProtocol.RESPONSES
        return MediaWireSend(target, option, endpoint, placement, responsesImage)
    }
    companion object {
        fun validateSt(settings: ModelSettings) {
            if (settings.responsesPath.isNotEmpty() || settings.oauth != null ||
                settings.requestOptions.customBody.let { it.isNotBlank() && MessagesRequest.jsonObject(it, 32, true).length() != 0 })
                throw MediaConfigurationConflict()
        }
        const val UNAVAILABLE = "当前接口无法确认这组参数的写法，未发送。"
        const val CONFLICT = "自定义请求与本次参数冲突，未发送。请检查模型设置。"
        private fun checkCustom(raw: String, placement: MediaPlacement) {
            if (raw.isEmpty()) return
            val body = MessagesRequest.jsonObject(raw, 32, true)
            require(listOf("input", "messages", "contents", "tools", "prompt", "extra_body", "video", "image", "images",
                "width", "height", "video_params", "image_params").none(body::has))
            require(!body.has("n") || body.opt("n") == 1)
            placement.write(body)
        }
        fun resolve(t: MediaTarget, option: MediaOption, settings: ModelSettings, publisher: PublisherShape?,
            registry: MediaRegistryWire? = null): MediaWirePlan {
            require(!settings.requestOptions.codex && settings.oauth == null && !settings.requestOptions.voiceTextOnly)
            require(t.protocol == settings.protocol.wireName && t.video == (option.duration != null))
            require(option.ratio != MediaOption.FOLLOW_IMAGE || t.hasImage)
            val endpoint = settings.requestEndpoint()
            val placement = if (t.video && StVideoSpec.applies(settings)) {
                require(t.model == settings.model)
                validateSt(settings)
                if (!StVideoSpec.hasManualOptions(t.model)) {
                    require(registry?.fields?.choice(option.ratio, option.resolution, option.duration) == option)
                }
                val params = StVideoSpec.parameters(t.model, t.hasImage, option)
                MediaPlacement(params.keys().asSequence().associateWith { params.get(it) }, "只提交一次，生成后可播放或保存", true)
            } else registry?.placement(t,option,settings) ?: PublisherParameters.resolve(t, option, requireNotNull(publisher))
            try {
                checkCustom(settings.requestOptions.customBody, placement)
            }
            catch (_: Exception) { throw MediaConfigurationConflict() }
            return MediaWirePlan(t, option, endpoint, placement, registry)
        }
    }
}

internal class MediaConfigurationConflict : Exception()

/** A new permit per explicit user send, shared by all sessions, continuations and reconnect paths. */
class MediaWireSend internal constructor(private val target: MediaTarget, private val option: MediaOption,
    private val endpoint: String, private val placement: MediaPlacement, internal val responsesImage: Boolean) {
    private val used = AtomicBoolean()
    internal val video get() = target.video
    internal fun stOption(settings: ModelSettings, hasImage: Boolean): MediaOption {
        require(video && StVideoSpec.applies(settings) && settings.model == target.model && hasImage == target.hasImage)
        require(settings.protocol.wireName == target.protocol && settings.requestEndpoint() == endpoint)
        MediaWirePlan.validateSt(settings)
        return option
    }
    internal fun takeStPermit(settings: ModelSettings, hasImage: Boolean) {
        stOption(settings, hasImage)
        check(used.compareAndSet(false, true)) { "生成请求不允许重复提交" }
    }
    internal fun apply(settings: ModelSettings, body: JSONObject, hosted: Boolean = false) {
        require(used.compareAndSet(false, true)) { "生成请求不允许重复提交" }
        require(settings.protocol.wireName == target.protocol && settings.requestEndpoint() == endpoint)
        require(!video || !StVideoSpec.applies(settings))
        require(hosted == responsesImage)
        if (hosted) {
            require(settings.protocol == ProviderProtocol.RESPONSES && !video)
            val tools = body.getJSONArray("tools")
            require(tools.length() == 1 && tools.getJSONObject(0).opt("type") == "image_generation")
            require(!body.has("tool_choice") && !body.has("parallel_tool_calls") && !body.has("max_tool_calls"))
            require(tools.getJSONObject(0).length() == 1)
        }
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
        placement.toolSize?.let { size ->
            require(hosted && size == (option.size ?: option.preset?.canvas()))
            body.getJSONArray("tools").getJSONObject(0).put("size", size)
        }
    }
}
