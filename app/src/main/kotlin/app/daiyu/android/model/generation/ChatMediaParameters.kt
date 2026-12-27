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
            // The chat parameter bar is opt-in. Do not even parse custom JSON for ordinary chat.
            val video = when (settings.generationOutput) {
                CatalogOutput.VIDEO -> true
                CatalogOutput.IMAGE -> false
                CatalogOutput.OTHER -> return null
            }
            val options = settings.requestOptions
            // A null target is ordinary chat in both the composer and the send gate. Keep the
            // selected ST video target even when a custom body tries to replace the model;
            // validateSt must reject the conflict instead of opening a text session.
            val model = if (StVideoSpec.applies(settings)) settings.model else {
                runCatching { ReasoningRequestPolicy.requestModel(settings.model, options) }.getOrNull()
                    ?.takeIf { it == settings.model } ?: return null
            }
            val host = runCatching { URI(settings.endpoint).host }.getOrNull().orEmpty()
            val protocol = settings.protocol.wireName
            val key = listOf("v1", slot, settings.endpoint, settings.responsesPath, model, protocol,
                video.toString(), hasImage.toString(), options.customBody).joinToString("\u0000")
            val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray()).toHexString()
            return MediaTarget(model, host, protocol, video, hasImage, digest)
        }
    }
}

internal data class MediaOption(val ratio: String, val resolution: String, val duration: Int? = null,
    val size: String? = null, val preset: ImagePreset? = null) {
    val instruction get() = listOfNotNull(
        ratio.takeIf { it.isNotEmpty() }?.let { "画幅 $it" },
        resolution.takeIf { it.isNotEmpty() }?.let { if (it.endsWith('K') || it.endsWith('p')) "分辨率 $it" else "尺寸 $it" },
        duration?.let { "时长 $it 秒" }, size?.takeUnless { it == resolution }?.let { "尺寸 $it" },
    ).joinToString("，", prefix = "本次生成要求：", postfix = "。")
    val summary get() = listOfNotNull(ratio.takeIf { it.isNotEmpty() }, resolution.takeIf { it.isNotEmpty() }, duration?.let { "${it} 秒" }).joinToString(" · ")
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
            if (followImage || ratio.isEmpty()) {
                require((ratio.isEmpty() || ratio == FOLLOW_IMAGE) && !row.has("size"))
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
    private val registry: RegistryFields? = null,
) {
    val parameters = registry?.axes ?: rules?.parameters ?: MediaAxes(options.map { it.ratio }.distinct(),
        options.map { it.resolution }.distinct(), options.mapNotNull { it.duration }.distinct())
    val defaultHint get() = rules?.defaultHint
    val groupCount get() = rules?.allowed?.size ?: options.size
    val namedSizes get() = registry?.sizeCodes?.isNotEmpty() == true
    val fixedSizeOnly get() = fixedSizes.isNotEmpty()
    val viewOnly get() = registry == null && groupCount == 0 && !fixedSizeOnly
    fun available(ratio: String?, resolution: String?, duration: Int?) = if (registry != null) registry.axes.matches(ratio,resolution,duration) else if (fixedSizeOnly) {
        duration == null && fixedSizes.values.any { (ratio == null || ratio == it.ratio) &&
            (resolution == null || resolution == it.resolution) }
    } else rules?.allowed?.any {
        it.axes.matches(ratio, resolution, duration)
    } ?: options.any {
        (ratio == null || it.ratio == ratio) && (resolution == null || it.resolution == resolution) &&
            (duration == null || it.duration == duration)
    }

    fun choice(ratio: String?, resolution: String?, duration: Int?): MediaOption? {
        if (registry != null) return registry.choice(ratio, resolution, duration)
        if (resolution == null) return null
        if (fixedSizeOnly) return fixedSizes[resolution]?.takeIf {
            duration == null && (ratio == null || ratio == it.ratio)
        }
        if (ratio == null && parameters.ratios.isNotEmpty()) return null
        if (rules == null) return options.singleOrNull {
            it.ratio == ratio && it.resolution == resolution && it.duration == duration
        }
        val group = rules.allowed.singleOrNull {
            (duration != null) == it.axes.durations.isNotEmpty() && it.axes.matches(ratio, resolution, duration)
        } ?: return null
        return MediaOption(ratio.orEmpty(), resolution, duration, group.size ?: resolution.takeIf { 'x' in it })
    }

    operator fun contains(option: MediaOption) = choice(option.ratio, option.resolution, option.duration) == option

    fun encode(): String = rules?.encoded ?: JSONObject().put("source",source).put("options", JSONArray().also { a ->
        options.forEach { a.put(it.encode()) }
    }).toString()
    companion object {
        fun fromVideoChoices(options: List<MediaOption>) = MediaCapabilities("video", options)
        fun fromRegistry(fields: RegistryFields) = MediaCapabilities("registry", emptyList(), registry = fields)
        fun parse(raw: String, target: MediaTarget) = parse(raw, target.video, target)
        fun parse(raw: String, video: Boolean) = parse(raw, video, null)
        private fun parse(raw: String, video: Boolean, target: MediaTarget?): MediaCapabilities {
            require(raw.length <= 32768)
            val obj = MessagesRequest.jsonObject(raw, 4, rejectDuplicateKeys = true)
            val source = obj.get("source") as String
            require(source.length <= 1024 && URI(source).let { it.scheme == "https" && !it.host.isNullOrBlank() && it.userInfo == null })
            if (target != null) require(MediaSourceSyntax.safeSource(source))
            if (obj.has("parameters")) {
                val rules = MediaCapabilityRules.read(obj, video, target?.hasImage == true)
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
                require(row.opt("ratio") != "")
                val follow = row.opt("ratio") == MediaOption.FOLLOW_IMAGE
                require(!follow || target?.hasImage == true)
                MediaOption.read(row, video, follow)
            }.distinct()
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
