package app.daiyu.android.model.generation

import app.daiyu.android.domain.*
import app.daiyu.android.model.ProviderProtocol
import app.daiyu.android.model.StreamingMedia
import app.daiyu.android.model.catalog.CatalogOutput
import app.daiyu.android.storage.ConversationModelBinding
import app.daiyu.android.storage.ModelSettings
import java.nio.file.Files
import java.security.MessageDigest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** The application interceptor always returns a fixture. No client proceeds to DNS or a server. */
class StVideoFlowTest {
    private val connection = ModelSettings("https://api.123336.xyz/v1/", "happywan", "fixture-only", false,
        generationOutput = CatalogOutput.VIDEO)
    private val binding = ConversationModelBinding("slot", "local-model")
    private val option = MediaOption("16:9", "480p", 5)
    private val prompt = "一只纸船"
    private val user = Message(MessageId("u"), ConversationId("c"), RunId("r"), "user",
        listOf(MessageBlock.Text("t", prompt)), RunStatus.COMPLETED)
    private val mp4 = "0000ftypisom-sample"
    private val job = """{"id":"task_v","status":"queued"}"""
    private val done = """{"id":"task_v","status":"completed","video_url":"https://other.example/video"}"""
    private val bytes = "image data".toByteArray()
    private fun pic() = StVideoApi.Picture("image/png", StreamingMedia(bytes.size.toLong(),
        MessageDigest.getInstance("SHA-256").digest(bytes).toHexString(), { bytes.inputStream() }))
    private class Fixture(val reply: (Int, Request, String) -> String) {
        val requests = mutableListOf<String>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val r = chain.request()
            assertEquals(listOf("Bearer fixture-only"), r.headers("Authorization"))
            assertTrue(r.url.host in setOf("api.123336.xyz", "v1.123336.xyz"))
            assertNull(r.url.query)
            val buffer = Buffer()
            r.body?.let { check(it.isOneShot()); it.writeTo(buffer) }
            requests.add(r.method + " " + r.url.encodedPath)
            val result = reply(requests.size, r, buffer.readUtf8())
            val mime = if (r.url.encodedPath.endsWith("/content")) "video/mp4" else "application/json"
            Response.Builder().request(r).protocol(Protocol.HTTP_1_1).message("fixture")
                .code(if (result == "503") 503 else 200).body(result.toResponseBody(mime.toMediaType())).build()
        }.build()
    }
    private fun permit(s: ModelSettings = connection, image: Boolean = false, choice: MediaOption = option): MediaWireSend {
        val target = requireNotNull(MediaTarget.from("slot", s, image))
        return MediaWirePlan.resolve(target, choice, s, null).newSend(s)
    }
    private fun rejected(block: () -> Unit) { assertTrue(runCatching(block).isFailure) }

    @Test fun unifiedTextRouteForEveryManualIdAndBothChatSettings() {
        for (id in listOf("happywan", "kling-4.5-preview", "seedance-2.5", StVideoApi.H3)) {
            for (protocol in listOf(ProviderProtocol.RESPONSES, ProviderProtocol.CHAT_COMPLETIONS)) {
                val s = connection.copy(model = id, protocol = protocol, endpoint = if (protocol == ProviderProtocol.RESPONSES)
                    "https://api.123336.xyz" else "https://v1.123336.xyz/v1")
                val f = Fixture { _, r, raw ->
                    assertEquals(if (protocol == ProviderProtocol.RESPONSES) "api.123336.xyz" else "v1.123336.xyz", r.url.host)
                    val obj = JSONObject(raw)
                    assertEquals(setOf("model", "prompt", "seconds", "resolution", "ratio"), obj.keys().asSequence().toSet())
                    assertEquals(id, obj.get("model")); assertEquals(prompt, obj.get("prompt"))
                    assertEquals(5, obj.get("seconds")); assertEquals("480p", obj.get("resolution"))
                    assertEquals("16:9", obj.get("ratio")); job
                }
                val api = StVideoApi(s, calls = f.client)
                assertEquals("task_v", api.submit(prompt, emptyList(), permit(s).stOption(s, false)))
                rejected { api.submit(prompt, emptyList(), option) }
                assertEquals(listOf("POST /v1/videos"), f.requests)
            }
        }
    }
    @Test fun stationNotAnAllowListAndDoesNotChangeUnrelatedServices() {
        val s = connection.copy(model = "【渠道一】future-1-0.8元/每次")
        val t = requireNotNull(MediaTarget.from("slot", s, false))
        fun field(value: Any) = JSONObject().put("type", "enum").put("enum", org.json.JSONArray().put(value))
        val fields = requireNotNull(RegistryFields.read(mapOf("duration" to field("5s"),
            "aspect_ratio" to field("16:9"), "resolution" to field("480p")), true))
        val wire = MediaRegistryWire(fields, null)
        val plan = MediaWirePlan.resolve(t, option, s, null, wire)
        val f = Fixture { _, _, raw -> assertEquals(s.model, JSONObject(raw).get("model")); job }
        StVideoApi(s, calls = f.client).submit(prompt, emptyList(), plan.newSend(s).stOption(s, false))
        assertEquals(listOf("POST /v1/videos"), f.requests)
        for (host in listOf("https://api.123336.xyz.other.org/v1", "https://other.example/v1", "https://api.123336.xyz/other")) {
            val other = s.copy(endpoint = host)
            assertFalse(StVideoSpec.applies(other)); rejected { StVideoApi(other, calls = f.client) }
            val target = requireNotNull(MediaTarget.from("slot", other, false))
            val normal = MediaWirePlan.resolve(target, option, other, null, wire).newSend(other)
            rejected { normal.stOption(other, false) }
            val body = JSONObject().put("model", s.model).put("input",org.json.JSONArray().put(
                JSONObject().put("role","user").put("content", option.instruction)))
            normal.apply(other, body); assertEquals("5s", body.get("duration")); assertFalse(body.has("seconds"))
        }
        rejected { permit(s) }
        rejected { permit(connection.copy(requestOptions = connection.requestOptions.copy(customBody = "{\"size\":\"1x1\"}"))) }
    }
    @Test fun h3UploadsOncePerOriginalAndUsesOnlyGenerationId() {
        val s = connection.copy(model = StVideoApi.H3)
        val f = Fixture { n, _, raw ->
            if (n <= 2) {
                assertTrue("name=\"kind\"" in raw && "name=\"file\"" in raw && "image data" in raw)
                """{"code":0,"data":{"ref":"task_image$n"}}"""
            } else {
                val obj = JSONObject(raw)
                assertEquals(listOf("task_image1","task_image2"), List(2) { obj.getJSONArray("images").getString(it) })
                assertFalse("image data" in raw); job
            }
        }
        val api = StVideoApi(s, calls = f.client)
        assertEquals("task_v", api.submit(prompt, listOf(pic(),pic()), option))
        assertEquals(listOf("POST /v1/h3/uploads", "POST /v1/h3/uploads", "POST /v1/videos"), f.requests)
        val template = MediaOption("9:16", "模板固定", 30)
        assertFalse(StVideoSpec.parameters(s.model, false, template).has("resolution"))
        rejected { permit(s, false, template.copy(duration = 25)) }
        rejected { permit(s, false, template.copy(resolution = "480p")) }
        val bad = Fixture { _, _, _ -> """{"code":0,"data":{"ref":"../wrong"}}""" }
        rejected { StVideoApi(s, calls = bad.client).submit(prompt, listOf(pic()), option) }
        assertEquals(listOf("POST /v1/h3/uploads"), bad.requests)
    }
    @Test fun otherImageRoutesPreserveOriginalsNoMixedModes() {
        for (model in listOf("happywan", "seedance-2.5", "kling-4.5-preview")) {
            val s = connection.copy(model = model)
            val kling = model.startsWith("kling")
            val chosen = if (kling) option.copy(ratio = MediaOption.FOLLOW_IMAGE) else option
            val f = Fixture { _, r, raw ->
                assertTrue(r.body?.contentType().toString().startsWith("multipart/form-data"))
                assertTrue("image data" in raw && "name=\"seconds\"" in raw)
                assertEquals(kling, "name=\"first_frame\"" in raw)
                assertEquals(kling, "name=\"last_frame\"" in raw)
                assertEquals(!kling, "name=\"reference_image\"" in raw)
                assertEquals(!kling, "name=\"ratio\"" in raw); job
            }
            StVideoApi(s, calls = f.client).submit(prompt, List(if (kling) 2 else 1) { pic() },
                permit(s, true, chosen).stOption(s, true))
            assertEquals(listOf("POST /v1/videos"), f.requests)
            if (kling) {
                rejected { permit(s, true) }; rejected { permit(s, true, chosen.copy(resolution = "720p")) }
            }
        }
    }
    @Test fun portPersistsBeforePollingResumesWithoutPostingAndDownloadsWithAuth() {
        val dir = Files.createTempDirectory("video-fixture").toFile()
        try {
            val task = StVideoTask(dir, "turn")
            val f = Fixture { n, _, body -> when (n) {
                1 -> { assertEquals(prompt, JSONObject(body).getString("prompt")); job }
                2 -> { assertEquals("task_v", task.read()?.id); "503" }
                3 -> """{"id":"task_v","status":"in_progress","progress":0}"""
                4 -> done
                5 -> mp4
                else -> error("unexpected request")
            } }
            fun port() = StChatVideo(connection, binding, "turn", StVideoTask(dir, "turn"), permit(), user, emptyList(),
                StVideoApi(connection, calls = f.client), pause = {})
            val initial = port()
            val events = mutableListOf<ModelEvent>()
            initial.open(listOf(user)).next(emptyList()) { events.add(it) }
            assertTrue((events.last() as ModelEvent.TextFinal).text.contains("暂停"))
            rejected { initial.open(listOf(user)).next(emptyList()) {} }
            val receipt = requireNotNull(task.read())
            rejected { receipt.verify(connection.copy(apiKey = "different")) }
            assertNull(StVideoTask(dir, "unrelated").read())
            port().open(listOf(user)).next(emptyList()) { events.add(it) }
            assertEquals("completed", task.read()?.status)
            assertFalse(events.toString().contains("task_v"))
            val file = dir.resolve("result.mp4")
            StVideoApi(connection, calls = f.client).download(receipt.id, file)
            assertEquals(mp4, file.readText())
            assertEquals(listOf("POST /v1/videos") + List(3) { "GET /v1/videos/task_v" } + "GET /v1/videos/task_v/content", f.requests)
            val data = dir.resolve("chat-video-tasks-v1").listFiles()!!.single().readText()
            assertFalse("fixture-only" in data || prompt in data || "https:" in data)
        } finally { dir.deleteRecursively() }
    }
    @Test fun noRepostOnAmbiguousSubmitAndNoFollowUpOnInvalidResponses() {
        for (response in listOf("503", "{}", """{"id":"task_../oops"}""")) {
            val f = Fixture { _, _, _ -> response }
            val api = StVideoApi(connection, calls = f.client)
            repeat(2) { rejected { api.submit(prompt, emptyList(), option) } }
            assertEquals(listOf("POST /v1/videos"), f.requests)
        }
        val f = Fixture { n, _, _ -> when(n) {
            1 -> """{"id":"task_other","status":"completed"}"""
            2 -> """{"id":"task_v","status":"mystery"}"""
            3 -> """{"id":"task_v","status":"failed"}"""
            else -> "<html>not a video</html>"
        } }
        val api = StVideoApi(connection, calls = f.client)
        rejected { api.query("task_a/b") }; repeat(2) { rejected { api.query("task_v") } }
        assertEquals("failed", api.query("task_v").status)
        val file = Files.createTempFile("bad", ".mp4").toFile()
        try { rejected { api.download("task_v", file) } } finally { file.delete() }
        api.cancel(); rejected { api.query("task_v") }; assertEquals(4, f.requests.size)
    }
}
