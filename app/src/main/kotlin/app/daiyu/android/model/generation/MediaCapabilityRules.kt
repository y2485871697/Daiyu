package app.daiyu.android.model.generation

import app.daiyu.android.diagnostics.RuntimeDiagnostics.Code
import org.json.JSONObject

/** An inventory is descriptive only. Only an explicitly allowed group can release an option. */
internal data class MediaAxes(
    val ratios: List<String>, val resolutions: List<String>, val durations: List<Int>,
) {
    fun matches(ratio: String?, resolution: String?, duration: Int?) =
        (ratio == null || ratio.isEmpty() && ratios.isEmpty() || ratio in ratios) && (resolution == null || resolution in resolutions) &&
            (duration == null || duration in durations)
}

internal data class MediaGroup(val axes: MediaAxes, val size: String? = null) {
    fun overlaps(other: MediaGroup) = (axes.ratios.isEmpty() && other.axes.ratios.isEmpty() || axes.ratios.any { it in other.axes.ratios }) &&
        axes.resolutions.any { it in other.axes.resolutions } &&
        (axes.durations.isEmpty() || axes.durations.any { it in other.axes.durations })
}

internal data class MediaCapabilityRules(
    val parameters: MediaAxes, val allowed: List<MediaGroup>, val defaultHint: String?,
    // Preserve the bounded, validated schema rather than serializing a product of all axes.
    val encoded: String,
) {
    companion object {
        private val ratioPattern = Regex("[1-9][0-9]{0,3}:[1-9][0-9]{0,3}")
        private val tier = Regex("[1-9][0-9]?(?:\\.[0-9])?K|[1-9][0-9]{1,4}p")
        private val pixels = Regex("[1-9][0-9]{1,4}x[1-9][0-9]{1,4}")

        // One grammar for instructions, validation and redacted diagnostics. This says
        // nothing about bounds, availability or the original wire spelling.
        val resolutionSyntax = Regex("(?:${tier.pattern}|${pixels.pattern})")

        // Casing guidance only. Never normalize submitted values or silently infer a publisher code.
        private val spelling = Regex("""(?<![a-zA-Z0-9_.+-])([1-9][0-9]{0,4}(?:\.[0-9])?)([pPKk])(?![a-zA-Z0-9_+-]|\.[a-zA-Z0-9])""")
        fun tierSpellings(text: String, cutLeft: Boolean = false, cutRight: Boolean = false,
            includeCanonical: Boolean = false): Map<String,String> {
            val codes = linkedMapOf<String, String>()
            val ambiguous = mutableSetOf<String>()
            for (hit in spelling.findAll(text)) {
                // A cut could leave the tail of a larger number or the prefix of a label.
                // Even a trailing period could continue into a version in the next slice.
                if (cutLeft && hit.range.first == 0) continue
                if (cutRight && (hit.range.last == text.lastIndex ||
                    hit.range.last == text.lastIndex - 1 && text.last() == '.')) continue
                val display = hit.groupValues[1] + if (hit.groupValues[2].equals("p",true)) "p" else "K"
                if (!tier.matches(display)) continue
                if (codes.size >= 32 && display !in codes) return emptyMap()
                if (codes.getOrPut(display) { hit.value } != hit.value) ambiguous.add(display)
            }
            return codes.filter { (key,value) -> (includeCanonical || key != value) && key !in ambiguous }
        }

        private fun JSONObject.only(vararg fields: String) {
            require(keys().asSequence().all { it in fields })
        }

        private inline fun <T> JSONObject.values(key: String, read: (Any) -> T): List<T> {
            if (!has(key)) return emptyList()
            val array = getJSONArray(key)
            require(array.length() in 1..120)
            return List(array.length()) { read(array.get(it)) }.also { require(it.distinct().size == it.size) }
        }

        private fun seconds(value: Any) = (value as Int).also { require(it in 1..120) }

        private fun axes(obj: JSONObject, video: Boolean, hasImage: Boolean, group: Boolean): MediaAxes {
            if (group) obj.only("ratios", "resolutions", "durations", "durationRange", "size")
            else obj.only("ratios", "resolutions", "durations", "durationRange")
            require(obj.length() > 0)
            val ratios = obj.values("ratios") { value ->
                val ratio = value as String
                if (ratio == MediaOption.FOLLOW_IMAGE) {
                    if (!hasImage) throw MediaLookupFailure("未附图片，不能使用“跟随原图”作为画面比例", Code.LOOKUP_OPTIONS)
                } else {
                    require(ratioPattern.matches(ratio))
                    val (w, h) = ratio.split(':').map(String::toDouble)
                    require(w / h in 0.1..10.0)
                }
                ratio
            }
            val resolutions = obj.values("resolutions") { value ->
                val res = value as String
                require(resolutionSyntax.matches(res))
                if (pixels.matches(res)) {
                    val (x, y) = res.split('x').map(String::toLong)
                    require(x * y <= 128_000_000 && x.toDouble() / y in 0.1..10.0)
                }
                res
            }
            require(video || (!obj.has("durations") && !obj.has("durationRange")))
            val durations = if (obj.has("durationRange")) {
                require(!obj.has("durations"))
                val range = obj.getJSONObject("durationRange")
                range.only("min", "max", "step")
                val min = seconds(range.get("min"))
                val max = seconds(range.get("max"))
                val step = seconds(range.get("step"))
                require(min <= max && (max - min) % step == 0)
                (min..max step step).toList()
            } else obj.values("durations", ::seconds)
            if (group) require((ratios.isNotEmpty() || hasImage && resolutions.all(tier::matches)) && resolutions.isNotEmpty() && video == durations.isNotEmpty())
            return MediaAxes(ratios, resolutions, durations)
        }

        fun read(obj: JSONObject, video: Boolean, image: Boolean): MediaCapabilityRules {
            obj.only("source", "parameters", "allow", "defaults")
            val inventory = axes(obj.getJSONObject("parameters"), video, image, false)
            if (inventory.ratios == listOf(MediaOption.FOLLOW_IMAGE) && inventory.resolutions.any(pixels::matches))
                throw MediaLookupFailure("跟随原图时不能指定固定像素尺寸", Code.LOOKUP_OPTIONS)
            val groups = mutableListOf<MediaGroup>()
            var pairs = 0
            if (obj.has("allow")) {
                val list = obj.getJSONArray("allow")
                require(list.length() in 1..120)
                for (index in 0 until list.length()) {
                    val row = list.getJSONObject(index)
                    val set = axes(row, video, image, true)
                    require(inventory.ratios.isEmpty() == set.ratios.isEmpty())
                    require(inventory.ratios.containsAll(set.ratios) && inventory.resolutions.containsAll(set.resolutions) &&
                        inventory.durations.containsAll(set.durations))
                    val size = if (row.has("size")) row.get("size") as String else null
                    if (size != null) require(pixels.matches(size) && set.ratios.size == 1 && set.resolutions.size == 1)
                    val group = MediaGroup(set, size)
                    require(groups.none { it.overlaps(group) })
                    pairs += set.ratios.size * set.resolutions.size
                    require(pairs <= 4096)
                    // A fixed pixel value must agree with every permitted ratio, never infer a new ratio.
                    for (r in set.ratios) for (res in set.resolutions) {
                        if (r == MediaOption.FOLLOW_IMAGE && (size != null || !tier.matches(res)))
                            throw MediaLookupFailure("跟随原图时不能指定固定像素尺寸", Code.LOOKUP_OPTIONS)
                        if (size != null || pixels.matches(res)) {
                            if (pixels.matches(res)) require(size == null || size == res)
                            MediaOption.read(MediaOption(r, res, set.durations.firstOrNull(), size).encode(), video)
                        }
                    }
                    groups.add(group)
                }
            }
            val hint = if (obj.has("defaults")) {
                val defaults = obj.getJSONObject("defaults")
                defaults.only("ratio", "resolution", "duration")
                require(defaults.length() > 0)
                val r = if (defaults.has("ratio")) defaults.get("ratio") as String else null
                val res = if (defaults.has("resolution")) defaults.get("resolution") as String else null
                val d = if (defaults.has("duration")) seconds(defaults.get("duration")) else null
                require(inventory.matches(r, res, d))
                listOfNotNull(r, res, d?.let { "$it 秒" }).joinToString(" · ")
            } else null
            return MediaCapabilityRules(inventory, groups, hint, obj.toString())
        }
    }
}
