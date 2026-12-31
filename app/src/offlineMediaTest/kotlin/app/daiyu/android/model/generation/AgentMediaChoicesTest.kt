package app.daiyu.android.model.generation

import app.daiyu.android.storage.ModelSettings
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AgentMediaChoicesTest {
    private val connection = ModelSettings("https://api.123336.xyz/v1/", StVideoApi.H3, "fixture", false)
    private val base = "https://api.123336.xyz/v1"
    private val picture = GenerationInput(byteArrayOf(1), "image/png")
    private val assets = object : GenerationAssets {
        override fun inspect(kind: GenerationKind, bytes: ByteArray, declaredMime: String) = GenerationMediaInfo(declaredMime, 16, 16)
        override fun commit(identity: GenerationIdentity, outputIndex: Int, kind: GenerationKind, bytes: ByteArray,
            info: GenerationMediaInfo) = error("not expected")
    }
    private fun options(ratio: String = "16:9", tier: String = "480p", seconds: Int = 5) =
        JSONObject().put("aspect_ratio", ratio).put("resolution", tier).put("duration", seconds)
    private fun resolve(model: String, image: Boolean = true) = AgentMediaChoices.resolve("test",
        connection.copy(model = model), true, image) { error("manual models do not fetch metadata") }
    private fun plan(model: String, count: Int, values: JSONObject): GenerationRequestPlan {
        val menu = resolve(model, count > 0)
        val station = requireNotNull(menu.station(connection.copy(model = model), values))
        val request = GenerationRequest(GenerationIdentity("op", "item"), GenerationProtocol.OPENAI_VIDEO_JSON,
            "$base/videos", "fixture", model, "test", List(count) { picture }, parameters = menu.parameters(values))
        return GenerationRequestPlan.station(request, station.settings, station.option, assets)
    }
    @Test fun onlyDeclaredValuesAndActualInputModeAreAccepted() {
        val menu = resolve(StVideoApi.H3)
        assertEquals(3, menu.describe().getJSONArray("groups").length())
        assertEquals(8, menu.maxInputs)
        assertFalse(menu.describe().toString().contains("fixture"))
        assertFalse(menu.matches("test", connection, true, false))
        assertFalse(menu.matches("test", connection.copy(model = "happywan"), true, true))
        for (invalid in listOf(options(seconds = 9), options(seconds = 19), options().put("model", "other"),
            options().put("duration", 5.1), options().put("endpoint", "ignored"), options(tier = "720p"))) {
            assertTrue(runCatching { menu.parameters(invalid) }.isFailure)
        }
        val conflict = connection.copy(requestOptions = connection.requestOptions.copy(customBody = """{"model":"other"}"""))
        assertTrue(runCatching { AgentMediaChoices.resolve("test", conflict, true, true) { error("no lookup") } }.exceptionOrNull() is MediaConfigurationConflict)
        assertTrue(runCatching { plan(StVideoApi.H3, 9, options()) }.isFailure)
        assertTrue(runCatching { plan("happywan", 2, options()) }.isFailure)
        assertTrue(runCatching { plan("kling-4.5-preview", 1, options()) }.isFailure)
    }
    @Test fun stationPreservesOrderedFramesAndExactWireFields() {
        val kling = plan("kling-4.5-preview", 2, options(MediaOption.FOLLOW_IMAGE))
        val raw = kling.body.toString(Charsets.UTF_8)
        assertTrue(raw.contains("name=\"first_frame\"")); assertTrue(raw.contains("name=\"last_frame\""))
        assertFalse(raw.contains("name=\"ratio\""))
        for (model in listOf("happywan", "seedance-2.5")) {
            assertTrue(plan(model, 1, options()).body.toString(Charsets.UTF_8).contains("name=\"reference_image\""))
            assertEquals(model, JSONObject(plan(model, 0, options()).body.toString(Charsets.UTF_8)).getString("model"))
        }
        val template = plan(StVideoApi.H3, 0, options(tier = "模板固定", seconds = 20))
        assertFalse(JSONObject(template.body.toString(Charsets.UTF_8)).has("resolution"))
    }
    @Test fun uploadsAndSingleSubmissionShareOneReservationAndUseOnlyAuthenticatedOriginalContent() {
        val plan = plan(StVideoApi.H3, 2, options(tier = "不指定", seconds = 9))
        val calls = mutableListOf<String>()
        var reserved = false
        var saved: Submission? = null
        val store = object : GenerationAttemptStore {
            override fun reserve(attempt: GenerationAttempt): GenerationReservation {
                if (reserved) return GenerationReservation.Existing(attempt.fingerprint, saved)
                reserved = true
                return GenerationReservation.Started
            }
            override fun finish(attempt: GenerationAttempt, submission: Submission) { saved = submission }
        }
        val station = requireNotNull(resolve(StVideoApi.H3).station(connection, options()))
        assertFalse(station.permitsContent("https://v1.123336.xyz/v1/videos/task_a/content"))
        assertFalse(station.permitsContent("$base/videos/task_a/content?redirect=1"))
        val client = VideoGenerationClient(GenerationIo(assets, store, station::permitsContent, GenerationHttp { request ->
            assertTrue(reserved); assertEquals("Bearer fixture", request.headers["Authorization"])
            calls.add(request.method + " " + request.url.removePrefix(base))
            val data = when (calls.size) {
                1, 2 -> """{"code":0,"data":{"ref":"task_upload${calls.size}"}}"""
                3 -> {
                    val json = JSONObject(request.body!!.toString(Charsets.UTF_8))
                    assertEquals("task_upload1", json.getJSONArray("images").getString(0))
                    assertEquals("task_upload2", json.getJSONArray("images").getString(1))
                    assertFalse(json.has("resolution"))
                    """{"id":"task_a"}"""
                }
                4 -> """{"id":"task_a","status":"completed","video_url":"https://untrusted.invalid"}"""
                else -> "0000ftypisom-sample"
            }
            GenerationHttpResponse(200, data.toByteArray(), if (calls.size == 5) "video/mp4" else "application/json")
        }))
        val pending = client.submit(plan) as Submission.Pending
        assertEquals(pending, saved); assertEquals(pending, client.submit(plan))
        assertTrue(client.poll(plan, pending.handle) is Submission.Completed)
        assertEquals(listOf("POST /h3/uploads", "POST /h3/uploads", "POST /videos", "GET /videos/task_a", "GET /videos/task_a/content"), calls)
    }
    @Test fun sharedRegistryCoversAllFourModesWithoutEndpointOrModelSubstitution() {
        for (video in listOf(false, true)) for (image in listOf(false, true)) {
            val mode = (if (image) "image" else "text") + (if (video) "-to-video" else "-to-image")
            val raw = """{"version":1,"model_count":1,"live_model_count":1,"deprecated_model_count":0,"models":[
                {"endpoint_id":"test/model","category":"$mode","inputs":[
                {"name":"aspect_ratio","type":"enum","enum":["16:9"]},
                {"name":"resolution","type":"enum","enum":["480p"]},
                {"name":"duration","type":"enum","enum":[5]}]}]}"""
            val saved = connection.copy(endpoint = "https://other.example/v1", model = "test/model")
            val menu = AgentMediaChoices.resolve("id", saved, video, image) { MediaRegistryIndex.parse(raw) }
            assertEquals(mode.replace('-', '_'), menu.describe().getString("mode"))
            val values = options().apply { if (!video) remove("duration") }
            assertNull(menu.station(saved, values))
            assertEquals("16:9", menu.parameters(values)["aspect_ratio"])
        }
    }
}
