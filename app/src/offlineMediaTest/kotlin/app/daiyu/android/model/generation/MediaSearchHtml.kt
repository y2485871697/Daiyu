package app.daiyu.android.model.generation

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser

/** Parse the fetched search page offline. Never resolve a base tag, load a resource, or
 * execute page code. Raw hrefs go through the same destination checks as RSS results. */
internal object MediaSearchHtml {
    private const val EXCLUDED = "nav,footer,aside,template,noscript,[hidden],[aria-hidden=true]," +
        "[data-ad],.result--ad,.b_ad,.b_adTop,.b_adBottom,.b_attribution,.b_cache,.b_menu,.b_moreLink,.b_deep,.result__url"
    private const val TITLE = ".sw-Card__titleMain,h2,h3,[role=heading],.b_title,.tilk"
    private const val SUMMARY = ".sw-Card__summary,.result__snippet,.b_caption p,.b_lineclamp2,.b_lineclamp3"

    suspend fun rows(html: String): String? {
        val context = currentCoroutineContext()
        context.ensureActive()
        // Limit DOM allocation even for a page made entirely of tiny tags.
        if (html.length > 4 * 1024 * 1024 || html.count { it == '<' } > 60_000) return null
        val doc = Parser.htmlParser().setMaxDepth(128).parseInput(html, "")
        context.ensureActive()
        doc.select(EXCLUDED).remove()
        val result = JSONArray()
        val seen = hashSetOf<String>()
        fun add(link: Element, heading: Element?, summary: Element?) {
            val href = link.attr("href").trim()
            if (href.length !in 1..4096 || href.startsWith('#') || href.startsWith("javascript:", true) ||
                href.startsWith("data:", true) || href in seen) return
            val title = heading?.text().orEmpty().ifBlank { link.text() }
                .ifBlank { link.attr("aria-label") }.ifBlank { link.attr("title") }
            if (title.isBlank()) return
            seen.add(href)
            result.put(JSONArray().put(href).put(title.take(220)).put(summary?.text().orEmpty().take(400)))
        }
        for (card in doc.select(".sw-Card.Algo,.b_algo,.result,#web > ol > li")) {
            context.ensureActive()
            if (result.length() == 32) break
            if (card.normalName() == "li" && card.parent()?.parent()?.id() == "web") {
                val first = card.firstElementChild() ?: continue
                if (first.normalName() == "a" && first.hasAttr("href"))
                    add(first, null, first.nextElementSibling()?.takeIf { it.normalName() == "div" })
                continue
            }
            val heading = card.selectFirst(TITLE)
            val titled = heading?.closest("a[href]")?.takeIf { it.parents().contains(card) }
                ?: heading?.selectFirst("a[href]")
            val link = titled ?: card.selectFirst("a.result__a[href]")
                ?: (if (card.hasClass("Algo")) null else card.selectFirst("a[href]")) ?: continue
            add(link, heading, card.selectFirst(SUMMARY) ?: card.selectFirst("p"))
        }
        return result.toString().takeIf { it.length <= 256 * 1024 }
    }
}
