package app.daiyu.android.model.generation

import app.daiyu.android.model.MessagesRequest
import org.json.JSONObject

/** The registry is an inventory, not a routing table. No URL, code or arbitrary field survives parsing. */
internal class MediaRegistryIndex private constructor(private val entries: List<Entry>) {
    internal class Entry(val id: String, val category: String, val aliases: Set<String>, val fields: RegistryFields?)
    val counts = entries.groupingBy { it.category }.eachCount()
    fun selectableIds(mode: String) = entries.filter { it.category == mode && it.fields != null }.map { it.id }
    fun find(t: MediaTarget): Entry {
        val mode = when {
            t.video && t.hasImage -> "image-to-video"
            t.video -> "text-to-video"
            t.hasImage -> "image-to-image"
            else -> "text-to-image"
        }
        fun byId(id: String): Entry? {
            val exact = entries.firstOrNull { it.id == id } ?: return null
            if (exact.category != mode) throw MediaLookupFailure("模型接口与${mediaInputMode(t.video,t.hasImage)}模式不符")
            return exact
        }
        fun byAlias(key: String): Entry? {
            if (key.isEmpty()) return null
            var match: Entry? = null
            for (entry in entries) {
                if (entry.category != mode || key !in entry.aliases) continue
                if (match != null) throw MediaLookupFailure("有多个同名接口，无法确定型号")
                match = entry
            }
            return match
        }

        // Only the inventory sees these keys. Never rewrite the service ID, request or cache key.
        val model = t.model.removePrefix("models/")
        byId(model)?.let { return it }
        byAlias(normalize(model, mode))?.let { return it }
        val clean = withoutNotes(model, mode).removePrefix("models/")
        val untagged = channel.replace(clean, " ").trim(' ', '-', '_', '/')
        for (candidate in linkedSetOf(clean, untagged)) {
            if (candidate == model || candidate.isEmpty()) continue
            byId(candidate)?.let { return it }
            byAlias(normalize(candidate, mode))?.let { return it }
        }
        val key = normalize(untagged, mode)

        // Allow one relay/namespace word before a complete, versioned registry alias.
        // Never drop a trailing token: an unknown version/variant must not become the base model.
        val prefix = key.substringBefore('-')
        val core = key.substringAfter('-', "")
        if (prefix.matches(namespace) && prefix !in qualifiers && core.isNotEmpty() && core.first() in 'a'..'z' &&
            core.any { it in '0'..'9' } && entries.none { it.category == mode && prefix in it.aliases }) {
            byAlias(core)?.let { return it }
        }
        throw MediaLookupFailure("未收录该型号的${mediaInputMode(t.video,t.hasImage)}参数")
    }

    companion object {
        private val modes = mapOf("text-to-image" to "t2i", "image-to-image" to "i2i",
            "text-to-video" to "t2v", "image-to-video" to "i2v")
        private val split = Regex("[ /_.-]+")
        private val valid = Regex("[A-Za-z0-9][A-Za-z0-9 /_.-]{1,199}")
        private val namespace = Regex("[a-z]{2,40}")
        private val qualifiers = setOf("pro", "fast", "turbo", "max", "lite", "ultra", "mini", "plus", "standard", "v")
        private val chineseModes = mapOf("文生图" to "t2i", "图生图" to "i2i", "文生视频" to "t2v", "图生视频" to "i2v")
        private val brackets = Regex("""[\[\]()（）【】]""")
        private val variantNote = Regex("专业版|标准版|极速版|快速版|轻量版|增强版|基础版|精简版|参考图|首尾帧")
        private val han = Regex("[一-鿿]+")
        private val price = Regex(
            """(?i)(?:^|[ _/-])(?:[¥￥${'$'}] *[0-9]+(?:\.[0-9]+)?|[0-9]+(?:\.[0-9]+)? *(?:元|块|积分|USD|CNY))(?: *(?:/|每) *每?(?:次|秒|张|条|个|call|s))?(?=${'$'}|[ _/-]|[一-鿿])"""
        )
        private val channel = Regex("""(?i)(?:^|[ _/-])(?:official|relay|channel|api|vip)(?=${'$'}|[ _/-])""")

        private fun withoutNotes(model: String, mode: String): String {
            if (model.length !in 2..512 || ".." in model || "//" in model || model.any { it.isISOControl() }) return ""
            if (variantNote.containsMatchIn(model)) return ""
            if (chineseModes.any { (label, code) -> label in model && code != modes[mode] }) return ""
            // Brackets are boundaries, not a license to erase [Pro], (1.5) or an input mode.
            val priced = price.replace(brackets.replace(model, " "), " ")
            return han.replace(priced, " ").trim(' ', '-', '_', '/')
        }

        // Match a complete ID or title. Preserve numeric boundaries (1.5 != 15), variants and qualifiers.
        private fun normalize(text: String, mode: String): String {
            if (!valid.matches(text)) return ""
            if ("//" in text || ".." in text) return ""
            val tokens = text.lowercase().split(split).toMutableList()
            val suffix = mode.split('-')
            if (tokens.takeLast(3) == suffix) repeat(3) { tokens.removeAt(tokens.lastIndex) }
            else if (tokens.lastOrNull() == modes[mode]) tokens.removeAt(tokens.lastIndex)
            if (tokens.isEmpty() || tokens.any { it.isEmpty() } || tokens.last() in modes.values) return ""
            return tokens.joinToString("-") { if (it.length > 1 && it.first() == 'v' && it.drop(1).all(Char::isDigit)) it.drop(1) else it }
        }
        fun parse(raw: String): MediaRegistryIndex {
            require(raw.length in 1..16_777_216)
            val root = MessagesRequest.jsonObject(raw, 16, rejectDuplicateKeys = true)
            val rows = root.getJSONArray("models")
            require(root.get("version") == 1 && rows.length() in 1..12000 && root.get("model_count") == rows.length())
            val seen = hashSetOf<String>()
            val entries = ArrayList<Entry>()
            var live = 0
            for (n in 0 until rows.length()) {
                val row = rows.getJSONObject(n)
                val id = row.get("endpoint_id") as String
                require(id.length in 1..256 && seen.add(id))
                if (row.has("deprecated")) {
                    require(row.get("deprecated") is Boolean)
                    if (row.getBoolean("deprecated")) continue
                }
                live++
                val category = row.opt("category") as? String ?: continue
                if (category !in modes) continue
                val title = row.opt("title") as? String ?: ""
                val aliases = listOf(id, id.substringAfter('/'), title).map { normalize(it, category) }.filter { it.isNotEmpty() }.toSet()
                val inputs = row.getJSONArray("inputs")
                require(inputs.length() <= 256)
                val fields = LinkedHashMap<String,JSONObject>()
                for (i in 0 until inputs.length()) {
                    val f = inputs.getJSONObject(i)
                    val name = f.get("name") as String
                    require(name.length in 1..128 && fields.put(name, f) == null)
                }
                entries.add(Entry(id, category, aliases, RegistryFields.read(fields, category.endsWith("video"))))
            }
            require(root.get("live_model_count") == live && root.get("deprecated_model_count") == rows.length() - live)
            require(entries.any { it.fields != null })
            return MediaRegistryIndex(entries)
        }
    }
}

internal class RegistryFields private constructor(val axes: MediaAxes, val tiers: Map<String,String>,
    val durations: Map<Int,Any>, val sizeCodes: Map<String,String>) {
    companion object {
        private val ratio = Regex("[1-9][0-9]{0,2}:[1-9][0-9]{0,2}")
        private val tier = Regex("[1-9][0-9]{1,3}[pP]|[1-9][0-9]?(?:[.][0-9])?[kK]")
        private val seconds = Regex("[1-9][0-9]{0,2}s?")
        private fun values(f: JSONObject?): List<Any> {
            if (f == null || f.opt("type") != "enum" || f.opt("is_list") == true) return emptyList()
            val items = f.optJSONArray("enum") ?: return emptyList()
            if (items.length() !in 1..256) return emptyList()
            return List(items.length()) { items.get(it) }
        }
        fun read(fields: Map<String,JSONObject>, video: Boolean): RegistryFields? {
            val ratios = values(fields["aspect_ratio"]).filterIsInstance<String>().filter {
                it.matches(ratio) && it.substringBefore(':').toDouble() / it.substringAfter(':').toDouble() in 0.1..10.0
            }.distinct()
            if (ratios.size > 32) return null
            val tiers = linkedMapOf<String,String>()
            for (v in values(fields["resolution"]).filterIsInstance<String>().filter(tier::matches)) {
                if (tiers.put(v.replace('k','K').replace('P','p'), v) != null) return null
            }
            // Named presets have a geometry but not a guaranteed number of pixels. Keep the exact code.
            val sizes = linkedMapOf<String,String>()
            if (!video && tiers.isEmpty() && ratios.isEmpty()) {
                for (v in values(fields["image_size"]).filterIsInstance<String>()) {
                    val label = ImagePreset.parse(v)?.label ?: MediaOption.fixedImageSize(v)?.resolution ?: continue
                    if (sizes.put(label,v) != null) return null
                }
            }
            val times = linkedMapOf<Int,Any>()
            if (video) {
                val f = fields["duration"] ?: return null
                if (f.opt("is_list") == true) return null
                if (f.opt("type") == "integer" && f.isNull("enum")) {
                    val lo = f.opt("min") as? Int ?: return null
                    val hi = f.opt("max") as? Int ?: return null
                    if (lo !in 1..120 || hi !in lo..120) return null
                    for (second in lo..hi) times[second] = second
                } else for (v in values(f)) {
                    if (v !is String && v !is Int || !v.toString().matches(seconds)) continue
                    val s = v.toString().removeSuffix("s").toInt()
                    if (s in 1..120 && times.put(s,v) != null) return null
                }
                if (times.isEmpty()) return null
            }
            if (tiers.size > 32 || sizes.size > 32 || (!video && ratios.isEmpty() && tiers.isEmpty() && sizes.isEmpty())) return null
            return RegistryFields(MediaAxes(ratios, (tiers.keys + sizes.keys).toList(), times.keys.sorted()), tiers, times, sizes)
        }
    }
}
