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
        val settings = ModelSettings("https://api.openai.com/v1", "gpt-4.1", "synthetic-key", false,
            requestOptions = ProviderRequestOptions(openAiWebSearchEnabled = true))
        val links = JSONArray()
        repeat(15) { links.put(link("https://$domain/models/other-$it", if (it == 0) title else "Guide $it")) }
        repeat(8) { links.put(link(url)) }
        for (video in listOf(true, false)) for (image in listOf(true, false)) {
            val t = MediaTarget("vendor/prism-8", "relay.example.org", "responses", video, image, "test-key")
            val ratio = if (image) MediaOption.FOLLOW_IMAGE else "3:2"
            val axes = JSONObject().put("ratios", JSONArray().put(ratio)).put("resolutions", JSONArray().put("2K"))
            if (video) axes.put("durations", JSONArray().put(7))
            val answer = JSONObject().put("source", selector().put("path", path)).put("parameters", axes)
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
            assertTrue("\"path\"" in prompt)
            val user = Message(MessageId("u"), ConversationId("c"), RunId("r"), "user",
                listOf(MessageBlock.Text("input", "fixture")), RunStatus.COMPLETED)
            var requests = 0
            val session = ResponsesModel(snapshot.asModelSettings(), { requests++; wire }, null, prompt)
                .open(listOf(user), emptyList<ToolDefinition>())
            val evidence = runBlocking { MediaCapabilityLookup.readResult(session, snapshot, t.host, t.model, video,
                settings, image, protocol = t.protocol, cacheKey = t.cacheKey) {} }
            assertNull(evidence.verifiedOnly()); assertEquals(url, evidence.source)
            val log = requireNotNull(snapshot.requestOptions.lookupTrace).json()
            assertEquals(23, log.getInt("citation_links")); assertEquals(16, log.getInt("source_count"))
            assertEquals(2, log.getInt("same_title_links"))
            assertFalse(listOf(title, domain, "prism-8").any { it in log.toString() })
            if (image) assertNull(evidence.resolve(t, false)) else {
                val caps = requireNotNull(evidence.resolve(t, true))
                assertEquals(url, caps.source)
                assertNotNull(caps.choice(ratio, "2K", if (video) 7 else null))
            }
            assertNull(evidence.resolve(t, true)); assertEquals(1, requests)
        }
    }
}
