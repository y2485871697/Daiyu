package app.daiyu.android.model.generation

import app.daiyu.android.model.MessagesRequest
import org.json.JSONArray
import org.json.JSONObject

/** Vertical request tables describe the inventory. Only complete typed request examples
 * establish combinations. Neither a default, a response nor adjacent rows establish one. */
internal object MediaFieldTable {
    private val ratios = Regex("[0-9]+:[0-9]+")
    private val tiers = Regex("[0-9]+(?:[.][0-9]+)?K|[0-9]+p")
    private val seconds = Regex("(?i)duration|seconds|时长|秒")
    // Match field tokens (including camelCase), not substrings in unrelated names.
    private val wordBreak = Regex("(?<=[a-z0-9])(?=[A-Z])")
    private val aspect = Regex("(?i)(?<![a-z])(?:aspect(?:ratio)?|ratio)(?![a-z])|画幅|比例")
    private val heading = Regex("""(?im)^#{1,6}[ \t]+(?:request (?:body|parameters)|请求体|请求参数)\s*$""")
    private val sample = Regex("""(?im)^#{1,6}[ \t]+(?:request example|请求示例)""")
    private val statement = Regex("""(?m)^[ \t]*(?:--data(?:-raw)?\s+['"]?)?\{""")
    fun read(t: MediaTarget, page: MediaPublicGuide): MediaLookupEvidence? = try {
        parse(t,page)
    } catch (_: Exception) { null }

    private fun parse(t: MediaTarget, page: MediaPublicGuide): MediaLookupEvidence? {
        val start = heading.findAll(page.excerpt).singleOrNull() ?: return null
        val body = page.excerpt.drop(start.range.last+1)
        val split = sample.find(body) ?: return null
        val lines = body.take(split.range.first).lineSequence().map { line ->
            line.trim().trim('|').replace("`", "").split('|').map(String::trim)
        }.toList()
        val header = lines.indices.singleOrNull { i -> lines[i].any { it.lowercase() in setOf("enum","allowed values","枚举","可选值") } } ?: return null
        val labels = lines[header].map { it.lowercase() }
        val path = labels.indexOfFirst { it in setOf("field path","field","parameter","name","字段名","字段","参数名") }
        val type = labels.indexOfFirst { it in setOf("type","类型") }
        val enumeration = labels.indexOfFirst { it in setOf("enum","allowed values","枚举","可选值") }
        val default = labels.indexOfFirst { it in setOf("default","默认值") }
        require(path >= 0 && type >= 0)
        val fields = linkedMapOf<String,PublisherField>()
        val inventory = JSONObject()
        val defaults = JSONObject()
        for (row in lines.drop(header+1).takeWhile { it.size > 1 }) {
            require(row.size == labels.size)
            val values = row[enumeration].split(',', '、','，').map(String::trim)
            val role = when {
                values.any(ratios::matches) -> "ratio"
                values.any(tiers::matches) -> "resolution"
                t.video && values.all { it.toIntOrNull() != null } && seconds.containsMatchIn(row.joinToString(" ")) -> "duration"
                else -> continue
            }
            val scalar = when (row[type].lowercase()) {
                "string", "字符串" -> "string"
                "int", "integer", "整数" -> "integer"
                else -> return null
            }
            require(fields.put(role,PublisherField(row[path],scalar)) == null)
            val axis = when (role) {
                "ratio" -> JSONArray(values.filter(ratios::matches))
                "resolution" -> JSONArray(values.filter(tiers::matches))
                else -> JSONArray(values.map(String::toInt))
            }
            inventory.put(role+"s",axis)
            if (default >= 0) for (i in 0 until axis.length()) {
                if (row[default] == axis.get(i).toString()) defaults.put(role,axis.get(i))
            }
        }
        if ("resolution" !in fields || t.video != ("duration" in fields)) return null
        if ("ratio" !in fields && (!t.hasImage || lines.any { it.size > 1 && it.size > path &&
                aspect.containsMatchIn(it[path].replace(wordBreak, " ")) })) return null
        val shape = PublisherShape(fields)
        val allow = JSONArray()
        val seen = mutableSetOf<String>()
        for (example in examples(body.drop(split.range.last+1))) {
            val group = JSONObject()
            for ((role,field) in fields) {
                var node: Any? = example
                for (segment in field.path.split('.')) node = (node as? JSONObject)?.opt(segment)
                if (field.type == "integer" && node !is Int || field.type == "string" && node !is String) return null
                val value = if (role == "duration") node.toString().toInt() else node
                group.put(role+"s",JSONArray().put(value))
            }
            if (seen.add(group.toString())) allow.put(group)
        }
        if (allow.length() == 0) return null
        val root = JSONObject().put("source",page.source).put("parameters",inventory).put("allow",allow)
        if (defaults.length() > 0) root.put("defaults",defaults)
        val caps = MediaCapabilities.parse(root.toString(),t)
        return MediaLookupEvidence(t,caps,false,document=true,publisher=shape)
    }

    private fun examples(text: String): List<JSONObject> {
        val result = mutableListOf<JSONObject>()
        var pos = 0
        while (pos < text.length && result.size < 32) {
            val start = statement.find(text,pos)?.range?.last ?: break
            pos = start
            var depth = 0
            var quoted = false
            var escaped = false
            do {
                val c = text[pos++]
                if (escaped) escaped = false
                else if (quoted && c == '\\') escaped = true
                else if (c == '"') quoted = !quoted
                else if (!quoted && c == '{') depth++
                else if (!quoted && c == '}') depth--
            } while (depth > 0 && pos < text.length)
            result += MessagesRequest.jsonObject(text.substring(start,pos),12,true)
        }
        return result
    }
}
