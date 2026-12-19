package app.daiyu.android.model.generation

import app.daiyu.android.diagnostics.RuntimeDiagnostics.Code
import app.daiyu.android.domain.*
import app.daiyu.android.model.LookupSearchTrace
import app.daiyu.android.model.ProviderProtocol
import app.daiyu.android.model.ProviderRequestOptions
import app.daiyu.android.model.ResponsesModel
import app.daiyu.android.storage.ModelSettings
import java.io.ByteArrayOutputStream
import java.net.URL
import java.security.cert.Certificate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MediaLookupDocumentTest {
    private val target = MediaTarget("grok-imagine-video-1.5", "relay.example.org", "responses", true, false, "private-cache")
    private val url = "https://docs.grok.com/developers/model-capabilities/video/generation.md"
    private fun directory() = GenerationHttpResponse(200, "<rss><item><link>$url</link></item></rss>".toByteArray(),"text/xml")
    private fun fixture() = GenerationHttp { if (it.url == url) response() else directory() }
    private val guide = """
        <script>do-not-forward</script>
        # Video generation for grok-imagine-video-1.5
        ## Configuration for text-to-video and image-to-video
        ### Duration
        Choose `duration` integer from 2 to 6 seconds; default is 4 seconds.
        ### Aspect ratio
        | `frame` | default: `3:2` |
        Image-to-video matches the input image shape.
        ### Resolution
        `quality` 720p (default)
        `quality` 480p
    """.trimIndent()
    private val settings = ModelSettings("https://api.openai.com/v1", "gpt-4.1", "offline-fixture", false,
        requestOptions = ProviderRequestOptions(customBody = """{"temperature":0.77}""", openAiWebSearchEnabled = false))
    private fun response(s: String = guide) = GenerationHttpResponse(200, s.toByteArray(), "text/markdown; charset=UTF-8")
    private fun body(image: Boolean = false): String {
        val axis = JSONObject().put("ratios", JSONArray().put(if (image) MediaOption.FOLLOW_IMAGE else "3:2"))
            .put("resolutions", JSONArray().put("720p").put("480p"))
            .put("durationRange", JSONObject().put("min", 2).put("max", 6).put("step", 1))
        fun field(name: String, type: String = "string") = JSONObject().put("path",name).put("type",type)
        val fields = JSONObject().put("resolution",field("quality")).put("duration",field("duration","integer"))
        if (!image) fields.put("ratio",field("frame"))
        val binding = JSONObject().put("model",target.model).put("input",mediaInputMode(true,image)).put("fields",fields)
        return JSONObject().put("binding",binding).put("parameters", axis).put("allow", JSONArray().put(axis))
            .put("defaults", JSONObject().put("duration", 4).put("resolution", "720p")).toString()
    }
    private fun row(text: String) = JSONObject().put("id", "m").put("role", "assistant").put("type", "message")
        .put("status", "completed").put("content", JSONArray().put(JSONObject().put("type", "output_text").put("text", text)))
    private class Wire(frame: String) : HttpsURLConnection(URL("https://api.openai.com/v1/responses")) {
        val sent = ByteArrayOutputStream()
        private val input = frame.byteInputStream()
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

    @Test fun documentNotVersionControlsValuesAndMode() {
        for (id in listOf(target.model, "grok-imagine-video-future")) {
            val t = target.copy(model = id)
            val page = guide.replace(target.model, id).replace("3:2", "7:5").replace("720p", "1440p")
                .replace("2 to 6 seconds", "2 to 23 seconds")
            val axes = JSONObject().put("ratios", JSONArray().put("7:5")).put("resolutions", JSONArray().put("1440p"))
                .put("durations", JSONArray().put(23))
            val answer = JSONObject().put("parameters", axes).put("allow", JSONArray().put(axes)).put("source", url)
            val doc = runBlocking { MediaLookupDocument.load(t, GenerationHttp { if (it.url == url) response(page) else directory() }, null) }
            answer.remove("source")
            answer.put("binding", JSONObject(body()).getJSONObject("binding").put("model", id))
            val evidence = doc.extract(ProviderProtocol.RESPONSES, listOf(row(answer.toString()).toString()), null) {}
            val caps = requireNotNull(evidence.resolve(t,true))
            assertNotNull(caps.choice("7:5", "1440p", 23))
            val wrong = answer.toString().replace("1440p", "1600p")
            assertTrue(runCatching { doc.extract(ProviderProtocol.RESPONSES, listOf(row(wrong).toString()), null) {} }.isFailure)
        }
    }

    @Test fun browserChoosesIndexThenReadsActualNestedFieldsWithNoImageRatio() {
        val t = target.copy(model = "orbit-${java.util.UUID.randomUUID().toString().take(6)}", hasImage = true)
        val page = """Image to Video for ${t.model}
            |Authorization: Bearer redacted
            |Request Body
            |{
            |  "render": { "quality": "720p", "length": 4 }
            |}
            |Supported durations: 2, 3, 4, 5, 6, default: 4
            |480p, 720p (default)
            |Response Body
            |ignore-response""".trimMargin()
        val answer = JSONObject(body(true)).apply {
            getJSONObject("parameters").remove("ratios")
            getJSONArray("allow").getJSONObject(0).remove("ratios")
            val b = getJSONObject("binding").put("model",t.model).getJSONObject("fields")
            b.getJSONObject("duration").put("path", "render.length")
            b.getJSONObject("resolution").put("path", "render.quality")
        }
        val doc = "https://docs.example.org/api/film"
        var calls = 0
        val result = runBlocking {
            MediaCapabilityLookup.query(settings,t.model,t.host,true,true,t.protocol,cacheKey=t.cacheKey,
                http = GenerationHttp { error("unexpected direct lookup") },
                browse = { actual, _, select ->
                    assertEquals(t,actual)
                    assertEquals(1,select(listOf("unrelated", "docs.example.org/api/film")))
                    doc to page
                }, createPort = { snapshot, prompt ->
                    assertFalse(snapshot.requestOptions.nativeSearchRequested)
                    val payload = if (++calls == 1) """{"index":1}""" else answer.toString()
                    val terminal = JSONObject().put("status","completed").put("output",JSONArray().put(row(payload)))
                    val wire = Wire("data: " + JSONObject().put("type","response.completed").put("response",terminal) + "\n\n")
                    ResponsesModel(snapshot.asModelSettings(), { wire }, null, prompt)
                })
        }
        assertEquals(2,calls)
        val caps = requireNotNull(result.resolve(t,true))
        assertNotNull(caps.choice(null,"720p",5))
        val filtered = MediaLookupDocument.rendered(t,doc,page) { false }.excerpt
        assertFalse("Bearer" in filtered || "ignore-response" in filtered)
        assertTrue(runCatching { MediaLookupDocument.rendered(t,doc,page.replace(t.model,t.model + "-other")) { false } }.isFailure)
    }

    @Test fun directGetAndOneResponsesPostNoSearchOrImageAndSeparateApproval() {
        for (image in listOf(false, true)) {
            val t = target.copy(hasImage = image)
            val terminal = JSONObject().put("status", "completed").put("output", JSONArray().put(row(body(image))))
            val wire = Wire("data: " + JSONObject().put("type", "response.completed").put("response", terminal) + "\n\n")
            var gets = 0; var posts = 0
            val evidence = runBlocking {
                MediaCapabilityLookup.query(settings, t.model, t.host, true, image, t.protocol, cacheKey = t.cacheKey,
                    http = GenerationHttp { request ->
                        gets++; assertEquals("GET", request.method); assertNull(request.body)
                        assertEquals(setOf("Accept"), request.headers.keys); if (gets == 1) assertTrue(request.url.startsWith("https://www.bing.com/search?")) else assertEquals(url,request.url)
                        if (gets == 1) directory() else response()
                    }, createPort = { snapshot, prompt ->
                        assertFalse(snapshot.requestOptions.nativeSearchRequested)
                        assertFalse("site:" in prompt); assertTrue(mediaInputMode(true, image) in prompt)
                        ResponsesModel(snapshot.asModelSettings(), { posts++; wire }, null, prompt)
                    })
            }
            val request = JSONObject(wire.sent.toString("UTF-8"))
            assertEquals(2, gets); assertEquals(1, posts)
            assertEquals(0, request.optJSONArray("tools")?.length() ?: 0)
            assertFalse(request.has("temperature"))
            val input = JSONObject(request.getJSONArray("input").getJSONObject(0).getString("content"))
            assertEquals(setOf("model", "hasImage", "video", "document"), input.keys().asSequence().toSet())
            assertTrue("### Resolution" in input.getString("document"))
            assertFalse(listOf(t.host, t.cacheKey, settings.apiKey, "do-not-forward", "web_search", "input_image").any { it in request.toString() })
            assertTrue(evidence.document); assertFalse(evidence.byCitation); assertNull(evidence.verifiedOnly())
            assertEquals(url, evidence.source)
            val caps = requireNotNull(evidence.resolve(t, true))
            assertNotNull(caps.choice(if (image) MediaOption.FOLLOW_IMAGE else "3:2", "720p", 5))
            assertNull(caps.choice("16:9", "720p", 5)); assertNull(evidence.resolve(t, true))
            assertEquals(evidence.source, MediaCapabilities.parse(caps.encode(), t).source)
        }
    }

    @Test fun invalidDocumentStopsBeforeModelAndNeverFallsBack() {
        for (reply in listOf(GenerationHttpResponse(302, byteArrayOf()), response("<html>unrelated</html>"),
            response(guide.replace("1.5", "1.5-lite")), response(guide.replace("text-to-video", "image-to-video")),
            response(guide + "x".repeat(524288)), GenerationHttpResponse(200, byteArrayOf(-1), "text/markdown"))) {
            var gets = 0
            val failure = runCatching { runBlocking {
                MediaCapabilityLookup.query(settings, target.model, target.host, true, false, target.protocol,
                    http = GenerationHttp { if (++gets == 1) directory() else reply }, createPort = { _, _ -> throw AssertionError("unexpected POST") })
            } }.exceptionOrNull()
            assertEquals(2, gets); assertEquals(Code.LOOKUP_DOCUMENT, (failure as MediaLookupFailure).code)
        }
    }

    @Test fun noSearchSettingNeededAndNoSecondPostOrFabricatedSource() {
        val offline = settings.copy(requestOptions = ProviderRequestOptions())
        for (text in listOf("{}", "not JSON", JSONObject(body()).put("source", url).toString(),
            body().replace("3:2", "9:16"), body().replace("\"max\":6", "\"max\":7"),
            JSONObject(body()).put("defaults", JSONObject().put("resolution", "480p")).toString())) {
            var posted = 0
            val error = runCatching { runBlocking {
                MediaCapabilityLookup.query(offline, target.model, target.host, true, false, target.protocol,
                    http = fixture(), createPort = { _, _ -> ModelPort { object : ModelSession {
                        override fun cancel() = Unit
                        override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                            posted++; sink(ModelEvent.ProtocolOutput(listOf(row(text).toString())))
                        }
                    } } })
            } }.exceptionOrNull()
            assertEquals(1, posted); assertTrue(error.toString(), error is MediaLookupFailure)
        }
        val failure = runCatching { runBlocking {
            MediaCapabilityLookup.query(offline, "other-model", target.host, true, false, target.protocol,
                http = GenerationHttp { req ->
                    assertTrue(req.url.startsWith("https://www.bing.com/search?"))
                    GenerationHttpResponse(503, byteArrayOf())
                })
        } }.exceptionOrNull()
        assertEquals(Code.LOOKUP_DOCUMENT, (failure as MediaLookupFailure).code)
    }

    @Test fun onlyTerminalProtocolTextAndReviewIsOneShot() = runBlocking {
        val doc = MediaLookupDocument.load(target, fixture(), null)
        val text = body()
        val part = JSONObject().put("type", "text").put("text", text)
        val rows = mapOf(ProviderProtocol.CHAT_COMPLETIONS to JSONObject().put("role", "assistant").put("content", text),
            ProviderProtocol.MESSAGES to JSONObject().put("role", "assistant").put("content", JSONArray().put(part)),
            ProviderProtocol.GEMINI to JSONObject().put("role", "model").put("parts", JSONArray().put(JSONObject().put("text", text))))
        for ((protocol, reply) in rows) {
            val result = doc.extract(protocol, listOf(reply.toString()), null) {}
            assertNull(result.resolve(target, false)); assertNull(result.resolve(target, true))
            val stale = doc.extract(protocol, listOf(reply.toString()), null) {}
            assertNull(stale.resolve(target.copy(cacheKey = "stale"), true))
        }
        val row = row(text).toString()
        assertTrue(runCatching { doc.extract(ProviderProtocol.RESPONSES, listOf(row, row), null) {} }.isFailure)
    }

    @Test fun cancellationAbortsDocumentBeforeOpeningModel() {
        val started = CountDownLatch(1)
        val network = object : GenerationHttp {
            override fun execute(request: GenerationHttpRequest): GenerationHttpResponse = error("missing cancellation")
            override fun execute(request: GenerationHttpRequest, cancellation: GenerationCancellation): GenerationHttpResponse {
                started.countDown()
                repeat(500) { if (cancellation.isCancellationRequested) return response(); Thread.sleep(5) }
                throw AssertionError("cancellation not delivered")
            }
        }
        runBlocking {
            val job = launch(Dispatchers.Default) {
                MediaCapabilityLookup.query(settings, target.model, target.host, true, false, target.protocol,
                    http = network, createPort = { _, _ -> throw AssertionError("unexpected POST") })
            }
            assertTrue(started.await(4, TimeUnit.SECONDS)); job.cancelAndJoin(); assertTrue(job.isCancelled)
        }
    }

    @Test fun failureEvidenceIsOptInAndDoesNotRetainDocument() {
        for (enabled in listOf(false, true)) {
            val trace = LookupSearchTrace(enabled)
            val doc = runBlocking { MediaLookupDocument.load(target, fixture(), trace) }
            assertTrue(runCatching { doc.extract(ProviderProtocol.RESPONSES, listOf(row("{}").toString()), trace) {} }.isFailure)
            val raw = trace.rawFailureEvidence(emptyList())
            assertEquals(if (enabled) "{}" else "", raw.getString("answer"))
            assertEquals(if (enabled) 1 else 0, raw.getJSONArray("links").length())
            assertFalse("Configuration" in raw.toString()); assertFalse("docs.grok.com" in trace.json().toString())
        }
    }
}
