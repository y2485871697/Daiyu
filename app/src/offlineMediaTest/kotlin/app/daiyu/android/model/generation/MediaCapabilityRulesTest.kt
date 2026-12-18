package app.daiyu.android.model.generation

import app.daiyu.android.domain.*
import app.daiyu.android.model.ProviderRequestOptions
import app.daiyu.android.storage.ModelSettings
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class MediaCapabilityRulesTest {
    private val source = "https://docs.example.org/models/prism-8"
    private val target = MediaTarget("vendor/prism-8", "relay.example.org", "responses", true, false, "fixture")
    private val all = """{"ratios":["1:1","3:2"],"resolutions":["720p","1080p"],"durationRange":{"min":2,"max":10,"step":2}}"""
    private val short = """{"ratios":["1:1"],"resolutions":["1080p"],"durations":[2,4]}"""
    private val long = """{"ratios":["3:2"],"resolutions":["720p"],"durationRange":{"min":4,"max":10,"step":2}}"""
    private fun answer(axes: String, groups: String? = null) =
        """{"source":"$source","parameters":$axes${groups?.let { ",\"allow\":[$it]" }.orEmpty()}}"""

    @Test fun rangesAndDiscreteRestrictionsWorkInAnySelectionOrder() {
        val caps = MediaCapabilities.parse(answer(all, "$short,$long"), target)
        assertEquals(listOf(2, 4, 6, 8, 10), caps.parameters.durations)
        assertTrue(caps.available(null, "1080p", 4))
        assertFalse(caps.available(null, "1080p", 6))
        assertFalse(caps.available("3:2", null, 2))
        assertFalse(caps.available("1:1", "720p", null))
        assertNull(caps.choice("3:2", "720p", null))
        assertNull(caps.choice(null, "720p", 10))
        assertNull(caps.choice("3:2", "720p", 5))
        assertTrue(MediaOption("3:2", "720p", 10) in caps)
        assertFalse(MediaOption("3:2", "1080p", 4) in caps)
        assertEquals(caps, MediaCapabilities.parse(caps.encode(), target))
    }

    @Test fun inventoryAndDefaultsNeverAuthorizeOrExtendAGroup() {
        val raw = JSONObject(answer(all)).put("defaults", JSONObject().put("ratio", "1:1")
            .put("resolution", "720p").put("duration", 4))
        val caps = MediaCapabilities.parse(raw.toString(), target)
        assertEquals("1:1 · 720p · 4 秒", caps.defaultHint)
        assertEquals(0, caps.groupCount)
        assertNull(caps.choice("1:1", "720p", 4))
        assertFalse(caps.available(null, null, null))
        assertNull(MediaCapabilities.parse(caps.encode(), target).choice("1:1", "720p", 4))
        val partial = MediaCapabilities.parse(answer("""{"durations":[5,9]}"""), target)
        assertEquals(listOf(5, 9), partial.parameters.durations)
        assertTrue(partial.parameters.ratios.isEmpty())
        assertFalse(partial.available(null, null, 5))
        raw.getJSONObject("defaults").put("duration", 9)
        assertTrue(runCatching { MediaCapabilities.parse(raw.toString(), target) }.isFailure)
    }

    @Test fun compactRuleDoesNotNeed405RowsOrAnyHardCodedFallback() {
        val axes = """{"ratios":["1:1","16:9","9:16","4:3","3:4","3:2","2:3","21:9","5:2"],"resolutions":["480p","720p","1080p"],"durationRange":{"min":1,"max":15,"step":1}}"""
        val guide = "https://docs.grok.com/developers/model-capabilities/video/generation"
        val known = target.copy(model = "grok-imagine-video-1.5")
        val raw = answer(axes, axes).replace(source, guide)
        for (model in listOf(known, target)) {
            val caps = MediaCapabilities.parse(raw, model)
            assertTrue(caps.encode().length < 1024)
            assertEquals(1, caps.groupCount)
            assertTrue(caps.options.isEmpty())
            assertEquals(405, caps.parameters.ratios.sumOf { r -> caps.parameters.resolutions.sumOf { res ->
                (1..15).count { d -> caps.choice(r, res, d) != null }
            } })
            assertEquals(caps, MediaCapabilities.parse(caps.encode(), model))
        }
        val updated = MediaCapabilities.parse(raw.replace(":15", ":16"), known)
        assertNotNull(updated.choice("16:9", "720p", 16))
        assertNull(updated.choice("16:9", "720p", 17))
        assertTrue(runCatching { MediaCapabilities.parse(raw.replace(guide, source), known) }.isFailure)
        assertEquals(0, MediaCapabilities.parse(answer(axes).replace(source, guide), known).groupCount)
    }

    @Test fun invalidRulesAreRejectedAsAWhole() {
        val valid = answer(all, short)
        listOf(answer(all, "$short,$short"), answer(all, "$short,$all"), answer(all, "{}"),
            answer(all, short.replace("1080p", "4K")), answer(all, short.replace("2,4", "2,3")),
            answer(all, short.replace("2,4", "2,2")), answer(all, short.replace("2,4", "2.5")),
            answer(all, short.replace("2,4", "\"2\"")), answer(all, short.replace("2,4", "null")),
            answer(all, short.replace("1:1", "跟随原图")), answer(all, """{"ratios":["1:1"]}"""),
            valid.replace(":10,", ":11,"), valid.replace(":10,", ":122,"), valid.replace("\"step\":2", "\"step\":0"),
            valid.replace("\"step\":2", "\"step\":2,\"step\":2"), valid.replace("\"step\":2", "\"extra\":2"),
            valid.replace("\"durationRange\"", "\"durations\":[2],\"durationRange\""),
            valid.replace("\"allow\"", "\"options\":[],\"allow\""), valid.replace("720p", "720p; injected"),
            answer("{}"), answer(all, ""), answer(all, short.replace("\"ratios\"", "\"extra\":true,\"ratios\""))
        ).forEach { raw -> assertTrue(raw, runCatching { MediaCapabilities.parse(raw, target) }.isFailure) }
        assertTrue(runCatching { MediaCapabilities.parse(valid, target.copy(video = false)) }.isFailure)
    }

    @Test fun fixedSizesMustBeTheOnlyImageAxisAndNeverFillGapsInRules() {
        val img = target.copy(video = false)
        val pixel = """{"resolutions":["1200x900"]}"""
        val caps = MediaCapabilities.parse(answer(pixel), img)
        assertEquals(MediaOption("4:3", "1200x900", size = "1200x900"), caps.choice(null, "1200x900", null))
        for (partial in listOf(pixel.replace("1200x900", "2K"),
                """{"resolutions":["1200x900","2K"]}""",
                """{"ratios":["4:3"],"resolutions":["1200x900"]}""")) {
            val restricted = MediaCapabilities.parse(answer(partial), img)
            assertTrue(restricted.viewOnly); assertFalse(restricted.available(null, null, null))
            assertNull(restricted.choice(null, "1200x900", null))
        }
        val inventory = """{"ratios":["4:3"],"resolutions":["1200x900","1600x1200"]}"""
        val allowed = """{"ratios":["4:3"],"resolutions":["1200x900"]}"""
        val limited = MediaCapabilities.parse(answer(inventory, allowed), img)
        assertNull(limited.choice("4:3", "1600x1200", null)); assertNull(limited.choice(null, "1200x900", null))
        assertNotNull(limited.choice("4:3", "1200x900", null))
        val movie = MediaCapabilities.parse(answer(pixel), target)
        assertTrue(movie.viewOnly); assertFalse(movie.available(null, null, null))
        assertNull(movie.choice(null, "1200x900", null))
    }

    @Test fun fixedPixelsAndInputFollowingDoNotMix() {
        val image = target.copy(video = false, hasImage = true)
        val fixed = """{"ratios":["3:2"],"resolutions":["2K"]}"""
        val sized = JSONObject(fixed).put("size", "1536x1024").toString()
        val caps = MediaCapabilities.parse(answer(fixed, sized), image)
        assertEquals(MediaOption("3:2", "2K", size = "1536x1024"), caps.choice("3:2", "2K", null))
        assertNull(caps.choice("3:2", "2K", 1))
        val follow = fixed.replace("3:2", "跟随原图")
        assertNotNull(MediaCapabilities.parse(answer(follow, follow), image).choice("跟随原图", "2K", null))
        assertTrue(runCatching { MediaCapabilities.parse(answer(follow, follow), image.copy(hasImage = false)) }.isFailure)
        assertTrue(runCatching { MediaCapabilities.parse(answer(follow, sized.replace("3:2", "跟随原图")), image) }.isFailure)
        assertTrue(runCatching { MediaCapabilities.parse(answer(fixed, sized.replace("1536", "1024")), image) }.isFailure)
    }

    @Test fun oneReceiptFourModesSourceAndChoiceRemainSeparate() {
        val settings = ModelSettings("https://api.openai.com/v1", "gpt-4.1", "synthetic-key", false,
            requestOptions = ProviderRequestOptions(openAiWebSearchEnabled = true, voiceTextOnly = true, lookupSources = true))
        for (video in listOf(true, false)) for (image in listOf(true, false)) {
            val t = target.copy(video = video, hasImage = image)
            val r = if (image) MediaOption.FOLLOW_IMAGE else "5:4"
            val axes = JSONObject().put("ratios", JSONArray().put(r)).put("resolutions", JSONArray().put("2K"))
            if (video) axes.put("durationRange", JSONObject().put("min", 1).put("max", 9).put("step", 2))
            val title = "Prism-8 API"
            val ref = JSONObject().put("domain", "docs.example.org").put("title", title)
            val doc = JSONObject().put("source", ref).put("parameters", axes).put("allow", JSONArray().put(axes))
            val link = JSONObject().put("type", "url_citation").put("url", source).put("title", title)
            var requests = 0
            fun read() = runBlocking {
                val session = object : ModelSession {
                    override fun cancel() = Unit
                    override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                        requests++
                        val part = JSONObject().put("type", "output_text").put("text", doc.toString()).put("annotations", JSONArray().put(link))
                        sink(ModelEvent.NativeSearch("s", NativeSearchPhase.COMPLETED))
                        sink(ModelEvent.ProtocolOutput(listOf(
                            """{"type":"web_search_call","id":"s","status":"completed","action":{"type":"search"}}""",
                            JSONObject().put("type", "message").put("content", JSONArray().put(part)).toString())))
                    }
                }
                MediaCapabilityLookup.readResult(session, settings.requestSnapshot(), t.host, t.model, video, settings,
                    image, protocol = t.protocol, cacheKey = t.cacheKey) {}
            }
            val prompt = MediaCapabilityLookup.instructions(video, image)
            assertTrue("parameters" in prompt && "allow" in prompt && "defaults" in prompt && t.host !in prompt)
            val result = read()
            assertNull(result.verifiedOnly())
            val caps = requireNotNull(result.resolve(t, true))
            assertNull(result.resolve(t, true))
            assertEquals(source, caps.source)
            assertFalse(title in caps.encode())
            assertNull(caps.choice(null, null, null))
            assertNotNull(caps.choice(r, "2K", if (video) 7 else null))
            assertEquals(1, requests)
            val rejected = read()
            assertNull(rejected.resolve(t, false)); assertNull(rejected.resolve(t, true))
            assertEquals(2, requests)
            ref.put("title", "Other")
            assertTrue(runCatching { read() }.isFailure)
            assertEquals(3, requests)
        }
    }
}
