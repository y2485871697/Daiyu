package app.daiyu.android.model.generation

import app.daiyu.android.domain.Message
import app.daiyu.android.domain.MessageBlock
import app.daiyu.android.model.MessagesRequest
import app.daiyu.android.model.ReasoningRequestPolicy
import app.daiyu.android.storage.ModelSettings
import app.daiyu.android.model.catalog.CatalogOutput
import java.net.URI
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

/** No key, prompt, private endpoint path or custom body in the cache or lookup prompt. */
internal data class MediaTarget(val model: String, val host: String, val protocol: String,
    val video: Boolean, val hasImage: Boolean, val cacheKey: String) {
    companion object {
        fun from(slot: String, settings: ModelSettings, hasImage: Boolean): MediaTarget? {
            val options = settings.requestOptions
            val model = runCatching { ReasoningRequestPolicy.requestModel(settings.model, options) }.getOrNull() ?: return null
            val configured = options.customBody.takeIf { it.contains("daiyu_") }?.let {
                runCatching { JSONObject(it) }.getOrNull()
            }
            // Imported output hints belong only to the exact API id, not a custom body override.
            val output = settings.catalogOutput.takeIf { settings.model == model }
            val video = when {
                configured?.optJSONObject("daiyu_media_reasoning")?.has("video_generation") == true -> true
                configured?.has("daiyu_image_config") == true && ImageGenerationModels.dedicated(model, true) -> false
                output == CatalogOutput.VIDEO -> true
                output == CatalogOutput.IMAGE -> false
                output == CatalogOutput.OTHER -> return null
                VideoGenerationModels.matches(model) -> true
                ImageGenerationModels.dedicated(model) -> false
                else -> return null
            }
            val host = runCatching { URI(settings.endpoint).host }.getOrNull().orEmpty()
            val protocol = settings.protocol.wireName
            val key = listOf("v1", slot, settings.endpoint, settings.responsesPath, model, protocol,
                video.toString(), hasImage.toString(), options.customBody).joinToString("\u0000")
            val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray()).joinToString("") { "%02x".format(it) }
            return MediaTarget(model, host, protocol, video, hasImage, digest)
        }
    }
}

internal data class MediaOption(val ratio: String, val resolution: String, val duration: Int? = null, val size: String? = null) {
    val instruction get() = "本次生成要求：画幅 ${ratio}，分辨率 ${resolution}" +
            (duration?.let { "，时长 $it 秒" } ?: "") + (size?.takeUnless { it == resolution }?.let { "，尺寸 $it" } ?: "") + "。"
    val summary get() = listOfNotNull(ratio, resolution, duration?.let { "${it} 秒" }).joinToString(" · ")
    fun encode(): JSONObject = JSONObject().put("ratio", ratio).put("resolution", resolution).apply {
        duration?.let { put("duration", it) }; size?.let { put("size", it) }
    }
    companion object {
        const val FOLLOW_IMAGE = "跟随原图"
        private val pixels = Regex("[1-9][0-9]{1,4}x[1-9][0-9]{1,4}")
        private val tier = Regex("[1-9][0-9]?(?:\\.[0-9])?[kK]|[1-9][0-9]{1,4}[pP]")
        // Width and height are one atomic choice. The reduced fraction describes its geometry,
        // not an extra selectable ratio, an inferred tier or a new source claim.
        fun fixedImageSize(value: String): MediaOption? {
            if (!pixels.matches(value)) return null
            val (width, height) = value.split('x').map(String::toInt)
            tailrec fun gcd(a: Int, b: Int): Int = if (b == 0) a else gcd(b, a % b)
            val divisor = gcd(width, height)
            val ratio = "${width / divisor}:${height / divisor}"
            return try { read(MediaOption(ratio, value, size = value).encode(), video = false) }
            catch (_: IllegalArgumentException) { null }
        }

        fun read(row: JSONObject, video: Boolean, followImage: Boolean = false): MediaOption {
            val ratio = row.getString("ratio")
            if (followImage) {
                require(ratio == FOLLOW_IMAGE && !row.has("size"))
                val resolution = row.getString("resolution")
                require(tier.matches(resolution))
                require(video == row.has("duration"))
                val duration = if (video) (row.get("duration") as Int).also { require(it in 1..120) } else null
                return MediaOption(ratio, resolution, duration)
            }
            require(ratio.matches(Regex("[1-9][0-9]{0,3}:[1-9][0-9]{0,3}")))
            val (w,h) = ratio.split(':').map(String::toDouble)
            require(w/h in 0.1..10.0)
            val res = row.getString("resolution").replace('×','x')
            val size = if (row.isNull("size")) res.takeIf(pixels::matches) else row.getString("size").replace('×','x')
            if (size != null) {
                require(pixels.matches(size))
                val (x,y) = size.split('x').map(String::toDouble)
                require(x*y <= 128_000_000 && kotlin.math.abs(x/y*h/w - 1) < 0.025)
            }
            require(tier.matches(res) || res == size)
            val duration = if (row.isNull("duration")) null else row.get("duration").let {
                require(video && it is Number && it.toDouble() == it.toInt().toDouble() && it.toInt() in 1..120)
                it.toInt()
            }
            require(video == (duration != null))
            return MediaOption(ratio, res.replace('P','p').replace('k','K'), duration, size)
        }
    }
}

internal data class MediaCapabilities private constructor(
    val source: String, val options: List<MediaOption>, private val rules: MediaCapabilityRules? = null,
    private val fixedSizes: Map<String, MediaOption> = emptyMap(),
) {
    val parameters = rules?.parameters ?: MediaAxes(options.map { it.ratio }.distinct(),
        options.map { it.resolution }.distinct(), options.mapNotNull { it.duration }.distinct())
    val defaultHint get() = rules?.defaultHint
    val groupCount get() = rules?.allowed?.size ?: options.size
    val fixedSizeOnly get() = fixedSizes.isNotEmpty()
    val viewOnly get() = groupCount == 0 && !fixedSizeOnly
    fun available(ratio: String?, resolution: String?, duration: Int?) = if (fixedSizeOnly) {
        duration == null && fixedSizes.values.any { (ratio == null || ratio == it.ratio) &&
            (resolution == null || resolution == it.resolution) }
    } else rules?.allowed?.any {
        it.axes.matches(ratio, resolution, duration)
    } ?: options.any {
        (ratio == null || it.ratio == ratio) && (resolution == null || it.resolution == resolution) &&
            (duration == null || it.duration == duration)
    }

    fun choice(ratio: String?, resolution: String?, duration: Int?): MediaOption? {
        if (resolution == null) return null
        if (fixedSizeOnly) return fixedSizes[resolution]?.takeIf {
            duration == null && (ratio == null || ratio == it.ratio)
        }
        if (ratio == null) return null
        if (rules == null) return options.singleOrNull {
            it.ratio == ratio && it.resolution == resolution && it.duration == duration
        }
        val group = rules.allowed.singleOrNull {
            (duration != null) == it.axes.durations.isNotEmpty() && it.axes.matches(ratio, resolution, duration)
        } ?: return null
        return MediaOption(ratio, resolution, duration, group.size ?: resolution.takeIf { 'x' in it })
    }

    operator fun contains(option: MediaOption) = choice(option.ratio, option.resolution, option.duration) == option

    fun encode(): String = rules?.encoded ?: JSONObject().put("source",source).put("options", JSONArray().also { a ->
        options.forEach { a.put(it.encode()) }
    }).toString()
    companion object {
        fun parse(raw: String, target: MediaTarget) = parse(raw, target.video, target)
        fun parse(raw: String, video: Boolean) = parse(raw, video, null)
        private fun parse(raw: String, video: Boolean, target: MediaTarget?): MediaCapabilities {
            require(raw.length <= 32768)
            val obj = MessagesRequest.jsonObject(raw, 4, rejectDuplicateKeys = true)
            val source = obj.get("source") as String
            require(source.length <= 1024 && URI(source).let { it.scheme == "https" && !it.host.isNullOrBlank() && it.userInfo == null })
            if (target != null) require(MediaCapabilityLookup.safeSource(source))
            val upstream = target != null && GrokVideoReference.eligible(target.model, video)
            if (upstream) require(GrokVideoReference.accepts(source, requireNotNull(target).hasImage))
            if (obj.has("parameters")) {
                val rules = MediaCapabilityRules.read(obj, video, target?.hasImage == true)
                if (upstream) require(GrokVideoReference.validAxes(requireNotNull(target).hasImage, rules.parameters) &&
                    rules.allowed.none { it.size != null })
                // Preserve the reviewed document and cache exactly. Do not synthesize allow groups
                // from independent axes, incomplete video inventories, mixed tiers or defaults.
                val axes = rules.parameters
                val sizes = if (!video && rules.allowed.isEmpty() && axes.ratios.isEmpty()) {
                    axes.resolutions.mapNotNull { MediaOption.fixedImageSize(it) }
                        .takeIf { it.size == axes.resolutions.size }.orEmpty().associateBy { it.resolution }
                } else emptyMap()
                return MediaCapabilities(source, emptyList(), rules, sizes)
            }
            require(obj.length() == 2)
            val rows = obj.getJSONArray("options")
            require(rows.length() in 1..120)
            val options = List(rows.length()) {
                val row = rows.getJSONObject(it)
                val follow = row.opt("ratio") == MediaOption.FOLLOW_IMAGE
                require(!follow || target?.hasImage == true)
                MediaOption.read(row, video, follow)
            }.distinct()
            if (upstream) require(options.all {
                GrokVideoReference.validRow(requireNotNull(target).hasImage, it.ratio, it.resolution, it.duration, it.size)
            })
            require(options.distinctBy { it.summary }.size == options.size)
            return MediaCapabilities(source, options)
        }
    }
}

/** Frozen alongside the existing send ticket. Only the pending model input sees the instruction. */
internal data class MediaSelection(val target: MediaTarget, val option: MediaOption, val wire: MediaWirePlan? = null) {
    fun project(message: Message): Message {
        val instruction = option.instruction
        val index = message.blocks.indexOfLast { it is MessageBlock.Text }
        if (index == -1) return message.copy(blocks = message.blocks + MessageBlock.Text("media-output",instruction))
        return message.copy(blocks = message.blocks.mapIndexed { i, block ->
            if (i == index && block is MessageBlock.Text) block.copy(text = block.text + "\n\n" + instruction) else block
        })
    }
}
