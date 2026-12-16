package app.daiyu.android.model.generation

import app.daiyu.android.delegation.ReasoningEffort
import app.daiyu.android.domain.*
import app.daiyu.android.model.LookupSearchTrace
import app.daiyu.android.model.ProviderRequestOptions
import app.daiyu.android.model.ResponsesModel
import app.daiyu.android.storage.ModelSettings
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.URL
import java.security.cert.Certificate
import javax.net.ssl.HttpsURLConnection

class MediaCitationPathTest {
    private val domain = "docs.example.org"
    private val title = "Prism API — Guide"
    private val path = "/models/prism-8/#Output"
    private val url = "https://$domain$path"
    private fun selector() = JSONObject().put("domain", domain).put("title", title)
    private fun link(value: String, name: String = title) = JSONObject().put("type", "url_citation")
        .put("url", value).put("title", name)

    @Test fun multiplePagesWithoutPathAreStillAmbiguousAndExactDuplicatesAreNot() {
        val trace = LookupSearchTrace()
        val sources = MediaLookupSources(trace)
        repeat(3) { sources.add(link(url), MediaLookupSources.Origin.CITATION) }
        assertEquals(url, sources.match(selector()) { false }.url)
        sources.add(link("https://$domain/models/other"), MediaLookupSources.Origin.CITATION)
        assertTrue(runCatching { sources.match(selector()) { false } }.exceptionOrNull() is MediaLookupFailure)
        assertEquals(LookupSearchTrace.Check.ANSWER_CITATION_AMBIGUOUS, trace.check)
        val log = trace.json()
        assertEquals(2, log.getInt("same_title_links"))
        assertFalse(listOf(title, domain, "prism-8").any { it in log.toString() })
        val result = sources.match(selector().put("path", path)) { false }
        assertEquals(url, result.url); assertTrue(result.byCitation)
    }

    @Test fun neverBorrowPathsFromOtherCitationsOrSearchHitsOrRepairMismatch() {
        val trace = LookupSearchTrace()
        val sources = MediaLookupSources(trace)
        sources.add(link(url), MediaLookupSources.Origin.CITATION)
        sources.add(link("https://$domain/search"), MediaLookupSources.Origin.SEARCH)
        sources.add(link("https://$domain/page"), MediaLookupSources.Origin.PAGE)
        sources.add(link("https://$domain/other", "Another title"), MediaLookupSources.Origin.CITATION)
        sources.add(link("https://elsewhere.org/other"), MediaLookupSources.Origin.CITATION)
        fun reject(ref: JSONObject) {
            assertTrue(runCatching { sources.match(ref) { "private-value" in it } }.exceptionOrNull() is MediaLookupFailure)
        }
        for (wrong in listOf("/search", "/page", "/other", path.lowercase(), path.substringBefore('#'),
                path.replace("/#", "#"), "/models/../models/prism-8/#Output", "/missing")) {
            reject(selector().put("path", wrong))
            assertEquals(LookupSearchTrace.Check.ANSWER_CITATION_PATH_MISMATCH, trace.check)
        }
        for (invalid in listOf<Any>(JSONObject.NULL, 7, url, "", "//other", "/private-value", "/x?q=v", "/x\n"))
            reject(selector().put("path", invalid))
        reject(selector().put("path", path).put("url", url))
        reject(selector().put("url", url))
    }

    private class Wire(body: String) : HttpsURLConnection(URL("https://api.openai.com/v1/responses")) {
        private val input = body.byteInputStream()
        private val sent = ByteArrayOutputStream()
        override fun connect() = Unit
        override fun disconnect() = Unit
        override fun usingProxy() = false
        override fun getCipherSuite() = "fixture"
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate> = emptyArray()
        override fun getInputStream() = input
        override fun getOutputStream() = sent
        override fun getResponseCode() = 200
        override fun getContentType() = "text/event-stream"
    }

    @Test fun responses23Citations16LinksResolveOnlyTheExactReviewedPathInAllModes() {
        val links = JSONArray()
        repeat(15) { links.put(link("https://$domain/models/other-$it", if (it == 0) title else "Guide $it")) }
        repeat(8) { links.put(link(url)) }
        checkReceipt(links, selector().put("path", path), 16, 2)
    }

    @Test fun responses9Citations8LinksUseUniqueTitleWithoutRewritingThePath() {
        val links = JSONArray()
        repeat(7) { links.put(link("https://$domain/models/other-$it", "Guide $it")) }
        repeat(2) { links.put(link(url)) }
        checkReceipt(links, selector(), 8, 1)
        checkReceipt(links, selector().put("path", "/models/other-1"), 8, 1, mismatch = true)
    }

    @Test fun pathDiagnosticsNeverChangeTheSelectedLinkOrRetainSourceData() {
        val base = "/models/prism-8"
        for ((variant, expected) in listOf("$base#details" to "FRAGMENT", "$base/" to "TRAILING_SLASH",
                "$base.md" to "MARKDOWN_SUFFIX", base.uppercase() to "PATH_CASE", "/other" to "PATH",
                "/wrong path" to "INVALID", "/search" to "PATH")) {
            val trace = LookupSearchTrace()
            val sources = MediaLookupSources(trace)
            sources.add(link("https://$domain$base"), MediaLookupSources.Origin.CITATION)
            sources.add(link("https://$domain/search"), MediaLookupSources.Origin.SEARCH)
            val failed = runCatching { sources.match(selector().put("path", variant)) { false } }.exceptionOrNull()
            assertTrue(failed is MediaLookupFailure)
            val log = trace.json()
            assertEquals("ANSWER_CITATION_PATH_MISMATCH", log.getString("validation_site"))
            assertEquals(1, log.getInt("same_title_links"))
            assertEquals(expected, log.getString("source_difference"))
            assertFalse(listOf(domain, title, base, variant).any { it in log.toString() })
        }
    }

    private fun checkReceipt(links: JSONArray, ref: JSONObject, distinct: Int, sameTitle: Int, mismatch: Boolean = false) {
        val settings = ModelSettings("https://api.openai.com/v1", "gpt-4.1", "synthetic-key", false,
            requestOptions = ProviderRequestOptions(openAiWebSearchEnabled = true))
        for (video in listOf(true, false)) for (image in listOf(true, false)) {
            val t = MediaTarget("vendor/prism-8", "relay.example.org", "responses", video, image, "test-key")
            val ratio = if (image) MediaOption.FOLLOW_IMAGE else "3:2"
            val axes = JSONObject().put("ratios", JSONArray().put(ratio)).put("resolutions", JSONArray().put("2K"))
            if (video) axes.put("durations", JSONArray().put(7))
            val answer = JSONObject().put("source", ref).put("parameters", axes)
                .put("allow", JSONArray().put(axes))
            val part = JSONObject().put("type", "output_text").put("text", answer.toString()).put("annotations", links)
            val msg = JSONObject().put("type", "message").put("id", "msg").put("role", "assistant")
                .put("status", "completed").put("content", JSONArray().put(part))
            val call = JSONObject().put("type", "web_search_call").put("id", "ws").put("status", "completed")
                .put("action", JSONObject().put("type", "search").put("queries", JSONArray().put("fixture")))
            val response = JSONObject().put("status", "completed").put("output", JSONArray().put(call).put(msg))
            val wire = Wire("data: " + JSONObject().put("type", "response.completed").put("response", response) + "\n\n")
            val snapshot = MediaCapabilityLookup.textSnapshot(settings, ReasoningEffort.DEFAULT)
            val prompt = MediaCapabilityLookup.instructions(video, image)
            assertTrue("只有一个引用网址时不要写路径" in prompt && "\"path\"" in prompt)
            assertFalse("\"path\"" in prompt.substringAfter("source 默认只写").substringBefore("。"))
            val user = Message(MessageId("u"), ConversationId("c"), RunId("r"), "user",
                listOf(MessageBlock.Text("input", "fixture")), RunStatus.COMPLETED)
            var requests = 0
            val session = ResponsesModel(snapshot.asModelSettings(), { requests++; wire }, null, prompt)
                .open(listOf(user), emptyList<ToolDefinition>())
            val result = runCatching { runBlocking { MediaCapabilityLookup.readResult(session, snapshot, t.host, t.model, video,
                settings, image, protocol = t.protocol, cacheKey = t.cacheKey) {} } }
            val log = requireNotNull(snapshot.requestOptions.lookupTrace).json()
            assertEquals(links.length(), log.getInt("citation_links")); assertEquals(distinct, log.getInt("source_count"))
            assertEquals(sameTitle, log.getInt("same_title_links"))
            assertFalse(listOf(title, domain, "prism-8").any { it in log.toString() })
            assertEquals(1, requests)
            if (mismatch) {
                assertTrue(result.exceptionOrNull() is MediaLookupFailure)
                assertEquals("ANSWER_CITATION_PATH_MISMATCH", log.getString("validation_site"))
                assertEquals("PATH", log.getString("source_difference"))
                continue
            }
            val evidence = result.getOrThrow()
            assertNull(evidence.verifiedOnly()); assertEquals(url, evidence.source)
            if (image) assertNull(evidence.resolve(t, false)) else {
                val caps = requireNotNull(evidence.resolve(t, true))
                assertEquals(url, caps.source)
                assertNotNull(caps.choice(ratio, "2K", if (video) 7 else null))
            }
            assertNull(evidence.resolve(t, true)); assertEquals(1, requests)
        }
    }
}
