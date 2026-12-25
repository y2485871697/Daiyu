package app.daiyu.android.model

import app.daiyu.android.domain.*
import app.daiyu.android.storage.ModelSettings
import app.daiyu.android.model.generation.MediaCapabilityLookup
import app.daiyu.android.model.generation.MediaLookupFailure
import app.daiyu.android.model.generation.MediaCapabilities
import app.daiyu.android.model.generation.MediaTarget
import app.daiyu.android.model.generation.MediaLookupIdleTimeout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.URL
import java.security.cert.Certificate
import javax.net.ssl.HttpsURLConnection

class ResponsesWebSearchTest {
    private val options = ProviderRequestOptions(openAiWebSearchEnabled = true)
    private val settings = ModelSettings("https://api.openai.com/v1", "gpt-4.1", "synthetic-key", false, requestOptions = options)
    private fun reject(work: () -> Unit) { try { work(); fail("must reject") } catch (_: IllegalArgumentException) {} }
    private fun search(status: String = "completed") = JSONObject().put("type", "web_search_call").put("id", "ws")
        .put("status", status).put("action", JSONObject().put("type", "search").put("queries", JSONArray().put("fixture")))
    private fun citation(url: String = "https://example.org/source?q=a&b=c") = JSONObject().put("type", "url_citation")
        .put("start_index", 0).put("end_index", 2).put("url", url).put("title", "[untrusted](javascript:alert(1))")
    private fun message(annotation: JSONObject = citation()) = JSONObject().put("type", "message").put("id", "msg")
        .put("role", "assistant").put("status", "completed").put("content", JSONArray().put(JSONObject()
            .put("type", "output_text").put("text", "😀 facts").put("annotations", JSONArray().put(annotation))))
    private fun wire(vararg output: JSONObject) = "data: " + JSONObject().put("type", "response.completed")
        .put("response", JSONObject().put("status", "completed").put("output", JSONArray(output.toList()))) + "\n\n"
    @Test fun lookupProjectionPreservesOnlyNumericCitationOffsetsForFailureDiagnostics() {
        val body = message(citation().put("extension_canary", "discard-me"))
        val trace = LookupSearchTrace(captureRawEvidence = true)
        ResponsesSearchProtocol.projectLookupMessage(body, trace)
        val annotation = body.getJSONArray("content").getJSONObject(0)
            .getJSONArray("annotations").getJSONObject(0)
        assertEquals(0, annotation.getInt("start_index"))
        assertEquals(2, annotation.getInt("end_index"))
        assertFalse(annotation.has("extension_canary"))
        trace.captureAnswer(body.getJSONArray("content").getJSONObject(0).getString("text"))
        trace.captureLink("CITATION", annotation.getString("url"), annotation.getString("title"), annotation)
        val evidence = trace.rawFailureEvidence(listOf("synthetic-key"))
        assertTrue(evidence.toString().contains("start_index"))
        assertTrue(evidence.toString().contains("https://example.org/source"))
        assertFalse(trace.json().toString().contains("example.org"))
    }

    private fun user() = Message(MessageId("u"), ConversationId("c"), RunId("r"), "user",
        listOf(MessageBlock.Text("input", "fixture")), RunStatus.COMPLETED)
    private class Connection(body: String) : HttpsURLConnection(URL("https://api.openai.com/v1/responses")) {
        val sent = ByteArrayOutputStream()
        var closed = false
        override fun connect() {}
        override fun disconnect() { closed = true }
        override fun usingProxy() = false
        override fun getCipherSuite() = "fixture"
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate> = emptyArray()
        private val input = body.byteInputStream()
        override fun getInputStream() = input
        override fun getOutputStream() = sent
        override fun getResponseCode() = 200
        override fun getContentType() = "text/event-stream"
        fun body() = JSONObject(sent.toString("UTF-8"))
    }

    private val lookupSource = "https://docs.example.org/video/guide"
    private fun lookupMessage(link: String = lookupSource, source: String = lookupSource): JSONObject {
        // Same field counts as the failing receipt; extension names are deliberately synthetic.
        val annotation = citation(link).apply {
            remove("start_index"); remove("end_index")
            put("extension_a", 123); put("extension_b", "discard"); put("extension_c", true)
        }
        val answer = JSONObject().put("source", source).put("options", JSONArray().put(JSONObject()
            .put("ratio", "1:1").put("resolution", "720p").put("duration", 5)))
        return message(annotation).apply { getJSONArray("content").getJSONObject(0).put("text", answer.toString()) }
    }

    private fun lookupResult(vararg items: JSONObject, model: String = "fixture-video", hasImage: Boolean = false,
                             reviewed: String = lookupSource): String =
        lookupStream(wire(*items), model, hasImage, reviewed)

    private fun lookupStream(body: String, model: String = "fixture-video", hasImage: Boolean = false,
                             reviewed: String = lookupSource): String = runBlocking {
        val isolated = settings.copy(requestOptions = options.copy(voiceTextOnly = true, lookupSources = true))
        val connection = Connection(body)
        val session = ResponsesModel(isolated) { connection }.open(listOf(user()), emptyList<ToolDefinition>())
        val target = MediaTarget(model, "api.example.org", "responses", true, hasImage, "fixture-key")
        val evidence = MediaCapabilityLookup.readResult(session, isolated.requestSnapshot(), target.host, model,
            true, isolated, hasImage, protocol = target.protocol, cacheKey = target.cacheKey) {}
        // Simulate the explicit review only for the fixture URL. Unknown links are never auto-trusted.
        (evidence.resolve(target, evidence.source == reviewed)
            ?: throw MediaLookupFailure("未确认来源")).encode()
    }

    private fun doneFrame(item: JSONObject, slot: Int? = null) = "data: " + JSONObject()
        .put("type", "response.output_item.done").put("item", item).apply {
            if (slot != null) put("output_index", slot)
        } + "\n\n"

    @Test fun lookupEmptyTerminalRestoresOnlyCompleteSameStreamEvidence() {
        val data = doneFrame(search(), 0) + doneFrame(grokMessage(), 1) + wire()
        assertEquals(guide, JSONObject(lookupStream(data, grok, reviewed = guide)).getString("source"))
        val unindexed = doneFrame(search()) + doneFrame(lookupMessage()) + wire()
        assertEquals(lookupSource, JSONObject(lookupStream(unindexed)).getString("source"))
        assertTrue(ResponsesStream.readBuffered(data.reader().buffered(), { false }, {}).isEmpty())
        val other = lookupMessage(source = lookupSource + "-different")
        // A nonempty terminal is authoritative, not supplemented or replaced by done events.
        val wrong = doneFrame(search()) + doneFrame(lookupMessage()) + wire(search(), other)
        val error = runCatching { lookupStream(wrong) }.exceptionOrNull()
        assertTrue(error is MediaLookupFailure && error.message.orEmpty().contains("不一致"))
    }

    @Test fun lookupEmptyTerminalRejectsPartialAmbiguousAndUntrustedEvidence() {
        val start = doneFrame(search(), 0)
        val message = doneFrame(lookupMessage(), 1)
        val bad = listOf(start, message, start + doneFrame(lookupMessage()), start + doneFrame(lookupMessage(), 0),
            start + doneFrame(lookupMessage(), 2), start + doneFrame(lookupMessage().put("status", "incomplete"), 1),
            start + message + doneFrame(lookupMessage().put("id", "second"), 2),
            start + message + doneFrame(lookupMessage(source = lookupSource + "-conflict"), 1),
            start + doneFrame(lookupMessage(source = lookupSource + "-different"), 1),
            start + doneFrame(lookupMessage("https://other.org/video", "https://other.org/video"), 1),
            doneFrame(search("failed"), 0) + message)
        for ((i, body) in bad.withIndex()) assertTrue("case $i", runCatching { lookupStream(body + wire()) }.isFailure)
        assertTrue(runCatching { lookupStream(start + message) }.isFailure)
    }

    @Test fun lookupIncompleteSearchDoneNeedsExactValidatedTerminalConfirmation() {
        val added = "data: " + JSONObject().put("type", "response.output_item.added").put("output_index", 0)
            .put("item", search("in_progress")) + "\n\n"
        for (field in listOf("action", "id", "status")) {
            val partial = search().apply { remove(field) }
            val trace = LookupSearchTrace()
            reject { ResponsesSearchProtocol.validateItem(partial, trace) }
            assertEquals(field.uppercase(), trace.json().getString("missing_call_field"))
            val prefix = added + doneFrame(partial, 0)
            val data = prefix + wire(search(), lookupMessage())
            assertEquals(lookupSource, JSONObject(lookupStream(data)).getString("source"))
            assertTrue(runCatching { ResponsesStream.readBuffered(data.reader().buffered(), { false }, {}) }.isFailure)
            for (tail in listOf(wire(), wire(partial, lookupMessage()), wire(search().put("id", "different"), lookupMessage()),
                wire(search("failed"), lookupMessage()), wire(lookupMessage(), search()))) {
                assertTrue(field, runCatching { lookupStream(prefix + tail) }.isFailure)
            }
        }
        val noId = doneFrame(search().apply { remove("id") }, 0) + wire(search(), lookupMessage())
        assertTrue(runCatching { lookupStream(noId) }.isFailure)
        val changed = search().apply { remove("status"); getJSONObject("action").put("query", "different") }
        assertTrue(runCatching { lookupStream(doneFrame(changed) + wire(search(), lookupMessage())) }.isFailure)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun lookupProgressKeepsOneRequestAliveForAnHourWithoutTotalDeadline() = runTest {
        val timeout = MediaLookupIdleTimeout(StandardTestDispatcher(testScheduler)) { testScheduler.currentTime }
        var starts = 0
        val result = timeout.run { progress ->
            starts++
            repeat(90) { n ->
                delay(40_000)
                progress(when (n % 3) {
                    0 -> ModelEvent.NativeSearch("s$n", NativeSearchPhase.COMPLETED)
                    1 -> ModelEvent.ReasoningDelta("r", "progress")
                    else -> ModelEvent.TextDelta("m", "text")
                })
            }
            "finished"
        }
        assertEquals("finished", result)
        assertEquals(1, starts)
        assertEquals(3_600_000L, testScheduler.currentTime)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun lookupIdleStartsAtLastProgressNotUsageOrEmptyText() = runTest {
        val timeout = MediaLookupIdleTimeout(StandardTestDispatcher(testScheduler)) { testScheduler.currentTime }
        val failure = runCatching {
            timeout.run { progress ->
                delay(45_000)
                progress(ModelEvent.NativeSearch("s", NativeSearchPhase.RUNNING))
                delay(40_000)
                progress(ModelEvent.TextFinal("m", ""))
                progress(ModelEvent.Usage(1, 2, null))
                delay(25_000)
            }
        }.exceptionOrNull()
        assertTrue(failure.toString(), failure is MediaLookupFailure && failure.message.orEmpty().contains("60 秒"))
        assertEquals(105_000L, testScheduler.currentTime)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun lookupIdleAndManualCancellationBothStopBlockingSessionOnce() = runTest {
        val timeout = MediaLookupIdleTimeout(StandardTestDispatcher(testScheduler)) { testScheduler.currentTime }
        for (manual in listOf(false, true)) {
            val started = CountDownLatch(1)
            val stop = CountDownLatch(1)
            val cancels = AtomicInteger()
            val requests = AtomicInteger()
            val session = object : ModelSession {
                override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                    requests.incrementAndGet()
                    started.countDown()
                    check(stop.await(10, TimeUnit.SECONDS))
                }
                override fun cancel() { cancels.incrementAndGet(); stop.countDown() }
            }
            val result = async {
                runCatching {
                    timeout.run { progress ->
                        withContext(Dispatchers.IO) {
                            MediaCapabilityLookup.readResult(session, settings.requestSnapshot(), "api.example.org",
                                grok, true, settings, progress = progress) {}
                        }
                    }
                }.exceptionOrNull()
            }
            testScheduler.runCurrent()
            assertTrue(started.await(5, TimeUnit.SECONDS))
            if (manual) {
                result.cancelAndJoin()
                assertTrue(result.isCancelled)
            } else {
                val failure = result.await()
                assertTrue(failure.toString(), failure is MediaLookupFailure && failure.message.orEmpty().contains("60 秒"))
            }
            assertEquals(1, requests.get())
            assertEquals(1, cancels.get())
        }
    }

    @Test fun lookupOnlyProjectsUrlEvidenceWithoutDisplayOffsetsOrExtensions() {
        val item = lookupMessage()
        reject { ResponsesSearchProtocol.validateItem(item) }
        val events = mutableListOf<ModelEvent>()
        val raw = ResponsesStream.readBuffered(wire(search(), item).reader().buffered(), { false }, events::add,
            lookupSources = true)
        val part = JSONObject(raw.last()).getJSONArray("content").getJSONObject(0)
        val evidence = part.getJSONArray("annotations").getJSONObject(0)
        assertEquals(setOf("type", "url", "title"), evidence.keys().asSequence().toSet())
        assertEquals(part.getString("text"), events.filterIsInstance<ModelEvent.TextFinal>().single().text)
        assertFalse(raw.last().contains("discard"))
        val result = JSONObject(lookupResult(search(), item))
        assertEquals(lookupSource, result.getString("source"))
        assertEquals(5, result.getJSONArray("options").getJSONObject(0).getInt("duration"))
    }

    private val citedTitle = "Prism — Video API · 完整文档"
    private fun selector(domain: String = "docs.example.org", title: String = citedTitle) =
        JSONObject().put("domain", domain).put("title", title)
    private fun byTitle(ref: Any, links: JSONArray, video: Boolean = true, duration: Int = 5): JSONObject {
        val output = lookupMessage()
        val part = output.getJSONArray("content").getJSONObject(0)
        val body = JSONObject(part.getString("text")).put("source", ref)
        val row = body.getJSONArray("options").getJSONObject(0)
        if (video) row.put("duration", duration) else row.remove("duration")
        part.put("text", body.toString()).put("annotations", links)
        return output
    }
    private fun cited(url: String = lookupSource, title: String = citedTitle) = citation(url).put("title", title)

    @Test fun lookupCitationOnlyReceiptWith22LinksResolvesOneOf16AndRequiresReviewInAllModes() {
        val config = settings.copy(endpoint = "https://ark.cn-beijing.volces.com/api/v3/responses")
        for (video in listOf(true, false)) for (image in listOf(true, false)) {
            val t = MediaTarget("vendor/prism-8", "api.example.org", "responses", video, image, "cache-canary")
            val title = if (video) citedTitle else "Prism — Image API"
            val doc = "https://docs.example.org/models/prism-8"
            val links = JSONArray()
            repeat(15) { links.put(cited("https://docs.example.org/models/other-$it", "$title $it")) }
            repeat(7) { links.put(cited(doc, title)) }
            val reply = byTitle(selector(title = title), links, video)
            val rows = (0 until 37).map { search().put("id", "s-$it") } + listOf(withoutAction(),
                JSONObject().put("type", "reasoning").put("id", "r"), reply)
            val frames = rows.mapIndexed { slot, row -> doneFrame(row, slot) }.joinToString("")
            val connection = Connection(frames + wire(*rows.toTypedArray()))
            val snapshot = MediaCapabilityLookup.textSnapshot(config, app.daiyu.android.delegation.ReasoningEffort.DEFAULT)
            val prompt = MediaCapabilityLookup.instructions(video, image)
            var calls = 0
            val session = ResponsesModel(snapshot.asModelSettings(), { calls++; connection }, null, prompt)
                .open(listOf(user()), emptyList<ToolDefinition>())
            val result = runBlocking { MediaCapabilityLookup.readResult(session, snapshot, t.host, t.model, video, config,
                image, protocol = t.protocol, cacheKey = t.cacheKey) {} }
            assertTrue(result.byCitation && "\"domain\"" in prompt && "\"page\"" in prompt)
            assertNull(result.verifiedOnly())
            assertEquals(doc, result.source)
            val trace = requireNotNull(snapshot.requestOptions.lookupTrace).json()
            assertEquals(39, trace.getInt("protocol_items")); assertEquals(1, trace.getInt("excluded_calls"))
            assertEquals(22, trace.getInt("citation_links")); assertEquals(16, trace.getInt("source_count"))
            assertEquals(0, trace.getInt("page_links")); assertEquals(0, trace.getInt("search_links"))
            assertFalse(trace.getBoolean("wire_sources_include"))
            assertFalse(listOf(title, "example.org", "prism-8", "720p").any { it in trace.toString() })
            val accepted = requireNotNull(result.resolve(t, true))
            assertNull(result.resolve(t, true)); assertEquals(doc, accepted.source)
            assertEquals(if (video) 5 else null, accepted.options.single().duration)
            assertEquals(accepted, MediaCapabilities.parse(accepted.encode(), t))
            assertFalse(title in accepted.encode()); assertEquals(1, calls)
        }
    }

    @Test fun lookupCitationRejectsAmbiguityWrongPathsUnsafeAndMixedEvidence() {
        fun denied(ref: Any, vararg annotations: JSONObject, expected: String) {
            val result = runCatching { lookupResult(search(), byTitle(ref, JSONArray(annotations.toList()))) }
            val failure = result.exceptionOrNull()
            assertTrue("$expected: $failure", failure is MediaLookupFailure && expected in failure.message.orEmpty())
        }
        denied(selector(), cited(), cited("$lookupSource-other"), expected = "多个")
        denied(selector(), cited(), cited("$lookupSource?private=hidden"), expected = "多个")
        denied(selector(), cited(title = "$citedTitle "), expected = "没有域名")
        denied(selector("example.org"), cited(), expected = "没有域名")
        denied(selector(), cited("https://docs.example.org.other.org/video"), expected = "没有域名")
        denied(selector(), cited("$lookupSource?token=test"), expected = "可信校验")
        denied(selector(), cited("$lookupSource/synthetic-key"), expected = "可信校验")
        denied(selector(title = "synthetic-key"), cited(title = "synthetic-key"), expected = "只含")
        denied(selector().put("url", "$lookupSource-other"), cited(), expected = "只含")
        denied("$lookupSource-other", cited(), expected = "不一致")
        denied(selector(), cited(title = ""), expected = "没有域名")
        val page = search().put("action", JSONObject().put("type", "open_page").put("url", lookupSource))
        val wrong = byTitle(selector(), JSONArray().put(cited("https://other.org/video")))
        assertTrue(runCatching { lookupResult(page, wrong) }.exceptionOrNull()?.message.orEmpty().contains("没有域名"))
        assertTrue(runCatching { lookupResult(byTitle(selector(), JSONArray().put(cited()))) }.isFailure)
        assertTrue(runCatching { lookupResult(search(), byTitle(selector(), JSONArray().put(cited()), duration = 121)) }.isFailure)
    }

    @Test fun lookupCitationKnownUpstreamStillNeedsFreshReviewAndValidRows() {
        val t = MediaTarget(grok, "api.example.org", "responses", true, false, "cache-canary")
        fun review(url: String = guide, duration: Int = 5) = runBlocking {
            val reply = byTitle(selector("docs.grok.com"), JSONArray().put(cited(url)), duration = duration)
            val snapshot = MediaCapabilityLookup.textSnapshot(settings, app.daiyu.android.delegation.ReasoningEffort.DEFAULT)
            val session = ResponsesModel(snapshot.asModelSettings()) { Connection(wire(search(), reply)) }
                .open(listOf(user()), emptyList<ToolDefinition>())
            MediaCapabilityLookup.readResult(session, snapshot, t.host, t.model, true, settings,
                protocol = t.protocol, cacheKey = t.cacheKey) {}
        }
        val declined = review()
        assertNull(declined.verifiedOnly()); assertNull(declined.resolve(t, false)); assertNull(declined.resolve(t, true))
        assertNull(review().resolve(t.copy(hasImage = true), true))
        assertEquals(guide, review().resolve(t, true)?.source)
        assertNull(review(guide.replace("overview", "editing")).verifiedOnly())
        assertTrue(runCatching { review(duration = 121) }.isFailure)
    }

    @Test fun lookupCitationMessagesAndGeminiOnlyUseSupportedTextCitations() {
        val t = MediaTarget("prism-8", "api.example.org", "responses", true, false, "key")
        val text = byTitle(selector(), JSONArray()).getJSONArray("content").getJSONObject(0).getString("text")
        fun read(protocol: ProviderProtocol, row: JSONObject) = runBlocking {
            val snapshot = settings.copy(protocol = protocol, requestOptions = options.copy(lookupSources = true)).requestSnapshot()
            val session = object : ModelSession {
                override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                    if (protocol == ProviderProtocol.MESSAGES) sink(ModelEvent.NativeSearch("s", NativeSearchPhase.COMPLETED))
                    sink(ModelEvent.ProtocolOutput(listOf(row.toString())))
                }
                override fun cancel() = Unit
            }
            MediaCapabilityLookup.readResult(session, snapshot, t.host, t.model, true, settings,
                protocol = t.protocol, cacheKey = t.cacheKey) {}.resolve(t, true)?.source
        }
        val citations = JSONArray().put(cited().put("type", "web_search_result_location"))
        val hit = JSONObject().put("type", "web_search_tool_result").put("tool_use_id", "s")
            .put("content", JSONArray().put(cited().put("type", "web_search_result")))
        val block = JSONObject().put("type", "text").put("text", text).put("citations", citations)
        val messages = JSONObject().put("content", JSONArray().put(hit).put(block))
        assertEquals(lookupSource, read(ProviderProtocol.MESSAGES, messages))
        block.remove("citations")
        assertTrue(runCatching { read(ProviderProtocol.MESSAGES, messages) }.isFailure)
        val web = JSONObject().put("uri", lookupSource).put("title", citedTitle)
        val support = JSONObject().put("groundingChunkIndices", JSONArray().put(0))
        val meta = JSONObject().put("groundingChunks", JSONArray().put(JSONObject().put("web", web)))
            .put("groundingSupports", JSONArray().put(support))
        val gemini = JSONObject().put("parts", JSONArray().put(JSONObject().put("text", text))).put("groundingMetadata", meta)
        assertEquals(lookupSource, read(ProviderProtocol.GEMINI, gemini))
        support.remove("groundingChunkIndices")
        assertTrue(runCatching { read(ProviderProtocol.GEMINI, gemini) }.isFailure)
    }

    @Test fun lookupSourceMismatchDiagnosesTwentyLinksWithoutAdmittingExcludedRecordsOrRetrying() {
        val config = settings.copy(endpoint = "https://ark.cn-beijing.volces.com/api/v3/responses")
        val snapshot = MediaCapabilityLookup.textSnapshot(config, app.daiyu.android.delegation.ReasoningEffort.DEFAULT)
        val claimed = "$lookupSource#private-canary"
        val links = JSONArray()
        repeat(18) { links.put(JSONObject().put("type", "url").put("url", "https://vendor.org/other-$it")) }
        val indexed = search().apply { getJSONObject("action").put("sources", links) }
        val opened = search().put("id", "opened").put("action", JSONObject().put("type", "open_page").put("url", lookupSource))
        val excluded = withoutAction().put("kind", "read_link").put("page", JSONObject().put("url", claimed))
        val reply = lookupMessage("https://vendor.org/video/cited", claimed).apply {
            getJSONArray("content").getJSONObject(0).getJSONArray("annotations")
                .put(JSONObject().put("type", "unknown").put("url", claimed))
        }
        val rows = (0 until 36).map { search().put("id", "s-$it") } + listOf(indexed, opened, excluded,
            withoutAction("second"), JSONObject().put("type", "reasoning").put("id", "r"), reply)
        val connection = Connection(wire(*rows.toTypedArray()))
        var calls = 0
        val session = ResponsesModel(snapshot.asModelSettings()) { calls++; connection }
            .open(listOf(user()), emptyList<ToolDefinition>())
        val failure = runCatching { runBlocking {
            MediaCapabilityLookup.readResult(session, snapshot, "api.example.org", "fixture-video", true, config) {}
        } }.exceptionOrNull()
        assertTrue(failure.toString(), failure is MediaLookupFailure && failure.message.orEmpty().contains("锚点"))
        assertEquals(1, calls)
        val log = requireNotNull(snapshot.requestOptions.lookupTrace).json()
        assertEquals("ANSWER_SOURCE_MISMATCH", log.getString("validation_site"))
        assertEquals("FRAGMENT", log.getString("source_difference"))
        assertEquals(20, log.getInt("source_count"))
        assertEquals(18, log.getInt("search_links"))
        assertEquals(1, log.getInt("page_links"))
        assertEquals(1, log.getInt("citation_links"))
        assertEquals(2, log.getInt("excluded_calls"))
        assertEquals(1, log.getInt("excluded_pages"))
        assertEquals(1, log.getInt("skipped_annotations"))
        assertFalse(log.getBoolean("wire_sources_include"))
        assertEquals(40, log.getInt("protocol_items"))
        val exposed = log.toString() + failure?.message
        assertFalse(listOf("https", "example.org", "vendor.org", "private-canary", "fixture", "synthetic-key", "720p").any { it in exposed })
    }

    @Test fun lookupSourceDifferencesNeverRelaxExactMatching() {
        val variants = listOf("$lookupSource/" to "TRAILING_SLASH", "$lookupSource.md" to "MARKDOWN_SUFFIX",
            "$lookupSource?token=hidden" to "QUERY", "$lookupSource#details" to "FRAGMENT",
            lookupSource.replace("guide", "Guide") to "PATH_CASE", "$lookupSource-other" to "PATH",
            lookupSource.replace("docs", "DOCS") to "HOST_CASE", "https://other.org/video/guide" to "HOST",
            lookupSource.replace("https:", "http:") to "ORIGIN", "bad url" to "INVALID")
        for ((url, expected) in variants) {
            val other = "https://unrelated.org/another"
            for (sources in listOf(setOf(other, lookupSource), setOf(lookupSource, other)))
                assertEquals(expected, LookupSourceDifference.classify(url, sources).name)
            val failure = runCatching { lookupResult(search(), lookupMessage(source = url)) }.exceptionOrNull()
            assertTrue(expected, failure is MediaLookupFailure && failure.message.orEmpty().contains("不一致"))
        }
    }

    @Test fun lookupStillRequiresSearchAndMatchingTrustedEvidence() {
        fun refusal(vararg items: JSONObject): String {
            val problem = runCatching { lookupResult(*items) }.exceptionOrNull()
            assertTrue(problem.toString(), problem is MediaLookupFailure)
            return problem?.message.orEmpty()
        }
        assertTrue(refusal(lookupMessage()).contains("搜索事件"))
        assertTrue(refusal(search(), lookupMessage(source = lookupSource + "-different")).contains("不一致"))
        val other = "https://other.org/video/guide"
        assertTrue(refusal(search(), lookupMessage(other, other)).contains("未确认来源"))
        val noSource = lookupMessage()
        val part = noSource.getJSONArray("content").getJSONObject(0)
        part.put("text", "{}")
        assertTrue(refusal(search(), noSource).contains("未找到"))
        part.put("text", "{\"options\":[]}")
        assertTrue(refusal(search(), noSource).contains("source"))
        part.getJSONArray("annotations").getJSONObject(0).put("type", "other")
        assertTrue(refusal(search(), noSource).contains("没有可核对"))
        reject { ResponsesSearchProtocol.projectLookupMessage(lookupMessage("javascript:bad"), null) }
    }

    private val grok = "grok-imagine-video-1.5"
    private val guide = "https://docs.grok.com/developers/model-capabilities/video/overview"
    private fun grokMessage(link: String = guide, ratio: String = "16:9", resolution: String = "720p", duration: Int = 10) =
        lookupMessage(link, link).apply {
            val part = getJSONArray("content").getJSONObject(0)
            val answer = JSONObject(part.getString("text"))
            answer.getJSONArray("options").getJSONObject(0).put("ratio", ratio).put("resolution", resolution).put("duration", duration)
            part.put("text", answer.toString())
        }

    private val generationGuide = guide.replace("overview", "generation")

    @Test fun lookupNewModelsUseTheSameWireAndManualReviewForAllFourModes() {
        val modes = mutableSetOf<String>()
        for (video in listOf(true, false)) for (image in listOf(true, false)) {
            val t = MediaTarget("new-maker/prism-8.42", "relay-canary.example.org", "wire-canary", video, image, "cache-canary")
            val input = MediaCapabilityLookup.lookupInput(settings, t.model, t.host, video, image, t.protocol)
            val data = JSONObject(input)
            assertEquals(setOf("model", "video", "hasImage"), data.keys().asSequence().toSet())
            assertEquals(t.model, data.getString("model"))
            assertEquals(video, data.getBoolean("video"))
            assertEquals(image, data.getBoolean("hasImage"))
            val doc = "https://docs.new-maker.org/models/prism-8.42"
            val row = JSONObject().put("ratio", if (image) "跟随原图" else "3:2").put("resolution", "2K")
            if (video) row.put("duration", 7)
            val json = JSONObject().put("source", doc).put("options", JSONArray().put(row))
            val reply = lookupMessage(doc, doc).apply { getJSONArray("content").getJSONObject(0).put("text", json.toString()) }
            val connection = Connection(wire(search(), reply))
            val snapshot = MediaCapabilityLookup.textSnapshot(settings, app.daiyu.android.delegation.ReasoningEffort.DEFAULT)
            val msg = Message(MessageId("u"), ConversationId("c"), RunId("r"), Message.USER_ROLE,
                listOf(MessageBlock.Text("input", input)), RunStatus.COMPLETED)
            var calls = 0
            val prompt = MediaCapabilityLookup.instructions(video, image)
            val session = ResponsesModel(snapshot.asModelSettings(), { calls++; connection }, null, prompt)
                .open(listOf(msg), emptyList<ToolDefinition>())
            val evidence = runBlocking {
                MediaCapabilityLookup.readResult(session, snapshot, t.host, t.model, video, settings, image,
                    protocol = t.protocol, cacheKey = t.cacheKey) {}
            }
            assertEquals(prompt, connection.body().getString("instructions"))
            assertTrue(evidence.mode in prompt && "只查原厂" in prompt)
            assertFalse(listOf("host", "protocol", "docs.grok.com", "720p", "16:9").any { it in prompt })
            val sent = connection.body().toString()
            assertTrue("prism-8.42" in sent && "hasImage" in sent)
            assertFalse(listOf(t.host, t.protocol, t.cacheKey).any { it in sent })
            assertNull(evidence.verifiedOnly())
            assertEquals(doc, evidence.source)
            assertEquals("docs.new-maker.org", evidence.domain)
            modes.add(evidence.mode)
            val accepted = requireNotNull(evidence.resolve(t, true))
            assertNull(evidence.resolve(t, true))
            assertEquals(accepted, MediaCapabilities.parse(accepted.encode(), t))
            assertEquals(row.getString("ratio"), accepted.options.single().ratio)
            assertEquals(if (video) 7 else null, accepted.options.single().duration)
            assertEquals(1, calls)
        }
        assertEquals(setOf("文生图", "图生图", "文生视频", "图生视频"), modes)
    }

    @Test fun lookupRejectedOrStaleSourceCannotReleaseRowsOrApproveTheNextResult() {
        val t = MediaTarget("unlisted-9", "api.example.org", "responses", true, false, "scope")
        val url = "https://vendor.org/video/guide"
        fun review() = runBlocking {
            val isolated = settings.copy(requestOptions = options.copy(voiceTextOnly = true, lookupSources = true))
            val session = ResponsesModel(isolated) { Connection(wire(search(), lookupMessage(url, url))) }
                .open(listOf(user()), emptyList<ToolDefinition>())
            MediaCapabilityLookup.readResult(session, isolated.requestSnapshot(), t.host, t.model, t.video, isolated,
                protocol = t.protocol, cacheKey = t.cacheKey) {}
        }
        val declined = review()
        assertNull(declined.resolve(t, false))
        assertNull(declined.resolve(t, true))
        for (other in listOf(t.copy(cacheKey = "different"), t.copy(model = "unlisted-8"), t.copy(hasImage = true),
            t.copy(video = false), t.copy(host = "other.org"), t.copy(protocol = "different"))) {
            assertNull(review().resolve(other, true))
        }
        assertNotNull(review().resolve(t, true))
        assertNull(review().verifiedOnly())
    }

    @Test fun lookupReviewNeverOverridesInvalidEvidenceOrParameterChecks() {
        val url = "https://vendor.org/video/guide"
        val snapshot = settings.copy(requestOptions = options.copy(voiceTextOnly = true, lookupSources = true)).requestSnapshot()
        fun denied(item: JSONObject) {
            val session = ResponsesModel(snapshot.asModelSettings()) { Connection(wire(search(), item)) }
                .open(listOf(user()), emptyList<ToolDefinition>())
            val result = runCatching { runBlocking {
                MediaCapabilityLookup.readResult(session, snapshot, "api.example.org", "unlisted-9", true, settings) {}
            } }
            assertTrue(result.isFailure)
        }
        listOf("http://vendor.org/video", "$url?token=value", "https://127.0.0.1/video", "https://vendor.local/video",
            "$url/synthetic-key", "https://vendor.org/news", "https://a@vendor.org/video").forEach { denied(lookupMessage(it, it)) }
        denied(lookupMessage(url, "$url-mismatch"))
        val missingInput = runCatching { lookupResult(search(), grokMessage(url, "跟随原图"), model = "unlisted-9") }.exceptionOrNull()
        assertTrue(missingInput is MediaLookupFailure && missingInput.message.orEmpty().contains("未附图片"))
        denied(grokMessage(url, duration = 121))
        denied(grokMessage(url, ratio = "1000:1"))
        denied(grokMessage(url, resolution = "123x999"))
        reject { MediaCapabilityLookup.lookupInput(settings, "synthetic-key", "api.example.org", true, false, "responses") }
    }

    @Test fun lookupEmptyAnswerNeverUsesOpenedGuideAsAnOptionOrRetries() {
        for (link in listOf(generationGuide, lookupSource, "$generationGuide?private=hidden")) {
            val call = search().put("action", JSONObject().put("type", "open_page").put("url", link))
            val empty = grokMessage(link).apply { getJSONArray("content").getJSONObject(0).put("text", "{}") }
            val connection = Connection(wire(call, empty))
            val snapshot = settings.copy(requestOptions = options.copy(voiceTextOnly = true, lookupSources = true)).requestSnapshot()
            var requests = 0
            val prompt = MediaCapabilityLookup.instructions(true, false)
            val session = ResponsesModel(snapshot.asModelSettings(), { requests++; connection }, null, prompt)
                .open(listOf(user()), emptyList<ToolDefinition>())
            val failure = runCatching { runBlocking {
                MediaCapabilityLookup.readResult(session, snapshot, "api.example.org", grok, true, settings) {}
            } }.exceptionOrNull()
            assertTrue(failure.toString(), failure is MediaLookupFailure && failure.message.orEmpty().contains("未返回"))
            assertEquals(1, requests)
            assertEquals(prompt, connection.body().getString("instructions"))
            val trace = requireNotNull(snapshot.requestOptions.lookupTrace).json()
            assertEquals("EMPTY_ANSWER", trace.getString("validation_site"))
            assertEquals(1, trace.getInt("source_count"))
            assertFalse(trace.has("reference_present"))
            assertFalse(trace.has("parameter_fields"))
            assertFalse(listOf("https", "hidden", "fixture", "untrusted", grok, "Quick start").any { it in trace.toString() })
        }
    }

    @Test fun lookupTextVideoKeepsOnlyExplicitRowsWithMatchingEvidence() {
        val call = search().put("action", JSONObject().put("type", "open_page").put("url", generationGuide))
        val answer = grokMessage(generationGuide, "9:16", "1080p", 7)
        answer.getJSONArray("content").getJSONObject(0).put("annotations", JSONArray())
        val data = JSONObject(lookupResult(call, answer, model = grok, reviewed = generationGuide))
        assertEquals(generationGuide, data.getString("source"))
        val rows = data.getJSONArray("options")
        assertEquals(1, rows.length())
        assertEquals("9:16", rows.getJSONObject(0).getString("ratio"))
        assertEquals("1080p", rows.getJSONObject(0).getString("resolution"))
        assertEquals(7, rows.getJSONObject(0).getInt("duration"))
        assertTrue(runCatching { lookupResult(search(), answer, model = grok, reviewed = generationGuide) }.isFailure)
    }

    private fun withoutAction(id: String = "partial") = search().put("id", id).apply { remove("action") }

    @Test fun lookupMixedCallsDropMissingActionWithoutLosingTheOtherSearches() {
        val rows = (0 until 38).map { search().put("id", "search-$it") } + listOf(
            withoutAction(), JSONObject().put("type", "reasoning").put("id", "r"), grokMessage())
        val frames = rows.mapIndexed { slot, item -> doneFrame(item, slot) }.joinToString("")
        val body = frames + wire(*rows.toTypedArray())
        assertEquals(guide, JSONObject(lookupStream(body, grok, reviewed = guide)).getString("source"))
        assertEquals(guide, JSONObject(lookupStream(frames + wire(), grok, reviewed = guide)).getString("source"))
        val events = mutableListOf<ModelEvent>()
        val output = ResponsesStream.readBuffered(body.reader().buffered(), { false }, events::add, lookupSources = true)
        assertEquals(40, output.size)
        assertFalse(output.any { JSONObject(it).optString("id") == "partial" })
        assertFalse(events.filterIsInstance<ModelEvent.NativeSearch>().any { it.itemId == "partial" })
        reject { ResponsesSearchProtocol.validateItem(withoutAction()) }
        assertTrue(runCatching { ResponsesStream.readBuffered(body.reader().buffered(), { false }, {}) }.isFailure)
    }

    @Test fun lookupMissingActionNeverProvidesCompletionPageOrConflictingIdentity() {
        val incomplete = withoutAction().put("kind", "read_link").put("page", JSONObject().put("url", guide))
        assertTrue(runCatching { lookupResult(incomplete, grokMessage(), model = grok) }.isFailure)
        val wrong = grokMessage().apply {
            getJSONArray("content").getJSONObject(0).getJSONArray("annotations").getJSONObject(0).put("url", lookupSource)
        }
        val error = runCatching { lookupResult(search(), incomplete, wrong, model = grok) }.exceptionOrNull()
        assertTrue(error is MediaLookupFailure && error.message.orEmpty().contains("不一致"))
        val bad = listOf(withoutAction("ws"), withoutAction().put("status", "failed"),
            withoutAction().put("error", JSONObject()), withoutAction().apply { remove("id") },
            withoutAction().apply { remove("status") }, search().put("id", "malformed").put("action", JSONObject.NULL))
        for (item in bad) assertTrue(runCatching { lookupResult(search(), item, lookupMessage()) }.isFailure)
        assertTrue(runCatching { lookupStream(doneFrame(withoutAction(), 0) +
            wire(search(), withoutAction(), lookupMessage())) }.isFailure)
    }

    @Test fun lookupProjectsExtraCallFieldsAtDoneAndTerminalWithoutUsingTheirUrls() {
        val extended = search().put("extension_a", "discard").put("extension_b", JSONObject().put("url", guide))
        reject { ResponsesSearchProtocol.validateItem(extended) }
        val frames = doneFrame(extended, 0) + wire(extended, lookupMessage())
        assertEquals(lookupSource, JSONObject(lookupStream(frames)).getString("source"))
        val raw = ResponsesStream.readBuffered(frames.reader().buffered(), { false }, {}, lookupSources = true)
        assertEquals(setOf("type", "id", "status", "action"), JSONObject(raw.first()).keys().asSequence().toSet())
        val trace = LookupSearchTrace()
        ResponsesSearchProtocol.projectLookupCall(JSONObject(extended.toString()), trace)
        assertEquals(2, trace.json().getInt("ignored_call_fields"))
        assertFalse(trace.json().toString().contains("extension"))
        assertTrue(runCatching { lookupResult(extended, lookupMessage(lookupSource, guide), model = grok) }.isFailure)
        for (field in listOf("arguments", "call_id", "name", "error")) {
            val disguised = JSONObject(extended.toString()).put(field, "bad")
            assertTrue(runCatching { lookupResult(disguised, lookupMessage()) }.isFailure)
        }
        val malformed = JSONObject(extended.toString()).apply {
            getJSONObject("action").put("sources", JSONArray().put(JSONObject().put("type", "url").put("url", "file:///bad")))
        }
        assertTrue(runCatching { lookupResult(malformed, lookupMessage()) }.isFailure)
    }

    @Test fun lookupGrokRelayUsesOnlyCitedUpstreamRowsAndRetainsReferenceOnRestore() {
        val target = MediaTarget(grok, "api.example.org", "responses", true, false, "key")
        val text = lookupResult(search(), grokMessage(), model = grok, reviewed = guide)
        val caps = MediaCapabilities.parse(text, target)
        assertEquals("16:9", caps.options.single().ratio)
        assertEquals(caps, MediaCapabilities.parse(caps.encode(), target))
        assertTrue(runCatching { lookupResult(search(), grokMessage(lookupSource), model = grok, reviewed = guide) }.isFailure)
        reject { MediaCapabilities.parse(JSONObject(text).put("source", "$lookupSource?private=hidden").toString(), target) }
        val pic = target.copy(hasImage = true, model = "xai/$grok")
        val url = guide.replace("docs.grok.com", "docs.x.ai").replace("overview", "image-to-video")
        val image = lookupResult(search(), grokMessage(url, "跟随原图"), model = pic.model, hasImage = true, reviewed = url)
        val saved = MediaCapabilities.parse(image, pic)
        assertEquals("跟随原图", saved.options.single().ratio)
        assertEquals(saved, MediaCapabilities.parse(saved.encode(), pic))
        reject { MediaCapabilities.parse(saved.encode(), target) }
        assertTrue(MediaCapabilityLookup.instructions(true, true).contains("跟随原图"))
        assertFalse(MediaCapabilityLookup.instructions(true, true).contains("docs.grok.com"))
    }

    @Test fun lookupRejectsUnreviewedTargetsInvalidRowsAndMissingEvidence() {
        fun denied(item: JSONObject, reviewed: String = guide) {
            val result = runCatching { lookupResult(search(), item, model = grok, reviewed = reviewed) }
            assertTrue(result.toString(), result.exceptionOrNull() is MediaLookupFailure)
        }
        // Approval is bound to one exact target, not a vendor or a family of models.
        val target = MediaTarget(grok, "api.example.org", "responses", true, false, "fixture-key")
        for (other in listOf(target.copy(model = "$grok-lite"), target.copy(model = "other/$grok"), target.copy(hasImage = true))) {
            val snapshot = settings.copy(requestOptions = options.copy(voiceTextOnly = true, lookupSources = true)).requestSnapshot()
            val session = ResponsesModel(snapshot.asModelSettings()) { Connection(wire(search(), grokMessage())) }
                .open(listOf(user()), emptyList<ToolDefinition>())
            val result = runBlocking { MediaCapabilityLookup.readResult(session, snapshot, target.host, grok, true, settings,
                protocol = target.protocol, cacheKey = target.cacheKey) {} }
            assertNull(result.resolve(other, true))
        }
        denied(grokMessage(guide.replace("grok.com", "grok.com.example.org")))
        denied(grokMessage(guide.replace("overview", "editing")))
        denied(grokMessage(guide.replace("overview", "image-to-video")))
        denied(grokMessage(ratio = "跟随原图"))
        // Invalid raw fields fail the row validator before any evidence can be reviewed.
        for (item in listOf(grokMessage(resolution = "invalid"), grokMessage(duration = 121))) {
            reject { lookupResult(search(), item, model = grok, reviewed = guide) }
        }
        denied(lookupMessage(lookupSource, guide))
        assertTrue(runCatching { lookupResult(grokMessage(), model = grok, reviewed = guide) }.exceptionOrNull() is MediaLookupFailure)
    }

    @Test fun lookupReceiptCountsAreRecordedBeforeRefusingInvalidOutputs() {
        fun checkReceipt(vararg counts: Int, expected: String) {
            val snapshot = settings.copy(requestOptions = options.copy(voiceTextOnly = true, lookupSources = true)).requestSnapshot()
            val session = object : ModelSession {
                override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                    counts.forEach { count -> sink(ModelEvent.ProtocolOutput(List(count) { "{}" })) }
                }
                override fun cancel() = Unit
            }
            val error = runCatching { runBlocking {
                MediaCapabilityLookup.readResult(session, snapshot, "api.example.org", grok, true, settings) {}
            } }.exceptionOrNull()
            assertTrue(error.toString(), error is MediaLookupFailure && error.message.orEmpty().contains(expected))
            val trace = requireNotNull(snapshot.requestOptions.lookupTrace).json()
            assertEquals(counts.size, trace.getInt("receipts"))
            assertEquals(counts.last(), trace.getInt("protocol_items"))
        }
        checkReceipt(0, expected = "空的")
        checkReceipt(129, expected = "超过")
        checkReceipt(1, 2, expected = "重复")
    }

    @Test fun voiceTextOnlyRetainsSelectedModelsNativeSearchSwitch() {
        for (enabled in listOf(false, true)) {
            val voice = options.copy(openAiWebSearchEnabled = enabled, voiceTextOnly = true)
            val request = voice.apply(ResponsesRequest.body("fixture", JSONArray(), emptyList(), voice.openAiWebSearchEnabled), ProviderProtocol.RESPONSES)
            assertEquals(enabled, request.has("tools"))
            assertFalse(request.has("audio")); assertFalse(request.has("modalities"))
        }
    }
    @Test fun realSearchLifecycleFramesReachRunnerCallbackWithoutLocalTool() {
        fun frame(type: String, item: JSONObject? = null) = "data: " + JSONObject().put("type", type).apply {
            if (item != null) put("item", item) else put("item_id", "ws")
        } + "\n\n"
        val body = frame("response.output_item.added", JSONObject().put("id", "ws").put("type", "web_search_call").put("status", "in_progress")) +
            frame("response.web_search_call.searching") + frame("response.web_search_call.completed") +
            frame("response.output_item.done", search()) + wire(search(), message())
        val events = mutableListOf<ModelEvent>()
        ResponsesStream.read(body.reader().buffered(), { false }, events::add)
        assertEquals(NativeSearchPhase.RUNNING, events.filterIsInstance<ModelEvent.NativeSearch>().first().phase)
        assertTrue(events.filterIsInstance<ModelEvent.NativeSearch>().any { it.phase == NativeSearchPhase.COMPLETED })
        assertTrue(events.none { it is ModelEvent.ToolReady })
        val observed = mutableListOf<ModelEvent.NativeSearch>()
        ChatRunner(ModelPort { object : ModelSession {
            override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) { events.forEach(sink) }
            override fun cancel() {}
        } }, object : ConversationStore { override fun save(message: Message) {} }, BatteryTool { error("no local tools") },
            app.daiyu.android.domain.runtime.RunnerOptions(onNativeSearch = observed::add)) {}.run(
            Message(MessageId("a"), ConversationId("c"), RunId("r"), Message.ASSISTANT_ROLE, emptyList(), RunStatus.RUNNING), listOf(user()))
        assertTrue(observed.isNotEmpty()); assertTrue(observed.all { it.itemId.endsWith(":ws") })
    }
    @Test fun searchFailedAndIncompleteRemainNonSuccess() {
        for ((status, phase) in listOf("failed" to NativeSearchPhase.FAILED, "incomplete" to NativeSearchPhase.INCOMPLETE)) {
            val events = mutableListOf<ModelEvent>()
            ResponsesStream.read(wire(search(status), message()).reader().buffered(), { false }, events::add)
            assertEquals(listOf(phase), events.filterIsInstance<ModelEvent.NativeSearch>().map { it.phase })
        }
    }
    @Test fun optionCodecIsStrictBackwardCompatibleAndClosedByDefault() {
        assertFalse(ProviderRequestOptions.decode(null).openAiWebSearchEnabled)
        assertFalse(ProviderRequestOptions.decode("""{"custom_body":"","speed_mode":null,"codex":false}""").openAiWebSearchEnabled)
        assertFalse(JSONObject(ProviderRequestOptions().encode()).has("openai_web_search_enabled"))
        assertEquals(options, ProviderRequestOptions.decode(options.encode()))
        for (value in listOf<Any>("true", 1, JSONObject.NULL, JSONArray(), JSONObject())) {
            val raw = JSONObject(ProviderRequestOptions().encode()).put("openai_web_search_enabled", value).toString()
            try { ProviderRequestOptions.decode(raw); fail("wrong type") } catch (_: IllegalStateException) {}
        }
        for (protocol in ProviderProtocol.entries.filter { it != ProviderProtocol.RESPONSES }) {
            options.validate(protocol)
            reject { options.apply(JSONObject(), protocol) }
        }
        reject { options.copy(customBody = """{"tools":[]}""").validate(ProviderProtocol.RESPONSES) }
    }
    @Test fun hostedSearchPreservesConfiguredGatewaySchemeButLookupEvidenceRequiresHttps() {
        settings.validate()
        for (endpoint in listOf("http://gateway.invalid/v1/responses", "https://API.OPENAI.COM:443/v1/responses", "https://gateway.invalid/v1/responses",
            "https://gateway.invalid:8443/custom/responses")) {
            val configured = settings.copy(endpoint = endpoint)
            configured.validate()
            assertEquals(endpoint, configured.requestEndpoint())
            assertTrue(configured.requestSnapshot().asModelSettings().requestOptions.openAiWebSearchEnabled)
        }
        val customPath = settings.copy(endpoint = "https://gateway.invalid/api", responsesPath = "/openai/responses")
        customPath.validate()
        customPath.copy(model = "").validateConnection()
        assertEquals("https://gateway.invalid/api/openai/responses", customPath.requestEndpoint())
        val insecure = lookupSource.replace("https:", "http:")
        val result = runCatching { lookupResult(search(), lookupMessage(insecure, insecure)) }.exceptionOrNull()
        assertTrue(result is MediaLookupFailure && result.message.orEmpty().contains("可信校验"))
        for (endpoint in listOf("ftp://gateway.invalid/v1/responses", "http://gateway.invalid:0/v1/responses", "https://user@gateway.invalid/v1/responses",
            "https://gateway.invalid:0/v1/responses", "https://gateway.invalid/v1/responses?tenant=x",
            "https://gateway.invalid/v1/responses#tail", "https://gateway.invalid/v1/chat/completions")) {
            reject { settings.copy(endpoint = endpoint).validate() }
        }
        reject { settings.copy(responsesPath = "//other.invalid/responses").validate() }
        settings.copy(endpoint = "https://gateway.invalid/v1/responses", requestOptions = ProviderRequestOptions()).validate()
        val snapshot = settings.requestSnapshot()
        assertTrue(snapshot.asModelSettings().requestOptions.openAiWebSearchEnabled)
        assertNotEquals(snapshot, settings.copy(requestOptions = ProviderRequestOptions()).requestSnapshot())
    }
    @Test fun bodyCombinesFixedHostedDeclarationWithUnchangedLocalFunctionSchemas() {
        val input = JSONArray(); val tool = ToolDefinition("fixture", "local", """{"type":"object"}""")
        assertFalse(ResponsesRequest.body("m", input, emptyList()).has("tools"))
        val body = ResponsesRequest.body("m", input, listOf(tool), true)
        val tools = body.getJSONArray("tools")
        assertEquals(2, tools.length()); assertEquals("function", tools.getJSONObject(0).getString("type"))
        assertEquals("fixture", tools.getJSONObject(0).getString("name")); assertFalse(tools.getJSONObject(0).getBoolean("strict"))
        assertEquals(setOf("type"), tools.getJSONObject(1).keys().asSequence().toSet())
        assertEquals("web_search", tools.getJSONObject(1).getString("type"))
        assertEquals("reasoning.encrypted_content", body.getJSONArray("include").getString(0))
        assertFalse(body.has("tool_choice")); assertFalse(body.getBoolean("store")); assertTrue(body.getBoolean("stream"))
    }
    @Test fun hostedOutputPreservesMarkdownAndRawReplayButNoLocalTool() {
        val output = listOf(search(), message()); val events = mutableListOf<ModelEvent>()
        val raw = ResponsesStream.read(wire(*output.toTypedArray()).reader().buffered(), { false }, events::add)
        assertTrue(events.filterIsInstance<ModelEvent.ToolReady>().isEmpty())
        val final = events.filterIsInstance<ModelEvent.TextFinal>().single()
        assertTrue(final.text.startsWith("😀 facts\n\n来源：\n\n"))
        assertFalse(final.text.contains("\u2060"))
        assertTrue(final.text.contains("](<https://example.org/source?q=a&b=c>)"))
        assertTrue(final.text.contains("\\[untrusted\\]"))
        assertEquals(output.map { it.toString() }, raw)
        val assistant = Message(MessageId("a"), ConversationId("c"), RunId("r"), "assistant",
            listOf(MessageBlock.Text("msg", final.text)), RunStatus.COMPLETED, protocolItems = raw)
        val replay = ResponsesRequest.history(listOf(assistant))
        assertEquals(raw, (0 until replay.length()).map { replay.getJSONObject(it).toString() })
    }
    @Test fun chatDropsOnlyTopLevelSearchExtensionsBeforeRetentionAndHistoryReplay() {
        fun extended(tag: String) = search().put("extension_a", tag)
            .put("extension_b", JSONObject().put("url", "https://discard.invalid/$tag"))
        val expected = listOf(search().toString(), message().toString())
        for (data in listOf(doneFrame(extended("done"), 0) + wire(extended("terminal"), message()),
                doneFrame(extended("done"), 0) + wire(search(), message()), wire(extended("terminal"), message()))) {
            val events = mutableListOf<ModelEvent>()
            val raw = ResponsesStream.readBuffered(data.reader().buffered(), { false }, events::add)
            assertEquals(expected, raw)
            assertTrue(events.filterIsInstance<ModelEvent.NativeSearch>().isNotEmpty())
            assertTrue(events.none { it is ModelEvent.ToolReady })
            val text = events.filterIsInstance<ModelEvent.TextFinal>().single().text
            assertTrue(text.contains("example.org/source"))
            assertFalse(text.contains("discard.invalid"))
            val assistant = Message(MessageId("a"), ConversationId("c"), RunId("r"), "assistant",
                listOf(MessageBlock.Text("msg", text)), RunStatus.COMPLETED, protocolItems = raw)
            val replay = ResponsesRequest.history(listOf(assistant))
            assertEquals(expected, (0 until replay.length()).map { replay.getJSONObject(it).toString() })
        }
        // This compatibility rule applies only to fresh provider output, not stored history.
        reject { ResponsesSearchProtocol.validateItem(extended("stored")) }
    }

    @Test fun chatSearchExtensionsCannotSupplyRequiredFieldsSourcesOrToolCalls() {
        fun extended() = search().put("metadata", JSONObject().put("status", "completed").put("action", search().getJSONObject("action")))
        val invalid = listOf(
            extended().apply { remove("action") }, extended().apply { remove("status") },
            extended().put("status", "searching"), extended().put("name", "local_tool"),
            extended().put("call_id", "spoofed"), extended().put("arguments", "{}"),
            extended().put("error", JSONObject().put("code", "failed")),
            extended().put("image_url", "https://discard.invalid/image"), extended().put("audio_url", "https://discard.invalid/audio"),
            extended().apply { getJSONObject("action").put("sources", JSONArray().put(JSONObject().put("type", "url").put("url", "file:///bad"))) },
            extended().apply { getJSONObject("action").put("extension_inside_action", true) },
        )
        for (item in invalid) for (data in listOf(doneFrame(item, 0) + wire(search(), message()), wire(item, message()))) {
            val events = mutableListOf<ModelEvent>()
            val failure = assertThrows(ModelRequestException::class.java) {
                ResponsesStream.readBuffered(data.reader().buffered(), { false }, events::add)
            }
            assertEquals(ModelFailure.PROTOCOL, failure.failure)
            assertTrue(events.none { it is ModelEvent.ToolReady || it is ModelEvent.ProtocolOutput || it is ModelEvent.TextFinal })
        }
    }

    @Test fun derivedSourcesRemainMarkdownLinksAfterUnclosedFencesAndNormalizeOnlyDisplayTargets() {
        fun links(blocks: List<app.daiyu.android.MarkdownBlock>): List<app.daiyu.android.MarkdownInline.Link> {
            fun inline(rows: List<app.daiyu.android.MarkdownInline>): List<app.daiyu.android.MarkdownInline.Link> = rows.flatMap {
                when (it) {
                    is app.daiyu.android.MarkdownInline.Link -> listOf(it)
                    is app.daiyu.android.MarkdownInline.Emphasis -> inline(it.content)
                    is app.daiyu.android.MarkdownInline.Strike -> inline(it.content)
                    else -> emptyList()
                }
            }
            return blocks.flatMap {
                when (it) {
                    is app.daiyu.android.MarkdownBlock.Paragraph -> inline(it.content)
                    is app.daiyu.android.MarkdownBlock.Heading -> inline(it.content)
                    is app.daiyu.android.MarkdownBlock.Items -> it.items.flatMap { item -> links(item.blocks) }
                    is app.daiyu.android.MarkdownBlock.Quote -> links(it.blocks)
                    else -> emptyList()
                }
            }
        }
        for (plain in listOf("```text\nfacts", "~~~text\nfacts", "````text\nfacts\n```", "```\nfacts\n```", "ordinary facts")) {
            val original = message(citation("HTTPS://example.org/a(b"))
            original.getJSONArray("content").getJSONObject(0).put("text", plain)
            val raw = original.toString()
            val display = ResponsesSearchProtocol.displayText(original, plain)
            val sources = links(app.daiyu.android.MarkdownParser.parse(display))
            assertEquals("plain=$plain", 1, sources.size)
            assertTrue(display.startsWith(plain))
            assertTrue(sources.all { it.destination == "https://example.org/a%28b" })
            assertEquals(raw, original.toString())
        }
        reject { ResponsesSearchProtocol.validateItem(message(citation("https://example.org:0/source"))) }
        val snapshot = settings.requestSnapshot()
        val auxiliary = snapshot.withoutNativeSearch()
        assertFalse(auxiliary.requestOptions.nativeSearchRequested)
        assertTrue(snapshot.requestOptions.openAiWebSearchEnabled)
        assertEquals(snapshot.customHeaders, auxiliary.customHeaders)
        assertEquals(snapshot.imageInputSupported, auxiliary.imageInputSupported)
    }
    @Test fun citationsNeverRewriteBodyMarkdownOrUsePartOffsetsAsInsertionPoints() {
        val first = message(citation().put("end_index", 1))
        val content = first.getJSONArray("content")
        content.put(JSONObject().put("type", "output_text").put("text", "second claim")
            .put("annotations", JSONArray().put(citation("https://example.org/second").put("end_index", 6))))
        val original = first.toString()
        val plain = "😀 factssecond claim"
        val display = ResponsesSearchProtocol.displayText(first, plain)
        assertTrue(display.startsWith(plain + "\n\n来源："))
        assertFalse(display.contains(" [1]("))
        assertEquals(original, first.toString())
        for (text in listOf("**bold**", "# Heading", "`quoted code`", "    indented", "[label](https://example.org/x)",
            "```text\ncode", "| a | b |\n| --- | --- |\n| c | d |", "> ```\n> code", "- ```\n  code")) {
            val item = message()
            item.getJSONArray("content").getJSONObject(0).put("text", text)
            val shown = ResponsesSearchProtocol.displayText(item, text)
            assertTrue(text, shown.startsWith(text))
            val blocks = app.daiyu.android.MarkdownParser.parse(shown)
            assertTrue(text, blocks.last() is app.daiyu.android.MarkdownBlock.Items)
        }
    }
    @Test fun hostCaseDuplicatesAreOneSourceAndRefusalAnnotationsCannotCrashDisplay() {
        val item = message(citation("https://EXAMPLE.org/source"))
        item.getJSONArray("content").getJSONObject(0).getJSONArray("annotations")
            .put(citation("https://example.org:443/source"))
        item.getJSONArray("content").put(JSONObject().put("type", "refusal").put("refusal", " no")
            .put("annotations", JSONArray().put(citation("https://unvalidated.example/"))))
        val display = ResponsesSearchProtocol.displayText(item, "😀 facts no")
        assertTrue(display.startsWith("😀 facts no"))
        assertEquals(1, Regex("\\n1\\. ").findAll(display).count())
        assertFalse(display.contains("\n2. "))
        assertFalse(display.contains("unvalidated.example"))
    }
    @Test fun duplicateTerminalMessageIdsFailBeforePublishing() {
        val events = mutableListOf<ModelEvent>()
        try {
            ResponsesStream.read(wire(message(), message()).reader().buffered(), { false }, events::add)
            fail("duplicate message")
        } catch (failure: ModelRequestException) { assertEquals(ModelFailure.PROTOCOL, failure.failure) }
        assertTrue(events.isEmpty())
    }
    @Test fun failedHostedSearchIsPreservedNotTurnedIntoSuccessOrLocalDispatch() {
        val events = mutableListOf<ModelEvent>()
        val raw = ResponsesStream.read(wire(search("failed"), message()).reader().buffered(), { false }, events::add)
        assertEquals("failed", JSONObject(raw.first()).getString("status"))
        assertTrue(events.none { it is ModelEvent.ToolReady })
        for (action in listOf(JSONObject().put("type", "search"), JSONObject().put("type", "open_page").put("url", JSONObject.NULL),
            JSONObject().put("type", "find_in_page").put("pattern", "text").put("url", "https://example.org/source"))) {
            ResponsesSearchProtocol.validateItem(search().put("action", action))
        }
        reject { ResponsesSearchProtocol.validateItem(search().put("name", "shell")) }
        reject { ResponsesSearchProtocol.validateItem(search().put("status", "searching")) }
    }
    @Test fun optionalSearchMetadataMayBeNullAndIncompleteSearchRemainsRawProtocol() {
        val action = JSONObject().put("type", "search").put("query", JSONObject.NULL)
            .put("queries", JSONObject.NULL).put("sources", JSONObject.NULL)
        val item = search("incomplete").put("action", action)
        val events = mutableListOf<ModelEvent>()
        val raw = ResponsesStream.read(wire(item, message()).reader().buffered(), { false }, events::add)
        assertEquals("incomplete", JSONObject(raw.first()).getString("status"))
        assertEquals(action.toString(), JSONObject(raw.first()).getJSONObject("action").toString())
        assertTrue(events.none { it is ModelEvent.ToolReady })
        reject { ResponsesSearchProtocol.validateItem(search().put("action", JSONObject().put("type", "find_in_page").put("pattern", "text"))) }
        reject { ResponsesSearchProtocol.validateItem(search().put("action", JSONObject().put("type", "find_in_page").put("pattern", "text").put("url", JSONObject.NULL))) }
        for (field in listOf("query", "queries", "sources")) {
            reject { ResponsesSearchProtocol.validateItem(search().put("action", JSONObject().put("type", "search").put(field, 1))) }
        }
    }
    @Test fun pollutedCitationsAreRejectedBeforeAnyTerminalTextOrUsage() {
        val cases = listOf(citation("javascript:alert(1)"), citation("file:///etc/passwd"), citation("https://u:p@example.org"),
            citation().put("start_index", -1), citation().put("end_index", 9999), citation().put("end_index", "2"),
            citation().put("end_index", 2.5), citation().put("start_index", 3).put("end_index", 2),
            citation().put("extra", "ignored?"), citation().put("type", "file_citation"))
        for (bad in cases) {
            val events = mutableListOf<ModelEvent>()
            try { ResponsesStream.read(wire(search(), message(bad)).reader().buffered(), { false }, events::add); fail("pollution") }
            catch (failure: ModelRequestException) { assertEquals(ModelFailure.PROTOCOL, failure.failure) }
            assertTrue(events.isEmpty())
            reject { ResponsesSearchProtocol.validateTextPart(message(bad).getJSONArray("content").getJSONObject(0)) }
        }
    }
    @Test fun actualMainRequestUsesFrozenSwitchButSummaryClearsItWithoutChangingMainSnapshot() {
        val connection = Connection(wire(message()))
        var count = 0
        ResponsesModel(settings) { count++; connection }.open(listOf(user()), emptyList<ToolDefinition>()).next(emptyList()) {}
        assertEquals(1, count); assertEquals("web_search", connection.body().getJSONArray("tools").getJSONObject(0).getString("type"))
        assertFalse(connection.instanceFollowRedirects); assertTrue(connection.closed)
        val snapshot = settings.requestSnapshot()
        val summary = Connection(wire(message()))
        SummaryProviderFactory.create(snapshot, 64, "Summarize only", connect = { summary })
            .open(listOf(user()), emptyList<ToolDefinition>()).next(emptyList()) {}
        assertFalse(summary.body().has("tools"))
        assertTrue(snapshot.requestOptions.openAiWebSearchEnabled)
        val gateway = settings.copy(endpoint = "https://gateway.invalid:8443/api", responsesPath = "/responses")
        val gatewayConnection = Connection(wire(search(), message()))
        val targets = mutableListOf<URL>()
        ResponsesModel(gateway) { target -> targets += target; gatewayConnection }
            .open(listOf(user()), emptyList<ToolDefinition>()).next(emptyList()) {}
        assertEquals(listOf("https://gateway.invalid:8443/api/responses"), targets.map { it.toString() })
        assertEquals("web_search", gatewayConnection.body().getJSONArray("tools").getJSONObject(0).getString("type"))
        assertFalse(gatewayConnection.instanceFollowRedirects)
        assertTrue(gatewayConnection.closed)
    }
    @Test fun allModelNamesUseTheSelectedResponsesSearchToolWithoutChangingTheSwitch() {
        for (model in listOf("deepseek-flash", "deepseek-v4-flash", "deepseek-v4.1-flash", "gpt-6-astra", "gpt-6.1-sol", "deepseek-v4-pro")) {
            for (enabled in listOf(false, true)) {
                val request = ResponsesRequest.body(model, JSONArray(), emptyList(), enabled)
                assertEquals(enabled, request.has("tools"))
                assertEquals(model, request.getString("model"))
                if (enabled) {
                    val tools = request.getJSONArray("tools")
                    assertEquals(1, tools.length())
                    assertEquals("web_search", tools.getJSONObject(0).getString("type"))
                }
            }
        }
    }

    @Test fun deepseekSourcesAndOutputIndexOnlyReceiptsStayNativeAndReplayUnchanged() {
        fun item(id: String, kind: String = "search", status: String = "completed") = search(status).put("id", id).put("kind", kind).apply {
            getJSONObject("action").put("sources", JSONArray().put(JSONObject().put("type", "url")
                .put("url", "https://example.org/news").put("title", "fixture").put("snippet", "search summary")
                .put("site_name", "Example").put("site_icon", "https://example.org/icon").put("published_at", "2026-01-02T03:04:05+00:00")))
        }
        fun frame(event: JSONObject) = "data: $event\n\n"
        val first = item("ds-a"); val second = item("ds-b", "deep_search")
        val frames = frame(JSONObject().put("type", "response.output_item.added").put("output_index", 0)
            .put("item", JSONObject(first.toString()).put("status", "in_progress"))) +
            frame(JSONObject().put("type", "response.output_item.added").put("output_index", 1)
                .put("item", JSONObject(second.toString()).put("status", "in_progress"))) +
            frame(JSONObject().put("type", "response.web_search_call.searching").put("output_index", 1)) +
            frame(JSONObject().put("type", "response.web_search_call.completed").put("output_index", 0)) +
            frame(JSONObject().put("type", "response.output_item.done").put("output_index", 0).put("item", first)) +
            frame(JSONObject().put("type", "response.output_item.done").put("output_index", 1).put("item", second))
        val events = mutableListOf<ModelEvent>()
        val raw = ResponsesStream.read((frames + wire(first, second, message())).reader().buffered(), { false }, events::add)
        assertTrue(events.none { it is ModelEvent.ToolReady })
        val searches = events.filterIsInstance<ModelEvent.NativeSearch>()
        assertTrue(searches.any { it.itemId == "ds-b" && it.phase == NativeSearchPhase.RUNNING })
        assertTrue(searches.any { it.itemId == "ds-a" && it.phase == NativeSearchPhase.COMPLETED })
        val assistant = Message(MessageId("a"), ConversationId("c"), RunId("r"), "assistant",
            listOf(MessageBlock.Text("msg", "fixture")), RunStatus.COMPLETED, protocolItems = raw)
        val replay = ResponsesRequest.history(listOf(assistant))
        assertEquals(raw, (0 until replay.length()).map { replay.getJSONObject(it).toString() })
        ResponsesSearchProtocol.validateItem(item("read", "read_link").put("action", JSONObject().put("type", "open_page"))
            .put("page", JSONObject().put("url", "https://example.org/page").put("title", "fixture").put("published_at", JSONObject.NULL))
            .put("signature", "opaque-replay-signature"))
        val failed = item("failed", status = "failed").put("error", JSONObject().put("code", "unavailable"))
        val failureEvents = mutableListOf<ModelEvent>()
        ResponsesStream.read(wire(failed, message()).reader().buffered(), { false }, failureEvents::add)
        assertEquals(listOf(NativeSearchPhase.FAILED), failureEvents.filterIsInstance<ModelEvent.NativeSearch>().map { it.phase })
        reject { ResponsesSearchProtocol.validateItem(item("bad").put("kind", "shell")) }
        reject { ResponsesSearchProtocol.validateItem(item("bad").apply { getJSONObject("action").getJSONArray("sources").getJSONObject(0).put("url", "file:///private") }) }
        reject { ResponsesSearchProtocol.validateItem(item("bad").apply { getJSONObject("action").getJSONArray("sources").getJSONObject(0).put("snippet", JSONObject()) }) }
        val confused = frame(JSONObject().put("type", "response.output_item.added").put("output_index", 0)
            .put("item", JSONObject(first.toString()).put("status", "in_progress"))) +
            frame(JSONObject().put("type", "response.web_search_call.completed").put("output_index", 0).put("item_id", "different-id"))
        val failure = runCatching { ResponsesStream.read(confused.reader().buffered(), { false }) {} }.exceptionOrNull()
        assertTrue(failure is ModelRequestException && failure.failure == ModelFailure.PROTOCOL)
        val state = ResponsesStream.State()
        val resumedEvents = mutableListOf<ModelEvent>()
        val interruption = runCatching {
            state.read(frame(JSONObject().put("type", "response.output_item.added").put("output_index", 0)
                .put("item", JSONObject(first.toString()).put("status", "in_progress"))).reader().buffered(), { false }, resumedEvents::add)
        }.exceptionOrNull()
        assertTrue(interruption is ModelRequestException && interruption.failure == ModelFailure.INCOMPLETE)
        state.read((frame(JSONObject().put("type", "response.web_search_call.completed").put("output_index", 0)) +
            wire(first, message())).reader().buffered(), { false }, resumedEvents::add)
        assertTrue(resumedEvents.filterIsInstance<ModelEvent.NativeSearch>().any {
            it.itemId == "ds-a" && it.phase == NativeSearchPhase.COMPLETED
        })
    }

}
