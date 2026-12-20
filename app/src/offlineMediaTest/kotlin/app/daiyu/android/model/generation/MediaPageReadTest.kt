package app.daiyu.android.model.generation

import app.daiyu.android.model.LookupBrowserTrace
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MediaPageReadTest {
    private val suffix = UUID.randomUUID().toString().take(8)
    private val id = "prism${suffix}v-5.7"
    private val t = MediaTarget(id, "relay.domain.org", "chat", true, false, "")
    private val url = "https://manuals.p$suffix.org/r$suffix".toHttpUrl()
    private val page = "<h1>$id text to video API reference</h1><p>Request parameters</p>" +
        "<table><tr><td>box.frame</td><td>string</td><td>16:9 or 4:3</td></tr>" +
        "<tr><td>box.ticks</td><td>integer</td><td>3 to 9 seconds</td></tr></table>"
    private val text = "$id text to video API reference. Request body: box.frame string accepts 16:9 or 4:3. box.ticks integer from 3 to 9 seconds."

    @Test fun numberOnlyAfterRankingTheFinalCandidatesInAllModes() = runBlocking {
        for (video in listOf(false, true)) for (image in listOf(false, true)) {
            val target = t.copy(video=video, hasImage=image)
            val mode = if (video) "Video generation" else if (image) "Image editing" else "Image generation"
            val cards = listOf("$url/news" to "$id news", "$url/home" to "$id model card",
                "$url/bad" to "$id tutorial API reference", "$url" to "$mode API reference").joinToString("") { (site,title) ->
                "<div class='b_algo'><h2><a href='$site'>$title</a></h2></div>"
            }
            val found = MediaSearchResults.find(target, "fixture", null) { _,_,_ -> MediaSearchHtml.rows(cards) }
            val sorted = MediaPageChoice.order(target, found)
            assertEquals(3,sorted.size); assertEquals(url, sorted.first().url)
            val rows = MediaPageChoice.numbered(sorted.map { it.description })
            for (i in sorted.indices) {
                assertEquals(i,rows.getJSONObject(i).getInt("index"))
                assertEquals(sorted[i].description,rows.getJSONObject(i).getString("result"))
            }
        }
    }

    @Test fun staticArticleInsteadOfShortContainerRejectsHiddenEvidence() = runBlocking {
        val trace = LookupBrowserTrace()
        val html = "<nav>NO_NAV</nav><article>$page<p style='display: none'>NO_HIDDEN</p>" +
            "<div hidden>NO_HIDDEN</div><script>NO_JS</script><h2>Response</h2><p>NO_RESULT</p></article>"
        val body = requireNotNull(MediaPageBody.read(t,url,html,trace.start(LookupBrowserTrace.Page.DOCUMENT),
            { error("unexpected alternate") }) { error("should not need a renderer") })
        assertTrue("box.frame|string|16:9 or 4:3" in body); assertFalse("NO_" in body)
        val log = JSONObject().also(trace::appendTo).toString()
        assertTrue("STATIC" in log); assertFalse(suffix in log || "box.frame" in log)
        for (bad in listOf(html.replace(id,"$id-plus"), html.replace(id,"<span hidden>$id</span>"),
            html.replace(id,"<span>https://site.org/$id</span>"), html.replace("text to video","image to video"))) {
            assertNull(MediaPageBody.read(t,url,bad,null,{error("alternate")}) { null })
        }
    }

    @Test fun versionAndInputMustMatchTheRequestNotTheResponse() {
        fun read(value: String) = MediaLookupDocument.rendered(t, url.toString(), value) { false }.excerpt
        val request = text.replace("text to video", "Video generation: text-to-video")
        assertEquals(request, read("$request\n## Response\nNO_RESPONSE"))
        assertTrue(read(request.replace("-5.7", " 5.7")).contains(" 5.7"))
        for (other in listOf("-57", "-5-7", "-5.70", "-5.7.1", "-5.7+extra")) {
            assertThrows(MediaLookupFailure::class.java) { read(request.replace("-5.7", other)) }
        }
        for (video in listOf(false, true)) {
            val target = t.copy(video = video)
            val mode = if (video) "Video generation: image-to-video" else "Image generation: image editing"
            val onlyImage = text.replace("text to video", mode) + "\n### Response body\n" + mediaInputMode(video,false)
            assertThrows(MediaLookupFailure::class.java) {
                MediaLookupDocument.rendered(target, url.toString(), onlyImage) { false }
            }
        }
    }

    private fun shell(ref: String) = "<head><base href='https://other.domain.org/'>" +
        "<link rel='alternate' type='text/markdown' href='$ref'></head><main>${"x".repeat(96)}</main>"

    @Test fun shortPageCanUseOnlyDeclaredSamePageRepresentation() = runBlocking {
        var count = 0
        val html = shell(url.encodedPath+".md")
        assertEquals(text,MediaPageBody.read(t,url,html,null,{
            count++; assertEquals("$url.md",it.toString()); text
        }) { error("render") })
        assertEquals(1,count)
        for (ref in listOf("https://else.org${url.encodedPath}.md","/unrelated.md", "/other/..${url.encodedPath}.md","$url.md?key=1","$url.md#foo",
                "http://${url.host}${url.encodedPath}.md","https://${url.host}:9443${url.encodedPath}.md")) {
            assertNull(MediaPageBody.read(t,url,shell(ref),null,{error("unexpected read")}) { null })
        }
        assertNull(MediaPageBody.read(t,url,html,null,{text.replace(id,"$id-other")}) { null })
        assertNull(MediaPageBody.read(t,url,"<main>${"x".repeat(96)}</main>",null,{error("invented URL")}) { null })
    }

    @Test fun shortRenderRetainsEarlierRejectionsWithoutPageData() = runBlocking {
        val attempt = LookupBrowserTrace.Attempt(LookupBrowserTrace.Page.DOCUMENT)
        assertNull(MediaPageBody.read(t, url, shell("$url.md"), attempt, { text.replace(id, "$id-other") }) {
            attempt.rejectAsset(LookupBrowserTrace.AssetReject.MIME)
            attempt.asset(false)
            repeat(24) { attempt.sampled("x".repeat(96)) }
            null
        })
        val row = attempt.json()
        assertEquals("SHORT", row.getString("static_read"))
        assertEquals("REJECTED", row.getString("alternate_read"))
        assertEquals("RENDER", row.getString("body_method"))
        assertEquals("SHORT", row.getString("snapshot"))
        assertEquals(96, row.getInt("peak_chars"))
        assertEquals(1, row.getInt("asset_reject_mime"))
        assertFalse(suffix in row.toString() || "box.frame" in row.toString())
    }

    @Test fun cancellationIsNotARenderFallback() {
        assertThrows(CancellationException::class.java) {
            runBlocking { MediaPageBody.read(t,url,shell("$url.md"),null,{throw CancellationException()}) { error("render") } }
        }
    }
}
