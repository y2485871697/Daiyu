package app.daiyu.android.model

import org.json.JSONArray
import org.json.JSONObject

/** Request-local counters and bounded, failure-only answer/source evidence. Never hold a wire object or item ID. */
internal class LookupSearchTrace(private val captureRawEvidence: Boolean = false) {
    val browser = if (captureRawEvidence) LookupBrowserTrace() else null
    enum class Route { NATIVE, DOCUMENT_DIRECT, DOCUMENT_AFTER_NATIVE }
    enum class Fallback { NO_EVENT, NO_COMPLETION, NO_CITATION, SOURCE_REJECTED, NO_COMBINATIONS }
    private var route: Route? = null
    private var toolsEnabled = false
    private var nativePreferred = false
    private var nativeSupported = false
    private var previousSearch: JSONObject? = null
    var fallback: Fallback? = null

    // Record the original switches, not the isolated document request's forced-off options.
    // Only retain the categorical snapshot, never the first trace's raw answer or links.
    fun noteRoute(options: ProviderRequestOptions, supported: Boolean, path: Route, previous: LookupSearchTrace? = null) {
        toolsEnabled = options.searchToolsEnabled
        nativePreferred = options.preferNativeSearch
        nativeSupported = supported
        route = path
        previousSearch = previous?.json()
    }

    enum class Check {
        CALL_FIELDS, KIND, PAGE_FIELDS, PAGE_URL, PAGE_METADATA, SIGNATURE, ERROR, ID, STATUS,
        ACTION_TYPE, ACTION_FIELDS, QUERY, SOURCES, SOURCE_FIELDS, SOURCE_TYPE, SOURCE_URL,
        SOURCE_TITLE, SNIPPET, SITE_NAME, PUBLISHED_AT, SITE_ICON, PAGE_ACTION, PAGE_ACTION_URL,
        CONTENT, TEXT, ANNOTATIONS, CITATION_FIELDS, CITATION_TYPE, CITATION_RANGE, CITATION_URL, CITATION_TITLE,
        EMPTY_ANSWER, ANSWER_RULES, ANSWER_OPTIONS, ANSWER_SOURCE_MISSING, ANSWER_SOURCE_MISMATCH, ANSWER_SOURCE_UNSAFE,
        ANSWER_SOURCE_REFERENCE, ANSWER_SOURCE_TOPIC,
        ANSWER_CITATION_INVALID, ANSWER_CITATION_MISSING, ANSWER_CITATION_AMBIGUOUS, ANSWER_CITATION_PATH_MISMATCH,
        ANSWER_PAGE_INVALID, ANSWER_PAGE_MISSING, ANSWER_PAGE_AMBIGUOUS;

        val label: String get() = when (this) {
            EMPTY_ANSWER -> "空的查询结果"
            CITATION_RANGE -> "网页引用位置"
            CITATION_URL, SOURCE_URL, PAGE_URL, PAGE_ACTION_URL -> "网页链接"
            ANNOTATIONS, CITATION_FIELDS, CITATION_TYPE, CITATION_TITLE -> "引用信息"
            CONTENT, TEXT -> "正文"
            SITE_ICON -> "来源图标"
            SOURCES, SOURCE_FIELDS, SOURCE_TYPE, SOURCE_TITLE, SNIPPET, SITE_NAME, PUBLISHED_AT -> "搜索来源"
            else -> "搜索记录"
        }
    }
    enum class CallField { ID, STATUS, ACTION }
    enum class Terminal { REPORTED, RECOVERED, NO_ITEMS, NO_MESSAGE, NO_SEARCH, AMBIGUOUS, UNCONFIRMED }
    var missingCallField: CallField? = null
    var terminal: Terminal? = null
    var doneCount = 0
    var ignoredCallFields = 0
    var excludedCalls = 0
    var check: Check? = null
    // Only for the current validator invocation; distinguishes a failed field-set check from stale counts.
    var lastFieldCheck: Check? = null
    var missingFields = 0
    var extraFields = 0
    var running = 0
    var completed = 0
    var terminalItems = 0
    var receipts = 0
    enum class SourceForm { URL, TITLE, DOMAIN_TITLE, DOMAIN_TITLE_PATH, DOMAIN_PAGE, DOCUMENT }
    enum class ParameterFields { NONE, OPTIONS, PARAMETERS, MIXED }
    var parameterFields: ParameterFields? = null
    enum class StreamExit { FAILED, ERROR, OUTPUT_LIMIT, CONTENT_FILTER, INCOMPLETE }
    var streamExit: StreamExit? = null
    var pageLinksMatched: Int? = null
    var sameHostCitations: Int? = null
    var otherHostMatches: Int? = null
    var sourceForm: SourceForm? = null
    var sameTitleLinks: Int? = null
    var sourceCount: Int? = null
    var referencePresent: Boolean? = null

    private val rawAnswer = StringBuilder()
    private val rawLinks = mutableListOf<JSONObject>()
    private var rawAnswerTruncated = false
    private var rawLinksTruncated = false

    internal fun captureAnswer(text: String) {
        if (!captureRawEvidence) return
        val room = MAX_RAW_ANSWER_CHARS - rawAnswer.length
        if (room <= 0) { rawAnswerTruncated = true; return }
        rawAnswer.append(text.take(room))
        if (text.length > room) rawAnswerTruncated = true
    }

    internal fun captureLink(origin: String, url: String, title: String, item: JSONObject) {
        if (!captureRawEvidence) return
        if (rawLinks.size >= MAX_RAW_LINKS) { rawLinksTruncated = true; return }
        val row = JSONObject().put("origin", origin).put("url", url).put("title", title)
        listOf("start_index", "end_index").forEach { key ->
            val value = item.opt(key)
            if (value is Int || value is Long) row.put(key, value)
        }
        rawLinks += row
    }

    /** Called only on lookup failure. Redact credentials and cap the separate local evidence row. */
    internal fun rawFailureEvidence(secrets: List<String>): JSONObject {
        if (!captureRawEvidence) return JSONObject().put("stage", "MEDIA_LOOKUP_EVIDENCE")
            .put("answer", "").put("links", JSONArray()).put("truncated", true)
        fun scrub(value: String): String {
            var result = value
            secrets.filter { it.length >= 4 }.forEach { secret -> result = result.replace(secret, "[REDACTED]") }
            result = Regex("(?i)(bearer\\s+)[a-z0-9._~+/-]+=*").replace(result) { it.groupValues[1] + "[REDACTED]" }
            result = Regex("(?i)([\"']?(?:api[_-]?key|access[_-]?token|token|authorization|secret|password|signature|sig)[\"']?\\s*[:=]\\s*)[\"']?([^\"'\\s,}]+)[\"']?")
                .replace(result) { it.groupValues[1] + "\"[REDACTED]\"" }
            result = Regex("(?i)\\b(?:sk-[a-z0-9_-]{12,}|AIza[a-z0-9_-]{20,})\\b").replace(result, "[REDACTED]")
            return result
        }
        val out = JSONObject().put("stage", "MEDIA_LOOKUP_EVIDENCE")
            .put("answer", scrub(rawAnswer.toString())).put("links", JSONArray())
        var accepted = 0
        for (link in rawLinks) {
            val safe = JSONObject().put("origin", link.getString("origin"))
                .put("url", scrub(link.getString("url"))).put("title", scrub(link.getString("title")))
            listOf("start_index", "end_index").forEach { key -> if (link.has(key)) safe.put(key, link.get(key)) }
            out.getJSONArray("links").put(safe)
            if (out.toString().toByteArray(Charsets.UTF_8).size > MAX_RAW_EVIDENCE_BYTES) {
                out.getJSONArray("links").remove(out.getJSONArray("links").length() - 1)
                rawLinksTruncated = true
                break
            }
            accepted++
        }
        var answer = out.getString("answer")
        while (out.toString().toByteArray(Charsets.UTF_8).size > MAX_RAW_EVIDENCE_BYTES && answer.isNotEmpty()) {
            answer = answer.dropLast(minOf(answer.length, 512))
            out.put("answer", answer)
            rawAnswerTruncated = true
        }
        out.put("truncated", rawAnswerTruncated || rawLinksTruncated || accepted < rawLinks.size)
        var json = out.toString()
        if (json.toByteArray(Charsets.UTF_8).size > MAX_RAW_EVIDENCE_BYTES) {
            val links = out.getJSONArray("links")
            while (links.length() > 0 && json.toByteArray(Charsets.UTF_8).size > MAX_RAW_EVIDENCE_BYTES - 128) {
                links.remove(links.length() - 1)
                out.put("truncated", true)
                json = out.toString()
            }
        }
        check(json.toByteArray(Charsets.UTF_8).size <= MAX_RAW_EVIDENCE_BYTES)
        return out
    }

    var referenceCitations: Int? = null
    var citationRanges = 0
    var missingRanges = 0
    var invalidRanges = 0
    var emptyRanges = 0
    var conflictingRanges = 0
    var sourceDifference: LookupSourceDifference? = null
    var searchLinks = 0
    var pageLinks = 0
    var citationLinks = 0
    var skippedLongLinks = 0
    var excludedPages = 0
    var skippedAnnotations = 0
    // Observe decoded Responses frames before sequence filtering, recovery and projection.
    // Counters are diagnostics only. A wire observation is never a search receipt.
    private var frames = 0
    private var searchFrames = 0
    private var callFrames = 0
    private var terminalCalls = 0
    private var terminalMessages = 0
    private var terminalCitations = 0
    fun observeResponsesFrame(type: String, event: JSONObject) {
        frames++
        if (type.startsWith("response.web_search_call.")) searchFrames++
        if ((type == "response.output_item.added" || type == "response.output_item.done") &&
            event.optJSONObject("item")?.opt("type") == "web_search_call") callFrames++
        if (type != "response.completed") return
        val items = event.optJSONObject("response")?.optJSONArray("output") ?: return
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            when (item.opt("type")) {
                "web_search_call" -> terminalCalls++
                "message" -> {
                    terminalMessages++
                    val parts = item.optJSONArray("content") ?: continue
                    for (j in 0 until parts.length()) {
                        val annotations = parts.optJSONObject(j)?.optJSONArray("annotations") ?: continue
                        for (k in 0 until annotations.length()) {
                            if (annotations.optJSONObject(k)?.opt("type") == "url_citation") terminalCitations++
                        }
                    }
                }
            }
        }
    }
    private var searchTool: Boolean? = null
    private var requiredTool: Boolean? = null
    private var includeSources: Boolean? = null

    private companion object {
        const val MAX_RAW_ANSWER_CHARS = 24 * 1024
        const val MAX_RAW_LINKS = 256
        const val MAX_RAW_EVIDENCE_BYTES = 56 * 1024
    }

    // Note only known field names mentioned by a 400; not proof of rejection or a retry hint.
    private var mentioned: List<String>? = null
    fun noteBadRequest(detail: app.daiyu.android.domain.ModelProviderDetail?) {
        val text = listOfNotNull(detail?.code, detail?.type, detail?.message).joinToString(" ").lowercase()
        val tokens = text.split(Regex("[^a-z0-9_]+"))
        mentioned = (app.daiyu.android.domain.RequestField.entries.map { it.wireName } +
            listOf("stream", "stream_options", "reasoning_effort", "response_format", "thinking"))
            .filter { it in tokens }
    }

    fun wire(body: JSONObject) {
        val tools = body.optJSONArray("tools")
        searchTool = tools != null && (0 until tools.length()).any { i ->
            val tool = tools.optJSONObject(i)
            tool?.opt("type") in setOf("web_search", "web_search_preview", "deepseek_web_search", "web_search_20250305") ||
                tool?.has("googleSearch") == true
        }
        requiredTool = body.opt("tool_choice") == "required"
        val include = body.optJSONArray("include")
        includeSources = include != null && (0 until include.length()).any { include.opt(it) == "web_search_call.action.sources" }
    }

    fun json() = JSONObject().put("running_events", running).put("completed_events", completed)
        .put("receipts", receipts).put("protocol_items", terminalItems).put("validation_site", check?.name ?: "NONE").also { out ->
            route?.let { out.put("lookup_route", it.name).put("search_tools_enabled", toolsEnabled)
                .put("native_preferred", nativePreferred).put("native_supported", nativeSupported) }
            fallback?.let { out.put("fallback_reason", it.name) }
            previousSearch?.let { out.put("native_attempt", it) }
            browser?.appendTo(out)
            out.put("done_items", doneCount)
            mentioned?.let { out.put("http_400_mentions", JSONArray(it)) }
            sourceCount?.let {
                out.put("source_count", it).put("search_links", searchLinks).put("page_links", pageLinks)
                    .put("citation_links", citationLinks).put("skipped_long_links", skippedLongLinks)
            }
            referenceCitations?.let { out.put("reference_citations", it) }
            if (citationRanges + missingRanges + invalidRanges + emptyRanges > 0) {
                out.put("citation_ranges", citationRanges).put("missing_ranges", missingRanges)
                    .put("invalid_ranges", invalidRanges).put("empty_ranges", emptyRanges)
                    .put("conflicting_ranges", conflictingRanges)
            }
            if (excludedPages > 0) out.put("excluded_pages", excludedPages)
            if (skippedAnnotations > 0) out.put("skipped_annotations", skippedAnnotations)
            parameterFields?.let { out.put("parameter_fields", it.name) }
            streamExit?.let { out.put("lookup_stream_exit", it.name) }
            sameHostCitations?.let { out.put("same_host_citations", it) }
            otherHostMatches?.let { out.put("other_host_page_matches", it) }
            pageLinksMatched?.let { out.put("matched_page_links", it) }
            sourceForm?.let { out.put("source_form", it.name) }
            sameTitleLinks?.let { out.put("same_title_links", it) }
            sourceDifference?.let { out.put("source_difference", it.name) }
            referencePresent?.let { out.put("reference_present", it) }
            if (ignoredCallFields > 0) out.put("ignored_call_fields", ignoredCallFields)
            if (excludedCalls > 0) out.put("excluded_calls", excludedCalls)
            terminal?.let { out.put("terminal", it.name) }
            missingCallField?.let { out.put("missing_call_field", it.name) }
            if (missingFields > 0) out.put("missing_fields", missingFields)
            if (extraFields > 0) out.put("extra_fields", extraFields)
            if (frames > 0) out.put("wire_frames",frames).put("wire_search_events",searchFrames)
                .put("wire_call_frames",callFrames).put("wire_terminal_calls",terminalCalls)
                .put("wire_terminal_messages",terminalMessages).put("wire_terminal_citations",terminalCitations)
            searchTool?.let { out.put("wire_search_tool", it) }
            requiredTool?.let { out.put("wire_required_tool", it) }
            includeSources?.let { out.put("wire_sources_include", it) }
        }
}
