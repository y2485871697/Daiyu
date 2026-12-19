package app.daiyu.android

import androidx.test.platform.app.InstrumentationRegistry
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.platform.testTag
import app.daiyu.android.attachments.WorkspaceImports
import app.daiyu.android.attachments.OpenedFileStore
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.data.model.AppearanceThemeMode
import app.daiyu.android.domain.*
import app.daiyu.android.media.video.MessageVideoOwner
import app.daiyu.android.media.video.MessageVideoReference
import app.daiyu.android.model.*
import app.daiyu.android.model.catalog.*
import app.daiyu.android.model.sessiongateway.SessionGatewayContext
import app.daiyu.android.storage.MessageVideoBlockCodec
import app.daiyu.android.storage.ModelSettings
import app.daiyu.android.ui.app.AgentAppTheme
import app.daiyu.android.ui.screens.chat.attachments.ComposerVideoAttachmentChip
import app.daiyu.android.ui.screens.chat.conversation.*
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URL
import java.security.MessageDigest
import java.security.cert.Certificate
import java.util.Base64
import java.util.UUID
import javax.net.ssl.HttpsURLConnection
import org.json.JSONObject

private fun config(protocol: ProviderProtocol) = ModelSettings("https://fixture.invalid", "unlisted-next", "fixture", false,
    protocol = protocol, catalogMediaInputs = CatalogMediaInputs.read(JSONObject(
        """{"architecture":{"input_modalities":["audio","video","text"]}}""")))
private fun digestOf(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
    .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
private fun audioRef(bytes: ByteArray) = SelectedMedia.mark(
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
        val settings = config(protocol)
        val plan = checkNotNull(DirectMediaPlan.capture(settings, user, { video.inputStream() }, { audio.inputStream() }))
        assertNull(plan.forHistory(settings, listOf(user.copy(id = MessageId("other")))))
        val wires = mutableListOf<Wire>()
        val model = NativeCompletionModel(settings, { url -> Wire(url, protocol == ProviderProtocol.GEMINI,
            if (wires.isEmpty()) status else 200, rejection).also { wires += it } },
            sessionContext = SessionGatewayContext(user.conversationId, directMedia = plan))
        model.open(listOf(user)).next(emptyList()) { event ->
            if (event is ModelEvent.ProtocolOutput) assertFalse(event.toString().contains("daiyu-media-"))
        }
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
            val error = if (status == 400 || status == 422) "unsupported tool_choice" else "unsupported input_audio"
            val failure = runCatching { send(ProviderProtocol.CHAT_COMPLETIONS, status, error) }.exceptionOrNull()
            assertTrue("unexpected retry or error for $status: $failure", failure is ModelRequestException)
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
        assertFalse(DirectMediaRoute.from(settings.copy(catalogMediaInputs = null)).acceptsFile(audioRef(audio)))
        val muted = config(ProviderProtocol.GEMINI).copy(catalogMediaInputs = CatalogMediaInputs(false, false))
        assertNull(DirectMediaPlan.capture(muted, user, { error("video") }, { error("audio") }))
    }
}

class DirectMediaAppearanceTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    @Test fun testModelSwitchKeepsLabelsAndChangesOnlyTheMediaBackground() {
        var enabled by mutableStateOf(false)
        var dark by mutableStateOf(false)
        val refs = ComposerReferences(audioRef(byteArrayOf(1)) + "\n文件引用（未读取）：/storage/notes.txt").references
        val route = DirectMediaRoute.from(config(ProviderProtocol.CHAT_COMPLETIONS))
        ui.runOnUiThread { ui.activity.setContent {
            AgentAppTheme(AppearanceSettings(themeMode = if (dark) AppearanceThemeMode.DARK else AppearanceThemeMode.LIGHT), false) {
                CompositionLocalProvider(LocalDirectMediaRoute provides if (enabled) route else DirectMediaRoute.NONE) {
                    Column(Modifier.safeDrawingPadding().width(322.dp).testTag("media-scene")
                        .background(if (dark) Color(0xff19181e) else Color.White).padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        ComposerReferenceChips(refs, true) {}
                        ComposerVideoAttachmentChip(1, "视频 1 · 8 秒", canDirectVideo("video/mp4", 200L), true, {}) {
                            Box(Modifier.fillMaxSize().background(Color(0xff86859a)))
                        }
                        MessageReferenceChips(refs)
                    }
                }
            }
        } }
        for (night in listOf(false, true)) {
            ui.runOnUiThread { dark = night; enabled = false }
            ui.waitForIdle()
            fun pixels(tag: String = "media-scene") = ui.onNodeWithTag(tag, true).captureToImage()
                .asAndroidBitmap().copy(android.graphics.Bitmap.Config.ARGB_8888, false)
            val before = pixels()
            val ordinary = pixels("message-reference:1")
            val eligible = pixels("message-reference:0")
            ui.runOnUiThread { enabled = true }
            ui.waitForIdle()
            ui.onNodeWithTag("message-reference:0", true).assertIsDisplayed()
            ui.onNodeWithTag("chat-reference:0", true).assertIsDisplayed()
            ui.onAllNodesWithText("直传", substring = true).assertCountEquals(0)
            val after = pixels()
            assertEquals(before.width, after.width); assertEquals(before.height, after.height)
            assertFalse(before.sameAs(after))
            assertFalse(eligible.sameAs(pixels("message-reference:0")))
            assertTrue(ordinary.sameAs(pixels("message-reference:1")))
            if (ui.activity.packageName == "app.daiyu.android.synthetic" && InstrumentationRegistry.getArguments().getString("exportMediaFixture") == "true") {
                File(ui.activity.cacheDir, "media-fixture-$night.png").outputStream().use {
                    after.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
                }
            }
        }
    }
}
