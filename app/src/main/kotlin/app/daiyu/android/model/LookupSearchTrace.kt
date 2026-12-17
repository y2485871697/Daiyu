package app.daiyu.android.model

import org.json.JSONObject

/** Only counters and closed categories survive a failed lookup. Never hold a wire object or item ID. */
internal class LookupSearchTrace {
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
    var missingFields = 0
    var extraFields = 0
    var running = 0
    var completed = 0
    var terminalItems = 0
    var receipts = 0
    enum class SourceForm { URL, TITLE, DOMAIN_TITLE, DOMAIN_TITLE_PATH, DOMAIN_PAGE }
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
    private var searchTool: Boolean? = null
    private var includeSources: Boolean? = null

    fun wire(body: JSONObject) {
        val tools = body.optJSONArray("tools")
        searchTool = tools != null && (0 until tools.length()).any { i ->
            val tool = tools.optJSONObject(i)
            tool?.opt("type") in setOf("web_search", "web_search_preview", "deepseek_web_search", "web_search_20250305") ||
                tool?.has("googleSearch") == true
        }
        val include = body.optJSONArray("include")
        includeSources = include != null && (0 until include.length()).any { include.opt(it) == "web_search_call.action.sources" }
    }

    fun json() = JSONObject().put("running_events", running).put("completed_events", completed)
        .put("receipts", receipts).put("protocol_items", terminalItems).put("validation_site", check?.name ?: "NONE").also { out ->
            out.put("done_items", doneCount)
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
            searchTool?.let { out.put("wire_search_tool", it) }
            includeSources?.let { out.put("wire_sources_include", it) }
        }
}
