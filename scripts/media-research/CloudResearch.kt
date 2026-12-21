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

    // Counts only. A substring in the cited visible slice is a diagnostic, never
    // a test of field membership, an assertion of support, or an assembly receipt.
    private fun resolutionStats(list: JSONArray, visible: String?): String {
        var caseOnly = 0
        var nonText = 0
        var numeric = 0
        var tier = 0
        var dimensions = 0
        var unknown = 0
        var seen = 0
        val syntax = MediaCapabilityRules.resolutionSyntax
        val number = Regex("""[0-9]+(?:\.[0-9]+)?""")
        val level = Regex("""[0-9]+(?:\.[0-9]+)?\s*[kKpP]""")
        val dimensionsLike = Regex("""[0-9]+\s*[xX×]\s*[0-9]+""")
        for (i in 0 until minOf(list.length(),120)) {
            val value = list.opt(i) as? String
            when {
                value == null -> nonText++
                value.length !in 1..24 -> unknown++
                syntax.matches(value) -> continue
                else -> {
                    if (visible != null && visible.contains(value)) seen++
                    when {
                        syntax.matches(value.replace('k','K').replace('P','p')) -> caseOnly++
                        number.matches(value) -> numeric++
                        level.matches(value) -> tier++
                        dimensionsLike.matches(value) -> dimensions++
                        else -> unknown++
                    }
                }
            }
        }
        val other = nonText + numeric + tier + dimensions + unknown
        return "res_count=${list.length()};res_case=$caseOnly;res_other=$other;non_text=$nonText;numeric=$numeric;" +
            "tier_form=$tier;dimensions=$dimensions;unknown=$unknown;cited_visible=${visible != null};invalid_seen=$seen"
    }

    // Never print untrusted keys, argument values, document material or provider messages.
    private fun shape(raw: String, docs: JSONArray?) {
        val obj = runCatching { MessagesRequest.jsonObject(raw,7,true) }.getOrNull()
        if (obj == null) { record("strict=false"); return }
        fun mask(row: JSONObject?, vararg keys: String) = if (row == null) "-" else
            "${row.length()}:" + keys.joinToString("") { if (row.has(it)) "1" else "0" }
        fun structure(row: JSONObject?) = mask(row,"evidence","capability","parameters","binding","allow","defaults","source")
        val cap = obj.optJSONObject("capability")
        val proof = obj.optJSONObject("evidence")
        cap?.optJSONObject("parameters")?.optJSONArray("resolutions")?.let { list ->
            val id = (proof?.opt("resolution") ?: proof?.opt("size")) as? Int
            val cited = docs?.let { rows -> (0 until rows.length()).map { rows.getJSONObject(it) }
                .singleOrNull { it.getInt("id") == id }?.getString("text") }
            record(resolutionStats(list,cited))
        }
        val tiers = cap?.optJSONObject("binding")?.optJSONObject("tiers")
        record("tier_map=${tiers != null};tier_codes=${tiers?.length() ?: 0}")
        val roles = arrayOf("model","ratio","resolution","duration","size","allow")
        record("strict=true;outer=${structure(obj)};inner=${structure(cap)};roles=${mask(proof,*roles)};" +
            "fields=${mask(cap?.optJSONObject("binding")?.optJSONObject("fields"),*roles)};groups=${cap?.optJSONArray("allow")?.length()}")
    }

    // Count URL shapes in the final protocol rows only, without recording their contents.
    // These are diagnostic buckets; only the production lookup can admit a seed.
    private fun citationShapes(rows: List<String>, target: MediaTarget): String {
        // Compare only the raw HTTPS authority and path. A peer is not a citation, even if
        // the query looks like tracking. Never construct, enqueue or return a URL here.
        val plain = mutableSetOf<Pair<String,String>>()
        val queried = mutableListOf<Pair<String,String>>()
        fun document(url: String) = runCatching {
            MediaSearchResults.document(url.toHttpUrl().newBuilder().fragment(null).build(),target)
        }.getOrDefault(false)
        fun observeSource(url: String?) {
            if (url == null || !runCatching { MediaCapabilityLookup.safeSource(url) }.getOrDefault(false) || !document(url)) return
            val uri = java.net.URI(url)
            plain.add(uri.rawAuthority to uri.rawPath)
        }
        val utmPart = Regex("(?i)utm_[a-z0-9_]{1,32}=[^&;]+")
        var blank = 0
        var utmOnly = 0
        var query = 0
        var home = 0
        var unsafe = 0
        var blocked = 0
        var publicPath = 0
        for (raw in rows.take(128)) {
            val item = MessagesRequest.jsonObject(raw,24,true)
            if (item.opt("type") == "web_search_call" && item.opt("status") == "completed") {
                val action = item.optJSONObject("action") ?: continue
                if (action.opt("type") in setOf("find_in_page","open_page")) observeSource(action.opt("url") as? String)
                val hits = action.optJSONArray("sources") ?: continue
                for (i in 0 until hits.length()) {
                    val hit = hits.optJSONObject(i) ?: continue
                    if (hit.opt("type") == "url") observeSource(hit.opt("url") as? String)
                }
                continue
            }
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
                        uri?.rawQuery != null -> {
                            query++
                            val q = requireNotNull(uri.rawQuery)
                            if (q.isEmpty()) blank++ else if (q.split('&').all(utmPart::matches)) utmOnly++
                            if (uri.scheme == "https" && uri.host != null && uri.rawAuthority == uri.host)
                                queried.add(uri.rawAuthority to uri.rawPath)
                        }
                        uri?.rawPath?.trim('/') == "" -> home++
                        !runCatching { MediaCapabilityLookup.safeSource(url) }.getOrDefault(false) -> unsafe++
                        !document(url) -> blocked++
                        else -> publicPath++
                    }
                }
            }
        }
        return "cite_query=$query;cite_home=$home;cite_unsafe=$unsafe;cite_blocked=$blocked;cite_path=$publicPath;" +
            "query_blank=$blank;query_utm_only=$utmOnly;query_other=${query-blank-utmOnly};" +
            "source_paths=${plain.size};query_path_peers=${queried.count { it in plain }}"
    }

    // Read back the serialized object independently of MediaPlacement. A nonempty body is
    // not proof that the selected values reached exactly the publisher's typed field paths.
    private fun matchesAssembly(body: JSONObject, model: String, input: String, option: MediaOption, shape: PublisherShape): Boolean {
        if (body.opt("model") != model || body.optJSONArray("input")?.toString() != input) return false
        val fields = shape.fields.entries.associateBy { it.value.path }
        var matched = 0
        fun visit(node: JSONObject, prefix: String): Boolean {
            if (node.length() == 0) return false
            for (key in node.keys()) {
                if (prefix.isEmpty() && key in setOf("input","model")) continue
                if (key.isEmpty() || '.' in key) return false
                val value = node.get(key)
                val path = prefix + key
                if (value is JSONObject) {
                    if (prefix.count { it == '.' } >= 5 || !visit(value,"$path.")) return false
                    continue
                }
                val (role,field) = fields[path] ?: return false
                val expected: Any = when (role) {
                    "ratio" -> shape.ratioCodes[option.ratio] ?: option.ratio
                    "resolution" -> shape.tiers[option.resolution] ?: option.resolution
                    "size" -> option.size ?: return false
                    "duration" -> {
                        val seconds = option.duration ?: return false
                        if (field.type == "integer") seconds else seconds.toString()
                    }
                    else -> return false
                }
                if (value != expected) return false
                matched++
            }
            return true
        }
        return visit(body,"") && matched == fields.size
    }

    private fun verifyChoice(t: MediaTarget, output: ModelSettings, choice: MediaOption,
        shape: PublisherShape, report: Boolean): Boolean {
        val permit = MediaWirePlan.resolve(t,choice,output,shape).newSend(output)
        val parts = JSONArray().put(JSONObject().put("text",choice.instruction))
        if (t.hasImage) parts.put(JSONObject().put("type","input_image"))
        val body = JSONObject().put("model",t.model).put("input",JSONArray().put(JSONObject().put("role","user").put("content",parts)))
        val input = body.getJSONArray("input").toString()
        permit.apply(output,body)
        val assembled = MessagesRequest.jsonObject(body.toString(),12,true)
        val exact = matchesAssembly(assembled,t.model,input,choice,shape)
        if (report) record("assembly_match=$exact;assembly_fields=${shape.fields.size}")
        return exact && runCatching { permit.apply(output,body) }.isFailure
    }

    // Inspect only the local navigation envelope. Never retain the text, search terms or URLs.
    private fun navigationStats(t: MediaTarget, nav: JSONArray, hints: JSONArray? = null,
        linked: JSONArray? = null): String {
        val name = MediaPublicGuide.printedName(t)
        var unread = 0
        var named = 0
        val matched = mutableSetOf<Int>()
        var expandable = 0
        check(nav.length() <= 96)
        for (i in 0 until nav.length()) {
            val row = nav.getJSONObject(i)
            val count = row.optInt("links",0)
            if (count != 0) {
                check(count in 1..minOf(MediaSearchResults.RESEARCH_BATCH,96 - nav.length()) &&
                    row.has("page") && !row.optBoolean("listed"))
                expandable++
            }
            val label = row.opt("candidate") as? String ?: continue
            unread++
            if (name?.containsMatchIn(label) == true) named++
            if (MediaPublicGuide.relevant(t, label)) matched.add(i)
        }
        val shown = mutableSetOf<Int>()
        if (hints != null) for (i in 0 until hints.length()) {
            val id = hints.getInt(i)
            check(id in matched && shown.add(id))
        }
        val direct = mutableSetOf<Int>()
        if (linked != null) {
            check((0 until nav.length()).any { nav.getJSONObject(it).optBoolean("eligible") })
            for (i in 0 until linked.length()) {
                val id = linked.getInt(i)
                check(nav.getJSONObject(id).has("candidate") && direct.add(id))
            }
        }
        return "unread_candidates=$unread;visible_named=$named;visible_relevant=${matched.size};" +
            "occupied=${nav.length()};expandable=$expandable;matched_hints=${shown.size};linked_hints=${direct.size}"
    }

    private fun windowStats(data: JSONObject): String {
        val nav = data.getJSONArray("navigation")
        val docs = data.getJSONArray("documents")
        var unseen = 0
        var partial = 0
        var visible = 0
        var qualified = 0
        val ids = mutableSetOf<Int>()
        for (i in 0 until docs.length()) {
            val doc = docs.getJSONObject(i)
            val id = doc.getInt("id")
            val row = nav.getJSONObject(id)
            check(ids.add(id) && row.getBoolean("eligible"))
            val chars = row.getInt("chars")
            val offset = doc.getInt("offset")
            val size = doc.getString("text").length
            check(size > 0 && offset in 0..(chars - size) && row.getBoolean("completeText") == (chars == size))
            visible += size
            qualified += chars
            if (size < chars) partial++
            if (row.getBoolean("moreText")) unseen++
        }
        check(visible <= 20500 && ids.size == (0 until nav.length()).count { nav.getJSONObject(it).optBoolean("eligible") })
        return "window_pages=${ids.size};window_chars=$visible;qualified_chars=$qualified;partial_pages=$partial;unseen_pages=$unseen"
    }

    // Do not log stop strings, response content, IDs or provider detail, even on failures.
    private fun streamReceipt(t: ModelTransportDiagnostic): String =
        "stream_signal=${t.incompleteSignal?.name ?: "NONE"};phase=${t.phase.name};headers=${t.responseHeadersSeen};" +
            "frames=${t.sseFrames};terminal=${t.completionReceived};eof=${t.eofSeen};partial=${t.partialFrame};" +
            "local_disconnect=${t.localDisconnectRequested}"

    // Compare two independently verified lookups without logging values, request text,
    // endpoints or source pages. Order and group partitioning are not choices. Every
    // component below has passed the bounded field/axis grammar (no | or newline).
    private fun choiceDigest(caps: MediaCapabilities, shape: PublisherShape, t: MediaTarget): String {
        val root = JSONObject(caps.encode())
        val rules = MediaCapabilityRules.read(root,t.video,t.hasImage)
        val rows = mutableListOf("format|1|${t.video}|${t.hasImage}|${caps.fixedSizeOnly}","model|${t.model}")
        for ((role,field) in shape.fields) rows.add("field|$role|${field.path}|${field.type}")
        val p = rules.parameters
        for (r in p.ratios) rows.add("ratio|$r|${shape.ratioCodes[r] ?: r}")
        for (v in p.resolutions) rows.add("resolution|$v|${shape.tiers[v] ?: v}")
        for (d in p.durations) rows.add("duration|$d")
        root.optJSONObject("defaults")?.let { defaults ->
            for (key in defaults.keys()) rows.add("default|$key|${defaults.get(key)}")
        }
        // Same bound as the proof; do not cross-multiply independent inventories.
        var count = 0
        for (group in rules.allowed) {
            val axes = group.axes
            for (ratio in axes.ratios.ifEmpty { listOf("") }) for (res in axes.resolutions) {
                for (seconds in axes.durations.ifEmpty { listOf(0) }) {
                    check(++count <= 24000)
                    val size = group.size ?: res.takeIf { 'x' in it }
                    rows.add("choice|$ratio|$res|$seconds|${size.orEmpty()}")
                }
            }
        }
        rows.sort()
        val digest = MessageDigest.getInstance("SHA-256")
        for (row in rows) digest.update((row + "\n").toByteArray(Charsets.UTF_8))
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun choiceFixtures(t: MediaTarget, ref: String) {
        val mapping = PublisherShape(mapOf("ratio" to PublisherField("shape","string"),
            "resolution" to PublisherField("quality","string"),"duration" to PublisherField("clip.time","integer")))
        fun axes(res: List<String>, seconds: List<Int>) = JSONObject().put("ratios",JSONArray(listOf("7:5")))
            .put("resolutions",JSONArray(res)).put("durations",JSONArray(seconds))
        val levels = listOf("640p","960p")
        val times = listOf(6,9)
        fun proof(groups: JSONArray, binding: PublisherShape = mapping, reverse: Boolean = false): String {
            val inventory = if (reverse) axes(levels.reversed(),times.reversed()) else axes(levels,times)
            val root = JSONObject().put("source",ref).put("parameters",inventory).put("allow",groups)
            return choiceDigest(MediaCapabilities.parse(root.toString(),t),binding,t)
        }
        val complete = JSONArray().put(axes(levels,times))
        val split = JSONArray().put(axes(levels,listOf(9))).put(axes(levels,listOf(6)))
        check(proof(complete) == proof(split,reverse=true))
        check(proof(complete) != proof(complete,mapping.copy(tiers=mapOf("640p" to "l","960p" to "h"))))
        check(proof(complete) != proof(complete,mapping.copy(fields=mapping.fields +
            ("duration" to PublisherField("clip.time","string")))))
        fun pairs(first: Int, second: Int) = JSONArray().put(axes(listOf("640p"),listOf(first)))
            .put(axes(listOf("960p"),listOf(second)))
        check(proof(pairs(6,9)) != proof(pairs(9,6)))
        val still = t.copy(video=false,hasImage=false)
        val shape = PublisherShape(mapOf("size" to PublisherField("output.frame","string")))
        fun sizes(a: String, b: String, preferred: String? = null): String {
            val root = JSONObject().put("source",ref).put("parameters",JSONObject().put("resolutions",JSONArray(listOf(a,b))))
            if (preferred != null) root.put("defaults",JSONObject().put("resolution",preferred))
            return choiceDigest(MediaCapabilities.parse(root.toString(),still),shape,still)
        }
        val square = "864x864"
        val wide = "1152x768"
        check(sizes(square,wide) == sizes(wide,square))
        check(sizes(square,wide) != sizes(square,"768x1152"))
        check(sizes(square,wide,square) != sizes(square,wide,wide))
        record("choice_fixture=true")
    }

    private fun receiptFixtures() {
        val trace = ProviderRequestTrace()
        trace.headersReceived(200)
        trace.frameReceived()
        trace.incompleteSignal = ModelIncompleteSignal.OUTPUT_LIMIT
        val diagnostic = trace.diagnostic(ModelRequestException(ModelFailure.INCOMPLETE), ModelFailure.INCOMPLETE)
        check(streamReceipt(diagnostic) == "stream_signal=OUTPUT_LIMIT;phase=DECODING;headers=true;frames=1;" +
            "terminal=false;eof=false;partial=false;local_disconnect=false")
        trace.endOfStream(true)
        val interrupted = trace.diagnostic(java.io.EOFException(), ModelFailure.NETWORK)
        check(streamReceipt(interrupted).startsWith("stream_signal=NONE;") && interrupted.partialFrame && interrupted.eofSeen)
        record("stream_fixture=true")
        val model = java.util.UUID.randomUUID().toString()
        val t = MediaTarget(model,"relay.example.org","responses",true,false,"test")
        val leads = JSONArray().put(JSONObject().put("candidate","$model text to video API reference"))
            .put(JSONObject().put("candidate","$model overview")).put(JSONObject().put("unavailable",true))
            .put(JSONObject().put("page",model).put("eligible",true))
        leads.getJSONObject(3).put("links",16)
        check(navigationStats(t,leads,JSONArray().put(0),JSONArray().put(1)) ==
            "unread_candidates=2;visible_named=2;visible_relevant=1;occupied=4;expandable=1;matched_hints=1;linked_hints=1")
        for (bad in listOf(listOf(2),listOf(3),listOf(1,1)))
            check(runCatching { navigationStats(t,leads,linked=JSONArray(bad)) }.isFailure)
        check(runCatching { navigationStats(t,leads,JSONArray().put(2)) }.isFailure)
        while (leads.length() < 96) leads.put(JSONObject().put("unavailable",true))
        check(runCatching { navigationStats(t,leads) }.isFailure)
        leads.getJSONObject(3).put("links",0)
        check(navigationStats(t,leads).endsWith(";occupied=96;expandable=0;matched_hints=0;linked_hints=0"))
        record("capacity_fixture=true")
        record("navigation_fixture=true")
        val mixed = JSONArray(listOf("3K","960P","990x990","480","3.14K","33×33",42,"unreported"))
        val counts = resolutionStats(mixed,"480 3.14K")
        check(counts == "res_count=8;res_case=1;res_other=5;non_text=1;numeric=1;tier_form=1;dimensions=1;unknown=1;cited_visible=true;invalid_seen=2")
        check(resolutionStats(mixed,null).endsWith(";cited_visible=false;invalid_seen=0"))
        record("resolution_fixture=true")
        val ref = "https://docs.example.org/reference"
        choiceFixtures(t,ref)
        val still = MediaTarget(model,"relay.example.org","chat",false,false,"test")
        val page = MediaPublicGuide.rendered(still,ref,"$model text to image API reference. Request parameters\n" +
            "view.frame string: enum 1280x896, 896x1280\nother string: default 960x960") { false }
        val pixels = page.pixelFieldHints(still)
        check(pixels.length() == 1 && pixels.getJSONArray("view.frame").length() == 2)
        val field = PublisherField("view.frame","string")
        page.checkFixedSizes(still,field,listOf("1280x896"))
        val denied = runCatching { page.checkFixedSizes(still,field,listOf("1280x896","960x960")) }.exceptionOrNull()
        check(denied is MediaLookupFailure && denied.sizeGap == MediaLookupFailure.SizeGap.PARTIAL)
        record("pixel_fixture=true")
        val call = JSONObject().put("type","web_search_call").put("status","completed")
            .put("action",JSONObject().put("type","search").put("sources",JSONArray()
                .put(JSONObject().put("type","url").put("url",ref))))
        val annotations = JSONArray()
        for (address in listOf("$ref?utm_source=test", "$ref?", "$ref?utm_source=test&variant=x", "$ref/other?p=1"))
            annotations.put(JSONObject().put("type","url_citation").put("url",address))
        val msg = JSONObject().put("type","message").put("content",JSONArray().put(JSONObject()
            .put("type","output_text").put("annotations",annotations)))
        val counters = citationShapes(listOf(msg.toString(),call.toString()),t)
        check(counters == "cite_query=4;cite_home=0;cite_unsafe=0;cite_blocked=0;cite_path=0;" +
            "query_blank=1;query_utm_only=1;query_other=2;source_paths=1;query_path_peers=3")
        val shape = PublisherShape(mapOf("ratio" to PublisherField("view.frame","string"),
            "duration" to PublisherField("view.length","integer"),"resolution" to PublisherField("tier","string")),
            mapOf("720p" to "low"))
        val choice = MediaOption("4:3","720p",7)
        val fields = JSONObject().put("frame","4:3").put("length",7)
        val body = JSONObject().put("model",model).put("input",JSONArray()).put("view",fields).put("tier","low")
        fun matches() = matchesAssembly(JSONObject(body.toString()),model,"[]",choice,shape)
        check(matches())
        fields.put("length","7"); check(!matches())
        fields.put("length",7); body.put("tier","720p"); check(!matches())
        body.put("tier","low"); fields.remove("frame"); check(!matches())
        body.put("view.frame","4:3"); check(!matches())
        body.remove("view.frame"); fields.put("frame","4:3"); fields.put("extra",7); check(!matches())
        for (video in listOf(true,false)) for (image in listOf(true,false)) {
            val output = ModelSettings("https://relay.example.org/v1",model,"no-generation-credential",false,
                generationOutput=if (video) CatalogOutput.VIDEO else CatalogOutput.IMAGE)
            val target = requireNotNull(MediaTarget.from("isolated",output,image))
            val mapping = when {
                video && !image -> shape
                video -> shape.copy(fields=shape.fields + ("duration" to PublisherField("view.length","string")))
                image -> PublisherShape(mapOf("size" to PublisherField("frame.pixels","string")))
                else -> shape.copy(fields=shape.fields - "duration",ratioCodes=mapOf("4:3" to "classic"))
            }
            val selected = when {
                video -> choice
                image -> MediaOption("4:3","960x720",size="960x720")
                else -> choice.copy(duration=null)
            }
            check(verifyChoice(target,output,selected,mapping,report=false))
        }
        val windows = MediaEvidenceWindow()
        val nav = JSONArray().put(JSONObject().put("eligible",true).put("chars",24000))
        windows.add(0,"a".repeat(24000),0)
        fun snapshot() = windowStats(JSONObject().put("navigation",nav).put("documents",windows.render(nav)))
        check(snapshot() == "window_pages=1;window_chars=20500;qualified_chars=24000;partial_pages=1;unseen_pages=1")
        windows.more(0)
        check(snapshot().endsWith("partial_pages=1;unseen_pages=0"))
        record("window_fixture=true")
        record("citation_fixture=true;assembly_fixture=true;assembly_modes=4")
    }

    // In-memory comparison only. No network client, provider connection, device settings or key.
    @Test fun documentFrame() {
        receiptFixtures()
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
                                    if (!native || discovery) check(definitions.isEmpty())
                                    val text = (history.single().blocks.single() as MessageBlock.Text).text
                                    check(key !in text && key !in prompt && t.host !in text)
                                    val documents = if (discovery) null else JSONObject(text).let { data ->
                                        val ready = data.getJSONArray("evidenceIds").length() > 0
                                        val left = data.getInt("actionsLeft")
                                        check(ready == (data.getJSONArray("documents").length() > 0))
                                        val permitted = when {
                                            left == 1 -> { check(ready); listOf("submit_capability") }
                                            ready -> MediaResearchAgent.tools.map { it.name }
                                            left == 2 -> listOf("read_page")
                                            else -> listOf("search_web","read_page","list_links")
                                        }
                                        check(("submit_capability" in prompt) == ready)
                                        if (native) check(definitions == MediaResearchAgent.tools.filter { it.name in permitted })
                                        record("proof_ready=$ready;prompt_chars=${prompt.length};input_chars=${text.length};tools=${definitions.size};left=$left")
                                        val linked = data.optJSONArray("linkedUnread")
                                        if (linked != null) check(ready && left > 1 && data.getInt("readsLeft") > 0)
                                        record(navigationStats(t, data.getJSONArray("navigation"), data.optJSONArray("matchedUnread"), linked))
                                        record(windowStats(data))
                                        val docs = data.getJSONArray("documents")
                                        val counts = (0 until docs.length()).map { docs.getJSONObject(it).optJSONArray("tierLabels")?.length() ?: 0 }
                                        record("tier_pages=${counts.count { it > 0 }};tier_labels=${counts.sum()}")
                                        if (!t.video) {
                                            val shown = (0 until docs.length()).mapNotNull { docs.getJSONObject(it).optJSONObject("pixelFields") }
                                            record("pixel_pages=${shown.size};pixel_nonempty=${shown.count { it.length() > 0 }}")
                                        }
                                        docs
                                    }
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
                                                    if (event is ModelEvent.ToolReady && event.invocation.name == "submit_capability") shape(event.invocation.arguments,documents)
                                                    if (event is ModelEvent.Usage) record("input=${event.inputTokens};output=${event.outputTokens}")
                                                    if (!discovery && event is ModelEvent.TextFinal) {
                                                        val action = runCatching { JSONObject(event.text).optString("action") }.getOrNull()
                                                        val code = listOf("search_web","read_page","list_links","find_in_page","submit_capability").indexOf(action ?: "")
                                                        record("action=$code;chars=${event.text.length}")
                                                        if (code == 4 || code < 0) shape(event.text,documents)
                                                    }
                                                    sink(event)
                                                    if (discovery && event is ModelEvent.ProtocolOutput) {
                                                        runCatching { record(citationShapes(event.items,t)) }.onFailure { record("cite_unclassified=true") }
                                                    }
                                                }
                                            } catch (e: ModelRequestException) {
                                                e.diagnostic?.transport?.let { record(streamReceipt(it)) }
                                                record("summary_output_limit=${e.diagnostic?.confirmedOutputLimit == true}")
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
                if (caps.fixedSizeOnly) {
                    check(!video && p.ratios.isEmpty() && caps.groupCount == 0 &&
                        result.publisher?.fields?.keys == setOf("size") && result.provenance.keys == setOf("model","size"))
                    check(p.resolutions.all { caps.choice(null,it,null)?.size == it })
                    record("fixed_choices=${p.resolutions.size}")
                }
                if (!result.selectable) throw MediaLookupFailure("No verified choices",Code.LOOKUP_OPTIONS)
                check(posts.get() > 0 && result.provenance.isNotEmpty())
                val choice = p.resolutions.firstNotNullOf { res ->
                    val ratio = p.ratios.firstOrNull { caps.available(it,res,null) }
                    val seconds = p.durations.firstOrNull { caps.available(ratio,res,it) }
                    caps.choice(ratio,res,seconds)
                }
                val publisher = requireNotNull(result.publisher)
                check(verifyChoice(t,output,choice,publisher,report=true))
                record("choices_sha256=" + choiceDigest(caps,publisher,t))
                record("assembled=true;generation_posts=0")
                check(!native || (seeded && readBeforePublicSearch && !publicSearch))
                done = true
            } finally {
                record("public_search=$publicSearch")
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
            (e as? MediaLookupFailure)?.actionSyntax?.let { record("action_syntax=${it.name}") }
            (e as? MediaLookupFailure)?.fieldIssue?.let {
                record("field_gap=${it.gap.name};role=${it.role.name};nested=${it.nested};allow=${it.hasAllow}")
            }
            (e as? MediaLookupFailure)?.durationGap?.let { record("duration_gap=${it.name}") }
            (e as? MediaLookupFailure)?.sizeGap?.let { record("size_gap=${it.name}") }
            val frames = e.stackTrace.filter { it.className.startsWith("app.daiyu.android.model.") }.take(5)
                .joinToString(",") { "${it.className.substringAfterLast('.').substringBefore('$')}:${it.lineNumber}" }
            record("failure=${(e as? MediaLookupFailure)?.code?.name};type=${e.javaClass.simpleName};at=$frames")
        } finally { record("requests=${posts.get()};complete=$done") }
        check(done) { "Research not verified" }
    }
}
