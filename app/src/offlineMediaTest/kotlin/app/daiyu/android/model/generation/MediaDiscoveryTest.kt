package app.daiyu.android.model.generation

import app.daiyu.android.model.catalog.CatalogOutput
import app.daiyu.android.domain.*
import app.daiyu.android.model.ProviderRequestOptions
import app.daiyu.android.storage.ModelSettings
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Synthetic citations and invented parameter values, never an assertion about a live model. */
class MediaDiscoveryTest {
    private val lookup = ModelSettings("https://api.example.org/v1", "text-engine", "fixture-token", false,
        requestOptions = ProviderRequestOptions(openAiWebSearchEnabled = true))
    private var calls = 0
    private lateinit var lastTrace: app.daiyu.android.model.LookupSearchTrace
    private fun read(t: MediaTarget, host: String = "docs.orbivane.org", publicDoc: String? = null, incomplete: String? = null,
        decorate: (JSONObject) -> Unit = {}, change: (JSONObject) -> Unit = {}): MediaLookupEvidence = runBlocking {
        val page = if (t.video) "video-example" else "image-example"
        val link = "https://$host/dev/api/$page"
        val axes = JSONObject().put("ratios", JSONArray().put("7:5")).put("resolutions", JSONArray().put("1440p"))
        fun field(name: String) = JSONObject().put("type", "string").put("path", "parameters.$name")
        val fields = JSONObject().put("ratio", field("aspect_ratio")).put("resolution", field("mode"))
        if (t.video) {
            fields.put("duration", field("duration"))
            axes.put("durations", JSONArray().put(23))
        }
        val binding = JSONObject().put("model", t.model).put("input", mediaInputMode(t.video,t.hasImage))
            .put("fields", fields).put("tiers", JSONObject().put("1440p", "example"))
        val body = JSONObject().put("parameters", axes).put("allow", JSONArray().put(axes)).put("binding", binding)
            .put("source", JSONObject().put("domain", host).put("page", page))
        if (publicDoc != null) body.remove("source")
        change(body)
        val cite = JSONObject().put("type", "url_citation").put("url", link)
        val text = JSONObject().put("type", "output_text").put("text", body.toString()).put("annotations", JSONArray().put(cite))
        decorate(text)
        val call = JSONObject().put("type", "web_search_call").put("id", "s").put("status", "completed")
            .put("action", JSONObject().put("type", "search"))
        val answer = JSONObject().put("type", "message").put("role", "assistant").put("content", JSONArray().put(text))
        val saved = if (publicDoc != null && incomplete == null) lookup.copy(requestOptions = ProviderRequestOptions()) else lookup
        val requests = mutableListOf<String>()
        MediaCapabilityLookup.query(saved,t.model,t.host,t.video,t.hasImage,t.protocol,cacheKey=t.cacheKey,
            http = GenerationHttp { req ->
                checkNotNull(publicDoc)
                check(req.method == "GET" && req.body == null && req.headers.keys == setOf("Accept"))
                check(t.host !in req.url && lookup.apiKey !in req.url)
                requests.add(req.url)
                if (requests.size == 1) {
                    check(req.url.startsWith("https://www.bing.com/search?") && t.model in req.url)
                    val rss = "<rss><item><link>https://example.org/dev/api/other</link></item><item><title>Orbivane API reference</title><link>$link</link></item></rss>"
                    GenerationHttpResponse(200,rss.toByteArray(),"application/rss+xml")
                } else {
                    check(requests.size == 2 && req.url == link)
                    GenerationHttpResponse(200,publicDoc.toByteArray(),"text/html")
                }
            }, createPort = { snapshot, instructions ->
                lastTrace = requireNotNull(snapshot.requestOptions.lookupTrace)
                val native = publicDoc == null || (incomplete != null && requests.isEmpty())
                check(snapshot.requestOptions.nativeSearchRequested == native && "binding" in instructions)
                check(requests.size == if (native) 0 else 2)
                ModelPort { messages ->
                    val input = (messages.single().blocks.single() as MessageBlock.Text).text
                    check(t.model in input && t.host !in input && lookup.apiKey !in input)
                    if (!native) check("document" in input && "hidden-script" !in input)
                    object : ModelSession {
                        override fun cancel() = Unit
                        override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                            calls++
                            if (native && incomplete != null) {
                                val partial = JSONObject(answer.toString())
                                partial.getJSONArray("content").getJSONObject(0).put("text", "{}").remove("annotations")
                                if (incomplete == "running") sink(ModelEvent.NativeSearch("s",NativeSearchPhase.RUNNING))
                                if (incomplete == "uncited") sink(ModelEvent.NativeSearch("s",NativeSearchPhase.COMPLETED))
                                sink(ModelEvent.ProtocolOutput(listOf(partial.toString())))
                            } else if (native) {
                                sink(ModelEvent.NativeSearch("s", NativeSearchPhase.COMPLETED))
                                sink(ModelEvent.ProtocolOutput(listOf(call.toString(),answer.toString())))
                            } else {
                                text.remove("annotations")
                                sink(ModelEvent.ProtocolOutput(listOf(answer.toString())))
                            }
                        }
                    }
                }
            })
    }
    @Test fun allModesUseOneQueryBindTypedFieldsAndKeepRelay() {
        for (video in listOf(true,false)) for (image in listOf(true,false)) {
            val settings = lookup.copy(generationOutput = if (video) CatalogOutput.VIDEO else CatalogOutput.IMAGE,
                model = if (video) "future-t2v" else "future-image-render",
                endpoint = "https://relay.example.org/v1", requestOptions = ProviderRequestOptions())
            val t = requireNotNull(MediaTarget.from("slot",settings,image))
            val result = read(t)
            assertTrue(result.byCitation && !result.document)
            assertEquals("NATIVE", lastTrace.json().getString("lookup_route"))
            assertFalse(lastTrace.json().has("fallback_reason"))
            val caps = requireNotNull(result.resolve(t,true))
            val option = requireNotNull(caps.choice("7:5", "1440p", if (video) 23 else null))
            val wire = MediaWirePlan.resolve(t,option,settings,result.publisher).newSend(settings)
            val parts = JSONArray().put(JSONObject().put("text",option.instruction))
            if (image) parts.put(JSONObject().put("type","input_image"))
            val request = JSONObject().put("model", t.model).put("input",JSONArray().put(JSONObject().put("role","user").put("content",parts)))
            wire.apply(settings,request)
            val p = request.getJSONObject("parameters")
            assertEquals("7:5",p.get("aspect_ratio")); assertEquals("example",p.get("mode"))
            if (video) assertEquals("23",p.get("duration")) else assertFalse(p.has("duration"))
            assertFalse(request.has("source") || request.has("binding"))
            assertTrue(runCatching { wire.apply(settings,request) }.isFailure)
        }
        assertEquals(4,calls)
    }
    @Test fun unsafeOrUnboundReceiptsDoNotBecomeRequests() {
        val t = MediaTarget("novel-t2v", "relay.example.org", "responses", true, false, "cache")
        fun denied(change: (JSONObject) -> Unit) { assertTrue(runCatching { read(t, change = change) }.exceptionOrNull() is MediaLookupFailure) }
        denied { it.remove("binding") }
        denied { it.getJSONObject("binding").put("model","another") }
        denied { it.getJSONObject("binding").put("input","图生视频") }
        denied { it.getJSONObject("binding").put("path","tools") }
        denied { it.getJSONObject("binding").getJSONObject("fields").put("callback_url","string") }
        denied { it.getJSONObject("binding").getJSONObject("fields").getJSONObject("resolution").put("path","billing.price") }
        denied { it.getJSONObject("source").put("page","other") }
        assertTrue(runCatching { read(t,"relay.example.org") }.exceptionOrNull() is MediaLookupFailure)
        assertEquals(8,calls)
    }

    @Test fun disabledNativeSearchUsesOnlyTheFetchedGuideAndNeverGuesses() {
        for (video in listOf(true,false)) for (image in listOf(false,true)) {
            val t = MediaTarget("new-render-7", "relay.example.org", "responses", video, image, "k")
            val doc = "<main>new-render-7 ${mediaInputMode(video,image)} parameters.aspect_ratio 7:5 parameters.mode example 1440p parameters.duration 23 <script>hidden-script</script></main>"
            val result = read(t,publicDoc=doc)
            val log = lastTrace.json()
            assertEquals("DOCUMENT_DIRECT", log.getString("lookup_route"))
            assertTrue(log.getBoolean("native_supported"))
            assertFalse(log.getBoolean("search_tools_enabled") || log.has("native_attempt"))
            assertTrue(result.document && !result.byCitation)
            assertNotNull(result.resolve(t,true)?.choice("7:5","1440p", if (video) 23 else null))
            val mismatch = runCatching { read(t,publicDoc=doc.replace("new-render-7","new-render-70")) }
            assertTrue(mismatch.exceptionOrNull() is MediaLookupFailure)
            val changed = runCatching { read(t,publicDoc=doc.replace("1440p","960p")) }
            assertTrue(changed.exceptionOrNull() is MediaLookupFailure)
        }
        assertEquals(8,calls)
    }

    @Test fun completedReplyWithoutSearchEvidenceUsesASeparateDocumentOnlyCall() {
        val t = MediaTarget("new-render-7", "relay.example.org", "responses", true, false, "k")
        val doc = "<main>new-render-7 text-to-video parameters.aspect_ratio 7:5 parameters.mode example 1440p parameters.duration 23</main>"
        for (reason in listOf("zero","running","uncited")) {
            val result = read(t, publicDoc = doc, incomplete = reason)
            val log = lastTrace.json()
            assertEquals("DOCUMENT_AFTER_NATIVE", log.getString("lookup_route"))
            assertTrue(log.getBoolean("search_tools_enabled") && log.getBoolean("native_preferred"))
            assertEquals("DOCUMENT", log.getString("source_form"))
            assertEquals(0, log.getInt("completed_events"))
            val first = log.getJSONObject("native_attempt")
            assertEquals("NATIVE", first.getString("lookup_route"))
            assertEquals(1, first.getInt("receipts"))
            assertEquals(if (reason == "running") 1 else 0, first.getInt("running_events"))
            assertEquals(if (reason == "uncited") 1 else 0, first.getInt("completed_events"))
            val expected = mapOf("zero" to "NO_EVENT", "running" to "NO_COMPLETION", "uncited" to "NO_CITATION")
            assertEquals(expected.getValue(reason), first.getString("fallback_reason"))
            assertFalse(listOf(t.model, t.host, lookup.apiKey, "orbivane", "parameters.aspect_ratio").any { it in log.toString() })
            assertTrue(result.document && !result.byCitation)
            assertNotNull(result.resolve(t,true)?.choice("7:5","1440p",23))
        }
        assertEquals(6, calls)
    }

    private fun mark(part: JSONObject, query: String = "?utm_source=fixture", prefix: String = "") {
        val cite = part.getJSONArray("annotations").getJSONObject(0)
        val url = cite.getString("url") + query
        val marker = "([${java.net.URI(url).host}]($url))"
        val body = part.getString("text") + prefix + " "
        part.put("text", body + marker + "\n")
        cite.put("url", url).put("start_index", body.length).put("end_index", body.length + marker.length)
    }

    @Test fun markedTailAndSingleReferralWorkForEveryMode() {
        for (video in listOf(true, false)) for (image in listOf(true, false)) {
            val t = MediaTarget("fresh-27", "relay.example.org", "responses", video, image, "k")
            val result = read(t, host = "docs.petalwave.org", decorate = { mark(it) })
            assertTrue(result.byCitation && result.publisher != null)
            val page = if (video) "video-example" else "image-example"
            assertEquals("https://docs.petalwave.org/dev/api/$page", result.source)
            val caps = requireNotNull(result.resolve(t, true))
            assertNotNull(caps.choice("7:5", "1440p", if (video) 23 else null))
            assertFalse("utm_source" in caps.encode())
        }
        assertEquals(4, calls)
    }

    @Test fun badTailsAndUnrelatedQueriesAreNotRepairedOrRetried() {
        val t = MediaTarget("fresh-27", "relay.example.org", "responses", true, false, "k")
        fun denied(stage: String, edit: (JSONObject) -> Unit) {
            val before = calls
            val failure = runCatching { read(t, decorate = edit) }.exceptionOrNull() as? MediaLookupFailure
            assertEquals(stage, failure?.code?.name)
            assertEquals(before + 1, calls)
        }
        fun citation(p: JSONObject) = p.getJSONArray("annotations").getJSONObject(0)
        denied("LOOKUP_JSON") { mark(it); citation(it).remove("start_index") }
        denied("LOOKUP_JSON") { mark(it); citation(it).put("end_index", 99999) }
        denied("LOOKUP_JSON") { mark(it); citation(it).put("url", "https://wrong.org/video-example") }
        denied("LOOKUP_JSON") { mark(it); it.put("text", it.getString("text") + "extra") }
        denied("LOOKUP_JSON") { mark(it, prefix = " {}") }
        denied("LOOKUP_JSON") { mark(it, prefix = " explanation") }
        denied("LOOKUP_JSON") { it.put("text", "{\"x\":1,\"x\":2}"); mark(it) }
        denied("LOOKUP_JSON") { mark(it); it.getJSONArray("annotations").put(JSONObject(citation(it).toString())) }
        denied("LOOKUP_SOURCE") { mark(it, "?utm_source=abc&other=123") }
        denied("LOOKUP_SOURCE") { mark(it, "?redirect=abc") }
        denied("LOOKUP_SOURCE") { mark(it, "?utm_source=abc%20def") }
        denied("LOOKUP_SOURCE") {
            mark(it, "")
            val second = JSONObject(citation(it).toString()).put("url", citation(it).getString("url") + "?utm_source=x")
            it.put("text", it.getString("text").substringBefore(" (["))
            it.getJSONArray("annotations").put(second)
        }
    }

    @Test fun htmlObjectScopesCarryTypesIntervalsAndWireCase() {
        val t = MediaTarget("fresh-27", "relay.example.org", "responses", true, false, "k")
        val doc = """<main><h1>Orbivane API reference</h1><p>text-to-video 文生视频</p>
            <h2>Create</h2><p>POST /render</p><h3>Request Body</h3>
            <p><strong>model</strong> <code>string</code></p>enum<ul><li><code>fresh-27</code></li></ul>
            <p><strong>parameters</strong> <code>object</code></p><section><p>Properties</p><div>
            <p><strong>aspect_ratio</strong> <code>string</code></p><p>7:5</p>
            <p><strong>mode</strong> <code>string</code></p><p>Default 1440P</p>
            <p><strong>duration</strong> <code>integer</code> (optional)</p><p>Range [20, 25]</p>
            </div></section><h3>Response</h3></main>""".trimIndent()
        fun inspect(page: String) = read(t, publicDoc = page) { body ->
            val b = body.getJSONObject("binding")
            b.getJSONObject("fields").getJSONObject("duration").put("type", "integer")
            b.getJSONObject("tiers").put("1440p", "1440P")
            body.put("defaults", JSONObject().put("resolution", "1440p"))
        }
        assertNotNull(inspect(doc).resolve(t,true)?.choice("7:5", "1440p", 23))
        for (bad in listOf(doc.replace("parameters", "elsewhere"), doc.replace("object", "array"),
                doc.replace("25]", "22]"), doc.replace("Range", "Options"), doc.replace("1440P", "1440p"))) {
            assertTrue(runCatching { inspect(bad) }.exceptionOrNull() is MediaLookupFailure)
        }
    }

    @Test fun badRequestHintsNeverKeepArbitraryProviderText() {
        val trace = app.daiyu.android.model.LookupSearchTrace()
        trace.noteBadRequest(ModelProviderDetail.sanitized(message = "bad max_tokens; opaque-xyz not stream_options_2"))
        val fields = trace.json().getJSONArray("http_400_mentions")
        assertEquals(1, fields.length()); assertEquals("max_tokens", fields.getString(0))
        assertFalse("opaque-xyz" in trace.json().toString())
    }

    @Test fun lookupReasoningReuseRequiresIndexedClosureAndRetainsAllSearches() {
        fun item(type: String, id: String) = JSONObject().put("type",type).put("id",id)
        fun event(type: String, slot: Int, obj: JSONObject) = JSONObject().put("type", "response.output_item.$type")
            .put("output_index",slot).put("item",obj)
        val thought = item("reasoning", "repeat").put("summary", JSONArray())
        val message = item("message", "m").put("role","assistant").put("status","completed").put("content",
            JSONArray().put(JSONObject().put("type","output_text").put("text","{}")))
        val searches = (1..6).map { item("web_search_call","web-$it").put("status","completed")
            .put("action",JSONObject().put("type","search").put("query","fixture")) }
        fun decode(closed: Boolean, empty: Boolean): List<String> {
            val output = listOf(thought) + searches + listOf(thought, message)
            val events = mutableListOf<JSONObject>()
            output.forEachIndexed { i, obj ->
                if (obj === thought) events.add(event("added",i,obj))
                if (i != 0 || closed) events.add(event("done",i,obj))
            }
            events.add(JSONObject().put("type","response.completed").put("response",JSONObject().put("status","completed")
                .put("output", if (empty) JSONArray() else JSONArray(output))))
            val reader = events.joinToString("") { "data: $it\n\n" }.reader().buffered()
            return app.daiyu.android.model.ResponsesStream.readBuffered(reader,{ false },{},lookupSources=true)
        }
        for (empty in listOf(false,true)) {
            val raw = decode(true,empty)
            assertEquals(6, raw.count { JSONObject(it).getString("type") == "web_search_call" })
            assertEquals("message", JSONObject(raw.last()).getString("type"))
            assertTrue(runCatching { decode(false,empty) }.exceptionOrNull() is ModelRequestException)
        }
    }

    companion object {
        /** Explicit local replay of one redacted answer and its typed citations. No real port or HTTP. */
        @JvmStatic fun main(args: Array<String>) {
            require(args.size == 4)
            val file = java.io.File(args[0])
            require(file.length() in 1L..262144L)
            val row = JSONObject(file.readText())
            require(!row.getBoolean("truncated"))
            val t = MediaTarget(args[1], "relay.example.org", "responses", args[2].toBooleanStrict(), args[3].toBooleanStrict(), "local")
            val links = row.getJSONArray("links")
            val annotations = JSONArray()
            for (i in 0 until links.length()) {
                val link = links.getJSONObject(i)
                if (link.getString("origin") == "CITATION") annotations.put(link.put("type", "url_citation"))
            }
            val test = MediaDiscoveryTest()
            val result = test.read(t, decorate = { it.put("text", row.getString("answer")).put("annotations", annotations) })
            check(test.calls == 1 && result.byCitation && result.publisher != null)
            val caps = requireNotNull(result.resolve(t, true))
            val axes = caps.parameters
            println("REPLAY_OK ratios=${axes.ratios.size} resolutions=${axes.resolutions.size} durations=${axes.durations.size} groups=${caps.groupCount}")
            for (r in axes.ratios) for (res in axes.resolutions) for (d in axes.durations) {
                if (caps.choice(r, res, d) != null) println("CHOICE $r $res $d")
            }
        }
    }
}
