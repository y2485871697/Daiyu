package app.daiyu.android.model.generation

import app.daiyu.android.model.LookupBrowserTrace
import app.daiyu.android.model.ProviderProtocol
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MediaSupplementTest {
    private val key = UUID.randomUUID().toString().take(6)
    private val id = "new$key-8.4"
    private val url = "https://manuals.$key-press.org/start"
    private val t = MediaTarget(id, "relay.domain.org", "chat", true, false, "")

    @Test fun weakResultsAreAugmentedBeforeSelectionAndNeverUsedAsEvidence() = runBlocking {
        for (video in listOf(false, true)) for (image in listOf(false, true)) {
            val target = t.copy(video = video, hasImage = image)
            val trace = LookupBrowserTrace()
            var calls = 0
            val list = MediaSearchResults.discover(target, "normal", trace) { request, rss, _ ->
                calls++
                assertFalse(rss)
                assertTrue(calls <= 3)
                if (calls == 1) """[["$url/post","News","Unrelated"]]""" else {
                    assertEquals("search.yahoo.co.jp", request.host)
                    val operation = if (video) "video generation" else if (image) "image editing" else "image generation"
                    assertEquals("$id $operation API" + if (calls == 2) " reference" else "", request.queryParameter("p"))
                    assertFalse(request.toString().contains(target.host))
                    JSONArray(listOf(url, "$url#duplicate", "$url/post", "https://${t.host}/doc",
                        "https://search.yahoo.co.jp/redir", "$url/login", "https://127.0.0.1/doc")
                        .map { listOf(it, "API reference", "Sample fields") }).toString()
                }
            }
            assertEquals(3, calls)
            assertEquals(listOf(url, "$url/post"), list.map { it.url.toString() })
            val log = JSONObject().also(trace::appendTo)
            assertEquals(2, log.getInt("supplemental_candidates"))
            assertFalse(key in log.toString())
        }
    }

    @Test fun traceDistinguishesTransportNoCardsAndPolicyWithoutLoggingContent() = runBlocking {
        for (state in listOf("DNS_OR_POLICY", "REDIRECT", "JSON", "NO_ROWS", "FILTERED", "BROAD")) {
            val trace = LookupBrowserTrace()
            suspend fun runLookup(log: LookupBrowserTrace?) = MediaSearchResults.discover(t, "normal", log) { req, _, attempt ->
                val term = req.queryParameter("p")
                if (term == null) """[["$url/news","News","Other"]]"""
                else if (!term.endsWith("reference")) "[]"
                else when (state) {
                    "DNS_OR_POLICY" -> { attempt?.networkError(java.net.UnknownHostException(id)); null }
                    "REDIRECT" -> { attempt?.status = 302; attempt?.stage = LookupBrowserTrace.Stage.REDIRECT; null }
                    "JSON" -> "not JSON"
                    "NO_ROWS" -> "[]"
                    "FILTERED" -> """[["$url/login","$id","Details"]]"""
                    else -> """[["$url/details","News","Other"]]"""
                }
            }
            assertEquals(runLookup(null), runLookup(trace))
            val doc = requireNotNull(trace.start(LookupBrowserTrace.Page.DOCUMENT))
            doc.sampled("$id short"); doc.sampled(""); doc.asset(false); doc.asset(true); doc.finish()
            val log = JSONObject().also(trace::appendTo)
            val pages = log.getJSONArray("browser_pages")
            val ref = pages.getJSONObject(1)
            assertEquals("REFERENCE", ref.getString("page"))
            assertTrue(ref.getLong("elapsed_ms") >= 0)
            when (state) {
                "NO_ROWS" -> assertEquals(0, ref.getInt("rows"))
                "FILTERED" -> assertEquals(1, ref.getInt("reject_action"))
                "BROAD" -> assertEquals("BROAD", pages.getJSONObject(2).getString("page"))
                else -> assertEquals(state, ref.getString("stage"))
            }
            val snapshot = pages.getJSONObject(pages.length() - 1)
            assertEquals("EMPTY", snapshot.getString("snapshot"))
            assertEquals(2, snapshot.getInt("samples")); assertEquals(id.length + 6, snapshot.getInt("peak_chars"))
            assertEquals(2, snapshot.getInt("asset_requests")); assertEquals(1, snapshot.getInt("asset_served"))
            for (text in listOf(url, id, t.host, "News", "Details", "normal")) assertFalse(text in log.toString())
        }
    }

    @Test fun bothSupplementalAttemptsLeaveRoomForTheDocument() = runBlocking {
        val trace = LookupBrowserTrace()
        MediaSearchResults.discover(t, "normal", trace) { request, rss, _ ->
            when {
                rss -> "<rss><channel/></rss>"
                request.queryParameter("p") != null -> """[["$url","News","Other"]]"""
                else -> "[]"
            }
        }
        assertNotNull(trace.start(LookupBrowserTrace.Page.DOCUMENT))
        for (page in LookupBrowserTrace.Page.entries) assertNull(trace.start(page))
        val list = JSONObject().also(trace::appendTo).getJSONArray("browser_pages")
        assertEquals(listOf("DUCK", "BING", "BING_RSS", "REFERENCE", "BROAD", "DOCUMENT"),
            (0 until list.length()).map { list.getJSONObject(it).getString("page") })
    }

    @Test fun strongPrimaryStopsAndCancellationEscapes() {
        var calls = 0
        runBlocking {
            MediaSearchResults.discover(t, "normal", null) { _, _, _ ->
                calls++; """[["$url","$id API reference","Text to video"]]"""
            }
        }
        assertEquals(1, calls)
        assertThrows(CancellationException::class.java) {
            runBlocking { MediaSearchResults.discover(t,"normal",null) { _,_,_ -> calls++; throw CancellationException() } }
        }
        assertEquals(2, calls)
    }

    @Test fun referenceStopsOnRelevantPageOrFailureAndBroadResultsCannotDisplaceIt() = runBlocking {
        for (payload in listOf(null, "[]", "not JSON", """[["$url","$id video generation API reference","Details"]]""")) {
            var calls = 0
            val results = MediaSearchResults.discover(t, "normal", null) { _, _, _ ->
                when (++calls) {
                    1 -> """[["$url/news","News","Other"]]"""
                    2 -> payload
                    else -> error("unnecessary search")
                }
            }
            assertEquals(2, calls)
            assertEquals(if (payload?.contains(id) == true) 2 else 1, results.size)
        }
        var calls = 0
        val merged = MediaSearchResults.discover(t, "normal", null) { _, _, _ ->
            val page = ++calls
            JSONArray((1..16).map { listOf("$url/$page/$it", "Guide", "Details") }).toString()
        }
        assertEquals(3, calls)
        assertEquals(24, merged.size)
        for (page in 1..3) assertTrue(merged.any { it.url.toString() == "$url/$page/1" })
    }

    @Test fun nestedFieldsSurviveSelectedHtmlIncludingEnglishRangeAndCase() {
        val group = "knobs$key"
        val html = """<main><h1>Video generation API reference</h1><p>Text-to-video for animators.</p>
            <h2>POST /create</h2><h3>Request body</h3><p><strong>model</strong> <code>string</code></p>
            <p>Valid values:</p><ul><li><code>$id</code></li></ul>
            <p><strong>$group</strong> <code>object</code></p><section><p>Properties</p>
            <p><strong>canvas</strong> <code>string</code> (Optional)</p><p>Ratios: 2:1 or 3:2</p>
            <p><strong>grade</strong> <code>string</code> (Optional)</p><p>Levels: 540P, 900P</p>
            <p><strong>ticks</strong> <code>integer</code> (Optional)</p><p>Use an integer within [3, 9] seconds.</p>
            </section><h3>Response</h3><p>8000P</p></main>"""
        val body = requireNotNull(MediaPublicGuide.typedBody(t,url,html))
        assertFalse("8000P" in body)
        assertNull(MediaPublicGuide.typedBody(t,url,html.replace(id,"$id-plus")))
        val doc = MediaLookupDocument.rendered(t,url,body) { false }
        val axes = """{"ratios":["2:1","3:2"],"resolutions":["540p","900p"],"durationRange":{"min":3,"max":9,"step":1}}"""
        val reply = """{"parameters":$axes,"allow":[$axes],"binding":{"model":"$id","input":"文生视频",
            "fields":{"ratio":{"path":"$group.canvas","type":"string"},"resolution":{"path":"$group.grade","type":"string"},
            "duration":{"path":"$group.ticks","type":"integer"}},"tiers":{"540p":"540P","900p":"900P"}}}"""
        val message = JSONObject().put("role","assistant").put("content",reply).toString()
        val ev = doc.extract(ProviderProtocol.CHAT_COMPLETIONS,listOf(message),null) {}
        assertTrue(ev.selectable)
        val option = requireNotNull(ev.resolve(t,true)?.choice("3:2","900p",7))
        val wire = JSONObject().also(PublisherParameters.resolve(t,option,requireNotNull(ev.publisher))::write).getJSONObject(group)
        assertEquals("900P",wire.getString("grade")); assertEquals(7,wire.get("ticks"))
        assertEquals("3:2",wire.getString("canvas"))
    }

    @Test fun markdownKeepsOnlyCompleteRequestDataAndProse() {
        val doc = """# Video generation
            Use $id for text-to-video. Set the optional configuration separately.
            ```bash
            curl -X POST https://host.domain.org/example
            -H 'Authorization: Bearer REDACT'
            -d '{"model":"$id","frame":"16:9","level":"960p","length":9}'
            ```
            ```json
            {"result":"not-an-option"}
            ```
            ### Duration
            Set `length` from 1 to 12 seconds. The default is 9.
        """.trimIndent()
        val text = requireNotNull(MediaDocumentText.markdown(doc.toByteArray()))
        assertTrue("960p" in text && "from 1 to 12" in text)
        for (part in listOf("https://","REDACT","not-an-option","Authorization")) assertFalse(part in text)
        assertNull(MediaDocumentText.markdown(byteArrayOf(-1)))
        assertNull(MediaDocumentText.markdown("<html>$doc".toByteArray()))
        assertThrows(MediaLookupFailure::class.java) { MediaLookupDocument.rendered(t,url,text.replace(id,"$id-plus")) { false } }
    }
}
