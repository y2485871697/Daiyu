package app.daiyu.android.model

import org.json.JSONObject

/** Only counters and closed categories survive a failed lookup. Never hold a wire object or item ID. */
internal class LookupSearchTrace {
    enum class Check {
        CALL_FIELDS, KIND, PAGE_FIELDS, PAGE_URL, PAGE_METADATA, SIGNATURE, ERROR, ID, STATUS,
        ACTION_TYPE, ACTION_FIELDS, QUERY, SOURCES, SOURCE_FIELDS, SOURCE_TYPE, SOURCE_URL,
        SOURCE_TITLE, SNIPPET, SITE_NAME, PUBLISHED_AT, SITE_ICON, PAGE_ACTION, PAGE_ACTION_URL,
        CONTENT, TEXT, ANNOTATIONS, CITATION_FIELDS, CITATION_TYPE, CITATION_RANGE, CITATION_URL, CITATION_TITLE,
        EMPTY_ANSWER;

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
    var sourceCount: Int? = null
    var referencePresent: Boolean? = null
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
            sourceCount?.let { out.put("source_count", it) }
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
