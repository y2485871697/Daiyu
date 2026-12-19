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
    @Test fun failedLookupEvidenceKeepsBodyLinksAndOffsetsButRedactsSecretsAndStaysBounded() {
        val disabled = LookupSearchTrace()
        disabled.captureAnswer("not retained")
        disabled.captureLink("CITATION", "https://private.example/doc", "private", JSONObject())
        assertEquals("", disabled.rawFailureEvidence(emptyList()).getString("answer"))
        assertEquals(0, disabled.rawFailureEvidence(emptyList()).getJSONArray("links").length())

        val trace = LookupSearchTrace(captureRawEvidence = true)
        val secret = "sk-lookup-secret-canary-123456"
        trace.captureAnswer("""{"source":"https://docs.example.org/a","note":"$secret"}""")
        trace.captureLink("CITATION", "https://docs.example.org/a?token=$secret", "guide $secret",
            JSONObject().put("start_index", 3).put("end_index", 8))
        val raw = trace.rawFailureEvidence(listOf(secret))
        val json = raw.toString()
        val answer = JSONObject(raw.getString("answer"))
        assertEquals("https://docs.example.org/a", answer.getString("source"))
        assertEquals("[REDACTED]", answer.getString("note"))
        val link = raw.getJSONArray("links").getJSONObject(0)
        assertEquals("https://docs.example.org/a", link.getString("url").substringBefore('?'))
        assertEquals(3, link.getInt("start_index")); assertEquals(8, link.getInt("end_index"))
        assertTrue(json.contains("[REDACTED]")); assertFalse(json.contains(secret))
        assertFalse(trace.json().toString().contains("docs.example.org"))
        assertTrue(json.toByteArray(Charsets.UTF_8).size <= 56 * 1024)

        val oversized = LookupSearchTrace(captureRawEvidence = true)
        oversized.captureAnswer("x".repeat(40 * 1024))
        repeat(300) { oversized.captureLink("CITATION", "https://docs.example.org/" + "x".repeat(256) + it,
            "title", JSONObject()) }
        val limited = oversized.rawFailureEvidence(emptyList())
        assertTrue(limited.getBoolean("truncated"))
        assertTrue(limited.getString("answer").isNotEmpty() && limited.getJSONArray("links").length() > 0)
        assertTrue(limited.toString().toByteArray(Charsets.UTF_8).size <= 56 * 1024)
        assertFalse(limited.getString("answer").contains("sk-"))
    }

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
        fun request() = JSONObject(sent.toString("UTF-8"))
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

    private fun page(value: String) = JSONObject().put("domain", domain).put("page", value)

    @Test fun modelSelectsOneOfTwoIdenticallyTitledPagesAmong21CitationsInAllModes() {
        val links = JSONArray()
        repeat(15) { links.put(link("https://$domain/models/other-$it", if (it == 0) title else "Guide $it")) }
        repeat(6) { links.put(link(url)) }
        checkReceipt(links, page("prism-8/#Output"), 16, null)
        checkReceipt(links, page("missing/#Output"), 16, null, mismatch = true)
    }

    @Test fun thirteenCitationsElevenUrlsNeverRepairMissingPageOrRetry() {
        val links = JSONArray()
        repeat(10) { links.put(link("https://$domain/other-$it")) }
        repeat(3) { links.put(link(url)) }
        checkReceipt(links, page("prism-8/"), 11, null, mismatch = true, pageDifference = "FRAGMENT")
        checkReceipt(links, page("prism-8/#Output"), 11, null)
    }

    @Test fun thirtyFourCitationsWithMissingHostCountRangesButNeverSelectALink() {
        val links = JSONArray()
        fun span(value: String, start: Any, end: Int) = link(value).put("start_index", start).put("end_index", end)
        val first = "https://foreign.org/video/a"
        val second = "https://foreign.org/video/b"
        repeat(3) { links.put(span(first, 2, 9)) }
        repeat(2) { links.put(span(second, 2, 9)) }
        links.put(span(first, 3, 3)).put(span(first, 0, 99999)).put(span(first, "3", 4))
        links.put(span(second, 5, 2)).put(link(second).put("end_index", 7))
        repeat(24) { links.put(link("https://foreign.org/video/other-$it")) }
        checkReceipt(links, page("prism-8/#Output"), 26, null, mismatch = true, pageDifference = "HOST")
    }

    @Test fun searchScopeDoesNotDependOnModelOrHardcodedSites() {
        val model = "grok-imagine-video-1.5"
        for (image in listOf(false, true)) {
            for (name in listOf(model, "xai/$model", model.uppercase(), "$model-lite")) {
                val prompt = MediaCapabilityLookup.instructions(true, image, name)
                assertFalse("site:" in prompt)
                assertTrue("原厂官方接口文档" in prompt && "示例值不是默认值" in prompt)
                assertFalse(listOf("/video/", "https://", "720p", "480p", "16:9", name).any { it in prompt })
            }
            for (name in listOf("vendor/$model", "other-video-lite", "unknown"))
                assertEquals(MediaCapabilityLookup.instructions(true, image), MediaCapabilityLookup.instructions(true, image, name))
            assertEquals(MediaCapabilityLookup.instructions(false, image), MediaCapabilityLookup.instructions(false, image, model))
        }
    }

    @Test fun foreignOnlyReceiptNeedsRealOfficialCitationEvenWithValidParameters() {
        val model = "grok-imagine-video-1.5"
        val guide = "https://docs.x.ai/developers/model-capabilities/video/generation"
        for (official in listOf(false, true)) {
            val links = JSONArray()
            repeat(21) { links.put(link("https://third.example.org/video/model-$it")) }
            repeat(2) { links.put(link("https://third.example.org/video/model-0")) }
            links.put(link(if (official) guide else "https://docs.x.ai.example.org/video/other"))
            val settings = ModelSettings("https://ark.cn-beijing.volces.com/api/v3/responses", "fixture", "synthetic-key", false,
                requestOptions = ProviderRequestOptions(openAiWebSearchEnabled = true))
            val snapshot = MediaCapabilityLookup.textSnapshot(settings, ReasoningEffort.DEFAULT)
            val body = JSONObject().put("source", page("video/generation").put("domain", "docs.x.ai"))
                .put("parameters", JSONObject().put("ratios", JSONArray().put("9:16")))
            val part = JSONObject().put("type", "output_text").put("text", body.toString()).put("annotations", links)
            val msg = JSONObject().put("type", "message").put("id", "msg").put("role", "assistant")
                .put("status", "completed").put("content", JSONArray().put(part))
            val call = JSONObject().put("type", "web_search_call").put("id", "ws").put("status", "completed")
                .put("action", JSONObject().put("type", "search").put("queries", JSONArray().put("fixture")))
            val response = JSONObject().put("status", "completed").put("output", JSONArray().put(call).put(msg))
            val wire = Wire("data: " + JSONObject().put("type", "response.completed").put("response", response) + "\n\n")
            val input = MediaCapabilityLookup.lookupInput(settings, model, "relay.example.org", true, false, "responses")
            val user = Message(MessageId("u"), ConversationId("c"), RunId("r"), "user",
                listOf(MessageBlock.Text("input", input)), RunStatus.COMPLETED)
            var requests = 0
            val session = ResponsesModel(snapshot.asModelSettings(), { requests++; wire }, null,
                MediaCapabilityLookup.instructions(true, false, model)).open(listOf(user), emptyList<ToolDefinition>())
            val result = runCatching { runBlocking {
                MediaCapabilityLookup.readResult(session, snapshot, "relay.example.org", model, true, settings) {}
            } }
            assertEquals(1, requests)
            val request = wire.request()
            assertFalse("site:" in request.getString("instructions"))
            assertFalse("relay.example.org" in request.toString() || request.has("include"))
            assertEquals(1, request.getJSONArray("tools").getJSONObject(0).length())
            val log = requireNotNull(snapshot.requestOptions.lookupTrace).json()
            assertEquals(24, log.getInt("citation_links")); assertEquals(22, log.getInt("source_count"))
            assertEquals(24, log.getInt("missing_ranges"))
            if (official) {
                assertEquals(guide, result.getOrThrow().source)
                assertNull(result.getOrThrow().verifiedOnly())
            } else {
                val failure = result.exceptionOrNull()
                assertTrue(failure is MediaLookupFailure && "选定页未匹配" in failure.message.orEmpty())
                assertEquals("ANSWER_PAGE_MISSING", log.getString("validation_site"))
                assertEquals("HOST", log.getString("source_difference"))
                assertFalse(log.has("reference_citations"))
            }
        }
    }

    @Test fun wrongHostCannotUseEvenASingleKnownGuideOrAnOpenedPage() {
        val guide = "https://docs.x.ai/developers/model-capabilities/video/"
        for (image in listOf(false, true)) for (generation in listOf(false, true)) {
            val links = JSONArray().put(link(guide + "image-to-video")).put(link(guide + "image-to-video"))
                .put(link(guide + "generation?private=secret")).put(link("https://other.org/video/generation"))
            if (generation) links.put(link(guide + "generation"))
            val settings = ModelSettings("https://api.openai.com/v1", "gpt-4.1", "synthetic-key", false,
                requestOptions = ProviderRequestOptions(openAiWebSearchEnabled = true))
            val snapshot = MediaCapabilityLookup.textSnapshot(settings, ReasoningEffort.DEFAULT)
            val body = JSONObject().put("source", page("other-page"))
                .put("parameters", JSONObject().put("durations", JSONArray().put(7)))
            val part = JSONObject().put("type", "output_text").put("text", body.toString()).put("annotations", links)
            val msg = JSONObject().put("type", "message").put("id", "msg").put("role", "assistant")
                .put("status", "completed").put("content", JSONArray().put(part))
            val call = JSONObject().put("type", "web_search_call").put("id", "ws").put("status", "completed")
                .put("action", JSONObject().put("type", "open_page").put("url", guide + "overview"))
            val response = JSONObject().put("status", "completed").put("output", JSONArray().put(call).put(msg))
            val wire = Wire("data: " + JSONObject().put("type", "response.completed").put("response", response) + "\n\n")
            val user = Message(MessageId("u"), ConversationId("c"), RunId("r"), "user",
                listOf(MessageBlock.Text("input", "fixture")), RunStatus.COMPLETED)
            var requests = 0
            val session = ResponsesModel(snapshot.asModelSettings(), { requests++; wire }, null,
                MediaCapabilityLookup.instructions(true, image)).open(listOf(user), emptyList<ToolDefinition>())
            val error = runCatching { runBlocking {
                MediaCapabilityLookup.readResult(session, snapshot, "relay.example.org", "grok-imagine-video-1.5",
                    true, settings, image) {}
            } }.exceptionOrNull()
            assertTrue(error is MediaLookupFailure)
            assertEquals(1, requests)
            val log = requireNotNull(snapshot.requestOptions.lookupTrace).json()
            assertEquals("ANSWER_PAGE_MISSING", log.getString("validation_site"))
            assertEquals("HOST", log.getString("source_difference"))
            assertFalse(log.has("reference_citations"))
            assertEquals(links.length(), log.getInt("missing_ranges"))
            assertFalse(listOf(guide, domain, title, "secret", "other-page").any { it in log.toString() })
        }
    }

    @Test fun pageMismatchDiagnosticsAreOrderIndependentAndNeverUseOtherReceipts() {
        val other = "https://foreign.example.org/models/prism-8/#Output"
        val cases = listOf(
            emptyList<String>() to "NO_CITATION", listOf("broken link") to "NO_HOST",
            listOf("https://foreign.example.org/private") to "HOST",
            listOf(other) to "OTHER_HOST", listOf(url.replace(domain, domain.uppercase())) to "HOST_CASE",
            listOf(url.replace("models", "hidden")) to "DIRECTORY",
            listOf(url.replace("/#", "#")) to "TRAILING_SLASH",
            listOf(url.replace("prism", "Prism")) to "PATH_CASE",
            listOf(url.replace("prism", "other")) to "PATH",
            listOf(url.substringBefore('#'), other, url.replace("models", "private")) to "FRAGMENT")
        for ((links, expected) in cases) for (ordered in listOf(links, links.reversed())) {
            val trace = LookupSearchTrace()
            val sources = MediaLookupSources(trace)
            sources.add(link(url), MediaLookupSources.Origin.SEARCH)
            sources.add(link(url), MediaLookupSources.Origin.PAGE)
            for (value in ordered) repeat(2) { sources.add(link(value), MediaLookupSources.Origin.CITATION) }
            val error = runCatching { sources.match(page("models/prism-8/#Output")) { false } }.exceptionOrNull()
            assertTrue(error is MediaLookupFailure)
            val log = trace.json()
            assertEquals("ANSWER_PAGE_MISSING", log.getString("validation_site"))
            assertEquals(expected, log.getString("source_difference"))
            assertEquals(0, log.getInt("matched_page_links"))
            assertEquals(links.count { it.startsWith("https://$domain/") }, log.getInt("same_host_citations"))
            assertEquals(links.count { it == other || it == url.replace(domain, domain.uppercase()) },
                log.getInt("other_host_page_matches"))
            val exposed = log.toString() + error?.message
            assertFalse(listOf(title, domain, "prism", "foreign", "hidden", "Output", "private").any { it in exposed })
        }
    }

    @Test fun providerStreamExitsAreClassifiedWithoutPayloadOrAnotherRequest() {
        val settings = ModelSettings("https://api.openai.com/v1", "gpt-4.1", "synthetic-key", false,
            requestOptions = ProviderRequestOptions(openAiWebSearchEnabled = true))
        val user = Message(MessageId("u"), ConversationId("c"), RunId("r"), "user",
            listOf(MessageBlock.Text("input", "fixture")), RunStatus.COMPLETED)
        for ((kind, reason, expected) in listOf(Triple("error", "", "ERROR"),
            Triple("response.failed", "", "FAILED"), Triple("response.incomplete", "max_output_tokens", "OUTPUT_LIMIT"),
            Triple("response.incomplete", "content_filter", "CONTENT_FILTER"),
            Triple("response.incomplete", "unknown-canary", "INCOMPLETE"))) {
            val error = JSONObject().put("message", "private-canary").put("code", "invalid_request_error")
            val event = JSONObject().put("type", kind)
            when (kind) {
                "error" -> event.put("error", error)
                "response.failed" -> event.put("response", JSONObject().put("error", error))
                else -> event.put("response", JSONObject().put("incomplete_details", JSONObject().put("reason", reason)))
            }
            val wire = Wire("data: $event\n\n")
            val snapshot = MediaCapabilityLookup.textSnapshot(settings, ReasoningEffort.DEFAULT)
            var requests = 0
            val session = ResponsesModel(snapshot.asModelSettings(), { requests++; wire }, null,
                MediaCapabilityLookup.instructions(true, false)).open(listOf(user), emptyList<ToolDefinition>())
            val failure = runCatching { runBlocking {
                MediaCapabilityLookup.readResult(session, snapshot, "relay.example.org", "vendor/prism-8", true, settings) {}
            } }.exceptionOrNull()
            assertTrue(failure is ModelRequestException)
            assertEquals(1, requests)
            val log = requireNotNull(snapshot.requestOptions.lookupTrace).json()
            assertEquals(expected, log.getString("lookup_stream_exit"))
            assertEquals(0, log.getInt("receipts"))
            assertFalse(listOf("canary", "invalid_request_error", "synthetic-key").any { it in log.toString() })
        }
    }

    @Test fun modelMustNameEnoughPathSegmentsWithoutGuessingOrReordering() {
        for (reverse in listOf(true, false)) {
            val trace = LookupSearchTrace()
            val sources = MediaLookupSources(trace)
            val second = "https://$domain/legacy/prism-8/#Output"
            val docs = listOf(url, second, url, "https://$domain/models/not-prism-8/#Output",
                "https://elsewhere.org/models/prism-8/#Output", "https://$domain/page#foo/models/prism-8/")
            for (u in if (reverse) docs.reversed() else docs) sources.add(link(u), MediaLookupSources.Origin.CITATION)
            fun denied(ref: JSONObject) {
                assertTrue(runCatching { sources.match(ref) { "private-value" in it } }.exceptionOrNull() is MediaLookupFailure)
            }
            denied(page("prism-8/#Output"))
            assertEquals(2, trace.pageLinksMatched)
            assertEquals(LookupSearchTrace.Check.ANSWER_PAGE_AMBIGUOUS, trace.check)
            val match = sources.match(page("models/prism-8/#Output")) { false }
            assertEquals(url, match.url); assertTrue(match.byCitation)
            assertEquals(second, sources.match(page("legacy/prism-8/#Output")) { false }.url)
            for (wrong in listOf("prism-8/", "prism-8#Output", "prism-8/#output", "PRISM-8/#Output",
                    "8/#Output", "models/prism-8/", "../prism-8/#Output", "/models/prism-8/#Output",
                    "", "private-value", "prism-8/?q=secret", "models//prism-8/#Output")) denied(page(wrong))
            denied(page("models/prism-8/#Output").put("title", title))
            denied(page("models/prism-8/#Output").put("path", path))
            denied(page("models/prism-8/#Output").put("domain", "example.org"))
            denied(selector().put("page", JSONObject.NULL))
            sources.add(link("https://$domain/models/prism-8/?private=secret#Output"), MediaLookupSources.Origin.CITATION)
            denied(page("models/prism-8/#Output"))
            assertEquals(LookupSearchTrace.Check.ANSWER_PAGE_AMBIGUOUS, trace.check)
            assertFalse(listOf(title, domain, "prism-8", "secret", "Output").any { it in trace.json().toString() })
        }
    }

    @Test fun selectedPageNeverBorrowsSearchOrPageEvidence() {
        val sources = MediaLookupSources(null)
        for (origin in listOf(MediaLookupSources.Origin.SEARCH, MediaLookupSources.Origin.PAGE)) {
            sources.add(link(url), origin)
            assertTrue(runCatching { sources.match(page("prism-8/#Output")) { false } }.isFailure)
        }
        sources.add(link(url, ""), MediaLookupSources.Origin.CITATION)
        val match = sources.match(page("prism-8/#Output")) { false }
        assertTrue(match.byCitation); assertEquals(url, match.url); assertEquals("", match.title)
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

    private fun checkReceipt(links: JSONArray, ref: Any, distinct: Int, sameTitle: Int?,
        mismatch: Boolean = false, pageDifference: String = "PATH") {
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
            assertTrue("选定一页" in prompt && "\"domain\"" in prompt && "\"page\"" in prompt)
            assertTrue("向前多复制目录段" in prompt && "source 默认只写" !in prompt)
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
                ref.has("page") -> "DOMAIN_PAGE"
                ref.has("path") -> "DOMAIN_TITLE_PATH"
                ref.has("domain") -> "DOMAIN_TITLE"
                else -> "TITLE"
            }
            assertEquals(form, log.getString("source_form"))
            assertEquals("PARAMETERS", log.getString("parameter_fields"))
            if (form == "DOMAIN_PAGE") assertEquals(if (mismatch) 0 else 1, log.getInt("matched_page_links"))
            assertFalse(listOf(title, domain, "prism-8").any { it in log.toString() })
            assertEquals(1, requests)
            if (mismatch) {
                assertTrue(result.exceptionOrNull() is MediaLookupFailure)
                if (ref is String) {
                    assertEquals("ANSWER_SOURCE_MISMATCH", log.getString("validation_site"))
                    assertEquals("HOST", log.getString("source_difference"))
                    assertFalse("missing.org" in log.toString() + result.exceptionOrNull()?.message)
                } else if (form == "DOMAIN_PAGE") {
                    assertEquals("ANSWER_PAGE_MISSING", log.getString("validation_site"))
                    if (pageDifference == "HOST") {
                        assertEquals(0, log.getInt("same_host_citations"))
                        assertEquals(0, log.getInt("other_host_page_matches"))
                        assertEquals(5, log.getInt("citation_ranges"))
                        assertEquals(1, log.getInt("conflicting_ranges"))
                        assertEquals(1, log.getInt("empty_ranges"))
                        assertEquals(4, log.getInt("invalid_ranges"))
                        assertEquals(24, log.getInt("missing_ranges"))
                        assertFalse(log.has("reference_citations"))
                        assertFalse(listOf("foreign", "start_index", "end_index", "99999").any { it in log.toString() })
                    } else assertEquals(distinct, log.getInt("same_host_citations"))
                    assertEquals(pageDifference, log.getString("source_difference"))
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
