package app.daiyu.android.model.generation

import app.daiyu.android.domain.*
import app.daiyu.android.model.ProviderRequestOptions
import app.daiyu.android.storage.ModelSettings
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MediaDocumentCatalogTest {
    private val settings = ModelSettings("https://api.openai.com/v1", "gpt-4.1", "offline-fixture", false,
        requestOptions = ProviderRequestOptions(openAiWebSearchEnabled = true, customBody = """{"temperature":0.75}"""))
    private val index = "https://aistudio.google.com/llms.txt"
    private val imageUrl = "https://aistudio.google.com/docs/image-generation.md"
    private val videoUrl = "https://aistudio.google.com/docs/veo.md"
    private val directory = "- [Images]($imageUrl): generation\n- [Videos]($videoUrl)"
    private val images = """
        ## Model selection
        Example (`gemini-7-flash-image`)
        ## Image generation (text-to-image) {#image}
        ## Image editing (text-and-image-to-image) {#edit}
        ### Aspect ratios and image size
        7 Flash Image
        | Aspect ratio | 1K resolution | 1K tokens |
        |---|---|---|
        | **1:1** | 1024x1024 | 100 |
        7 Flash Image Plus
        | Aspect ratio | 8K resolution | 8K tokens |
        |---|---|---|
        | **1:1** | 8192x8192 | 100 |
    """.trimIndent()
    private val videos = """
        ## Text to video generation
        ## Image to video generation
        ## Veo API parameters and specifications
        | Parameter | Veo 7 & Veo 7 Fast | Veo 7 Lite |
        | `image`: initial | image | n/a |
        | `prompt`: input | string | string |
        | `aspectRatio`: shape | `"16:9"` (default) | `"4:3"` |
        | `resolution`: size | `"720p"` (default), `"1080p"` (only supports 8s duration) | `"480p"` |
        | `durationSeconds`: seconds | `"4"`, `"8"` | `"6"` |
        ## Model versions
        `veo-7-generate-preview`
    """.trimIndent()
    private fun target(video: Boolean, image: Boolean) = MediaTarget(if (video) "google/veo-7-generate-preview" else
        "gemini-7-flash-image", "relay.example.org", "responses", video, image, "cache")
    private fun body(video: Boolean) = JSONObject().apply {
        val axes = JSONObject().put("ratios", JSONArray().put(if (video) "16:9" else "1:1"))
            .put("resolutions", JSONArray().put(if (video) "720p" else "1K"))
        if (video) axes.put("durations", JSONArray().put(4))
        put("parameters", axes).put("allow", JSONArray().put(JSONObject(axes.toString())))
    }
    private fun response(value: String) = GenerationHttpResponse(200, value.toByteArray(), "text/plain")

    @Test fun allModesReadDirectoryThenOnePageThenOneIsolatedExtraction() {
        for (video in listOf(false, true)) for (image in listOf(false, true)) {
            val t = target(video, image)
            val requests = mutableListOf<String>()
            val answer = JSONObject().put("type", "message").put("role", "assistant").put("content", JSONArray().put(
                JSONObject().put("type", "output_text").put("text", body(video).toString())))
            val evidence = runBlocking {
                MediaCapabilityLookup.query(settings, t.model, t.host, video, image, t.protocol, cacheKey = t.cacheKey,
                    http = GenerationHttp { req ->
                        assertEquals("GET", req.method); assertNull(req.body); assertEquals(setOf("Accept"), req.headers.keys)
                        requests.add(req.url)
                        response(when (req.url) { index -> directory; videoUrl -> videos; imageUrl -> images; else -> error("unexpected GET") })
                    }, createPort = { snapshot, prompt ->
                        assertFalse(snapshot.requestOptions.nativeSearchRequested)
                        assertTrue(mediaInputMode(video, image) in prompt); assertFalse("site:" in prompt)
                        assertEquals(!video, "禁止时长相关字段" in prompt)
                        ModelPort { object : ModelSession {
                            override fun cancel() = Unit
                            override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                                requests.add("extract"); sink(ModelEvent.ProtocolOutput(listOf(answer.toString())))
                            }
                        } }
                    })
            }
            val url = if (video) videoUrl else imageUrl
            assertEquals(listOf(index, url, "extract"), requests); assertEquals(url, evidence.source)
            assertNull(evidence.verifiedOnly()); assertNotNull(evidence.resolve(t, true)); assertNull(evidence.resolve(t, true))
        }
    }

    @Test fun noAmbiguousExternalOrWrongModeSourcesOrFallback() {
        for (dir in listOf("$directory\n$directory", directory.replace(imageUrl, "$imageUrl?x=1"),
            directory.replace("aistudio.google.com", "aistudio.google.com.invalid"), "- [Video]($videoUrl)")) {
            val requests = mutableListOf<String>()
            val result = runCatching { runBlocking {
                val t = target(false, true)
                MediaCapabilityLookup.query(settings, t.model, t.host, false, true, t.protocol,
                    http = GenerationHttp { requests.add(it.url); response(dir) },
                    createPort = { _, _ -> throw AssertionError("unexpected extraction") })
            } }
            assertTrue(result.exceptionOrNull() is MediaLookupFailure); assertEquals(listOf(index), requests)
        }
        val t = target(false, true)
        for (bad in listOf(images.replace("flash-image", "flash-image-lite"), images.replace("## Image editing", "## Other"))) {
            assertTrue(runCatching { MediaDocumentSections.read(MediaDocumentCatalog.GEMINI, t, bad) }.isFailure)
        }
        assertTrue(runCatching { MediaDocumentCatalog.forTarget(t.copy(model = "other/${t.model}")) }.isFailure)
    }

    @Test fun crossModelWrongDefaultsSizesAndInvalidPairsAreNotAdmitted() {
        val img = target(false, true); val v = target(true, false)
        val facts = MediaDocumentSections.read(MediaDocumentCatalog.GEMINI, img, images)
        assertFalse("8K" in facts.excerpt)
        assertFalse(facts.supports(JSONObject(body(false).toString().replace("1K", "8K")), img))
        assertFalse(facts.supports(body(false).put("defaults", JSONObject().put("ratio", "1:1")), img))
        assertFalse(facts.supports(body(false).apply { getJSONArray("allow").getJSONObject(0).put("size", "2048x2048") }, img))
        val movie = MediaDocumentSections.read(MediaDocumentCatalog.VEO, v, videos)
        assertFalse("480p" in movie.excerpt)
        val high = body(true).toString().replace("720p", "1080p")
        assertFalse(movie.supports(JSONObject(high), v)); assertTrue(movie.supports(JSONObject(high.replace("[4]", "[8]")), v))
    }

    @Test fun fixedPixelInventoryDoesNotInventRatiosAndRunwayBindsOneModelAndMode() {
        val t = target(false, false).copy(model = "openai/gpt-image-7")
        val page = "## Overview\n`gpt-image-7`\n## Generate Images\n### Size and quality options\n| Recommended sizes | `1024x1024` |"
        val f = MediaDocumentSections.read(MediaDocumentCatalog.forTarget(t), t, page)
        assertTrue(f.supports(JSONObject("""{"parameters":{"resolutions":["1024x1024"]}}"""), t))
        assertFalse(f.supports(body(false), t))
        val run = target(true, true).copy(model = "runway/gen7.5")
        val doc = "#### POST /v1/image_to_video - model `gen7.5`\n- `ratio` (string, required) - one of `1280:720`, `720:1280`.\n- `duration` (integer, required) - 2-10."
        val rf = MediaDocumentSections.read(MediaDocumentCatalog.RUNWAY, run, doc)
        val selection = body(true).toString().replace("16:9", "1280:720").replace("720p", "1280x720")
        assertTrue(rf.supports(JSONObject(selection), run))
        // The geometry validator rejects a swapped orientation before document lookup.
        assertThrows(IllegalArgumentException::class.java) {
            rf.supports(JSONObject(selection.replace("1280x720", "720x1280")), run)
        }
        // Same shape but not the documented size for this ratio. Both axes exist independently.
        val twoSizes = MediaDocumentSections.read(MediaDocumentCatalog.RUNWAY, run,
            doc.replace("`720:1280`", "`1920:1080`"))
        assertFalse(twoSizes.supports(JSONObject(selection.replace("1280x720", "1920x1080")), run))
        assertTrue(runCatching { MediaDocumentSections.read(MediaDocumentCatalog.RUNWAY, run.copy(hasImage = false), doc) }.isFailure)
    }

    @Test fun noModelRequestForUnknownPublisherWrongVersionOrMissingModeConfiguration() {
        val edit = "https://docs.grok.com/developers/model-capabilities/images/editing.md"
        val cases = listOf(
            Triple("unknown/image-7", emptyList<String>(), ""),
            Triple("google/gemini-7-flash-image-lite", listOf(index, imageUrl), images),
            Triple("xai/grok-imagine-image-7", listOf("https://docs.grok.com/llms.txt", edit),
                "# Image editing\n`grok-imagine-image-7`\n## Related\nSee text-to-image settings")
        )
        for ((model, expected, page) in cases) {
            val seen = mutableListOf<String>()
            val failure = assertThrows(MediaLookupFailure::class.java) {
                runBlocking {
                    MediaCapabilityLookup.query(settings, model, "relay.example.org", false, true, "responses",
                        http = GenerationHttp { request ->
                            seen.add(request.url)
                            response(if (seen.size == 1) "- [Guide](${expected.last()})" else page)
                        }, createPort = { _, _ -> throw AssertionError("unexpected model request") })
                }
            }
            assertEquals(app.daiyu.android.diagnostics.RuntimeDiagnostics.Code.LOOKUP_DOCUMENT, failure.code)
            assertEquals(expected, seen)
        }
    }
}
