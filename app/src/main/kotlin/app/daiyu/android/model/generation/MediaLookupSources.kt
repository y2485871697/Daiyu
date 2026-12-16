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
    private val citations = mutableSetOf<Pair<String, String>>()
    val keys: Set<String> get() = titles.keys

    fun add(item: JSONObject, origin: Origin, key: String = "url") {
        val url = item.opt(key) as? String ?: return
        val title = (item.opt("title") as? String).orEmpty()
        // Keep all distinct typed links for ambiguity checks, even those too long to accept.
        if (origin == Origin.CITATION && title.isNotBlank()) citations.add(url to title)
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

    fun match(source: Any?, sensitive: (String) -> Boolean): Match {
        trace?.check = Check.ANSWER_SOURCE_MISSING
        if (source is JSONObject) return citation(source, sensitive)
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
            val field = if (domain == null) "域名" else "路径"
            throw MediaLookupFailure("正文引用有多个同名链接（${matches.size} 个），查询模型未指明$field", Code.LOOKUP_SOURCE)
        }
        val (url, citedTitle) = matches.single()
        return Match(url, citedTitle, true)
    }
}
