package app.daiyu.android.model.generation

import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import app.daiyu.android.domain.*
import app.daiyu.android.diagnostics.RuntimeDiagnostics.Code
import app.daiyu.android.model.*
import app.daiyu.android.model.catalog.CatalogOutput
import app.daiyu.android.storage.ModelSettings
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test

/** Copied only to the disposable cloud androidTest source set. No saved settings or generation port. */
class CloudResearch {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private fun record(value: String) {
        instrumentation.sendStatus(2, Bundle().apply { putString("research", value) })
    }

    // Never print untrusted keys, argument values, document material or provider messages.
    private fun shape(raw: String) {
        val obj = runCatching { MessagesRequest.jsonObject(raw,7,true) }.getOrNull()
        if (obj == null) { record("strict=false"); return }
        fun mask(row: JSONObject?, vararg keys: String) = if (row == null) "-" else
            "${row.length()}:" + keys.joinToString("") { if (row.has(it)) "1" else "0" }
        fun structure(row: JSONObject?) = mask(row,"evidence","capability","parameters","binding","allow","defaults","source")
        val cap = obj.optJSONObject("capability")
        val proof = obj.optJSONObject("evidence")
        // Never print a provider value, even if an invalid tier contains arbitrary text.
        val list = cap?.optJSONObject("parameters")?.optJSONArray("resolutions")
        if (list != null) {
            var caseOnly = 0
            var other = 0
            for (i in 0 until minOf(list.length(),120)) {
                val v = list.opt(i) as? String
                if (v == null || v.length > 24) other++
                else if (v.matches(Regex("""[1-9][0-9]?(?:\.[0-9])?k|[1-9][0-9]{1,4}P"""))) caseOnly++
                else if (!v.matches(Regex("""[1-9][0-9]?(?:\.[0-9])?K|[1-9][0-9]{1,4}p|[1-9][0-9]{1,4}x[1-9][0-9]{1,4}"""))) other++
            }
            record("res_count=${list.length()};res_case=$caseOnly;res_other=$other")
        }
        val roles = arrayOf("model","ratio","resolution","duration","size","allow")
        record("strict=true;outer=${structure(obj)};inner=${structure(cap)};roles=${mask(proof,*roles)};" +
            "fields=${mask(cap?.optJSONObject("binding")?.optJSONObject("fields"),*roles)};groups=${cap?.optJSONArray("allow")?.length()}")
    }

    // Count URL shapes in the final protocol rows only, without recording their contents.
    // These are diagnostic buckets; only the production lookup can admit a seed.
    private fun citationShapes(rows: List<String>, target: MediaTarget) {
        var query = 0
        var home = 0
        var unsafe = 0
        var blocked = 0
        var publicPath = 0
        for (raw in rows.take(128)) {
            val item = MessagesRequest.jsonObject(raw,24,true)
            if (item.opt("type") != "message") continue
            val parts = item.optJSONArray("content") ?: continue
            for (i in 0 until parts.length()) {
                val part = parts.optJSONObject(i) ?: continue
                if (part.opt("type") != "output_text") continue
                val notes = part.optJSONArray("annotations") ?: continue
                for (j in 0 until notes.length()) {
                    val note = notes.optJSONObject(j) ?: continue
                    if (note.opt("type") != "url_citation") continue
                    val url = note.opt("url") as? String ?: continue
                    val uri = runCatching { java.net.URI(url) }.getOrNull()
                    when {
                        uri?.rawQuery != null -> query++
                        uri?.rawPath?.trim('/') == "" -> home++
                        !runCatching { MediaCapabilityLookup.safeSource(url) }.getOrDefault(false) -> unsafe++
                        !runCatching { MediaSearchResults.document(url.toHttpUrl().newBuilder().fragment(null).build(),target) }.getOrDefault(false) -> blocked++
                        else -> publicPath++
                    }
                }
            }
        }
        record("cite_query=$query;cite_home=$home;cite_unsafe=$unsafe;cite_blocked=$blocked;cite_path=$publicPath")
    }

    // In-memory comparison only. No network client, provider connection, device settings or key.
    @Test fun documentFrame() {
        val browser = MediaDocumentBrowser(instrumentation.targetContext)
        val top = AtomicInteger()
        val scripts = AtomicInteger()
        val marker = java.util.UUID.randomUUID().toString()
        val attempt = LookupBrowserTrace.Attempt(LookupBrowserTrace.Page.DOCUMENT)
        val html = """<main>Document $marker ${"visible text ".repeat(36)}<span hidden>invisible</span></main>
            <script>document.querySelector('main').append(' inside');
                if (window.WebSocket === undefined && window.RTCPeerConnection === undefined &&
                    location.protocol === 'https:' && location.hostname.endsWith('.invalid'))
                    document.querySelector('main').append(' isolated');</script>
            <script src="/fixture.js"></script>"""
        val text = runBlocking {
            kotlinx.coroutines.withTimeoutOrNull(23000L) {
                browser.render("https://document.invalid/check".toHttpUrl(),html,attempt) { req,origin ->
                    if (req.isForMainFrame) {
                        top.incrementAndGet()
                        null
                    } else if (req.method == "GET" && req.url.toString() == "https://$origin/fixture.js") {
                        scripts.incrementAndGet()
                        android.webkit.WebResourceResponse("application/javascript","UTF-8",
                            "document.querySelector('main').append(' external')".byteInputStream())
                    } else null
                }
            }
        }.orEmpty()
        val ok = marker in text && "inside" in text && "external" in text && scripts.get() == 1 &&
            top.get() == 0 && "isolated" in text && "invisible" !in text
        record("main_as_asset=${top.get()};isolated=${"isolated" in text};hidden=${"invisible" in text};assets=${scripts.get()};" +
            "length=${text.length};html=${marker in text};inline=${"inside" in text};external=${"external" in text};ok=$ok")
        check(ok) { "The isolated document or its local script did not load" }
    }

    @Test fun lookup() {
        val args = InstrumentationRegistry.getArguments()
        val readerId = requireNotNull(args.getString("readerId"))
        require(readerId.matches(Regex("[a-zA-Z0-9][a-zA-Z0-9._/-]{0,80}")) && !readerId.startsWith("sk-",true))
        val targetId = requireNotNull(args.getString("targetId"))
        val mode = requireNotNull(args.getString("operation"))
        val live = args.getString("live") == "yes"
        require(mode in setOf("t2v","i2v","t2i","i2i"))
        val video = mode.endsWith("v")
        val image = mode.startsWith("i")
        val native = args.getString("route") == "native"
        val posts = AtomicInteger()
        var nativeTrace: LookupSearchTrace? = null
        var seeded = false
        var readBeforePublicSearch = false
        var publicSearch = false
        var done = false
        try {
            val auth = if (live) Socket("127.0.0.1", 31827).use { sock ->
                sock.soTimeout = 8000
                val stream = sock.getInputStream().bufferedReader()
                requireNotNull(stream.readLine()) to requireNotNull(stream.readLine()).also {
                    require(it.length in 12..256 && it.none(Char::isWhitespace))
                }
            } else "https://relay.example.org/v1" to "not-authorized-for-model"
            val (base,key) = auth
            if (live) {
                val allowed = MessageDigest.getInstance("SHA-256").digest(base.toByteArray()).joinToString("") { "%02x".format(it) } == "bb2a8caaefcfecc27f93b906225cd2cde8d541db67ab9091d10a15826804b4ae"
                record("authorized_base=$allowed")
                require(allowed)
            }
            val reader = ModelSettings(base,readerId,key,false,
                protocol=if (native) ProviderProtocol.RESPONSES else ProviderProtocol.CHAT_COMPLETIONS,
                requestOptions=ProviderRequestOptions(openAiWebSearchEnabled=native, preferNativeSearch=native))
            val output = ModelSettings(base,targetId,"no-generation-credential",false,
                generationOutput=if (video) CatalogOutput.VIDEO else CatalogOutput.IMAGE)
            val t = requireNotNull(MediaTarget.from("isolated",output,image))
            val browser = MediaDocumentBrowser(instrumentation.targetContext)
            var attempts: LookupBrowserTrace? = null
            val web = object : MediaResearchWeb {
                override suspend fun search(t: MediaTarget, query: String, progress: () -> Unit): List<MediaSearchResults.Candidate> {
                    // A native trial must not borrow results from an ordinary index, even if it
                    // has already read a native seed. Stop before that GET, with the actual reason.
                    if (native) {
                        val reason = nativeTrace?.fallback
                        record("native_stop=${reason?.name ?: "PUBLIC_SEARCH"}")
                        throw MediaLookupFailure("Independent native search evidence required", when (reason) {
                            LookupSearchTrace.Fallback.NO_EVENT -> Code.LOOKUP_NO_EVENT
                            LookupSearchTrace.Fallback.NO_COMPLETION -> Code.LOOKUP_NO_COMPLETION
                            LookupSearchTrace.Fallback.NO_CITATION -> Code.LOOKUP_NO_CITATION
                            else -> Code.LOOKUP_SOURCE
                        })
                    }
                    publicSearch = true
                    attempts = currentCoroutineContext()[LookupBrowserTrace]
                    return browser.search(t,query,progress).also { rows ->
                        record("candidates=${rows.size};relevant=${rows.count { MediaPublicGuide.relevant(t,it.description) }}")
                    }
                }
                override suspend fun read(t: MediaTarget,url: HttpUrl,visit: (HttpUrl) -> Boolean,progress: () -> Unit): MediaReading {
                    attempts = currentCoroutineContext()[LookupBrowserTrace]
                    return browser.read(t,url,visit,progress).also { p ->
                        if (native && !publicSearch && p.text.isNotBlank()) readBeforePublicSearch = true
                        val eligible = runCatching { MediaPublicGuide.rendered(t,p.url.toString(),p.text) { key in it } }.isSuccess
                        record("eligible=$eligible;page_chars=${p.text.length};links=${p.links.size};named=${MediaPublicGuide.printedName(t)?.containsMatchIn(p.text)}")
                    }
                }
            }
            record("native=$native;mode=$mode;live=$live")
            try {
                if (!live) {
                    val trace = LookupBrowserTrace()
                    val operation = if (video) (if (image) "image to video" else "text to video") else (if (image) "image editing" else "text to image")
                    val hits = runBlocking(trace) { web.search(t,"${t.model} $operation official API documentation request parameters") {} }
                    done = hits.isNotEmpty()
                    check(done); return
                }
                val result = runBlocking(LookupBrowserTrace()) {
                    MediaCapabilityLookup.query(reader,t.model,t.host,t.video,t.hasImage,t.protocol,cacheKey=t.cacheKey,
                        research=web,createPort={ snapshot,prompt ->
                            val config = snapshot.asModelSettings()
                            val discovery = config.requestOptions.nativeSearchRequested
                            check(config.requestEndpoint() == if (native) "$base/responses" else "$base/chat/completions")
                            if (discovery) {
                                check(native && posts.get()==0 && nativeTrace==null)
                                nativeTrace = requireNotNull(config.requestOptions.lookupTrace)
                            }
                            val transport = ModelFactory.create(snapshot,prompt)
                            object : ModelPort by transport {
                                override fun open(history: List<Message>, definitions: List<ToolDefinition>): ModelSession {
                                    if (native && !discovery) check(definitions == MediaResearchAgent.tools)
                                    else check(definitions.isEmpty())
                                    val text = (history.single().blocks.single() as MessageBlock.Text).text
                                    check(key !in text && key !in prompt && t.host !in text)
                                    if (native && !discovery && posts.get() == 1) {
                                        val tr = requireNotNull(nativeTrace)
                                        val n = JSONObject(text).getJSONArray("navigation").length()
                                        val wire = tr.json()
                                        seeded = wire.optBoolean("wire_search_tool") && wire.optBoolean("wire_required_tool") &&
                                            tr.completed > 0 && tr.citationLinks > 0 && tr.fallback == null && !publicSearch && n > 0
                                        record("seeded=$seeded;count=$n")
                                        check(seeded) // Do not pay for a fallback as a substitute for the native test.
                                    }
                                    val session = transport.open(history,definitions)
                                    return object : ModelSession by session {
                                        override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                                            try {
                                                check(posts.incrementAndGet() <= (if (native) 17 else 16))
                                                session.next(outputs) { event ->
                                                    if (event is ModelEvent.NativeSearch) record("native_event=${event.phase.name}")
                                                    if (event is ModelEvent.ToolReady) record("tool=${MediaResearchAgent.tools.indexOfFirst { it.name == event.invocation.name }}")
                                                    if (event is ModelEvent.ToolReady && event.invocation.name == "submit_capability") shape(event.invocation.arguments)
                                                    if (event is ModelEvent.Usage) record("input=${event.inputTokens};output=${event.outputTokens}")
                                                    if (!discovery && event is ModelEvent.TextFinal) {
                                                        val action = runCatching { JSONObject(event.text).optString("action") }.getOrNull()
                                                        val code = listOf("search_web","read_page","list_links","find_in_page","submit_capability").indexOf(action ?: "")
                                                        record("action=$code;chars=${event.text.length}")
                                                        if (code == 4 || code < 0) shape(event.text)
                                                    }
                                                    sink(event)
                                                    if (discovery && event is ModelEvent.ProtocolOutput) {
                                                        runCatching { citationShapes(event.items,t) }.onFailure { record("cite_unclassified=true") }
                                                    }
                                                }
                                            } catch (e: ModelRequestException) {
                                                record("output_limit=${e.diagnostic?.confirmedOutputLimit == true}")
                                                record("model=${e.failure.name};http=${e.diagnostic?.httpStatus}")
                                                throw e
                                            }
                                        }
                                    }
                                }
                            }
                        })
                }
                val caps = requireNotNull(result.resolve(t,true))
                val p = caps.parameters
                record("proof=${result.provenance.size};ratios=${p.ratios.size};resolutions=${p.resolutions.size};durations=${p.durations.size};groups=${caps.groupCount};selectable=${result.selectable}")
                check(posts.get() > 0 && result.selectable && result.provenance.isNotEmpty())
                val choice = p.resolutions.firstNotNullOf { res ->
                    val ratio = p.ratios.firstOrNull { caps.available(it,res,null) }
                    val seconds = p.durations.firstOrNull { caps.available(ratio,res,it) }
                    caps.choice(ratio,res,seconds)
                }
                val permit = MediaWirePlan.resolve(t,choice,output,result.publisher).newSend(output)
                val parts = JSONArray().put(JSONObject().put("text",choice.instruction))
                if (image) parts.put(JSONObject().put("type","input_image"))
                val body = JSONObject().put("model",t.model).put("input",JSONArray().put(JSONObject().put("role","user").put("content",parts)))
                permit.apply(output,body)
                check(body.length() > 2 && runCatching { permit.apply(output,body) }.isFailure)
                record("assembled=true;generation_posts=0")
                check(!native || (seeded && readBeforePublicSearch && !publicSearch))
                done = true
            } finally {
                nativeTrace?.let { tr ->
                    val wire = tr.json()
                    record(listOf("wire_frames","wire_search_events","wire_call_frames","wire_terminal_calls",
                        "wire_terminal_messages","wire_terminal_citations","excluded_calls","skipped_annotations",
                        "done_items","protocol_items").joinToString(";") { "$it=${wire.optInt(it)}" })
                    record("search_tool=${wire.optBoolean("wire_search_tool")};required=${wire.optBoolean("wire_required_tool")};sources=${wire.optBoolean("wire_sources_include")}")
                    record("events=${tr.completed};citations=${tr.citationLinks};fallback=${tr.fallback?.name};read_seed=$readBeforePublicSearch;check=${tr.check?.name}")
                }
                attempts?.let { trace ->
                    val data = JSONObject().also(trace::appendTo)
                    for (group in listOf("browser_pages","research_pages")) {
                        val rows = data.optJSONArray(group) ?: continue
                        for (i in 0 until rows.length()) record("trace=" + rows.getJSONObject(i))
                    }
                }
            }
        } catch (e: Throwable) {
            val frames = e.stackTrace.filter { it.className.startsWith("app.daiyu.android.model.") }.take(5)
                .joinToString(",") { "${it.className.substringAfterLast('.').substringBefore('$')}:${it.lineNumber}" }
            record("failure=${(e as? MediaLookupFailure)?.code?.name};type=${e.javaClass.simpleName};at=$frames")
        } finally { record("requests=${posts.get()};complete=$done") }
        check(done) { "Research not verified" }
    }
}
