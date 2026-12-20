package app.daiyu.android.model.generation

import app.daiyu.android.model.LookupBrowserTrace.Attempt
import app.daiyu.android.model.LookupBrowserTrace.AlternateRead
import app.daiyu.android.model.LookupBrowserTrace.StaticRead
import app.daiyu.android.model.LookupBrowserTrace.Body
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.HttpUrl
import org.jsoup.parser.Parser

/** Only the single chosen document. Neither search labels nor another search hit may fill a short page. */
internal object MediaPageBody {
    private val hidden = Regex("""(?i)(?:^|;)\s*(?:display\s*:\s*none|visibility\s*:\s*hidden)\b""")
    private val request = Regex("""(?i)\b(?:request (?:body|parameters)|body parameters|POST\s+/|optional|integer|string)\b|请求体|请求参数|可选|字符串|整数""")
    private val stop = Regex("""(?i)^(?:response|returns|output|返回|响应|输出)(?:\b|参数|体|示例)""")
    private const val OMIT = "script,style,template,noscript,iframe,svg,nav,aside,footer,form,button," +
        "[hidden],[inert],[aria-hidden=true],[role=navigation],[role=menu],[role=dialog]"

    suspend fun read(t: MediaTarget, url: HttpUrl, html: String, trace: Attempt?,
        alternate: suspend (HttpUrl) -> String?, render: suspend () -> String?): String? =
        read(t, url, html, trace, null, alternate, render)

    suspend fun read(t: MediaTarget, url: HttpUrl, html: String, trace: Attempt?,
        references: MediaReferences?, alternate: suspend (HttpUrl) -> String?, render: suspend () -> String?): String? {
        val context = currentCoroutineContext()
        context.ensureActive()
        if (!MediaSearchResults.document(url, t) || html.length > 4 * 1024 * 1024 || html.count { it == '<' } > 60_000) return null
        fun checked(value: String?): String? {
            if (value == null) return null
            return try { MediaPublicGuide.rendered(t, url.toString(), value) { false }.excerpt }
                catch (_: MediaLookupFailure) { null }
        }
        val doc = Parser.htmlParser().setMaxDepth(128).parseInput(html, "")
        context.ensureActive()
        if (references != null) {
            doc.select("script,style,template,noscript,iframe,svg,form,[hidden],[inert],[aria-hidden=true]").remove()
            for (el in doc.select("[style]")) if (hidden.containsMatchIn(el.attr("style"))) el.remove()
            references.html(url, doc)
        }
        doc.select(OMIT).remove()
        for (el in doc.select("[style]")) if (hidden.containsMatchIn(el.attr("style"))) el.remove()
        val main = doc.select("main,[role=main]")
        val articles = doc.select("article")
        val root = when {
            main.size == 1 && articles.size <= 1 -> main.first()
            main.isEmpty() && articles.size == 1 -> articles.first()
            else -> null
        }
        // Keep field nesting for typed sections. Do not flatten an object into apparent root fields.
        doc.outputSettings().prettyPrint(false)
        val structured = root ?: doc.body()
        val typed = MediaPublicGuide.typedBody(t, url.toString(), structured.outerHtml())
        checked(typed)?.let { trace?.body = Body.TYPED; return it }
        if (root != null && root.selectFirst("section section,section > p > strong + code") == null) {
            // Preserve line and cell boundaries. Never use an unfinished cut across two operations.
            val boundary = root.select("h1,h2,h3,h4,h5,h6").firstOrNull { stop.containsMatchIn(it.text().trim()) }
            if (boundary != null) {
                var node: org.jsoup.nodes.Element? = boundary
                while (node != null && node != root) {
                    // A response can be a bare text node, not just another element.
                    // Remove from the tail so long sibling lists are not shifted repeatedly.
                    val container = node.parent() ?: break
                    while (container.childNodeSize() > node.siblingIndex() + 1) {
                        container.childNode(container.childNodeSize() - 1).remove()
                    }
                    if (node == boundary) node.remove()
                    node = container
                }
            }
            root.select("p,li,div,tr,pre,h1,h2,h3,h4,h5,h6,dt,dd,br").forEach { it.before(org.jsoup.nodes.TextNode("\n")); it.after(org.jsoup.nodes.TextNode("\n")) }
            root.select("td,th").forEach { it.after(org.jsoup.nodes.TextNode("|")) }
            val text = root.wholeText().lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.joinToString("\n")
            trace?.staticChars = text.length
            val result = when {
                text.length < 100 -> StaticRead.SHORT
                text.length > 24000 -> StaticRead.TOO_LARGE
                !request.containsMatchIn(text) -> StaticRead.NO_REQUEST
                else -> {
                    checked(text)?.let {
                        trace?.staticRead = StaticRead.ACCEPTED
                        trace?.body = Body.STATIC
                        return it
                    }
                    StaticRead.REJECTED
                }
            }
            trace?.staticRead = result
            // A visible overview or partial reference is useful navigation, not yet evidence.
            if (references != null && text.length in 100..24000) {
                trace?.body = Body.STATIC
                return text
            }
        } else trace?.staticRead = if (root == null) StaticRead.NO_SINGLE_ROOT else StaticRead.NESTED
        context.ensureActive()
        // Only an explicit publisher-declared representation of this exact path; ignore <base>,
        // redirects, locale links and credentials. Never synthesize a URL or follow arbitrary anchors.
        val path = url.encodedPath.trimEnd('/')
        val md = doc.head().select("link[rel=alternate][type=text/markdown][href]").mapNotNull { link ->
            val ref = link.attr("href").trim()
            if (ref.split('/').any { it == ".." || it == "." } || ref.any { it.isWhitespace() || it.isISOControl() }) return@mapNotNull null
            if ('?' in ref || '#' in ref || '@' in ref || '\\' in ref || '%' in ref) return@mapNotNull null
            url.resolve(ref)?.takeIf { it.host == url.host && it != url &&
                it.encodedPath in setOf("$path.md", "$path.markdown", path.removeSuffix(".html") + ".md") &&
                MediaSearchResults.document(it, t) }
        }.distinct().singleOrNull()
        if (md != null) {
            trace?.body = Body.ALTERNATE
            trace?.alternateRead = AlternateRead.READING
            val content = alternate(md)
            context.ensureActive()
            (checked(content) ?: content?.takeIf { references != null })?.let { trace?.alternateRead = AlternateRead.ACCEPTED; return it }
            trace?.alternateRead = if (content == null) AlternateRead.UNREADABLE else AlternateRead.REJECTED
        } else trace?.alternateRead = AlternateRead.NO_UNIQUE_LINK
        trace?.body = Body.RENDER
        return render()
    }
}
