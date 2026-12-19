package app.daiyu.android.model.generation

import app.daiyu.android.model.MessagesRequest
import app.daiyu.android.model.ProviderProtocol
import app.daiyu.android.model.ResponsesImageOutput
import app.daiyu.android.storage.ModelSettings
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONArray
import org.json.JSONObject

internal data class MediaPlacement(val path: String, val values: Map<String, Any>, val label: String) {
    fun write(body: JSONObject, hosted: Boolean = false) {
        for (container in MediaFields.containers) {
            val node = MediaFields.at(body, container) ?: continue
            if ("mode" in values && node.has("mode")) require(container == path && node.get("mode") == values["mode"])
            for (key in MediaFields.all) if (node.has(key)) {
                require(container == path && values[key] == node.get(key))
            }
        }
        if (path == TOOL && !hosted) return // custom-body preflight, before the hosted tool exists
        val destination = if (path == TOOL) {
            val tools = body.getJSONArray("tools")
            require(tools.length() == 1)
            tools.getJSONObject(0).also { require(it.opt("type") == "image_generation") }
        } else requireNotNull(MediaFields.at(body, path, create = true))
        for ((name, value) in values) {
            require(!destination.has(name) || destination.get(name) == value)
            destination.put(name, value)
        }
        require(values.all { (name, value) -> destination.get(name) == value })
    }
    companion object { const val TOOL = "tools[0]" }
}

/** Memory only. No key, URL, schema or field paths are restored from the user's last selection. */
internal class MediaWirePlan private constructor(private val target: MediaTarget, private val option: MediaOption,
    private val endpoint: String, private val placement: MediaPlacement,
    private val policy: MediaDocumentPolicy = MediaDocumentPolicy()) {
    val label get() = placement.label
    fun matches(t: MediaTarget, o: MediaOption) = t == target && o == option
    fun newSend(settings: ModelSettings): MediaWireSend {
        require(settings.requestEndpoint() == endpoint && settings.protocol.wireName == target.protocol)
        checkCustom(settings.requestOptions.customBody, placement)
        return MediaWireSend(target, option, endpoint, placement, policy)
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
        fun hosted(t: MediaTarget) = !t.video && t.protocol == ProviderProtocol.RESPONSES.wireName && ResponsesImageOutput.applies(t.model)
        fun nativeImage(t: MediaTarget) = !t.video && t.protocol == ProviderProtocol.GEMINI.wireName &&
            MediaDocumentCatalog.GEMINI.matches(t.model, t.video)
        fun resolve(t: MediaTarget, option: MediaOption, settings: ModelSettings, publisher: PublisherShape?,
            policy: MediaDocumentPolicy = MediaDocumentPolicy()): MediaWirePlan {
            require(!settings.requestOptions.codex && settings.oauth == null && !settings.requestOptions.voiceTextOnly)
            require(t.protocol == settings.protocol.wireName && t.video == (option.duration != null))
            require(option.ratio != MediaOption.FOLLOW_IMAGE || t.hasImage)
            val endpoint = settings.requestEndpoint()
            val placement = when {
                hosted(t) -> {
                    require(option.size == option.resolution)
                    MediaPlacement(MediaPlacement.TOOL, mapOf("size" to option.resolution), "图片尺寸将随请求发送")
                }
                nativeImage(t) -> {
                    require(option.resolution.endsWith('K') && option.ratio != MediaOption.FOLLOW_IMAGE)
                    MediaPlacement("generationConfig.imageConfig", mapOf("aspectRatio" to option.ratio,
                        "imageSize" to option.resolution), "画幅和分辨率将随请求发送")
                }
                else -> PublisherParameters.resolve(t, option, publisher, policy)
                    ?: error("原厂文档没有明确的参数字段，未调用生成接口")
            }
            try {
                if (ArkParameters.direct(t)) {
                    ArkParameters.endpoint(settings, t.video)
                    ArkParameters.checkCustom(settings.requestOptions.customBody)
                }
                checkCustom(settings.requestOptions.customBody, placement)
            }
            catch (_: Exception) { throw MediaConfigurationConflict() }
            return MediaWirePlan(t, option, endpoint, placement, policy)
        }
    }
}

internal class MediaConfigurationConflict : Exception()

/** A new permit per explicit user send, shared by all sessions, continuations and reconnect paths. */
class MediaWireSend internal constructor(private val target: MediaTarget, private val option: MediaOption,
    private val endpoint: String, private val placement: MediaPlacement,
    private val policy: MediaDocumentPolicy = MediaDocumentPolicy()) {
    private val used = AtomicBoolean()
    internal val video get() = target.video
    internal val arkDirect get() = ArkParameters.direct(target)
    internal fun arkBody(settings: ModelSettings, prompt: String, images: List<String>): JSONObject {
        require(arkDirect && used.compareAndSet(false, true))
        require(settings.requestEndpoint() == endpoint && settings.protocol.wireName == target.protocol)
        require(settings.model == target.model && target.hasImage == images.isNotEmpty())
        require(prompt.contains(option.instruction))
        return ArkParameters.body(target, prompt, images, option, policy.maxReferences).also { placement.write(it) }
    }
    internal fun apply(settings: ModelSettings, body: JSONObject, hosted: Boolean = false) {
        require(!arkDirect && used.compareAndSet(false, true)) { "生成请求不允许重复提交" }
        require(settings.protocol.wireName == target.protocol && settings.requestEndpoint() == endpoint)
        require(hosted == (placement.path == MediaPlacement.TOOL))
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
        placement.write(body, hosted)
    }
}
