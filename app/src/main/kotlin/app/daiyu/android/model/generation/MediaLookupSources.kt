package app.daiyu.android.model.generation

import app.daiyu.android.diagnostics.RuntimeDiagnostics.Code
import app.daiyu.android.model.LookupSearchTrace
import app.daiyu.android.model.LookupSearchTrace.Check
import app.daiyu.android.model.LookupSearchTrace.SourceForm
import app.daiyu.android.model.LookupSourceDifference
import java.net.URI
import java.net.URISyntaxException
import org.json.JSONObject

/** Request-local. A title from an ordinary search hit must never be paired with a different citation. */
internal class MediaLookupSources(private val trace: LookupSearchTrace?) {
    enum class Origin { SEARCH, PAGE, CITATION }
    class Match(val url: String, val title: String, val byCitation: Boolean)
    private val titles = mutableMapOf<String, String>()
    private val citedUrls = mutableSetOf<String>()
    private val citations = mutableSetOf<Pair<String, String>>()
    val keys: Set<String> get() = titles.keys

    fun add(item: JSONObject, origin: Origin, key: String = "url") {
        val url = item.opt(key) as? String ?: return
        val title = (item.opt("title") as? String).orEmpty()
        // Keep all distinct typed links for ambiguity checks, even those too long to accept.
        trace?.captureLink(origin.name, url, title, item)
        if (origin == Origin.CITATION) {
            citedUrls.add(url)
            if (title.isNotBlank()) citations.add(url to title)
        }
        if (url.length > 2048) { trace?.let { it.skippedLongLinks++ }; return }
        trace?.let {
            when (origin) {
                Origin.SEARCH -> it.searchLinks++
                Origin.PAGE -> it.pageLinks++
                Origin.CITATION -> it.citationLinks++
            }
        }
        if (titles[url].isNullOrBlank()) titles[url] = title.take(2048)
        require(titles.size <= 256)
    }

    // Count distinct body citations only. Do not substitute a different document on mismatch.
    fun navigation() = citedUrls.map { it to titles[it].orEmpty() }
    fun onlyCites(predicate: (String) -> Boolean) = citedUrls.isNotEmpty() && citedUrls.all(predicate)
    fun countCitations(predicate: (String) -> Boolean): Int = citedUrls.count(predicate)

    fun match(source: Any?, referenceCount: Int? = null, sensitive: (String) -> Boolean): Match {
        trace?.check = Check.ANSWER_SOURCE_MISSING
        if (source is JSONObject) return if (source.has("page")) selectedPage(source, referenceCount, sensitive) else citation(source, sensitive)
        val url = (source as? String)?.takeIf { it.isNotBlank() }
            ?: throw MediaLookupFailure("查询结果缺少有效的来源链接（source）")
        trace?.sourceForm = SourceForm.URL
        val title = titles[url] ?: run {
            trace?.check = Check.ANSWER_SOURCE_MISMATCH
            val difference = LookupSourceDifference.classify(url, keys)
            trace?.sourceDifference = difference
            if (difference == LookupSourceDifference.HOST)
                throw MediaLookupFailure("来源不一致：模型所写域名不在回执的 ${titles.size} 个链接中", Code.LOOKUP_SOURCE)
            throw MediaLookupFailure("来源与回执不一致：${difference.hint}（${titles.size} 个链接）", Code.LOOKUP_SOURCE)
        }
        return Match(url, title, false)
    }

    // The model names its page, not a position in a provider-specific list. Compare complete
    // trailing path segments on the exact cited host. Never construct a URL or rank candidates.
    private fun selectedPage(source: JSONObject, referenceCount: Int?, sensitive: (String) -> Boolean): Match {
        trace?.sourceForm = SourceForm.DOMAIN_PAGE
        trace?.check = Check.ANSWER_PAGE_INVALID
        val domain = source.opt("domain") as? String
        val page = source.opt("page") as? String
        if (source.length() != 2 || domain == null || domain.length !in 4..253 || sensitive(domain) ||
            page == null || page.length !in 1..1024 || sensitive(page) || page.startsWith('/') ||
            !page.matches(Regex("[A-Za-z0-9._~/-]+(#[A-Za-z0-9._~/-]+)?")) ||
            page.substringBefore('#').removeSuffix("/").split('/').any { it.isEmpty() || it == "." || it == ".." })
            throw MediaLookupFailure("选定页必须只含完整域名和原始路径末段", Code.LOOKUP_SOURCE)
        val suffix = "/" + page.substringBefore('#')
        val fragment = if ('#' in page) page.substringAfter('#') else null
        val matches = citedUrls.filter { link ->
            val uri = try { URI(link) } catch (_: URISyntaxException) { return@filter false }
            if (uri.host != domain) return@filter false
            // Do not match a suffix inside a fragment, or ignore an extra fragment. Count
            // conflicting unsafe/query variants before applying the ordinary URL safety gate.
            uri.rawPath.endsWith(suffix) && uri.rawFragment == fragment
        }
        trace?.pageLinksMatched = matches.size
        if (matches.isEmpty()) {
            trace?.check = Check.ANSWER_PAGE_MISSING
            val difference = LookupSourceDifference.diagnosePage(domain, suffix, fragment, citedUrls, trace)
            trace?.sourceDifference = difference
            val reason = if (referenceCount == 0 && difference == LookupSourceDifference.HOST)
                "正文引用中没有可核验的原厂文档，模型填写的域名也未出现"
            else difference.hint
            throw MediaLookupFailure("选定页未匹配：$reason（${citedUrls.size} 个不同的正文引用链接），未采用", Code.LOOKUP_SOURCE)
        }
        if (matches.size != 1) {
            trace?.check = Check.ANSWER_PAGE_AMBIGUOUS
            throw MediaLookupFailure("查询模型未区分 ${matches.size} 个同路径末段的页面，未采用", Code.LOOKUP_SOURCE)
        }
        val url = matches.single()
        // A search hit's title must never supply the topic of a citation without a title.
        val title = citations.filter { it.first == url }.singleOrNull()?.second.orEmpty()
        return Match(url, title, true)
    }

    private fun citation(source: JSONObject, sensitive: (String) -> Boolean): Match {
        trace?.check = Check.ANSWER_CITATION_INVALID
        val domain = source.opt("domain") as? String
        val title = source.opt("title") as? String
        val hasPath = source.has("path")
        val path = source.opt("path") as? String
        val hasDomain = source.has("domain")
        // A title-only claim must be unique across ALL cited URLs before any safety or topic filter.
        // A conflicting explicit URL, domain or path must never fall back to this mode.
        if (title.isNullOrBlank() || title.length > 2048 || title.any { it.isISOControl() } || sensitive(title) ||
            (hasDomain && (domain == null || domain.length !in 4..253 || sensitive(domain))) ||
            (hasPath && !hasDomain) || source.length() != (if (hasPath) 3 else if (hasDomain) 2 else 1))
            throw MediaLookupFailure("引用必须只含原始完整标题，重名时可加完整域名和原始路径", Code.LOOKUP_SOURCE)
        if (hasPath && (path == null || path.length !in 2..1024 || !path.startsWith('/') || path.startsWith("//") ||
                '?' in path || path.any { it.isISOControl() } || sensitive(path)))
            throw MediaLookupFailure("引用路径必须是正文引用中以 / 开头的原始路径", Code.LOOKUP_SOURCE)
        trace?.sourceForm = when {
            hasPath -> SourceForm.DOMAIN_TITLE_PATH
            hasDomain -> SourceForm.DOMAIN_TITLE
            else -> SourceForm.TITLE
        }
        val sameTitle = citations.filter { (link, citedTitle) ->
            citedTitle == title && (domain == null || try { URI(link).host == domain } catch (_: URISyntaxException) { false })
        }
        trace?.sameTitleLinks = sameTitle.size
        if (sameTitle.isEmpty()) {
            trace?.check = Check.ANSWER_CITATION_MISSING
            val hint = if (domain == null) "正文引用中没有完整标题一致的文档" else "正文引用中没有域名和完整标题都一致的文档"
            throw MediaLookupFailure(hint, Code.LOOKUP_SOURCE)
        }
        // Compare the exact suffix, including any fragment. Never build, repair or normalize a URL.
        val matches = if (path == null) sameTitle else sameTitle.filter { (link, _) ->
            domain != null && link.startsWith("https://$domain/") && link.substring("https://".length + domain.length) == path
        }
        if (matches.isEmpty()) {
            trace?.check = Check.ANSWER_CITATION_PATH_MISMATCH
            val difference = LookupSourceDifference.classifyPath(requireNotNull(path), sameTitle)
            trace?.sourceDifference = difference
            val count = if (sameTitle.size == 1) "仅一条同名引用" else "${sameTitle.size} 条同名引用"
            throw MediaLookupFailure("$count，路径核对不一致：${difference.hint}，未采用", Code.LOOKUP_SOURCE)
        }
        if (matches.size != 1) {
            trace?.check = Check.ANSWER_CITATION_AMBIGUOUS
            throw MediaLookupFailure("查询模型未区分多个同名页面（${matches.size} 个），未采用", Code.LOOKUP_SOURCE)
        }
        val (url, citedTitle) = matches.single()
        return Match(url, citedTitle, true)
    }
}

/** Only a terminal Responses display suffix can be outside the object. Positions are
 * local to the last part. No offset selects a source or removes any JSON field. */
internal fun lookupJsonText(raw: String, lastPart: JSONObject?): String {
    val annotations = lastPart?.optJSONArray("annotations") ?: return raw
    val part = lastPart.getString("text")
    val end = raw.trimEnd(' ', '\t', '\r', '\n').length
    if (end == 0 || raw[end - 1] != ')' || annotations.length() !in 1..128) return raw
    if (!raw.endsWith(part)) return raw
    val base = raw.length - part.length
    val spans = sortedMapOf<Int, Int>()
    for (i in 0 until annotations.length()) {
        val cite = annotations.optJSONObject(i) ?: return raw
        if (cite.opt("type") != "url_citation") return raw
        val start = cite.opt("start_index") as? Int ?: return raw
        val stop = cite.opt("end_index") as? Int ?: return raw
        if (start < 0 || stop <= start || stop > part.length || stop - start > 1400) return raw
        val link = cite.opt("url") as? String ?: return raw
        if (link.length !in 1..1024 || link.any { it.isWhitespace() || it in "()[]" || it.isISOControl() }) return raw
        val host = try { URI(link).host } catch (_: URISyntaxException) { null } ?: return raw
        val marker = "[$host]($link)"
        val actual = part.substring(start, stop)
        if (actual != marker && actual != "($marker)") return raw
        if (spans.put(base + start, base + stop) != null) return raw
    }
    var cursor = spans.firstKey()
    for ((from, to) in spans) {
        if (from < cursor || (cursor until from).any { raw[it] !in " \t\r\n" }) return raw
        cursor = to
    }
    if (cursor != end) return raw
    val prefix = raw.substring(0, spans.firstKey()).trimEnd(' ', '\t', '\r', '\n')
    return if (prefix.endsWith('}')) prefix else raw
}
