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
            val pixels = if (o.ratio.isNotEmpty() && o.resolution.endsWith('p') &&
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
            // No advertised schema. Pass only the exact typed inputs actually declared by the
            // matched endpoint. Never reinterpret these as a guarantee about the relay.
            // Only explicit pixel choices are sizes on the Responses tool. A named preset
            // is not a pixel promise; keep its typed extension just like other relay fields.
            if (!t.video && settings.protocol == ProviderProtocol.RESPONSES && o.size != null) {
                require(fields.sizeCodes[o.resolution] == o.size && o.ratio.isEmpty())
                return MediaPlacement(emptyMap(), "按模型字段发送，中转兼容性未验证", true, toolSize = o.size)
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
    val pixel = sizeCodes[resolution]?.takeIf { MediaOption.fixedImageSize(it) != null }
    return MediaOption(ratio.orEmpty(), resolution.orEmpty(), duration, pixel)
}
