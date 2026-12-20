package app.daiyu.android.model.generation

import app.daiyu.android.domain.*
import app.daiyu.android.model.ProviderProtocol
import app.daiyu.android.model.ProviderRequestOptions
import app.daiyu.android.model.catalog.CatalogOutput
import app.daiyu.android.storage.ModelSettings
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Offline contract: no provider transport. Use a new publisher, route and schema on every run. */
class MediaPublicFlowTest {
    @Test fun documentSelectionThroughSingleUsePlacementInAllFourModes() = runBlocking {
        val query = ModelSettings("https://text.domain.org/v1", "query-only", "offline-fixture", false,
            protocol = ProviderProtocol.CHAT_COMPLETIONS,
            requestOptions = ProviderRequestOptions(openAiWebSearchEnabled = false))
        for (video in listOf(false, true)) for (image in listOf(false, true)) for (html in listOf(false, true)) {
            val suffix = UUID.randomUUID().toString().take(8)
            val id = "lumen$suffix-4.7"
            val origin = "https://manuals.p$suffix.org/spec-$suffix"
            val group = "output$suffix"
            val mode = mediaInputMode(video, image)
            val settings = query.copy(endpoint = "https://relay.domain.org/v1", model = id)
            assertNull(MediaTarget.from("slot", settings, image))
            val route = settings.copy(generationOutput = if (video) CatalogOutput.VIDEO else CatalogOutput.IMAGE)
            val target = requireNotNull(MediaTarget.from("slot", route, image))
            val docs = """# $id $mode API reference
                |All request controls are independent. Example: 4:3 at 540p.
                |$group.frame string: 4:3 or 3:2
                |$group.tier string: 540p or 960p
                |${if (video) "$group.ticks integer: range [3, 9] seconds" else ""}
            """.trimMargin()
            val axes = JSONObject().put("ratios", JSONArray(listOf("4:3", "3:2")))
                .put("resolutions", JSONArray(listOf("540p", "960p")))
            fun field(name: String, type: String) = JSONObject().put("path", "$group.$name").put("type", type)
            val fields = JSONObject().put("ratio", field("frame", "string")).put("resolution", field("tier", "string"))
            if (video) {
                fields.put("duration", field("ticks", "integer"))
                axes.put("durationRange", JSONObject().put("min", 3).put("max", 9).put("step", 1))
            }
            val reply = JSONObject().put("parameters", axes).put("allow", JSONArray().put(axes))
                .put("binding", JSONObject().put("model", id).put("input", mode).put("fields", fields))
            val responses = ArrayDeque(listOf("""{"index":0}""", reply.toString()))
            // The protocol gate wins even if the saved preference requests native search.
            val saved = query.copy(requestOptions = query.requestOptions.copy(openAiWebSearchEnabled = html))
            val evidence = MediaCapabilityLookup.query(saved, id, target.host, video, image, target.protocol,
                cacheKey = target.cacheKey, http = GenerationHttp { error("no index or network") },
                browse = { current, _, choose ->
                    assertEquals(target, current)
                    val pages = MediaSearchResults.discover(current, "fixture", null) { url, _, _ ->
                        if (url.queryParameter("p") == null) "[]" else
                            MediaSearchHtml.rows("""<div class="b_algo"><h2><a href="$origin/news">$id release notes</a></h2></div>
                                <div class="sw-Card Algo"><section><a href="$origin">
                                <h3><b>$id</b> $mode API reference</h3><p>Request options</p>
                                </a></section></div>""")
                    }
                    val sorted = MediaPageChoice.order(current, pages)
                    assertEquals(2, sorted.size)
                    val selected = sorted[choose(sorted.map { it.description })]
                    assertEquals(origin, selected.url.toString())
                    val source = if (html) "<article><pre>$docs</pre><h2>Response</h2>NO_RESPONSE</article>"
                        else "<head><link rel='alternate' type='text/markdown' href='$origin.md'></head><main>Loading</main>"
                    val excerpt = requireNotNull(MediaPageBody.read(current, selected.url, source, null, { link ->
                        check(!html && link.toString() == "$origin.md")
                        MediaDocumentText.markdown(docs.toByteArray())
                    }) { error("unexpected WebView") })
                    assertFalse("NO_RESPONSE" in excerpt)
                    origin to excerpt
                }, createPort = { snapshot, _ ->
                    val log = requireNotNull(snapshot.requestOptions.lookupTrace).json()
                    assertEquals("DOCUMENT_DIRECT", log.getString("lookup_route"))
                    assertEquals(html, log.getBoolean("search_tools_enabled"))
                    assertTrue(log.getBoolean("native_preferred"))
                    assertFalse(log.getBoolean("native_supported") || log.has("native_attempt"))
                    assertFalse(snapshot.requestOptions.nativeSearchRequested)
                    ModelPort {
                        object : ModelSession {
                            override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                                val msg = JSONObject().put("role", "assistant").put("content", responses.removeFirst())
                                sink(ModelEvent.ProtocolOutput(listOf(msg.toString())))
                            }
                            override fun cancel() = Unit
                        }
                    }
                })
            assertTrue(responses.isEmpty()); assertTrue(evidence.selectable)
            assertEquals(origin, evidence.source)
            val caps = requireNotNull(evidence.resolve(target, true))
            val seconds = if (video) 7 else null
            assertNotNull(caps.choice("4:3", "540p", seconds))
            assertNull(caps.choice("3:2", "960p", 10))
            val choice = requireNotNull(caps.choice("3:2", "960p", seconds))
            val send = MediaWirePlan.resolve(target, choice, route, evidence.publisher).newSend(route)
            val parts = JSONArray().put(JSONObject().put("type", "text").put("text", choice.instruction))
            if (image) parts.put(JSONObject().put("type", "image_url"))
            val body = JSONObject().put("model", id).put("messages", JSONArray().put(
                JSONObject().put("role", "user").put("content", parts)))
            send.apply(route, body)
            val actual = body.getJSONObject(group)
            assertEquals("3:2", actual.get("frame")); assertEquals("960p", actual.get("tier"))
            assertEquals(seconds, actual.opt("ticks"))
            assertThrows(IllegalArgumentException::class.java) { send.apply(route, body) }
        }
    }
}
