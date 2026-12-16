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

    @Test fun responses26Citations21LinksUseOnlyExplicitTitleAndRejectForeignUrlInAllModes() {
        val links = JSONArray()
        repeat(20) { links.put(link("https://vendor-$it.org/video/guide", "Guide $it")) }
        repeat(6) { links.put(link(url)) }
        checkReceipt(links, JSONObject().put("title", title), 21, 1)
        checkReceipt(links, "https://missing.org/models/prism-8", 21, null, mismatch = true)
    }

    @Test fun titleOnlyRequiresUniqueExactCitationBeforeAnyFiltering() {
        val trace = LookupSearchTrace()
        val sources = MediaLookupSources(trace)
        val ref = JSONObject().put("title", title)
        fun denied(value: Any) {
            assertTrue(runCatching { sources.match(value) { "private-key" in it } }.exceptionOrNull() is MediaLookupFailure)
        }
        sources.add(link(url), MediaLookupSources.Origin.SEARCH)
        sources.add(link(url), MediaLookupSources.Origin.PAGE)
        denied(ref)
        repeat(2) { sources.add(link(url), MediaLookupSources.Origin.CITATION) }
        val match = sources.match(ref) { false }
        assertTrue(match.byCitation); assertEquals(url, match.url)
        assertEquals("TITLE", trace.json().getString("source_form"))
        denied(JSONObject().put("title", "$title "))
        denied(JSONObject().put("title", "private-key"))
        denied(JSONObject().put("title", title).put("domain", JSONObject.NULL))
        denied(JSONObject().put("title", title).put("path", path))
        denied(JSONObject().put("title", title).put("url", url))
        denied(JSONObject().put("title", title).put("domain", "missing.org"))
        denied("https://missing.org/models/prism-8")
        sources.add(link("https://other.org/video/guide"), MediaLookupSources.Origin.CITATION)
        denied(ref)
        assertEquals(LookupSearchTrace.Check.ANSWER_CITATION_AMBIGUOUS, trace.check)
        assertEquals(2, trace.sameTitleLinks)
        assertEquals(url, sources.match(selector()) { false }.url)
        sources.add(link("https://$domain/private?token=hidden"), MediaLookupSources.Origin.CITATION)
        denied(ref); denied(selector())
        assertEquals(url, sources.match(selector().put("path", path)) { false }.url)
        assertFalse(listOf(title, domain, "missing.org", "hidden").any { it in trace.json().toString() })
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

    private fun checkReceipt(links: JSONArray, ref: Any, distinct: Int, sameTitle: Int?, mismatch: Boolean = false) {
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
            val default = prompt.substringAfter("source 默认只写").substringBefore("。")
            assertTrue("\"title\"" in default && "\"domain\"" !in default && "\"path\"" !in default)
            assertTrue("不要返回网址字符串" in prompt && "完整 HTTPS URL 字符串" !in prompt)
            val user = Message(MessageId("u"), ConversationId("c"), RunId("r"), "user",
                listOf(MessageBlock.Text("input", "fixture")), RunStatus.COMPLETED)
            var requests = 0
            val session = ResponsesModel(snapshot.asModelSettings(), { requests++; wire }, null, prompt)
                .open(listOf(user), emptyList<ToolDefinition>())
            val result = runCatching { runBlocking { MediaCapabilityLookup.readResult(session, snapshot, t.host, t.model, video,
                settings, image, protocol = t.protocol, cacheKey = t.cacheKey) {} } }
            val log = requireNotNull(snapshot.requestOptions.lookupTrace).json()
            assertEquals(links.length(), log.getInt("citation_links")); assertEquals(distinct, log.getInt("source_count"))
            if (sameTitle == null) assertFalse(log.has("same_title_links"))
            else assertEquals(sameTitle, log.getInt("same_title_links"))
            val form = when {
                ref !is JSONObject -> "URL"
                ref.has("path") -> "DOMAIN_TITLE_PATH"
                ref.has("domain") -> "DOMAIN_TITLE"
                else -> "TITLE"
            }
            assertEquals(form, log.getString("source_form"))
            assertFalse(listOf(title, domain, "prism-8").any { it in log.toString() })
            assertEquals(1, requests)
            if (mismatch) {
                assertTrue(result.exceptionOrNull() is MediaLookupFailure)
                if (ref is String) {
                    assertEquals("ANSWER_SOURCE_MISMATCH", log.getString("validation_site"))
                    assertEquals("HOST", log.getString("source_difference"))
                    assertFalse("missing.org" in log.toString() + result.exceptionOrNull()?.message)
                } else {
                    assertEquals("ANSWER_CITATION_PATH_MISMATCH", log.getString("validation_site"))
                    assertEquals("PATH", log.getString("source_difference"))
                }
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
