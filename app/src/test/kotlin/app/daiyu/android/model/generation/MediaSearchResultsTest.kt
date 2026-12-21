package app.daiyu.android.model.generation

import app.daiyu.android.model.LookupBrowserTrace
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MediaSearchResultsTest {
    private val target = MediaTarget("unknown-8-preview", "relay.domain.org", "chat", true, false, "private-slot")
    private val query = "unknown-8-preview text to video official API documentation request parameters"
    private val url = "https://docs.newpublisher.org/api/generate"
    private fun item(link: String) = """<item><title>API &amp; Reference</title><link>$link</link>
        <description><![CDATA[<b>Request fields</b>]]></description></item>"""
    private fun feed(items: String) = "<rss version='2.0'><channel><link>https://www.bing.com/search</link>$items</channel></rss>"

    @Test fun noDuckResponseAndZeroHtmlRowsUseOneFeedAndKeepDocumentSlot() = runBlocking {
        val trace = LookupBrowserTrace()
        val hosts = mutableListOf<String>()
        val candidates = MediaSearchResults.find(target, query, trace) { request, rss, attempt ->
            assertEquals(query, request.queryParameter("q"))
            assertEquals(if (rss) setOf("q", "format") else setOf("q"), request.queryParameterNames)
            assertFalse(request.toString().contains(target.host))
            hosts.add(request.host)
            when (hosts.size) {
                1 -> { attempt!!.status = 202; null }
                2 -> { attempt!!.status = 200; attempt.resultHint = true; "[]" }
                else -> {
                    assertTrue(rss)
                    assertEquals("rss", request.queryParameter("format"))
                    feed(item("$url?track=drop&amp;other=drop#section") + item(url))
                }
            }
        }
        assertEquals(listOf("html.duckduckgo.com", "www.bing.com", "www.bing.com"), hosts)
        assertEquals(url, candidates.single().url.toString())
        assertTrue("Request fields" in candidates.single().description)
        assertFalse("drop" in candidates.single().description)
        assertNotNull(trace.start(LookupBrowserTrace.Page.DOCUMENT))
        assertNull(trace.start(LookupBrowserTrace.Page.DOCUMENT))
        val log = JSONObject().also(trace::appendTo)
        val pages = log.getJSONArray("browser_pages")
        assertEquals(0, pages.getJSONObject(1).getInt("rows"))
        assertEquals("BING_RSS", pages.getJSONObject(2).getString("page"))
        assertEquals(1, pages.getJSONObject(2).getInt("accepted"))
        assertEquals(1, pages.getJSONObject(2).getInt("reject_duplicate"))
        for (text in listOf(url, target.model, target.host, "Request fields")) assertFalse(text in log.toString())
    }

    @Test fun declinedFeedKeepsOnlyAggregateHintsWithoutChangingCandidates() = runBlocking {
        for (video in listOf(false, true)) for (image in listOf(false, true)) {
            val t = target.copy(video = video, hasImage = image)
            val trace = LookupBrowserTrace()
            val mode = mediaInputMode(video, image)
            val rows = feed(item("$url/a").replace("Request fields", "Unknown 8 Preview $mode") +
                item("$url/b").replace("Request fields", "unknown-8-preview-plus tutorial") +
                item("$url/c").replace("Request fields", "x".repeat(265) + " unknown-8-preview") +
                item("$url/d").replace("API &amp; Reference", "unknown-8-preview") +
                item("$url/d") + item("https://docs.newpublisher.org/") + item("https://${t.host}/doc") +
                item("$url/e").replace("Request fields", t.host) + item("$url/login"))
            suspend fun load(log: LookupBrowserTrace?) = MediaSearchResults.find(t, query, log) { _, rss, _ ->
                if (rss) rows else "[]"
            }
            val candidates = load(trace)
            assertEquals(load(null), candidates)
            assertEquals(4, candidates.size)
            trace.noteChoice(JSONObject().put("index", -1), candidates.size)
            val log = JSONObject().also(trace::appendTo)
            assertEquals("DECLINED", log.getString("browser_choice"))
            val page = log.getJSONArray("browser_pages").getJSONObject(2)
            assertEquals(9, page.getInt("rows"))
            assertEquals(4, page.getInt("accepted"))
            val hints = page.getJSONObject("candidate_hints")
            assertEquals(2, hints.getInt("model"))
            assertEquals(3, hints.getInt("docs"))
            for (key in listOf("model_in_heading_or_path", "mode", "model_and_mode", "model_mode_docs",
                "unrelated", "clipped", "model_before_clip", "reject_home", "reject_relay", "reject_mention"))
                assertEquals(key, 1, hints.getInt(key))
            for (secret in listOf("newpublisher", t.host, t.model, mode, "Request fields", "Unknown 8 Preview"))
                assertFalse(secret in log.toString())
        }
    }

    @Test fun explicitDeclineIsNotAMalformedSelection() {
        val trace = LookupBrowserTrace()
        for ((value, expected) in listOf(0 to "SELECTED", -1 to "DECLINED", 4 to "INVALID_INDEX",
            -2 to "INVALID_INDEX", "-1" to "INVALID_SHAPE")) {
            trace.noteChoice(JSONObject().put("index", value), 4)
            assertEquals(expected, JSONObject().also(trace::appendTo).getString("browser_choice"))
        }
        trace.noteChoice(JSONObject().put("index", -1).put("extra", "private"), 4)
        assertEquals("INVALID_SHAPE", JSONObject().also(trace::appendTo).getString("browser_choice"))
    }

    @Test fun bothFormatsExcludeActionsTrackersRelayCredentialsAndPrivateLocations() = runBlocking {
        val bad = listOf("https://127.0.0.1/local", "https://relay.domain.org/docs", "https://sub.relay.domain.org/docs",
            "https://user:pass@docs.newpublisher.org/api", "https://www.bing.com/other", "https://docs.newpublisher.org/login",
            "https://docs.newpublisher.org:9443/api", "https://host.invalid/docs", "http://docs.newpublisher.org/api")
        var count = 0
        val candidates = MediaSearchResults.find(target, query, null) { _, rss, _ ->
            count++
            if (rss) feed(bad.joinToString("") { item(it) })
            else JSONArray(bad.map { listOf(it, "API", "docs") }).toString()
        }
        assertEquals(3, count)
        assertTrue(candidates.isEmpty())
    }

    @Test fun firstValidHtmlStopsSearchAndCleansKnownRedirectsInAllModes() = runBlocking {
        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString("$url?click=drop#fragment".toByteArray())
        for (video in listOf(true, false)) for (image in listOf(true, false)) {
            var calls = 0
            val candidates = MediaSearchResults.find(target.copy(video = video, hasImage = image), query, null) { _, rss, _ ->
                calls++
                assertFalse(rss)
                if (video && calls == 1) null else {
                    val link = if (video) "/ck/a?u=a1$encoded" else "/l/?uddg=https%3A%2F%2Fdocs.newpublisher.org%2Fapi%2Fgenerate"
                    JSONArray().put(JSONArray().put(link).put("API").put("docs ?click=drop")).toString()
                }
            }
            assertEquals(if (video) 2 else 1, calls)
            assertEquals(url, candidates.single().url.toString())
            assertFalse("drop" in candidates.single().description)
        }
    }

    @Test fun researchRanksBeforeCutoffAndSkipsExtraIndexForStrongLabels() = runBlocking {
        for (video in listOf(false,true)) for (image in listOf(false,true)) {
            val t = target.copy(video=video,hasImage=image)
            val mode = mediaInputMode(video,image)
            val cards = JSONArray()
            for (i in 1..9) cards.put(JSONArray(listOf("$url/$i", "$mode API reference", "related family")))
            cards.put(JSONArray(listOf("$url/end", "${t.model} $mode API reference", "Details")))
            var requests = 0
            val result = MediaSearchResults.research(t,query,null) { _,rss,_ ->
                assertEquals(1,++requests); assertFalse(rss); cards.toString()
            }
            assertEquals(8,result.size)
            assertEquals("$url/end",result.first().url.toString())
        }
    }

    @Test fun researchAugmentsWeakHitsOnceAndKeepsBothIndexesBoundedAndPrivate() = runBlocking {
        for (video in listOf(false,true)) for (image in listOf(false,true)) {
            val t = target.copy(video=video,hasImage=image)
            val mode = mediaInputMode(video,image)
            val trace = LookupBrowserTrace()
            suspend fun lookup(log: LookupBrowserTrace?): List<MediaSearchResults.Candidate> {
                val hosts = mutableListOf<String>()
                val result = MediaSearchResults.research(t,query,log) { request,rss,_ ->
                    assertFalse(rss); assertFalse(request.host in hosts); hosts.add(request.host)
                    val cards = JSONArray()
                    fun card(path: String, title: String, snippet: String = "Details") {
                        cards.put(JSONArray(listOf(path,title,snippet)))
                    }
                    if (hosts.size == 1) {
                        assertEquals(query,request.queryParameter("q"))
                        for (i in 1..8) card("$url/$i", "$mode API reference", "${t.model}-sibling")
                    } else {
                        assertEquals(query,request.queryParameter("p"))
                        val title = "${t.model} $mode API reference"
                        for (i in 1..16) card("$url/alt/$i", "$mode API reference")
                        for (bad in listOf("https://${t.host}/docs", "https://127.0.0.1/docs", "$url/login")) card(bad,title)
                        card("$url/tutorial", "Tutorial $title")
                        card("$url/end",title)
                        card("$url/1",title)
                        card("$url/2",t.model)
                    }
                    cards.toString()
                }
                assertEquals(listOf("html.duckduckgo.com","search.yahoo.co.jp"),hosts)
                return result
            }
            val result = lookup(trace)
            assertEquals(lookup(null),result)
            assertEquals(16,result.map { it.url }.distinct().size)
            assertEquals(16,result.size)
            assertEquals(setOf("$url/end","$url/1"),result.take(2).map { it.url.toString() }.toSet())
            assertEquals(2,result.count { MediaPublicGuide.relevant(t,it.description) })
            for (i in 1..8) assertTrue(result.any { it.url.toString() == "$url/$i" })
            val log = JSONObject().also(trace::appendTo)
            val pages = log.getJSONArray("browser_pages")
            assertEquals("REFERENCE",pages.getJSONObject(1).getString("page"))
            for (word in listOf(t.model, t.host, url, query, mode, "sibling")) assertFalse(word in log.toString())
        }
    }

    @Test fun weakResearchDoesNotReplayAfterRefusalTimeoutOrCancellation() = runBlocking {
        val weak = """[["$url","Developer API reference","Request parameters"]]"""
        for (outcome in listOf("empty","pending","403","429","timeout","cancel")) {
            var calls = 0
            val result = runCatching {
                MediaSearchResults.research(target,query,null) { _,_,a ->
                    when (++calls) {
                        1 -> weak
                        2 -> when (outcome) {
                            "empty" -> "[]"
                            "cancel" -> throw CancellationException()
                            "timeout" -> { a.timedOut = true; weak }
                            else -> {
                                a.stage = LookupBrowserTrace.Stage.HTTP
                                a.status = if (outcome == "pending") 202 else outcome.toInt()
                                weak.replace("/generate", "/not-a-result")
                            }
                        }
                        else -> error("replayed search")
                    }
                }
            }
            assertEquals(2,calls)
            when (outcome) {
                "empty", "pending" -> assertEquals(url,result.getOrThrow().single().url.toString())
                "cancel" -> assertTrue(result.exceptionOrNull() is CancellationException)
                else -> assertTrue(result.exceptionOrNull() is MediaLookupFailure)
            }
        }
    }

    @Test fun rejectsInvalidFeedsAndDoesNotRetryRefusedPages() = runBlocking {
        val valid = feed(item(url))
        for (bad in listOf("<!DOCTYPE rss>" + valid, "<html>$valid</html>", valid.dropLast(1),
            valid + " ".repeat(131072), feed("<other>${item(url)}</other>"), feed("<item><link>$url</link></item>"))) {
            assertTrue(MediaSearchResults.find(target, query, null) { _, rss, _ -> if (rss) bad else "[]" }.isEmpty())
        }
        var calls = 0
        assertTrue(MediaSearchResults.find(target, query, null) { _, _, _ -> calls++; null }.isEmpty())
        assertEquals(2, calls)
        try {
            MediaSearchResults.find(target, query, null) { _, _, _ -> calls++; throw CancellationException() }
            fail("cancelled lookup continued")
        } catch (_: CancellationException) { assertEquals(3, calls) }
    }

    @Test fun feedItemsAreBoundedAndNeverReplaceDocumentEvidence() = runBlocking {
        val items = (1..40).joinToString("") { item("$url/$it") }
        val candidates = MediaSearchResults.find(target, query, null) { _, rss, _ -> if (rss) feed(items) else "[]" }
        assertEquals(8, candidates.size)
        assertThrows(MediaLookupFailure::class.java) {
            MediaLookupDocument.rendered(target, url, candidates.first().description) { false }
        }
        Unit
    }

    @Test fun extractsMobileCardsWithoutNavigationOrAds() = runBlocking {
        val html = """<!doctype html><meta charset="utf-8">
                <nav><h2><a href="$url/nav">ignore</a></h2></nav>
                <div class="b_ad"><div class="b_algo"><a href="$url/ad"><h2>ignore</h2></a></div></div>
                <li class="b_algo"><a href="$url/mobile"><h2>Nested title</h2></a><p>Request fields</p></li>
                <div class="b_algo"><a href="$url/card"><span>Mobile card</span></a></div>
                <div class="b_algo"><a href="$url/role"><span role="heading">API</span></a></div>
                <li class="b_algo"><h2><a href="$url/desktop">Desktop</a></h2></li>
                <div class="result"><a class="result__a" href="$url/duck">Duck</a></div>
                <div class="sw-Card Algo Algo-Default"><section><div><a href="$url/compact">
                <div>host label</div><h3 class="sw-Card__titleMain"><b>Generation</b> API</h3>
                <div><p class="sw-Card__summary">Request details</p></div></a></div></section></div>
                <div class="sw-Card Algo" data-ad><a href="$url/paid"><h3>Paid</h3></a></div>
                <div id="web"><ol><li><a href="$url/organic"><b>API</b> reference</a><div>Model fields</div></li>
                <li data-ad><a href="$url/ad2">Sponsored</a></li></ol></div>
                <div><a href="$url/nav2">navigation</a></div>
                <template><div class="result"><a href="$url/template">fake</a></div></template>
                <script>const item = '<div class="b_algo"><a href="$url/script">fake</a></div>';</script>
                <div hidden><div class="result"><a href="$url/hidden">fake</a></div></div>"""
        val rows = JSONArray(requireNotNull(MediaSearchHtml.rows(html)))
        val cards = (0 until rows.length()).map { rows.getJSONArray(it) }.associateBy { it.getString(0).substringAfterLast('/') }
        assertEquals(7, rows.length())
        assertEquals("Generation API", cards.getValue("compact").getString(1))
        assertEquals("Request details", cards.getValue("compact").getString(2))
        assertEquals("Model fields", cards.getValue("organic").getString(2))
        assertEquals(setOf("mobile", "card", "role", "desktop", "duck", "organic", "compact"), cards.keys)
    }

    @Test fun downloadedSearchHtmlUsesOnlyCheckedDestinationsAndBoundedRows() = runBlocking {
        val html = """<base href="https://ignore.org/"><script>${"x".repeat(433077)}</script>
            <div class="sw-Card Algo"><a href="$url?foo=1&amp;y=2" ping="/tracking">
            <div>Site</div><h3 class="sw-Card__titleMain"><b>Request</b> &amp; parameters</h3>
            <p class="sw-Card__summary">Example fields</p></a></div>""" +
            listOf("/path", "https://127.0.0.1/api", "https://relay.domain.org/api", "$url/login", "$url#dup")
                .joinToString("") { """<li class="b_algo"><h2><a href="$it">Not another document</a></h2></li>""" }
        val candidates = MediaSearchResults.find(target, query, null) { _, _, _ -> MediaSearchHtml.rows(html) }
        assertEquals(url, candidates.single().url.toString())
        assertTrue(candidates.single().description.contains("Request & parameters"))
        val many = (1..40).joinToString("") { """<div class="result"><a href="$url/$it">Title</a></div>""" }
        assertEquals(32, JSONArray(requireNotNull(MediaSearchHtml.rows(many))).length())
        assertNull(MediaSearchHtml.rows("<i>".repeat(60_001)))
        assertEquals("[]", MediaSearchHtml.rows("<p>verify you are human</p>"))
    }
}
