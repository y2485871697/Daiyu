package app.daiyu.android.model.generation

import app.daiyu.android.GeneratedVideoLink
import app.daiyu.android.domain.*
import app.daiyu.android.model.*
import app.daiyu.android.model.sessiongateway.SessionGatewayContext
import app.daiyu.android.storage.ModelSettings
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.URL
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ArkChatTest {
    private val base = "https://ark.cn-beijing.volces.com"
    private val image = ModelSettings("$base/api/coding/v3", "doubao-seedream-4-0-260415", "fixture", false)
    private val video = image.copy(model = "doubao-seedance-2-5-260628")
    private val noProbe = GenerationHttp { error("unexpected schema probe") }
    private val size = MediaOption("16:9", "2K", size = "2848x1600")
    private val clip = MediaOption("16:9", "720p", 6)
    private val user = Message(MessageId("m"), ConversationId("c"), RunId("r"), "user",
        listOf(MessageBlock.Text("t", "test")), RunStatus.COMPLETED)
    private fun target(settings: ModelSettings, ref: Boolean) = requireNotNull(MediaTarget.from("slot", settings, ref))

    @Test fun verifiedTablesSeparateVersionsModesAndPixelPairsWithoutModel() = runBlocking {
        val list = ArkParameters.IMAGE.substringBeforeLast('/') + "/model-list.md"
        val http = GenerationHttp { req ->
            assertEquals("GET", req.method); assertNull(req.body); assertEquals(setOf("Accept"), req.headers.keys)
            val text = when (req.url) {
                "https://ark.volcengine.com/llms.txt" -> listOf(list, ArkParameters.IMAGE, ArkParameters.VIDEO).joinToString("\n") { "- [x]($it): index" }
                list -> "|[${image.model}](x) |\n|[${video.model}](y) |"
                ArkParameters.IMAGE -> """`POST $base/api/v3/images/generations`
                    |* **Seedream-4.0**
                    |  * 文生图、单图生图
                    |## 鉴权
                    |**image** `string / string[]`
                    |**size** `string`
                    |**Seedream-4.0**
                    |`2K`
                    || 分辨率 | 宽高比 | 宽高像素值 |
                    || --- | --- | --- |
                    || 2K | 1:1 | 2048x2048 |
                    || | 16:9 | 2848x1600 |""".trimMargin()
                ArkParameters.VIDEO -> """`POST $base/api/v3/contents/generations/tasks`
                    |* **Doubao-Seedance-2.5 系列**
                    |  * 文生视频、图生视频-首帧
                    |**参数传入方式说明**
                    |**resolution** `string`
                    |* **Seedance-2.5**：可选值 `720p`、`4k`
                    |* **Seedance-2.5-flash**：可选值 `480p`
                    |**ratio** `string`
                    |* 可选值：`16:9`、`adaptive`
                    |首帧 / 首尾帧生视频任务仅支持配置`ratio`为 `adaptive`
                    |**duration** `integer`
                    |* **Seedance-2.6、Seedance-2.5 系列**：取值范围 `[4, 30]`""".trimMargin()
                else -> error("unexpected URL")
            }
            GenerationHttpResponse(200, text.toByteArray(), "text/markdown")
        }
        for (ref in listOf(true, false)) for (model in listOf(image, video)) {
            val t = target(model, ref)
            val evidence = ArkParameters.load(t, http)
            assertNull(evidence.verifiedOnly())
            val caps = MediaCapabilities.parse(requireNotNull(evidence.resolve(t, true)).encode(), t)
            if (t.video) {
                assertEquals(!ref, clip in caps)
                assertEquals(ref, MediaOption(MediaOption.FOLLOW_IMAGE, "4K", 30) in caps)
                assertFalse(clip.copy(duration = 3) in caps); assertFalse(clip.copy(resolution = "480p") in caps)
            } else {
                assertTrue(size in caps); assertFalse(size.copy(size = "2048x2048") in caps)
            }
        }
        assertTrue(runCatching { ArkParameters.load(target(video.copy(model = "seedance-2-5-000000"), false), http) }.isFailure)
    }

    @Test fun relayKeepsItsAddressAndGetsPublisherFieldsInAllModes() = runBlocking {
        for (conf in listOf(image, video, video.copy(model = "grok-imagine-video-1.5"))) for (ref in listOf(true,false)) {
            val settings = conf.copy(endpoint = "https://example.invalid/v1")
            val t = target(settings, ref)
            val option = if (!t.video) size else if (ref) clip.copy(ratio = MediaOption.FOLLOW_IMAGE) else clip
            val plan = MediaWirePlan.resolve(t, option, settings, null, noProbe)
            val send = plan.newSend(settings)
            assertFalse(send.arkDirect)
            val parts = JSONArray().put(JSONObject().put("text", option.instruction))
            if (ref) parts.put(JSONObject().put("type", "input_image"))
            val body = JSONObject().put("model", t.model).put("input", JSONArray().put(JSONObject().put("role", "user").put("content",parts)))
            send.apply(settings, body)
            if (!t.video) assertEquals(size.size, body.get("size")) else {
                assertEquals(6, body.get("duration")); assertEquals("720p", body.get("resolution"))
                if (conf == video) assertEquals(if (ref) "adaptive" else "16:9", body.get("ratio"))
                else if (ref) assertFalse(body.has("aspect_ratio")) else assertEquals("16:9", body.get("aspect_ratio"))
            }
            assertTrue(runCatching { send.apply(settings, body) }.isFailure)
        }
    }

    @Test fun referenceBytesAreStreamedOnlyIntoArkImageOrFirstFrame() = runBlocking {
        val bytes = byteArrayOf(1,2,3)
        val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        for (settings in listOf(image, video)) {
            val t = target(settings,true)
            val media = StreamingMedia(3, sha) { bytes.inputStream() }
            val option = if (t.video) clip.copy(ratio = MediaOption.FOLLOW_IMAGE) else size
            val send = MediaWirePlan.resolve(t,option,settings,null,noProbe).newSend(settings)
            val request = send.arkBody(settings, option.instruction, listOf("data:image/png;base64,${media.token}"))
            val buffer = ByteArrayOutputStream()
            PreparedRequestBody.prepareBound(request,listOf(media),!t.video) { false }.use { it.writeTo(buffer) { false } }
            val parsed = JSONObject(buffer.toString("UTF-8"))
            val url = if (t.video) {
                val item = parsed.getJSONArray("content").getJSONObject(1)
                assertEquals("first_frame",item.get("role")); item.getJSONObject("image_url").get("url")
            } else parsed.getJSONArray("image").get(0)
            assertEquals("data:image/png;base64,AQID", url)
        }
    }

    private class Transport(val replies: List<String>) {
        val methods = mutableListOf<String>()
        val urls = mutableListOf<String>()
        val post = ByteArrayOutputStream()
        fun connect(url: URL): ModelHttpConnection = object : ModelHttpConnection {
            override var requestMethod = ""
            override var doOutput = false
            override var instanceFollowRedirects = true
            override var connectTimeout = 0
            override var readTimeout = 0
            override fun setRequestProperty(name: String, value: String) {}
            override fun send(size: Long, write: (OutputStream) -> Unit) { write(post) }
            override fun responseCode(onRequestSent: () -> Unit): Int {
                assertFalse(instanceFollowRedirects); methods.add(requestMethod); urls.add(url.toString()); onRequestSent(); return 200
            }
            override val contentType = "application/json"
            override val inputStream get() = replies[methods.lastIndex].byteInputStream()
            override val errorStream get() = null
            override fun disconnect() {}
        }
    }

    @Test fun singleCreateThenReadOnlyPollOrImagePublication() = runBlocking {
        for (settings in listOf(video,image)) {
            val t = target(settings,false)
            val option = if (t.video) clip else size
            val plan = MediaWirePlan.resolve(t,option,settings,null,noProbe)
            val events = mutableListOf<ModelEvent>()
            val link = "https://media.example.com/result.mp4?a=b&x=y"
            val transport = Transport(if (t.video) listOf("""{"id":"job1"}""", """{"id":"job1","status":"running"}""",
                """{"id":"job1","status":"succeeded","content":{"video_url":"$link"}}""") else listOf("""{"data":[{"b64_json":"AQID"}]}"""))
            val ctx = SessionGatewayContext(user.conversationId, mediaSend = plan.newSend(settings), publishReplyImage = {
                assertArrayEquals(byteArrayOf(1,2,3), it); "reply-image"
            })
            val snapshot = settings.requestSnapshot()
            assertTrue(ModelFactory.create(snapshot, ctx) is ArkChatModel)
            val session = ArkChatModel(snapshot, ctx, transport::connect, 0).open(listOf(MediaSelection(t,option,plan).project(user)))
            session.next(emptyList()) { events.add(it) }
            assertTrue(runCatching { session.next(emptyList()) {} }.isFailure)
            val result = events.single() as ModelEvent.TextFinal
            val body = JSONObject(transport.post.toString("UTF-8"))
            assertFalse(body.has("tools")); assertFalse(body.has("input"))
            if (t.video) {
                val endpoint = "$base/api/v3/contents/generations/tasks"
                assertEquals(listOf(endpoint,"$endpoint/job1","$endpoint/job1"),transport.urls)
                assertEquals(listOf("POST","GET","GET"),transport.methods)
                assertEquals(link,GeneratedVideoLink.parse(result.text).toString())
            } else {
                assertEquals(listOf("POST"),transport.methods); assertEquals("$base/api/v3/images/generations",transport.urls.single())
                assertEquals("reply-image",result.itemId); assertEquals("b64_json",body.get("response_format"))
            }
        }
    }
}
