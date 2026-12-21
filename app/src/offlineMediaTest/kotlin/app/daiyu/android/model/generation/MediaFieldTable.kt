package app.daiyu.android.model.generation

import app.daiyu.android.model.MessagesRequest
import org.json.JSONArray
import org.json.JSONObject

/** A complete example proves field placement. A typed, independently configurable request
 * object can expose more than the example. Flat inventories and defaults cannot. */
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
        val rows = lines.drop(header+1).takeWhile { it.size > 1 }
        val required = labels.indexOfFirst { it in setOf("required", "必填", "是否必填") }
        val optional = setOf("no", "false", "否", "可选")
        var independent = required >= 0 && labels.distinct().size == labels.size
        for (row in rows) {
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
            // A partially recognized enum or a conditional/required control is not independent.
            independent = independent && row[required].lowercase() in optional &&
                values.all { value -> when (role) {
                    "ratio" -> ratios.matches(value) || value == "adaptive"
                    "resolution" -> tiers.matches(value)
                    else -> value.toIntOrNull()?.toString() == value
                } }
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
        // Validate every example against the enum BEFORE considering the larger group.
        val examplesOnly = MediaCapabilities.parse(root.toString(),t)
        val parent = fields.values.map { it.path.substringBeforeLast('.', "") }.distinct().singleOrNull()
        val container = rows.singleOrNull { it[path] == parent }
        val controls = fields.values.map { it.path }.toSet()
        val expand = independent && !parent.isNullOrEmpty() && container != null &&
            container[type].lowercase() in setOf("object", "对象") && container[required].lowercase() in optional &&
            rows.count { it[path] in controls } == fields.size &&
            !coupled(body.take(split.range.first), fields)
        val caps = if (expand) {
            root.put("allow", JSONArray().put(inventory))
            MediaCapabilities.parse(root.toString(),t)
        } else examplesOnly
        return MediaLookupEvidence(t,caps,false,document=true,publisher=shape)
    }

    // A field note tying two controls together, a second table or an explicit limitation
    // invalidates the independent-object interpretation. Keep only the verified examples.
    private val limit = Regex("""(?i)\b(?:combinations?|compatibility|incompatible|mutually exclusive|requires?|depends? on|limited to|restricted to|only supports?|supports? only|only available|only for|only with|only when|only at|only if|exclusive to|not available|not allowed|only valid|cannot exceed|cannot be combined|not supported|maximum|minimum|up to|at most|at least)\b|组合|搭配|互斥|仅支持|只支持|不支持|不得|不能|上限|下限|限制|必须|依赖|最多|最少""")
    private val resolutionNote = Regex("""(?i)resolution|分辨率|\b\d+(?:\.\d+)?(?:p|k)\b""")
    private val durationNote = Regex("""(?i)duration|seconds?|时长|\d+\s*(?:s\b|秒)""")
    private val aspectNote = Regex("""(?i)(?<![a-z])ratio|画幅|比例|\d+:\d+""")
    private val explicitValue = Regex("""\d+(?:p\b|:\d+|\s*seconds?)""")
    private fun coupled(request: String, fields: Map<String, PublisherField>): Boolean {
        val kinds = mapOf("ratio" to aspectNote, "resolution" to resolutionNote, "duration" to durationNote)
        var tableEnded = false
        var inTable = false
        for (line in request.lineSequence()) {
            val cells = line.trim().trim('|').replace("`", "").split('|').map(String::trim)
            if (cells.size > 1) {
                if (tableEnded) return true
                inTable = true
                // Container descriptions list the names of their children, not their constraints.
                if (cells.any { it.lowercase() in setOf("object", "对象") } && !limit.containsMatchIn(line) &&
                    !explicitValue.containsMatchIn(line)) continue
            } else if (inTable) tableEnded = true
            val roles = kinds.count { (role, pattern) -> pattern.containsMatchIn(line) ||
                fields[role]?.let { line.contains(it.path) } == true }
            if (roles > 1 || roles > 0 && limit.containsMatchIn(line) ||
                line.contains("combination", true) || "组合" in line || "搭配" in line) return true
        }
        return false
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
