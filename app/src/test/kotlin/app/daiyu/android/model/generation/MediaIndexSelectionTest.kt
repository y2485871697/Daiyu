package app.daiyu.android.model.generation

import app.daiyu.android.domain.*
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
}
