package app.daiyu.android.model.generation

import app.daiyu.android.model.catalog.CatalogOutput
import app.daiyu.android.model.generation.MediaSearchResults.Candidate
import app.daiyu.android.storage.ModelSettings
import java.util.UUID
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MediaFieldListsTest {
    private class Fixture(image: Boolean) {
        val key = UUID.randomUUID().toString().take(7)
        val id = "view-$key-7.1"
        val mode = mediaInputMode(false,image)
        val settings = ModelSettings("https://relay.example.org/v1",id,"fixture",false,generationOutput=CatalogOutput.IMAGE)
        val target = requireNotNull(MediaTarget.from("trial",settings,image))
        val url = "https://docs-$key.org/refs/$key".toHttpUrl()
        val path = "crop$key.frame"
        val field = PublisherField(path,"string")
        val samples = listOf("864x864","1152x768","768x1152")
        val doc = """## $id $mode API
            |### Body Parameters
            |- `engine: optional string`
            |  - `"$id-other"`
            |  - `"$id"`
            |- `$path: optional string or "dynamic" or "864x864" or 4 more`
            |
            |  Choose `dynamic` (default) or a standard size such as `864x864`, `1152x768` or `768x1152`.
            |  Custom dimensions such as `1248x848` must meet the published limits.
            |  - `string`
            |  - `"dynamic" or "864x864" or 4 more`
            |    - `"dynamic"`
            |    - `"864x864"`
            |    - `"1152x768"`
            |    - `"768x1152"`
            |    - `"256x256"`
            |- `preview$key: optional string`
            |  - `"432x432"`
            |### Returns
            |Response only: 2048x2048
        """.trimMargin()
        fun read(text: String = doc) = MediaReading(url,requireNotNull(MediaDocumentText.markdown(text.toByteArray())),emptyList())
        fun guide(text: String = doc) = MediaPublicGuide.rendered(target,url.toString(),read(text).text) { false }
        fun submit(sizes: List<String>): JSONObject {
            val binding = JSONObject().put("model",id).put("input",mode).put("fields",JSONObject().put("size",
                JSONObject().put("path",path).put("type","string")))
            val caps = JSONObject().put("binding",binding).put("parameters",JSONObject().put("resolutions",JSONArray(sizes)))
            return JSONObject().put("action","submit_capability").put("capability",caps)
                .put("evidence",JSONObject().put("model",0).put("size",0))
        }
    }

    @Test fun declaredAndEnumeratedPixelsAssembleAfterOneExplicitRead() = runBlocking {
        for (native in listOf(true,false)) for (image in listOf(true,false)) {
            val f = Fixture(image)
            val leads = listOf(Candidate(f.url,"Official ${f.id} ${f.mode} API reference"))
            var reads = 0
            var searches = 0
            var calls = 0
            val web = object : MediaResearchWeb {
                override suspend fun search(t: MediaTarget, query: String, progress: () -> Unit): List<Candidate> {
                    searches++; return leads
                }
                override suspend fun read(t: MediaTarget, url: HttpUrl, visit: (HttpUrl) -> Boolean, progress: () -> Unit): MediaReading {
                    reads++; assertTrue(visit(url)); assertEquals(f.url,url); return f.read()
                }
            }
            val result = MediaResearchAgent(f.target,web,{},{false},{}).run(if (native) leads else emptyList(),native) { prompt,input,_ ->
                assertEquals(calls > 0, "不能照搬全部类型取值" in prompt)
                if (calls++ == 0) JSONObject().put("action","read_page").put("id",0) else {
                    val doc = JSONObject(input).getJSONArray("documents").getJSONObject(0)
                    assertFalse(doc.getString("text").contains("2048x2048"))
                    assertEquals(JSONArray(f.samples).toString(),doc.getJSONObject("pixelFields").getJSONArray(f.path).toString())
                    f.submit(f.samples)
                }
            }
            assertEquals(1,reads); assertEquals(if (native) 0 else 1,searches); assertEquals(2,calls)
            val caps = requireNotNull(result.resolve(f.target,true))
            assertTrue(caps.fixedSizeOnly && caps.parameters.ratios.isEmpty()); assertEquals(f.samples,caps.parameters.resolutions)
            assertNull(caps.choice(null,"256x256",null))
            val choice = requireNotNull(caps.choice(null,f.samples.last(),null))
            val content = JSONArray().put(JSONObject().put("text",choice.instruction))
            if (image) content.put(JSONObject().put("type","input_image"))
            val body = JSONObject().put("model",f.id).put("input",JSONArray().put(JSONObject().put("role","user").put("content",content)))
            MediaWirePlan.resolve(f.target,choice,f.settings,result.publisher).newSend(f.settings).apply(f.settings,body)
            assertEquals(f.samples.last(),body.getJSONObject("crop${f.key}").get("frame")); assertEquals(3,body.length())
        }
    }

    @Test fun onlyAnExplicitFinalReadCanUnlockTheLastSubmission() = runBlocking {
        for (native in listOf(false,true)) for (qualified in listOf(false,true)) {
            val f = Fixture(false)
            val leads = (0..7).map { i -> Candidate(if (i == 7) f.url else
                f.url.newBuilder().addPathSegment("section$i").build(),"Section $i") }
            var calls = 0
            var reads = 0
            val web = object : MediaResearchWeb {
                override suspend fun search(t: MediaTarget, query: String, progress: () -> Unit) = leads.take(1)
                override suspend fun read(t: MediaTarget, url: HttpUrl, visit: (HttpUrl) -> Boolean, progress: () -> Unit): MediaReading {
                    assertEquals(leads[reads++].url,url); assertTrue(visit(url))
                    if (reads == 8 && qualified) return f.read()
                    return MediaReading(url,"Index",leads.drop(reads).take(1))
                }
            }
            val result = runCatching {
                MediaResearchAgent(f.target,web,{},{false},{}).run(if (native) leads.take(1) else emptyList(),native) { prompt,input,tools ->
                    val n = calls++
                    val data = JSONObject(input)
                    assertEquals(16-n,data.getInt("actionsLeft"))
                    assertEquals(n == 15,"submit_capability" in prompt)
                    val names = when (n) {
                        14 -> listOf("read_page")
                        15 -> listOf("submit_capability")
                        else -> listOf("search_web","read_page","list_links")
                    }
                    assertEquals(if (native) names else emptyList(), tools.map { it.name })
                    if (n < 15) JSONObject().put("action",if (n % 2 == 0) "read_page" else "list_links").put("id",n/2)
                    else f.submit(f.samples).apply { getJSONObject("evidence").put("model",7).put("size",7) }
                }
            }
            assertEquals(8,reads); assertEquals(if (qualified) 16 else 15,calls)
            if (qualified) assertTrue(result.getOrThrow().selectable)
            else assertEquals(app.daiyu.android.diagnostics.RuntimeDiagnostics.Code.LOOKUP_LIMIT,
                (result.exceptionOrNull() as MediaLookupFailure).code)
        }
    }

    @Test fun bilingualListsAllowDifferentKeysAndBulletLayouts() {
        val f = Fixture(false)
        val field = PublisherField("matrix${f.key}","string")
        for ((heading,label) in listOf("请求参数" to "可选值：384x576、576x384", "Request fields" to "Supported sizes: 384x576, 576x384")) {
            val body = """## ${f.mode} developer API reference for ${f.id}
                |## $heading
                |* variant: string
                |    * "${f.id}"
                |* ${field.path}: required string or null
                |    $label
                |    * "576x384"
                |    * "384x576"
                |* finish: integer
            """.trimMargin()
            val g = f.guide(body)
            assertEquals(2,g.pixelFieldHints(f.target).getJSONArray(field.path).length())
            g.checkFixedSizes(f.target,field,listOf("384x576","576x384"))
        }
    }

    @Test fun sharedEnumCustomAndNeighbourValuesNeverExtendAList() {
        val f = Fixture(false)
        for (extra in listOf("256x256","1248x848","432x432")) {
            val e = assertThrows(MediaLookupFailure::class.java) {
                MediaResearchProof.submit(f.target,f.submit(f.samples+extra),mapOf(0 to f.read())) { false }
            }
            assertEquals(MediaLookupFailure.SizeGap.PARTIAL,e.sizeGap)
        }
    }

    @Test fun shortSummaryCannotBypassAConflictingNestedEnum() {
        val f = Fixture(false)
        val short = f.doc.replace("optional string or \"dynamic\" or \"864x864\" or 4 more", "string")
            .replace("`\n\n  Choose `dynamic` (default) or a standard size such as `864x864`, `1152x768` or `768x1152`.",
                "`\n  Supported sizes: 864x864, 1152x768, 768x1152")
        assertTrue(short.contains("string`\n  Supported sizes:"))
        f.guide(short).checkFixedSizes(f.target,f.field,f.samples)
        for (bad in listOf(short.replace("    - `\"768x1152\"`", "    - `\"880x880\"`"),
            short.replace("- `engine: optional string`","Unrelated examples:"),
            short.replace("  - `string`", "  For a different variant:\n  - `string`"),
            short.replace("  - `string`", "  768x1152 is deprecated.\n  - `string`"))) {
            val g = f.guide(bad)
            assertFalse(g.pixelFieldHints(f.target).has(f.path))
            assertThrows(MediaLookupFailure::class.java) { g.checkFixedSizes(f.target,f.field,f.samples) }
        }
    }

    @Test fun ambiguousTruncatedOrUnscopedListsDoNotBecomeOptions() {
        val f = Fixture(true)
        val text = f.doc
        for (invalid in listOf(
            text.replace("Body Parameters","Usage notes"),
            text.replace("- `\"${f.id}\"`","- `\"${f.id}-other\"`"),
            text.replace("optional string or","optional integer or"),
            text.replace("Choose `dynamic`", "Only a different model may use `dynamic`"),
            text.replace("  Choose", "  For another model:\n  Choose"),
            text.replace("  - `string`", "  Unsupported for landscape\n  - `string`"),
            text.replace("    - `\"768x1152\"`", "    - `\"1152x768\"`"),
            text.replace("  - `string`", "  - `child: string`"),
            text.replace("    - `\"768x1152\"`", "      - `\"768x1152\"`"),
            text.replace("  - `string`", "  Allowed values: 864x864"),
            text.replace("- `preview", "- `${f.path}: string`\n- `preview"),
            text.substringBefore("- `preview"),
        )) {
            val g = f.guide(invalid)
            assertFalse(g.pixelFieldHints(f.target).has(f.path))
            assertThrows(MediaLookupFailure::class.java) { g.checkFixedSizes(f.target,f.field,f.samples) }
        }
    }
}
