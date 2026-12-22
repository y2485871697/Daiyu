package app.daiyu.android.model.generation

import app.daiyu.android.model.ProviderProtocol
import app.daiyu.android.storage.ModelSettings

/** A registry identifier determines the available controls only, never the transport. */
internal class MediaRegistryWire(val fields: RegistryFields, private val service: MediaServiceFields.Contract?) {
    fun current(settings: ModelSettings) = MediaServiceFields.lookup(settings) === service
    fun placement(t: MediaTarget, o: MediaOption, settings: ModelSettings): MediaPlacement {
        require(settings.model == t.model && fields.choice(o.ratio,o.resolution,o.duration) == o)
        val values = linkedMapOf<String,Any>()
        if (service != null) {
            require(service.fields.isNotEmpty())
            val paths = service.fields
            fun put(value: Any, vararg names: String) {
                val field = names.mapNotNull { paths[it] }.single()
                require(!field.path.startsWith(if (t.video) "image_config." else "video_config."))
                values[field.path] = field.encode(value)
            }
            // Encode pixel dimensions only on a declared size transport, with exact integer geometry.
            val ratioFields = arrayOf("ratio", "aspect_ratio", "aspectRatio")
            val preset = o.preset
            if (preset != null) {
                val destinations = listOf("image_size" in paths, ratioFields.any(paths::containsKey),
                    "size" in paths, "width" in paths || "height" in paths)
                require(destinations.count { it } == 1)
            }
            val pixels = if (preset != null && ("size" in paths || "width" in paths || "height" in paths)) {
                val choices = paths["size"]?.values.orEmpty()
                if (choices.isEmpty()) preset.canvas() else choices.filterIsInstance<String>().single { value ->
                    MediaOption.fixedImageSize(value) != null &&
                        value.substringBefore('x').toInt() * preset.height == value.substringAfter('x').toInt() * preset.width
                }
            } else if (o.ratio.isNotEmpty() && o.resolution.endsWith('p') &&
                listOf("ratio", "aspect_ratio", "aspectRatio", "resolution", "imageSize").none(paths::containsKey)) {
                val (a,b) = o.ratio.split(':').map(String::toInt)
                val lines = o.resolution.dropLast(1).toInt()
                val base = minOf(a,b)
                require(lines * maxOf(a,b) % base == 0)
                "${a * lines / base}x${b * lines / base}"
            } else null
            if (pixels != null) {
                if ("size" in paths) put(pixels,"size") else {
                    put(pixels.substringBefore('x').toInt(),"width")
                    put(pixels.substringAfter('x').toInt(),"height")
                }
            } else {
                if (o.ratio.isNotEmpty()) put(o.ratio,"ratio","aspect_ratio","aspectRatio")
                if (o.resolution.isNotEmpty()) {
                    val code = fields.sizeCodes[o.resolution]
                    when {
                        code == null -> put(fields.tiers.getValue(o.resolution), "resolution", "imageSize")
                        "image_size" in paths -> put(code,"image_size")
                        preset != null -> put(preset.ratio, *ratioFields)
                        o.size != null && "size" in paths -> put(o.size,"size")
                        o.size != null -> {
                            put(o.size.substringBefore('x').toInt(),"width")
                            put(o.size.substringAfter('x').toInt(),"height")
                        }
                        else -> error("no equivalent preset")
                    }
                }
            }
            o.duration?.let { put(it,"duration","duration_seconds","durationSeconds","seconds") }
        } else if (settings.protocol == ProviderProtocol.GEMINI && !t.video) {
            require(fields.sizeCodes.isEmpty())
            if (o.ratio.isNotEmpty()) values["generationConfig.imageConfig.aspectRatio"] = o.ratio
            if (o.resolution.isNotEmpty()) {
                require(o.resolution.endsWith('K'))
                values["generationConfig.imageConfig.imageSize"] = o.resolution
            }
        } else if (settings.protocol in setOf(ProviderProtocol.CHAT_COMPLETIONS, ProviderProtocol.RESPONSES) &&
            settings.responsesPath.isEmpty()) {
            // Responses consumes a pixel canvas on its sole image tool. Do not send a second,
            // competing top-level size. Other transports retain the original inventory code.
            if (!t.video && settings.protocol == ProviderProtocol.RESPONSES && o.resolution in fields.sizeCodes) {
                require(o.ratio.isEmpty())
                val canvas = o.size ?: requireNotNull(o.preset).canvas()
                return MediaPlacement(emptyMap(), "图片工具尺寸 ${canvas.replace('x', '×')}，中转兼容性未验证", true, toolSize = canvas)
            }
            if (o.ratio.isNotEmpty()) values["aspect_ratio"] = o.ratio
            fields.tiers[o.resolution]?.let { values["resolution"] = it }
            fields.sizeCodes[o.resolution]?.let { values["image_size"] = it }
            o.duration?.let { values["duration"] = fields.durations.getValue(it) }
            require(values.isNotEmpty())
            return MediaPlacement(values, "按模型字段发送，中转兼容性未验证", true)
        } else error("unconfirmed media extension")
        require(values.isNotEmpty())
        return MediaPlacement(values, "已按当前协议组装，实际效果以生成结果为准", true)
    }
}

internal fun RegistryFields.choice(ratio: String?, resolution: String?, duration: Int?): MediaOption? {
    if (axes.ratios.isNotEmpty() && ratio !in axes.ratios || axes.ratios.isEmpty() && !ratio.isNullOrEmpty()) return null
    if (axes.resolutions.isNotEmpty() && resolution !in axes.resolutions || axes.resolutions.isEmpty() && !resolution.isNullOrEmpty()) return null
    if (durations.isEmpty() && duration != null || durations.isNotEmpty() && duration !in durations) return null
    val code = sizeCodes[resolution]
    val preset = code?.let { ImagePreset.parse(it) }
    return MediaOption(ratio.orEmpty(), resolution.orEmpty(), duration, if (preset == null) code else null, preset)
}
