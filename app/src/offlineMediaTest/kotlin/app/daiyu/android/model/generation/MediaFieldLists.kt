package app.daiyu.android.model.generation

/** A type shared by several models can list more literals than any one of them
 * supports. Require two independent witnesses under ONE typed request field:
 * a positive, unqualified list and its individual string alternatives. Neither
 * a type preview, a numeric bound nor free prose supplies an option by itself. */
internal object MediaFieldLists {
    private val heading = Regex("""^ {0,3}#{1,6}\s+(.+)$""")
    private val request = Regex("""(?i)(?:request(?: body| parameters| fields)?|body parameters|请求(?:体|参数|字段))[:：]?""")
    private val item = Regex("""^[-*+] +`?([A-Za-z][\w.-]{0,95})`? *: *(.*)$""")
    private val stringType = Regex("""(?i)^`?(?:(?:optional|required) +)?(?:string\b|字符串)""")
    private val qualified = Regex("""(?i)\b(?:if|when|unless|only|except|excluding|unsupported|not|cannot|unavailable|forbidden|restricted|deprecated|disabled|excepted|instead|legacy)\b|不支持|仅限|禁止|不可|除外|仅适用|仅支持|已弃用|不适用|不包括""")
    private val label = Regex("""(?i)^(?:(?:use|choose|select) +)?(?:`[a-z_][\w-]{0,31}`(?: +\(default\))? +or +)?(?:a +)?(?:standard sizes?|(?:supported|allowed|valid) (?:values|sizes)|标准尺寸|支持的尺寸|可选值) *(?:such as |are |include |[:：=] *|包括|例如)""")
    private val separator = Regex("""(?i)\s*+(?:[,，、|] *+(?:or +)?|or +|或) *+""")
    private val literal = Regex("""^[-*+] +`?"([\w.:/-]{1,128})"`?$""")
    private val option = Regex("""(?:`([\w.:-]{1,32})`|"([\w.:-]{1,32})"|([\w.:-]{1,32}))""")

    private val typeRow = Regex("""(?i)^[-*+] +`?(?:string|null|字符串|"[\w.:/-]{1,128}"(?: +or +(?:"[\w.:/-]{1,128}"|\d{1,3} more)){1,120})`?$""")
    private val custom = Regex("""(?i)\bcustom (?:sizes?|dimensions?|resolutions?)\b|自定义(?:尺寸|分辨率)""")
    private val limit = Regex("""(?i)^(?:[-*+] +)?(?:the |each |both |total |maximum |minimum |max |min ){0,3}(?:width|height|aspect ratio|pixels?|edges?|sides?|longer|shorter|longest|shortest|dimensions?|宽|高|长宽比|像素|总像素|长边|短边)""")

    // An indented literal in prose or in a response isn't a model selector. Require
    // a separate peer declaration and exact model membership under that peer.
    private fun named(lines: List<String>, start: Int, end: Int, index: Int, model: String): Boolean {
        var peer = false
        for (i in start+1 until end) {
            val line = lines[i]
            if (line.isBlank()) continue
            if (!line.startsWith(' ')) {
                val type = item.matchEntire(line)?.groupValues?.get(2)
                peer = i != index && type != null && stringType.containsMatchIn(type) && !qualified.containsMatchIn(type)
            } else if (peer && '\t' !in line && line.indexOfFirst { it != ' ' } in 2..8 &&
                literal.matchEntire(line.trim())?.groupValues?.get(1) == model) return true
        }
        return false
    }

    // null: no nested declaration, so the independent flat-list grammar can be tried.
    // empty: a structured declaration failed; do not reinterpret just its first line.
    fun read(body: String, field: PublisherField, model: String, value: Regex): Set<String>? {
        if (field.type != "string" || body.length > 24000) return emptySet()
        val lines = body.lines()
        val occurrences = lines.indices.filter { i ->
            item.matchEntire(lines[i])?.groupValues?.get(1) == field.path
        }
        if (occurrences.isEmpty()) return null
        val index = occurrences.singleOrNull() ?: return emptySet()
        val next = (index+1 until lines.size).firstOrNull {
            val line = lines[it]
            line.isNotBlank() && (!line.startsWith(' ') || heading.matches(line))
        } ?: lines.size
        if ((index+1 until next).none { lines[it].isNotBlank() }) return null
        val type = item.matchEntire(lines[index])!!.groupValues[2]
        if (!stringType.containsMatchIn(type) || qualified.containsMatchIn(type)) return emptySet()
        val start = (index-1 downTo 0).firstOrNull { heading.matches(lines[it]) } ?: return emptySet()
        if (!request.matches(heading.matchEntire(lines[start])!!.groupValues[1].trim())) return emptySet()
        // A document clipped mid-list has no closing peer or following heading.
        if (next == lines.size || next-index > 256 || !item.matches(lines[next]) && !heading.matches(lines[next])) return emptySet()
        val end = (next until lines.size).firstOrNull { heading.matches(lines[it]) } ?: lines.size
        if (!named(lines,start,end,index,model)) return emptySet()
        var limits = false
        val members = linkedSetOf<String>()
        var level: Int? = null
        var declared: Set<String>? = null
        for (i in index+1 until next) {
            val raw = lines[i]
            if (raw.isBlank()) continue
            val row = raw.trim()
            if ('\t' in raw || qualified.containsMatchIn(row) || item.matches(row) || heading.matches(row)) return emptySet()
            // An intervening subtitle or qualification can change the scope of a list.
            if (declared == null && (raw.indexOfFirst { !it.isWhitespace() } !in 2..4 || !label.containsMatchIn(row))) return emptySet()
            val atom = literal.matchEntire(row)?.groupValues?.get(1)
            if (atom != null) {
                if (!value.matches(atom)) continue
                val indent = raw.indexOfFirst { !it.isWhitespace() }
                if (indent !in 2..8 || level != null && indent != level || !members.add(atom) || members.size > 120) return emptySet()
                level = indent
                continue
            }
            val lead = label.find(row)
            if (lead == null) {
                // Once the positive list is read, only a type outline or a separate
                // custom-size note can intervene. Never borrow its bounds or examples.
                if (typeRow.matches(row)) { limits = false; continue }
                if (members.isNotEmpty()) return emptySet()
                if (custom.containsMatchIn(row)) { limits = true; continue }
                if (limits && limit.containsMatchIn(row)) continue
                return emptySet()
            }
            if (members.isNotEmpty() || raw.indexOfFirst { !it.isWhitespace() } !in 2..4) return emptySet()
            val tail = row.drop(lead.value.length).trim().trimEnd('.', '。')
            if (tail.length > 4096) return emptySet()
            val tokens = separator.split(tail)
            if (tokens.size !in 1..120) return emptySet()
            val choices = linkedSetOf<String>()
            for (token in tokens) {
                val match = option.matchEntire(token) ?: return emptySet()
                val word = match.groupValues.drop(1).first { it.isNotEmpty() }
                if (!value.matches(word) || !choices.add(word)) return emptySet()
            }
            if (declared != null && declared != choices) return emptySet()
            declared = choices
        }
        return declared?.takeIf { members.containsAll(it) }.orEmpty()
    }
}
