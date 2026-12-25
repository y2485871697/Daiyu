package app.daiyu.android.model

import app.daiyu.android.model.LookupSearchTrace.Check
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI

/** Hosted search is protocol data, never a local tool invocation or an instruction to visit a URL. */
internal object ResponsesSearchProtocol {
    private const val MAX_CITATIONS = 128
    private const val MAX_URL = 8192
    private const val MAX_TITLE = 2048
    private val citationFields = setOf("type", "start_index", "end_index", "url", "title")

    // The discriminator has already been read. Never log arbitrary keys or infer absent values.
    fun missingCallField(item: JSONObject): LookupSearchTrace.CallField? =
        LookupSearchTrace.CallField.entries.singleOrNull { !item.has(it.name.lowercase()) }

    private val callFields = setOf("type", "id", "status", "action")
    private val deepSeekFields = setOf("kind", "page", "signature", "error")

    /** Live chat journals only the known wire fields after validation. Do not normalize stored history. */
    fun projectChatCall(item: JSONObject) {
        // A non-null error is protocol state, not an extension to silently discard.
        require(item.isNull("error") || item.has("kind"))
        projectLookupCall(item, null)
    }

    /** Unknown top-level fields cannot supply a URL, status or tool; the original action and
     * its sources still go through validateItem. Lookup and live chat use the same projection. */
    fun projectLookupCall(item: JSONObject, lookup: LookupSearchTrace?) {
        lookup?.check = Check.CALL_FIELDS
        require(item.opt("type") == "web_search_call")
        require(item.isNull("error") || item.opt("status") in setOf("failed", "incomplete"))
        require(!item.has("call_id") && !item.has("arguments") && !item.has("name"))
        app.daiyu.android.model.images.FrozenMessageImagePlan.rejectRawImageNode(item)
        val deepSeek = item.has("kind")
        val extras = item.keys().asSequence().filterNot { it in callFields || (deepSeek && it in deepSeekFields) }.toList()
        extras.forEach { item.remove(it) }
        lookup?.let { it.ignoredCallFields += extras.size }
        lookup?.check = null
    }

    /** Validate identity only for a record that will be excluded from both completions and evidence. */
    fun checkExcludedCall(item: JSONObject, lookup: LookupSearchTrace?) {
        lookup?.check = Check.CALL_FIELDS
        lookup?.missingCallField = LookupSearchTrace.CallField.ACTION
        if (item.optJSONObject("page")?.opt("url") is String) lookup?.let { it.excludedPages++ }
        require(item.opt("type") == "web_search_call" && !item.has("action"))
        require(text(item, "id", 200).isNotBlank())
        require(item.opt("status") == "completed" && item.isNull("error"))
        lookup?.check = null
    }

    fun validateItem(item: JSONObject, lookup: LookupSearchTrace? = null) {
        lookup?.lastFieldCheck = null
        when (item.opt("type")) {
            "web_search_call" -> {
                val deepseek = item.has("kind")
                lookup?.check = Check.CALL_FIELDS
                if (lookup != null) missingCallField(item)?.let { lookup.missingCallField = it }
                fields(item, callFields, if (deepseek) deepSeekFields else emptySet(), lookup)
                if (deepseek) {
                    lookup?.check = Check.KIND
                    require(item.opt("kind") in setOf("search", "deep_search", "image_search", "deep_image_search", "read_link"))
                    if (item.has("page") && !item.isNull("page")) {
                        lookup?.check = Check.PAGE_FIELDS
                        val page = item.opt("page") as? JSONObject ?: invalid()
                        fields(page, setOf("url"), setOf("title", "published_at"), lookup)
                        lookup?.check = Check.PAGE_URL
                        url(text(page, "url", MAX_URL))
                        lookup?.check = Check.PAGE_METADATA
                        optionalText(page, "title", MAX_TITLE)
                        optionalText(page, "published_at", 128)
                    }
                    lookup?.check = Check.SIGNATURE
                    optionalText(item, "signature", 1_048_576)
                    if (item.has("error") && !item.isNull("error")) {
                        lookup?.check = Check.ERROR
                        require(item.opt("status") in setOf("failed", "incomplete"))
                        val error = item.opt("error") as? JSONObject ?: invalid()
                        fields(error, setOf("code"), lookup = lookup)
                        require(text(error, "code", 200).isNotBlank())
                    }
                }
                lookup?.check = Check.ID
                require(text(item, "id", 200).isNotBlank())
                lookup?.check = Check.STATUS
                require(item.opt("status") in setOf("completed", "failed", "incomplete")) { "不支持此原生搜索状态" }
                lookup?.check = Check.ACTION_TYPE
                val action = item.opt("action") as? JSONObject ?: invalid()
                when (action.opt("type")) {
                    "search" -> {
                        lookup?.check = Check.ACTION_FIELDS
                        fields(action, setOf("type"), setOf("query", "queries", "sources"), lookup)
                        lookup?.check = Check.QUERY
                        if (action.has("query") && !action.isNull("query")) text(action, "query", 16384)
                        if (action.has("queries") && !action.isNull("queries")) {
                            val queries = action.opt("queries") as? JSONArray ?: invalid()
                            require(queries.length() <= 128)
                            repeat(queries.length()) { require(queries.opt(it) is String && (queries.opt(it) as String).length <= 16384) }
                        }
                        if (action.has("sources") && !action.isNull("sources")) {
                            lookup?.check = Check.SOURCES
                            val sources = action.opt("sources") as? JSONArray ?: invalid()
                            require(sources.length() <= 1024)
                            repeat(sources.length()) { index ->
                                lookup?.check = Check.SOURCE_FIELDS
                                val source = sources.opt(index) as? JSONObject ?: invalid()
                                fields(source, setOf("type", "url"), if (deepseek)
                                    setOf("title", "snippet", "site_name", "site_icon", "published_at") else emptySet(), lookup)
                                lookup?.check = Check.SOURCE_TYPE
                                require(source.opt("type") == "url")
                                lookup?.check = Check.SOURCE_URL
                                url(text(source, "url", MAX_URL))
                                if (deepseek) {
                                    lookup?.check = Check.SOURCE_TITLE
                                    optionalText(source, "title", MAX_TITLE)
                                    lookup?.check = Check.SNIPPET
                                    optionalText(source, "snippet", 16384)
                                    lookup?.check = Check.SITE_NAME
                                    optionalText(source, "site_name", MAX_TITLE)
                                    lookup?.check = Check.PUBLISHED_AT
                                    optionalText(source, "published_at", 128)
                                    lookup?.check = Check.SITE_ICON
                                    optionalText(source, "site_icon", MAX_URL)?.takeIf { it.isNotBlank() }?.let(::url)
                                }
                            }
                        }
                    }
                    "open_page", "find_in_page" -> {
                        lookup?.check = Check.PAGE_ACTION
                        val required = if (action.opt("type") == "find_in_page") setOf("type", "pattern", "url") else setOf("type")
                        fields(action, required, setOf("url"), lookup)
                        if (action.has("pattern")) text(action, "pattern", 16384)
                        lookup?.check = Check.PAGE_ACTION_URL
                        if (action.opt("type") == "find_in_page" || action.has("url") && !action.isNull("url"))
                            url(text(action, "url", MAX_URL))
                    }
                    else -> invalid()
                }
            }
            "message" -> {
                lookup?.check = Check.CONTENT
                val content = item.opt("content") as? JSONArray ?: invalid()
                repeat(content.length()) { index ->
                    lookup?.check = Check.CONTENT
                    val part = content.opt(index) as? JSONObject ?: invalid()
                    if (part.opt("type") == "output_text") validateTextPart(part, lookup)
                }
            }
        }
        lookup?.check = null
    }

    // Diagnostics only. Interpret offsets within one output_text as UTF-16 bounds, not
    // as proof of the URL selected by the model. Never retain offsets or change admission.
    private fun countRange(citation: JSONObject, length: Int, link: String,
        ranges: MutableMap<Pair<Int, Int>, String>, trace: LookupSearchTrace) {
        fun index(key: String): Int? {
            val value = citation.opt(key)
            if (value !is Int && value !is Long) return null
            return (value as Number).toLong().takeIf { it in 0L..length.toLong() }?.toInt()
        }
        val start = index("start_index")
        val end = index("end_index")
        when {
            !citation.has("start_index") && !citation.has("end_index") -> trace.missingRanges++
            start == null || end == null || start > end -> trace.invalidRanges++
            start == end -> trace.emptyRanges++
            else -> {
                trace.citationRanges++
                val key = start to end
                val old = ranges[key]
                if (old == null) ranges[key] = link
                else if (old.isNotEmpty() && old != link) {
                    trace.conflictingRanges++
                    ranges[key] = "" // Already counted this span; a validated URL cannot be empty.
                }
            }
        }
    }

    /** One-shot parameter lookups consume plain JSON, not rich text or replayable chat history.
     * Keep typed URLs and offsets for diagnostics and terminal citation separation. Offsets never change
     * matching or source admission. The caller still requires completed native search evidence. */
    fun projectLookupMessage(item: JSONObject, lookup: LookupSearchTrace?) {
        lookup?.check = Check.CONTENT
        require(item.opt("type") == "message")
        val content = item.opt("content") as? JSONArray ?: invalid()
        repeat(content.length()) { index ->
            lookup?.check = Check.CONTENT
            val part = content.opt(index) as? JSONObject ?: invalid()
            require(part.opt("type") == "output_text")
            lookup?.check = Check.TEXT
            val body = part.opt("text") as? String ?: invalid()
            if (!part.has("annotations")) return@repeat
            val ranges = mutableMapOf<Pair<Int, Int>, String>()
            lookup?.check = Check.ANNOTATIONS
            val annotations = part.opt("annotations") as? JSONArray ?: invalid()
            require(annotations.length() <= MAX_CITATIONS)
            val links = JSONArray()
            for (i in 0 until annotations.length()) {
                lookup?.check = Check.CITATION_FIELDS
                val citation = annotations.optJSONObject(i) ?: invalid()
                if (citation.opt("type") != "url_citation") {
                    lookup?.let { it.skippedAnnotations++ }
                    continue
                }
                lookup?.check = Check.CITATION_URL
                val link = text(citation, "url", MAX_URL)
                url(link) // Validate, but preserve the exact URL for matching against the answer.
                if (lookup != null) countRange(citation, body.length, link, ranges, lookup)
                lookup?.check = Check.CITATION_TITLE
                val title = optionalText(citation, "title", MAX_TITLE).orEmpty()
                links.put(JSONObject().put("type", "url_citation").put("url", link).put("title", title).apply {
                    listOf("start_index", "end_index").forEach { key ->
                        val value = citation.opt(key)
                        if (value is Int || value is Long) put(key, value)
                    }
                })
            }
            part.put("annotations", links)
        }
        lookup?.check = null
    }

    fun validateTextPart(part: JSONObject) = validateTextPart(part, null)

    private fun validateTextPart(part: JSONObject, lookup: LookupSearchTrace?) {
        lookup?.check = Check.TEXT
        val value = part.opt("text") as? String ?: invalid()
        if (!part.has("annotations")) return
        lookup?.check = Check.ANNOTATIONS
        val annotations = part.opt("annotations") as? JSONArray ?: invalid()
        require(annotations.length() <= MAX_CITATIONS) { "网页引用过多" }
        repeat(annotations.length()) { index ->
            lookup?.check = Check.CITATION_FIELDS
            val citation = annotations.opt(index) as? JSONObject ?: invalid()
            fields(citation, citationFields, lookup = lookup)
            lookup?.check = Check.CITATION_TYPE
            require(citation.opt("type") == "url_citation") { "不支持此引用类型" }
            lookup?.check = Check.CITATION_RANGE
            val start = offset(citation.opt("start_index")); val end = offset(citation.opt("end_index"))
            // Retain the historic UTF-16 acceptance bound for raw replay; display no longer uses offsets.
            require(start <= end && end <= value.length) { "网页引用位置无效" }
            lookup?.check = Check.CITATION_URL
            url(text(citation, "url", MAX_URL))
            lookup?.check = Check.CITATION_TITLE
            text(citation, "title", MAX_TITLE)
        }
    }

    /** Preserve provider Markdown; validated citations occupy a separate top-level section. */
    fun displayText(item: JSONObject, plain: String): String {
        validateItem(item)
        if (item.opt("type") != "message") return plain
        val sources = linkedMapOf<String, Pair<String, String>>()
        val content = item.getJSONArray("content")
        repeat(content.length()) { index ->
            val part = content.getJSONObject(index)
            if (part.opt("type") == "output_text") part.optJSONArray("annotations")?.let { annotations ->
                repeat(annotations.length()) { position ->
                    val citation = annotations.getJSONObject(position)
                    val target = url(citation.getString("url"))
                    val uri = URI(target)
                    val port = uri.port.takeUnless { it == -1 || it == 80 && uri.scheme == "http" || it == 443 && uri.scheme == "https" }
                    val key = "${uri.scheme}://${uri.host.lowercase(java.util.Locale.ROOT)}:${port ?: ""}${uri.rawPath.orEmpty()}?${uri.rawQuery.orEmpty()}#${uri.rawFragment.orEmpty()}"
                    val title = citation.getString("title")
                    val previous = sources[key]
                    if (previous == null || previous.second.isBlank() && title.isNotBlank()) sources[key] = target to title
                }
            }
        }
        if (sources.isEmpty()) return plain
        val section = sources.values.mapIndexed { index, (target, title) ->
            "${index + 1}. [${label(title.ifBlank { "网页来源 ${index + 1}" })}](<$target>)"
        }.joinToString("\n", "来源：\n\n")
        return app.daiyu.android.MarkdownParser.appendStandaloneSection(plain, section)
    }

    // One emitter is shared by the compatibility witness and its raw-coordinate projection.
    fun legacyDisplayText(item: JSONObject, plain: String): String = emitLegacy(item, plain, false).text

    internal data class LegacyProjection(val witness: String, val source: String,
        val coordinates: app.daiyu.android.MarkdownSourceCoordinates)

    internal fun legacyProjection(item: JSONObject, plain: String): LegacyProjection {
        val emitted = emitLegacy(item, plain, true)
        val footer = emitted.footer
        val source = if (footer == null) plain else
            app.daiyu.android.MarkdownParser.appendStandaloneSection(plain, emitted.text.substring(footer + 2))
        val boundaries = requireNotNull(emitted.boundaries)
        if (footer != null) {
            // Keep this historical source list in its original order, including duplicates.
            // That makes every old footer boundary exact; new responses still use displayText().
            val inserted = source.length - plain.length - (emitted.text.length - footer)
            for (index in footer + 1 until boundaries.size) boundaries[index] = plain.length + inserted + index - footer
        }
        return LegacyProjection(emitted.text, source,
            app.daiyu.android.MarkdownSourceCoordinates.from(boundaries, source.length))
    }

    private data class LegacyEmission(val text: String, val boundaries: MutableList<Int>?, val footer: Int?)

    private fun emitLegacy(item: JSONObject, plain: String, mapped: Boolean): LegacyEmission {
        validateItem(item)
        if (item.opt("type") != "message") return LegacyEmission(plain,
            if (mapped) (0..plain.length).toMutableList() else null, null)
        val sources = linkedMapOf<String, String>()
        val content = item.getJSONArray("content")
        repeat(content.length()) { index ->
            val part = content.getJSONObject(index)
            if (part.opt("type") == "output_text") part.optJSONArray("annotations")?.let { annotations ->
                repeat(annotations.length()) { position ->
                    val citation = annotations.getJSONObject(position)
                    sources.putIfAbsent(url(citation.getString("url")), citation.getString("title"))
                }
            }
        }
        if (sources.isEmpty()) return LegacyEmission(plain,
            if (mapped) (0..plain.length).toMutableList() else null, null)
        val numbers = sources.keys.withIndex().associate { it.value to it.index + 1 }
        val displayed = StringBuilder()
        val boundaries = if (mapped) mutableListOf(0) else null
        var consumed = 0
        fun inserted(value: String) {
            displayed.append(value)
            repeat(value.length) { boundaries?.add(consumed) }
        }
        fun copied(value: String) {
            displayed.append(value)
            repeat(value.length) { consumed++; boundaries?.add(consumed) }
        }
        repeat(content.length()) { index ->
            val part = content.getJSONObject(index)
            val text = when (part.opt("type")) {
                "output_text" -> part.getString("text")
                "refusal" -> part.getString("refusal")
                else -> ""
            }
            val citations = sortedMapOf<Int, LinkedHashSet<String>>()
            part.optJSONArray("annotations")?.let { annotations ->
                repeat(annotations.length()) { position ->
                    val citation = annotations.getJSONObject(position)
                    val target = url(citation.getString("url"))
                    val end = offset(citation.opt("end_index"))
                    val boundary = text.offsetByCodePoints(0, minOf(end, text.codePointCount(0, text.length)))
                    citations.getOrPut(boundary) { linkedSetOf() }.add(target)
                }
            }
            fun markers(at: Int) {
                citations[at]?.forEach { target -> inserted(" [${numbers.getValue(target)}](<$target>)") }
            }
            markers(0)
            var position = 0
            while (position < text.length) {
                val character = text.codePointAt(position)
                if (position == 0 || text[position - 1] == '\n' || text[position - 1] == '\r') inserted("\u2060")
                if (character < 128 && character.toChar() in "\\`*_{}[]()<>#+-.!|~&") inserted("\\")
                val next = position + Character.charCount(character)
                copied(text.substring(position, next))
                position = next
                markers(position)
            }
        }
        require(!mapped || consumed == plain.length)
        val footer = displayed.length
        inserted(sources.entries.mapIndexed { index, (url, title) ->
            "${index + 1}. [${label(title.ifBlank { "网页来源 ${index + 1}" })}](<$url>)"
        }.joinToString("\n", "\n\n来源：\n\n"))
        return LegacyEmission(displayed.toString(), boundaries, footer)
    }

    private fun label(value: String): String = buildString {
        value.forEach { character ->
            if (character in "\\`*_{}[]()<>#+-.!|~") append('\\')
            append(if (character == '\n' || character == '\r' || character == '\t') ' ' else character)
        }
    }

    private fun url(value: String): String {
        require(value.isNotBlank() && value.length <= MAX_URL && value.none { it.isWhitespace() || it.code < 32 || it.code == 127 }) { "网页引用地址无效" }
        val uri = try { URI(value) } catch (_: Exception) { null }
        require(uri != null && uri.scheme?.lowercase() in setOf("http", "https") && !uri.host.isNullOrEmpty() &&
            uri.rawUserInfo == null && (uri.port == -1 || uri.port in 1..65535)) { "网页引用地址无效" }
        val ascii = uri.toASCIIString()
        return uri.scheme.lowercase() + ascii.substring(ascii.indexOf(':'))
            .replace("(", "%28").replace(")", "%29").replace("<", "%3C").replace(">", "%3E")
    }

    private fun offset(value: Any?): Int {
        require(value is Int || value is Long) { "网页引用位置无效" }
        val number = (value as Number).toLong()
        require(number in 0..Int.MAX_VALUE.toLong()) { "网页引用位置无效" }
        return number.toInt()
    }

    private fun text(value: JSONObject, key: String, limit: Int): String {
        val text = value.opt(key) as? String ?: invalid()
        require(text.length <= limit && text.none { it.code < 32 && it !in "\n\r\t" || it.code == 127 }) { "原生搜索字段无效" }
        return text
    }

    private fun optionalText(value: JSONObject, key: String, limit: Int): String? =
        if (!value.has(key) || value.isNull(key)) null else text(value, key, limit)

    private fun fields(value: JSONObject, required: Set<String>, optional: Set<String> = emptySet(),
        lookup: LookupSearchTrace? = null) {
        val actual = value.keys().asSequence().toSet()
        if (lookup != null) {
            lookup.lastFieldCheck = lookup.check
            lookup.missingFields = required.count { it !in actual }
            lookup.extraFields = actual.count { it !in required && it !in optional }
        }
        require(actual.containsAll(required) && actual.all { it in required || it in optional }) { "原生搜索结构无效" }
    }
    private fun invalid(): Nothing = throw IllegalArgumentException("原生搜索结构无效")
}
