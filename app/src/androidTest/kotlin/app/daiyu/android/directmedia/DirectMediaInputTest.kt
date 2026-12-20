package app.daiyu.android.directmedia

import androidx.test.platform.app.InstrumentationRegistry
import app.daiyu.android.attachments.OpenedFileStore
import app.daiyu.android.attachments.WorkspaceImports
import app.daiyu.android.domain.*
import app.daiyu.android.media.video.MessageVideoOwner
import app.daiyu.android.media.video.MessageVideoReference
import app.daiyu.android.model.*
import app.daiyu.android.model.catalog.*
import app.daiyu.android.model.sessiongateway.SessionGatewayContext
import app.daiyu.android.storage.MessageVideoBlockCodec
import app.daiyu.android.storage.ModelSettings
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URL
import java.security.MessageDigest
import java.security.cert.Certificate
import java.util.Base64
import java.util.UUID
import javax.net.ssl.HttpsURLConnection
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

internal fun config(protocol: ProviderProtocol) = ModelSettings("https://fixture.invalid", "unlisted-next", "fixture", false,
    protocol = protocol, catalogMediaInputs = CatalogMediaInputs.read(JSONObject(
        """{"architecture":{"input_modalities":["audio","video","text"]}}""")))
private fun digestOf(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
    .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
internal fun audioRef(bytes: ByteArray) = SelectedMedia.mark(
    "文件引用（未读取）：/storage/clip.mp3\n附件信息（按需读取）：录音.mp3（${bytes.size} 字节）；共享标识：${"a".repeat(64)}",
    "audio/mpeg", bytes.size.toLong(), digestOf(bytes))

class DirectMediaInputTest {
    private val audio = ByteArray(50301) { it.toByte() }
    private val video = ByteArray(100003) { (it * 7).toByte() }
    private val ref = MessageVideoReference(MessageVideoOwner("room", "owner"), UUID.randomUUID().toString(),
        "video/mp4", video.size.toLong(), digestOf(video), 1000, 16, 16)
    private val user = Message(MessageId("owner"), ConversationId("room"), RunId("run"), "user", listOf(
        MessageBlock.Text("user", "分析\n${audioRef(audio)}"), MessageVideoBlockCodec.fromAsset(ref),
        MessageBlock.Text("local-video-files", "fallback-only")), RunStatus.COMPLETED)

    private class Wire(url: URL, val gemini: Boolean, val status: Int, val rejection: String) : HttpsURLConnection(url) {
        val sent = ByteArrayOutputStream()
        override fun connect() {}
        override fun disconnect() {}
        override fun usingProxy() = false
        override fun getCipherSuite() = "fixture"
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate> = emptyArray()
        override fun getOutputStream() = sent
        override fun getResponseCode() = status
        override fun getContentType() = "text/event-stream; charset=utf-8"
        override fun getErrorStream() = JSONObject().put("error", JSONObject().put("message", rejection)).toString().byteInputStream()
        override fun getInputStream() = (if (gemini)
            "data: {\"candidates\":[{\"index\":0,\"content\":{\"role\":\"model\",\"parts\":[{\"text\":\"ok\"}]},\"finishReason\":\"STOP\"}]}\n\n"
        else "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n").byteInputStream()
    }
    private fun send(protocol: ProviderProtocol, status: Int = 200, rejection: String = "unsupported input_audio"): List<JSONObject> {
        val settings = config(protocol).copy(catalogMediaInputs = null)
        var accepted = 0
        val plan = checkNotNull(DirectMediaPlan.capture(settings, user, { video.inputStream() }, { audio.inputStream() },
            onAccepted = { ids, files ->
                assertEquals(setOf(ref.id), ids); assertEquals(setOf(audioRef(audio)), files); accepted++
            }))
        assertNull(plan.forHistory(settings, listOf(user.copy(id = MessageId("other")))))
        val wires = mutableListOf<Wire>()
        val model = NativeCompletionModel(settings, { url -> Wire(url, protocol == ProviderProtocol.GEMINI,
            if (wires.isEmpty()) status else 200, rejection).also { wires += it } },
            sessionContext = SessionGatewayContext(user.conversationId, directMedia = plan))
        model.open(listOf(user)).next(emptyList()) { event ->
            if (event is ModelEvent.ProtocolOutput) assertFalse(event.toString().contains("daiyu-media-"))
        }
        assertEquals(if (status == 200) 1 else 0, accepted)
        return wires.map { JSONObject(it.sent.toString("UTF-8")) }
    }
    @Test fun testWorkspaceAudioReopensOnlyFromOriginalImport() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(ctx.cacheDir.canonicalFile, "media-${UUID.randomUUID()}")
        val host = File(root, "work")
        check(host.mkdirs())
        val imports = WorkspaceImports(root)
        try {
            val item = imports.save(host, "/workspace", "sample.wav", audio.inputStream(), audio.size.toLong(),
                android.os.CancellationSignal()) { _, _, _ -> }
            imports.finish(item, true)
            val doc = OpenedFileStore.Document(android.net.Uri.EMPTY, item.file.name, "audio/x-wav", item.bytes,
                item.file.path, imported = item)
            val selected = checkNotNull(DirectMediaRoute.from(config(ProviderProtocol.CHAT_COMPLETIONS)).file(doc.reference()))
            assertEquals("audio/wav", selected.mime)
            assertArrayEquals(audio, imports.openSelected(host, selected.path, selected.digest).use { it.readBytes() })
            assertTrue(runCatching { imports.openSelected(host, selected.path, "0".repeat(64)).close() }.isFailure)
            assertTrue(runCatching { imports.openSelected(root, selected.path, selected.digest).close() }.isFailure)
        } finally { root.deleteRecursively() }
    }
    @Test fun testChatAndGeminiTransmitOriginalBytes() {
        val chat = send(ProviderProtocol.CHAT_COMPLETIONS).single()
        val content = chat.getJSONArray("messages").getJSONObject(0).getJSONArray("content")
        assertFalse(chat.toString().contains("fallback-only"))
        assertFalse(chat.toString().contains("/storage/"))
        val videoUrl = content.getJSONObject(1).getJSONObject("video_url").getString("url")
        assertEquals("data:video/mp4;base64," + Base64.getEncoder().encodeToString(video), videoUrl)
        val sound = content.getJSONObject(2).getJSONObject("input_audio")
        assertEquals("mp3", sound.getString("format"))
        assertEquals(Base64.getEncoder().encodeToString(audio), sound.getString("data"))
        val gemini = send(ProviderProtocol.GEMINI).single()
        val parts = gemini.getJSONArray("contents").getJSONObject(0).getJSONArray("parts")
        for ((index, bytes) in listOf(video, audio).withIndex()) {
            val item = parts.getJSONObject(index + 1).getJSONObject("inlineData")
            assertEquals(if (index == 0) "video/mp4" else "audio/mpeg", item.getString("mimeType"))
            assertEquals(Base64.getEncoder().encodeToString(bytes), item.getString("data"))
        }
    }
    @Test fun testRejectedInputFallsBackOnce() {
        val requests = send(ProviderProtocol.CHAT_COMPLETIONS, 400)
        assertEquals(2, requests.size)
        assertTrue(requests.first().toString().contains("input_audio"))
        assertTrue(requests.last().toString().contains("fallback-only"))
        assertFalse(requests.last().toString().contains("input_audio"))
        val gemini = send(ProviderProtocol.GEMINI, 422, "Video input is not supported")
        assertEquals(2, gemini.size)
        assertTrue(gemini.first().toString().contains("inlineData"))
        assertFalse(gemini.last().toString().contains("inlineData"))
        assertTrue(gemini.last().toString().contains("fallback-only"))
    }
    @Test fun testNoReplayOnServerErrorOrUnrelatedRejection() {
        for (status in listOf(400, 401, 403, 408, 422, 429, 500, 503)) {
            val error = when (status) {
                400 -> "unsupported tool_choice"
                422 -> "unsupported audio output"
                else -> "unsupported input_audio"
            }
            val failure = runCatching { send(ProviderProtocol.CHAT_COMPLETIONS, status, error) }.exceptionOrNull()
            assertTrue("unexpected retry or error for $status: $failure", failure is ModelRequestException)
            val detail = (failure as ModelRequestException).diagnostic
            assertEquals(status, detail?.httpStatus)
            assertFalse(detail?.providerDetail?.message.orEmpty().contains("input_audio"))
        }
    }
    @Test fun testPartialAndConflictingDeclarations() {
        val inputs = CatalogMediaInputs.read(JSONObject("""{"supports_audio_input":true}"""))
        assertEquals(CatalogMediaInputs(true, null), inputs)
        val record = CatalogModelParameters(mediaInputs = inputs)
        assertEquals(inputs, CatalogModelParametersCodec.decode(CatalogModelParametersCodec.encode(record)).mediaInputs)
        assertEquals(CatalogMediaInputs(false, true), CatalogMediaInputs.read(JSONObject(
            """{"input_modalities":["audio","video"],"capabilities":{"audio_input":false}}""")))
        assertEquals(CatalogMediaInputs(false, false), CatalogMediaInputs.read(JSONObject(
            """{"input_modalities":["text","image"],"output_modalities":["audio"]}""")))
    }
    @Test fun testInputDeclarationsSurviveRoundTripAndExcludeOutput() {
        assertNull(CatalogMediaInputs.read(JSONObject("""{"output_modalities":["video","audio"]}""")))
        val settings = config(ProviderProtocol.CHAT_COMPLETIONS)
        val record = CatalogModelParameters(mediaInputs = settings.catalogMediaInputs)
        val decoded = CatalogModelParametersCodec.decode(CatalogModelParametersCodec.encode(record))
        val route = DirectMediaRoute.from(ProviderSnapshot.capture(decoded.applyTo(settings, "never-seen")).asModelSettings())
        assertTrue(route.acceptsFile(audioRef(audio)))
        assertFalse(route.acceptsFile("文件引用（未读取）：/storage/clip.mp3"))
        assertFalse(route.acceptsVideo("video/mp4", DirectMediaRoute.MAX_BYTES + 1))
        assertTrue(DirectMediaRoute.from(settings.copy(catalogMediaInputs = null)).acceptsFile(audioRef(audio)))
        val muted = config(ProviderProtocol.GEMINI).copy(catalogMediaInputs = CatalogMediaInputs(false, false))
        assertNotNull(DirectMediaPlan.capture(muted, user, { error("video") }, { error("audio") }))
    }
}
