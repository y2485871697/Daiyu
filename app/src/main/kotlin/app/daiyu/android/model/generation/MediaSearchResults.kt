package app.daiyu.android.model.generation

import app.daiyu.android.GenerationPublicNetworkHttp
import app.daiyu.android.model.LookupBrowserTrace
import app.daiyu.android.model.LookupBrowserTrace.Attempt
import app.daiyu.android.model.LookupBrowserTrace.Attempt.Hint
import app.daiyu.android.model.LookupBrowserTrace.Page
import app.daiyu.android.model.LookupBrowserTrace.Reject
import app.daiyu.android.model.LookupBrowserTrace.Stage
import java.io.StringReader
import java.util.Base64
import javax.xml.parsers.SAXParserFactory
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.helpers.DefaultHandler

/** Discovery only. Every format passes the same destination checks before the single model choice. */
internal object MediaSearchResults {
    private val duck = "https://html.duckduckgo.com/html/".toHttpUrl()
    private val bing = "https://www.bing.com/search".toHttpUrl()
    private val feed = bing.newBuilder().addQueryParameter("format", "rss").build()
    val ACTION = Regex("(?i)/(?:logout|login|sign-?in|sign-?out|oauth|delete|unsubscribe|redirect|track|click|confirm|activate|revoke|remove)(?:/|$)")

    private val alternate = "https://search.yahoo.co.jp/search".toHttpUrl()

    // A nonempty result list is not a successful search if it has no relevant developer pages.
    // Merge before the only selection. Neither a search URL nor a snippet can authorize a read.
    suspend fun discover(t: MediaTarget, query: String, trace: LookupBrowserTrace?,
        fetch: suspend (HttpUrl, Boolean, Attempt?) -> String?): List<Candidate> {
        val initial = find(t, query, trace, fetch)
        val id = t.model.substringAfterLast('/')
        if (id.isBlank() || initial.any { MediaPublicGuide.relevant(t, it.description) }) return initial
        currentCoroutineContext().ensureActive()
        val operation = if (t.video) "video generation" else if (t.hasImage) "image editing" else "image generation"
        // An organic results page may contain only aggregators. Prefer reference pages;
        // try a broader operation query only after an actual but weak result, never a refusal.
        suspend fun supplement(kind: Page, term: String): List<Candidate> {
            currentCoroutineContext().ensureActive()
            val search = alternate.newBuilder().addQueryParameter("p", term).build()
            val attempt = trace?.start(kind)
            try {
                val rows = fetch(search, false, attempt)
                currentCoroutineContext().ensureActive()
                return rows?.let { parseCandidates(it, search, t, attempt, 16) }.orEmpty()
            } finally {
                attempt?.finish()
            }
        }
        val reference = supplement(Page.REFERENCE, "$id $operation API reference")
        val extra = if (reference.isNotEmpty() && reference.none { MediaPublicGuide.relevant(t, it.description) }) {
            val broad = supplement(Page.BROAD, "$id $operation API")
            // Do not let one full page crowd out the other or the original candidates.
            (reference.take(8) + broad.take(8) + reference.drop(8) + broad.drop(8))
                .distinctBy { it.url }.take(16)
        } else reference
        trace?.supplementalCandidates = extra.size
        var remaining = 24000
        return (extra + initial).distinctBy { it.url }.take(24).takeWhile {
            remaining -= it.description.length
            remaining >= 0
        }
    }

    suspend fun find(t: MediaTarget, query: String, trace: LookupBrowserTrace?,
        fetch: suspend (HttpUrl, Boolean, Attempt?) -> String?): List<Candidate> {
        for ((kind, base) in listOf(Page.DUCK to duck, Page.BING to bing, Page.BING_RSS to feed)) {
            currentCoroutineContext().ensureActive()
            val rss = kind == Page.BING_RSS
            val search = base.newBuilder().addQueryParameter("q", query).build()
            val attempt = trace?.start(kind)
            try {
                val raw = fetch(search, rss, attempt)
                // Only consult the feed after an empty parsed Bing page. No replay on HTTP refusal.
                if (raw == null) {
                    if (kind == Page.DUCK) continue
                    break
                }
                currentCoroutineContext().ensureActive()
                val rows = if (rss) feedRows(raw) ?: break else raw
                val candidates = parseCandidates(rows, search, t, attempt)
                if (candidates.isNotEmpty()) return candidates
            } finally {
                attempt?.finish()
            }
        }
        return emptyList()
    }

    // Parse only direct RSS item fields. Reject declarations before parsing, disable external
    // resolution, and bound the input, nesting, item count and text regardless of the HTTP layer.
    private fun feedRows(xml: String): String? {
        if (xml.length !in 1..131072 || "<!DOCTYPE" in xml || "<!ENTITY" in xml ||
            '\u0000' in xml || '\uFFFD' in xml) return null
        val rows = JSONArray()
        return runCatching {
            val handler = object : DefaultHandler() {
                private val path = mutableListOf<String>()
                private val fields = mutableMapOf<String, StringBuilder>()
                override fun resolveEntity(publicId: String?, systemId: String?): InputSource = throw SAXException()
                override fun startElement(uri: String?, local: String?, name: String, attrs: Attributes) {
                    require(path.size < 32)
                    path.add(name)
                    if (path.size == 1) require(name == "rss")
                    if (path.size == 3) fields.clear()
                    if (path.size == 4 && path[1] == "channel" && path[2] == "item" &&
                        name in setOf("title", "link", "description")) {
                        require(!fields.containsKey(name))
                        fields[name] = StringBuilder()
                    }
                }
                override fun characters(ch: CharArray, start: Int, length: Int) {
                    if (path.size != 4) return
                    val field = fields[path.last()] ?: return
                    if (field.length <= 4096) field.append(ch, start, minOf(length, 4097 - field.length))
                }
                override fun endElement(uri: String?, local: String?, name: String) {
                    if (path.size == 3 && name == "item" && rows.length() < 32) {
                        val link = fields["link"]?.takeIf { it.length <= 4096 }?.toString()?.trim().orEmpty()
                        val title = fields["title"]?.toString()?.trim().orEmpty()
                        if (link.startsWith("https://") && link.length <= 4096 && title.isNotBlank()) {
                            val snippet = fields["description"]?.toString().orEmpty().replace(Regex("<[^<>]*>"), " ")
                            rows.put(JSONArray().put(link).put(title.take(220)).put(snippet.take(400)))
                        }
                    }
                    path.removeAt(path.lastIndex)
                }
            }
            SAXParserFactory.newInstance().newSAXParser().parse(InputSource(StringReader(xml)), handler)
            rows.toString()
        }.getOrNull()
    }

    // The fallback accepts only actual RSS item roots, not snippets or links embedded in markup.
    fun indexRoots(xml: String): List<Pair<String, String>> {
        val rows = JSONArray(feedRows(xml) ?: return emptyList())
        return (0 until rows.length()).mapNotNull { i ->
            val row = rows.getJSONArray(i)
            val url = row.getString(0)
            val host = url.toHttpUrlOrNull()?.host ?: return@mapNotNull null
            if (!url.equals("https://$host", true) && !url.equals("https://$host/", true)) return@mapNotNull null
            host to row.getString(1)
        }
    }

    data class Candidate(val url: HttpUrl, val description: String)

    private fun parseCandidates(raw: String, search: HttpUrl, t: MediaTarget, attempt: Attempt?, limit: Int = 8): List<Candidate> {
        attempt?.stage = Stage.JSON
        val rows = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        attempt?.stage = Stage.FILTER
        attempt?.rows = rows.length()
        val found = linkedMapOf<HttpUrl, Candidate>()
        for (i in 0 until minOf(rows.length(), 32)) {
            val row = rows.optJSONArray(i) ?: continue
            val url = runCatching { destination(search, row.getString(0)) }.getOrNull()
            if (url == null) { attempt?.reject(Reject.DESTINATION); continue }
            if (!document(url, t, attempt)) continue
            val title = label(row.optString(1), 140)
            if (title.isBlank()) { attempt?.reject(Reject.TITLE); continue }
            val snippet = label(row.optString(2), 260)
            val description = "${url.host}${url.encodedPath} | $title | $snippet"
            if (t.host.isNotBlank() && description.contains(t.host, ignoreCase = true)) {
                attempt?.hint(Hint.REJECT_MENTION)
                attempt?.reject(Reject.SOURCE)
                continue
            }
            if (found.putIfAbsent(url, Candidate(url, description)) != null)
                attempt?.reject(Reject.DUPLICATE)
            else if (attempt != null) {
                MediaPublicGuide.noteCandidate(attempt, t, "${url.host}${url.encodedPath} | $title", description,
                    label(row.optString(1), 220), label(row.optString(2), 400))
            }
            if (found.size == limit) break
        }
        attempt?.accepted = found.size
        attempt?.stage = Stage.DONE
        return found.values.toList()
    }

    private fun label(value: String, limit: Int): String = value
        .replace(Regex("(?i)https?://\\S+|(?:[?&#]|%3f|%26|%23)\\S+|\\b(?:uddg|msclkid|u|url)=\\S+"), " ")
        .replace(Regex("[\\p{C}\\s|]+"), " ").trim().take(limit)

    // Unwrap known search links locally. Never visit a click tracker, or retain query/fragment.
    private fun destination(search: HttpUrl, href: String): HttpUrl? {
        val link = search.resolve(href) ?: return null
        val target = when {
            link.host.on("duckduckgo.com") && link.encodedPath.trim('/') == "l" ->
                link.queryParameter("uddg")?.toHttpUrlOrNull()
            link.host.on("bing.com") && link.encodedPath == "/ck/a" -> {
                val u = link.queryParameter("u") ?: return null
                if (u.startsWith("a1")) String(Base64.getUrlDecoder().decode(u.drop(2)), Charsets.UTF_8)
                    .toHttpUrlOrNull() else u.toHttpUrlOrNull()
            }
            else -> link
        } ?: return null
        return target.newBuilder().query(null).fragment(null).build()
    }

    private fun String.on(domain: String) = this == domain || endsWith(".$domain")

    fun document(url: HttpUrl, t: MediaTarget, attempt: Attempt? = null): Boolean {
        var reason = Reject.HOST
        val allowed = runCatching {
            if (url.host != GenerationPublicNetworkHttp.checkedHost(url.toString()) || url.port != 443) return@runCatching false
            reason = Reject.SEARCH
            if (url.host.on("duckduckgo.com") || url.host.on("bing.com") || url.host.on("yahoo.co.jp")) return@runCatching false
            reason = Reject.ACTION
            if (ACTION.containsMatchIn(url.encodedPath)) return@runCatching false
            reason = Reject.SOURCE
            MediaDiscovery.allowed(url.toString(), t)
        }.getOrDefault(false)
        if (!allowed && attempt != null) {
            attempt.reject(reason)
            if (reason == Reject.SOURCE) {
                if (url.encodedPath == "/") attempt.hint(Hint.REJECT_HOME)
                if (url.host.on(t.host.lowercase()) || t.host.lowercase().on(url.host)) attempt.hint(Hint.REJECT_RELAY)
            }
        }
        return allowed
    }

    // Mobile results can wrap a heading in an anchor or omit h2/h3 entirely. Stay inside
    // the organic card for the broader match; never enumerate arbitrary navigation links.
    const val RESULTS = """(() => {
        const out = [], seen = new Set();
        const add = (a, box, heading) => {
            if (!a || !box || out.length >= 32 || a.closest('.result--ad,.b_ad,.b_adTop,.b_adBottom,[data-ad],nav,footer')) return;
            const href = (a.getAttribute('href') || '').trim();
            if (!href || href.length > 4096 || seen.has(href) || /^(#|javascript:|data:)/i.test(href)) return;
            const label = ((heading && heading.textContent) || a.textContent || '').trim() ||
                a.getAttribute('aria-label') || a.getAttribute('title') || '';
            if (!label.trim()) return;
            const s = box.querySelector(':scope > a + div,.sw-Card__summary,.result__snippet,.b_caption p,.b_lineclamp2,.b_lineclamp3,p');
            seen.add(href);
            out.push([href, label.slice(0,220), s ? s.textContent.slice(0,400) : '']);
        };
        for (const box of document.querySelectorAll('.sw-Card.Algo')) {
            const heading = box.querySelector('.sw-Card__titleMain,h2,h3,[role=heading]');
            const a = heading && heading.closest('a[href]');
            if (a && box.contains(a)) add(a, a, heading);
            if (out.length >= 32) return out;
        }
        for (const a of document.querySelectorAll('#web > ol > li > a[href]:first-child')) {
            add(a, a.parentElement, null);
        }
        for (const a of document.querySelectorAll('a.result__a,h2 a[href],h3 a[href]')) {
            add(a, a.closest('.result,.b_algo,article,li') || a.parentElement, null);
            if (out.length >= 32) return out;
        }
        for (const box of document.querySelectorAll('.b_algo,.result')) {
            const heading = box.querySelector('h2,h3,[role=heading],.b_title,.tilk');
            const link = heading && (heading.closest('a[href]') || heading.querySelector('a[href]'));
            if (link) add(link, box, heading);
            else {
                const before = out.length;
                for (const a of box.querySelectorAll('a[href]')) {
                    if (a.closest('.b_attribution,.b_cache,.b_menu,.b_moreLink,.b_deep,.result__url')) continue;
                    add(a, box, heading);
                    if (out.length !== before) break;
                }
            }
            if (out.length >= 32) break;
        }
        return out;
    })()"""
}
