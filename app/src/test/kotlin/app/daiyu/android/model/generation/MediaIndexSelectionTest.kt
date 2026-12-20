package app.daiyu.android.model.generation

import app.daiyu.android.domain.*
import app.daiyu.android.GenerationPublicNetworkHttp
import app.daiyu.android.PublicReadFailure
import app.daiyu.android.PublicReadRejected
import app.daiyu.android.model.LookupBrowserTrace
import app.daiyu.android.model.ProviderProtocol
import app.daiyu.android.model.ProviderRequestOptions
import app.daiyu.android.storage.ModelSettings
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MediaIndexSelectionTest {
    private val brand = "nova" + UUID.randomUUID().toString().take(6)
    private val site = "https://$brand.org"
    private val id = "$brand-22.8-preview"
    private val mount = "/guide-" + UUID.randomUUID().toString().take(7)
    private val doc = "$site$mount/create.md"
    private val decline = """{"index":-1}"""
    private val settings = ModelSettings("https://text.domain.org/v1", "query-only", "offline-fixture", false,
        protocol = ProviderProtocol.CHAT_COMPLETIONS, requestOptions = ProviderRequestOptions(openAiWebSearchEnabled = false))
    private val urls = mutableListOf<String>()
    private var calls = 0

    private fun lookup(reply: String, video: Boolean = true, image: Boolean = false, pageId: String = id,
        cancelLookup: Boolean = false, root: String = "$site/") = runBlocking {
        val mode = (if (image) "Image" else "Text") + " to " + (if (video) "Video" else "Image")
        val schema = "| Field | Type | Enum | Default | Description |\n|---|---|---|---|---|\n" +
            "| frame.p | string | 960p, 1440p | 960p | tier |\n" +
            (if (!image) "| frame.q | string | 7:5, 5:4 | 7:5 | aspect |\n" else "") +
            (if (video) "| frame.duration | int | 13, 31 | 13 | seconds |\n" else "")
        val params = JSONObject().put("p", "1440p")
        if (!image) params.put("q", "7:5")
        if (video) params.put("duration", 31)
        val endpoint = "# $mode - Create\n- Path: /$mode/$pageId\n### Request Body\n$schema\n" +
            "### Response Body\n{}\n### Request Example\n${JSONObject().put("frame",params)}\n### Response Example\n{}"
        val http = GenerationHttp { req ->
            assertEquals("GET", req.method)
            assertNull(req.body)
            assertEquals(setOf("Accept"), req.headers.keys)
            assertFalse(req.url.contains("relay.domain.org"))
            urls.add(req.url)
            val content = when (req.url) {
                "$site/llms.txt" -> "[API Documentation]($site$mount/guide/entry)"
                "$site$mount/llms.txt" -> "[$id $mode Create](https://other.domain.org/a.md)\n" +
                    "[$id $mode Create]($site/login/create.md)\n[$id $mode Create]($doc)"
                doc -> endpoint
                "$site$mount/guide/entry" -> return@GenerationHttp GenerationHttpResponse(404, byteArrayOf())
                else -> {
                    assertEquals(1, urls.size)
                    assertTrue(req.url.startsWith("https://www.bing.com/search?format=rss&"))
                    "<rss><channel><item><title>$brand AI</title><link>$root</link></item></channel></rss>"
                }
            }
            GenerationHttpResponse(200, content.toByteArray(), if (urls.size == 1) "text/xml" else "text/markdown")
        }
        MediaCapabilityLookup.query(settings, id, "relay.domain.org", video, image, "chat", http = http,
            browse = { _, _, choose ->
                choose(listOf("publisher.org/overview | overview"))
                throw MediaLookupFailure("page unavailable")
            }, createPort = { _, _ -> ModelPort {
                object : ModelSession {
                    override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                        calls++
                        if (cancelLookup) throw CancellationException()
                        val message = JSONObject().put("role","assistant").put("content",reply)
                        sink(ModelEvent.ProtocolOutput(listOf(message.toString())))
                    }
                    override fun cancel() = Unit
                }
            } })
    }

    @Test fun onlyExplicitDeclineReadsPublishedTableInAllFourModes() {
        for (video in listOf(true, false)) for (image in listOf(true, false)) {
            calls = 0; urls.clear()
            val result = lookup(decline, video, image)
            assertEquals(1, calls)
            assertEquals(listOf("$site/llms.txt", "$site$mount/llms.txt", doc), urls.drop(1))
            assertTrue(result.selectable)
            assertEquals(doc, result.source)
            val t = MediaTarget(id,"relay.domain.org","chat",video,image,"")
            val caps = requireNotNull(result.resolve(t, true))
            assertNotNull(caps.choice(if (image) null else "7:5", "1440p", if (video) 31 else null))
        }
    }

    @Test fun invalidIndexFailedReadAndCancellationNeverStartIndexReads() {
        for (value in listOf("-2", "1", "0", "\"-1\"", "-1,\"extra\":true")) {
            assertThrows(MediaLookupFailure::class.java) { lookup("{\"index\":$value}") }
        }
        assertThrows(CancellationException::class.java) { lookup(decline, cancelLookup = true) }
        assertEquals(6, calls)
        assertTrue(urls.isEmpty())
    }

    @Test fun wrongVersionAndNonRootsCannotSupplyOptions() {
        assertThrows(MediaLookupFailure::class.java) { lookup(decline, pageId = "$id-plus") }
        assertEquals(listOf("$site/llms.txt", "$site$mount/llms.txt", doc, "$site$mount/guide/entry"), urls.drop(1))
        for (bad in listOf(doc, "$site/?track=1", "$site:9443/", "https://relay.domain.org/")) {
            urls.clear()
            assertThrows(MediaLookupFailure::class.java) { lookup(decline, root = bad) }
            assertEquals(1, urls.size)
        }
        assertEquals(5, calls)
    }

    private fun indexed(image: Boolean, video: Boolean, change: (String) -> String = { it }): Pair<MediaTarget, MediaLookupEvidence> {
        val target = MediaTarget(id, "relay.domain.org", "chat", video, image, "")
        val mode = (if (image) "Image" else "Text") + " to " + (if (video) "Video" else "Image")
        val ratio = if (image) "" else "| frame.aspect_ratio | string | No | adaptive | 21:9, 16:9, 4:3, 1:1, 3:4, 9:16, adaptive | aspect ratio |\n"
        val clock = if (!video) "" else "| frame.duration | int | No | 30 | ${(3..45).joinToString()} | Target duration in seconds |\n"
        val sample = JSONObject().put("resolution", if (image) "480p" else "1080p")
        if (!image) sample.put("aspect_ratio", "16:9")
        if (video) sample.put("duration", if (image) 10 else 5)
        val body = "# $mode - Create Task\n- Path: /$mode/$id\n### Request Body\n" +
            "| Field Path | Type | Required | Default | Enum | Description |\n|---|---|---:|---|---|---|\n" +
            "| frame | object | No | - | - | Output configuration such as resolution, duration |\n" +
            "| frame.resolution | string | No | 1080p | 480p, 1080p | Output resolution |\n" + ratio + clock +
            "\n#### Request Body Field Notes\n- frame.resolution: Setting 480p enables draft mode.\n" +
            (if (video) "- frame.duration: The duration takes precedence over prompt requests.\n" else "") +
            "### Response Body\nDuration 51 seconds, 720p only\n### Request Example\n" +
            "--data '${JSONObject().put("frame",sample)}'\n### Response Example\n{}"
        val result = runBlocking {
            MediaLookupDocument.fromIndex(target, GenerationHttp { req ->
                assertEquals("GET",req.method); assertNull(req.body)
                val data = when (req.url) {
                    "$site/llms.txt" -> "[$id $mode Create]($doc)"
                    doc -> change(body)
                    else -> {
                        assertTrue(req.url.startsWith("https://www.bing.com/search?format=rss&"))
                        "<rss><channel><item><title>$brand AI</title><link>$site/</link></item></channel></rss>"
                    }
                }
                GenerationHttpResponse(200,data.toByteArray(),if (data.startsWith("<rss>")) "text/xml" else "text/markdown")
            }, {}, { false })
        }
        return target to result
    }

    @Test fun optionalObjectEnumsAreNotLimitedToTheExampleAndWriteTypedNonExampleChoices() {
        for (video in listOf(false,true)) for (image in listOf(false,true)) {
            val (t,result) = indexed(image,video)
            val caps = requireNotNull(result.resolve(t,true))
            val ratios = if (image) listOf(null) else listOf("21:9","16:9","4:3","1:1","3:4","9:16")
            val durations = if (video) (3..45).toList() else listOf(null)
            assertEquals(ratios.filterNotNull(), caps.parameters.ratios)
            assertEquals(durations.filterNotNull(), caps.parameters.durations)
            for (r in ratios) for (res in listOf("480p", "1080p")) for (d in durations) {
                assertTrue(caps.available(r,res,d))
                val option = requireNotNull(caps.choice(r,res,d))
                val request = JSONObject()
                PublisherParameters.resolve(t,option,requireNotNull(result.publisher)).write(request)
                val sent = request.getJSONObject("frame")
                assertEquals(res,sent.get("resolution")); assertEquals(r,sent.opt("aspect_ratio"))
                assertEquals(d,sent.opt("duration"))
            }
            assertFalse(caps.available(null,"720p",null)); assertFalse(caps.available(null,null,46))
            if (image) assertFalse(caps.available("16:9",null,null))
        }
    }

    @Test fun restrictedPartialOrInvalidEnumsNeverExpandTheExample() {
        for (edit in listOf<(String) -> String>(
            { it.replace("Output resolution", "1080p only supports 5 seconds") },
            { it.replace("### Response Body", "- 480p 仅支持 10 秒\n### Response Body") },
            { it.replace("int | No", "int | Conditional") },
            { it.replace("480p, 1080p", "480p, 1080p, custom") },
            { it.replace("object | No", "object | Yes") },
        )) {
            val (t,result) = indexed(false,true,edit)
            val caps = requireNotNull(result.resolve(t,true))
            assertNotNull(caps.choice("16:9","1080p",5))
            assertNull(caps.choice("9:16","480p",45))
        }
        assertThrows(MediaLookupFailure::class.java) {
            indexed(false,true) { it.replace("480p, 1080p", "480p, 960p").replace("No | 1080p", "No | 960p") }
        }
    }

    @Test fun indexFailuresDistinguishReadAndNoMatchWithoutLoggingContent() {
        for (failed in listOf(true,false)) {
            val trace = LookupBrowserTrace()
            val target = MediaTarget(id,"relay.domain.org","chat",true,false,"")
            assertThrows(MediaLookupFailure::class.java) {
                runBlocking(trace) {
                    MediaLookupDocument.fromIndex(target,GenerationHttp { req ->
                        if (req.url == "$site/") return@GenerationHttp GenerationHttpResponse(200, "<nav>private-title</nav>".toByteArray(),"text/html")
                        if (req.url == "$site/llms.txt") GenerationHttpResponse(if (failed) 404 else 200,
                            "private-title".toByteArray(),"text/plain")
                        else GenerationHttpResponse(200,"<rss><channel><item><title>$brand AI</title><link>$site/</link></item></channel></rss>".toByteArray(),"text/xml")
                    }, {}, { false })
                }
            }
            val out = JSONObject().also { trace.appendTo(it) }
            assertEquals("INDEX",out.getString("index_stage"))
            assertEquals(1,out.getJSONObject("index_counts").getInt(if (failed) "read_failed" else "no_links"))
            for (text in listOf(brand,"private-title", "https",id)) assertFalse(text in out.toString())
        }
    }

    @Test fun indexReadFailuresAreTypedWithoutRawPayloadsOrReplays() {
        val cases = listOf<Pair<String, () -> GenerationHttpResponse>>(
            "REDIRECT" to { GenerationHttpResponse(302,byteArrayOf()) },
            "HTTP" to { GenerationHttpResponse(404,byteArrayOf()) },
            "MIME" to { GenerationHttpResponse(200,"hidden-page".toByteArray(),"hidden-mime") },
            "EMPTY" to { GenerationHttpResponse(200,byteArrayOf(),"application/rss+xml") },
            "SIZE" to { GenerationHttpResponse(200,ByteArray(17),"text/markdown") },
            "TEXT" to { GenerationHttpResponse(200,byteArrayOf(-1),"text/plain") },
            "TEXT" to { GenerationHttpResponse(200,byteArrayOf(0),"text/plain") },
            "TRANSPORT" to { throw java.net.UnknownHostException("hidden-host") },
        )
        val trace = LookupBrowserTrace().also { it.indexStage = LookupBrowserTrace.IndexStage.INDEX }
        var attempts = 0
        for ((index,case) in cases.withIndex()) {
            val url = listOf("$site/llms.txt","$site$mount/llms.txt",doc,"$site/search?q=hidden-query")[index % 4]
            val http = GenerationHttp { req ->
                attempts++
                assertEquals("GET",req.method); assertNull(req.body)
                case.second()
            }
            assertThrows(MediaLookupFailure::class.java) {
                runBlocking(trace) { MediaLookupDocument.read(http,url,16,"索引",search=index%4==3,guide=index%4!=3) }
            }
        }
        assertEquals(cases.size,attempts)
        val out = JSONObject().also(trace::appendTo)
        val failures = out.getJSONArray("index_read_failures")
        assertEquals(cases.size,failures.length())
        for ((i,case) in cases.withIndex()) {
            val row = failures.getJSONObject(i)
            assertEquals(case.first,row.getString("reason"))
            assertEquals(listOf("ROOT_INDEX","CHILD_INDEX","DOCUMENT","SEARCH")[i%4],row.getString("target"))
        }
        assertEquals(302, failures.getJSONObject(0).getInt("http"))
        assertEquals(404, failures.getJSONObject(1).getInt("http"))
        assertEquals("DNS_OR_POLICY", failures.getJSONObject(7).getString("network"))
        for (text in listOf(brand,mount,"hidden-","https",id)) assertFalse(text in out.toString())
    }

    @Test fun transportRetainsOnlyCategoryAndCancellationDoesNotBecomeReadFailure() {
        val trace = LookupBrowserTrace().also { it.indexStage = LookupBrowserTrace.IndexStage.INDEX }
        val failures = listOf(java.net.SocketTimeoutException("hidden") to PublicReadFailure.TIMEOUT,
            javax.net.ssl.SSLException("hidden") to PublicReadFailure.TLS,
            java.net.ConnectException("hidden") to PublicReadFailure.CONNECT,
            java.io.IOException("hidden") to PublicReadFailure.IO)
        for ((error,category) in failures) {
            val safe = PublicReadRejected(PublicReadFailure.classify(error))
            assertNull(safe.cause); assertFalse("hidden" in safe.toString())
            assertEquals(category,PublicReadFailure.classify(safe))
        }
        val error = assertThrows(PublicReadRejected::class.java) {
            GenerationPublicNetworkHttp.readBounded(ByteArray(10).inputStream(),4,GenerationCancellation())
        }
        assertEquals(PublicReadFailure.SIZE, error.category)
        assertThrows(CancellationException::class.java) {
            runBlocking(trace) { MediaLookupDocument.read(GenerationHttp { throw CancellationException() },
                "$site/llms.txt",64,"索引",guide=true) }
        }
        assertFalse(JSONObject().also(trace::appendTo).has("index_read_failures"))
    }


    @Test fun missingRootLlmsUsesOnlyThatValidatedRootAndItsPublishedSameHostLinks() {
        val target = MediaTarget("orbit" + UUID.randomUUID().toString().take(8) + "-video-3.2",
            "relay.domain.org", "chat", true, false, "")
        val host = target.model.substringBefore('-')
        val origin = "https://$host.org"
        val mount = "/docs-" + UUID.randomUUID().toString().take(7)
        val doc = "$origin$mount/video-create.md"
        val body = """# Text to Video - Create Task
            |- Path: /text-to-video/${target.model}
            |### Request Body
            || Field Path | Type | Required | Default | Enum | Description |
            ||---|---|---|---|---|---|
            || settings | object | No | - | - | Output configuration |
            || settings.ratio | string | No | 16:9 | 16:9, 9:16 | Aspect ratio |
            || settings.resolution | string | No | 1080p | 480p, 1080p | Output resolution |
            || settings.duration | int | No | 5 | 5, 10 | Duration seconds |
            |### Response Body
            |ignored response data
            |### Request Example
            |--data '{"settings":{"ratio":"16:9","resolution":"1080p","duration":5}}'
            |### Response Example
            |{}
        """.trimMargin()
        for (status in listOf(302,404)) {
            urls.clear()
            val result = runBlocking {
                MediaLookupDocument.fromIndex(target,GenerationHttp { req ->
                    assertEquals("GET",req.method); assertNull(req.body)
                    urls += req.url
                    val (code,text,mime) = when (req.url) {
                        "$origin/llms.txt" -> Triple(status,"", "text/plain")
                        "$origin/" -> Triple(200,"<nav><a href=\"$mount/guide\">$host API Documentation</a></nav>","text/html")
                        "$origin$mount/llms.txt" -> Triple(200,"[$host 3.2 text-to-video create]($doc)","text/markdown")
                        doc -> Triple(200,body,"text/markdown")
                        else -> {
                            assertEquals(1,urls.size)
                            assertTrue(req.url.startsWith("https://www.bing.com/search?format=rss&"))
                            Triple(200,"<rss><channel><item><title>$host AI</title><link>$origin/</link></item></channel></rss>","application/rss+xml")
                        }
                    }
                    GenerationHttpResponse(code,text.toByteArray(),mime)
                }, {}, { false })
            }
            assertEquals(listOf("$origin/llms.txt","$origin/","$origin$mount/llms.txt",doc),urls.drop(1))
            assertTrue(result.selectable)
            assertEquals(doc,result.source)
            val caps = requireNotNull(result.resolve(target,true))
            assertNotNull(caps.choice("16:9","1080p",5))
            assertNotNull(caps.choice("9:16","480p",10))
            assertNull(caps.choice("16:9","720p",10))
        }
    }

    @Test fun homepageIsNavigationOnlyAndDoesNotAuthorizeSearchPathsOrOtherOrigins() {
        val target = MediaTarget(id,"relay.domain.org","chat",true,false,"")
        assertFalse(MediaDiscovery.allowed("$site/", target))
        val trace = LookupBrowserTrace().apply { noteInput(target.video,target.hasImage) }
        val home = "# Text to Video - Create\n- Path: /text-to-video/$id\n### Request Body\n" +
            "| Field | Type | Enum | Default | Description |\n|---|---|---|---|---|\n" +
            "| frame.p | string | 960p, 1440p | 960p | tier |\n" +
            "| frame.q | string | 7:5, 5:4 | 7:5 | aspect |\n" +
            "| frame.duration | int | 13, 31 | 13 | seconds |\n" +
            "### Request Example\n{\"frame\":{\"p\":\"960p\",\"q\":\"7:5\",\"duration\":13}}\n" +
            "<nav><a href=\"https://foreign.org/api.md\">$id Text to Video</a>" +
            "<a href=\"/login/entry\">$id Text to Video</a></nav>" +
            "<script><a href=\"/fake.md\">$id Text to Video</a></script>"
        assertThrows(MediaLookupFailure::class.java) {
            runBlocking(trace) {
                MediaLookupDocument.fromIndex(target,GenerationHttp { req ->
                    urls += req.url
                    when (req.url) {
                        "$site/llms.txt" -> GenerationHttpResponse(404, byteArrayOf())
                        "$site/" -> GenerationHttpResponse(200,home.toByteArray(),"text/html")
                        else -> {
                            assertEquals(1,urls.size)
                            val rss = "<rss><channel><item><title>$brand AI</title><link>$site/</link></item>" +
                                "<item><title>$brand API</title><link>$doc</link></item></channel></rss>"
                            GenerationHttpResponse(200,rss.toByteArray(),"text/xml")
                        }
                    }
                }, {}, { false })
            }
        }
        assertEquals(listOf("$site/llms.txt","$site/"),urls.drop(1))
        val out = JSONObject().also(trace::appendTo)
        assertEquals("TEXT_TO_VIDEO",out.getString("lookup_input_mode"))
        assertEquals(1,out.getJSONObject("index_counts").getInt("filtered"))
        assertFalse(out.toString().contains(brand))
    }
}
