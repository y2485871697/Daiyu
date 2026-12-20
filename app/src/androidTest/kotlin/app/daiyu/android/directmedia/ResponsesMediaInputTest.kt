package app.daiyu.android.directmedia

import app.daiyu.android.ControllerVideoFile
import app.daiyu.android.videoFileModelHistory
import app.daiyu.android.diagnostics.DiagnosticEvent
import app.daiyu.android.domain.*
import app.daiyu.android.media.video.MessageVideoOwner
import app.daiyu.android.media.video.MessageVideoReference
import app.daiyu.android.model.*
import app.daiyu.android.model.catalog.CatalogMediaInputs
import app.daiyu.android.model.sessiongateway.SessionGatewayContext
import app.daiyu.android.storage.MessageVideoBlockCodec
import app.daiyu.android.storage.videoAssets
import java.io.ByteArrayOutputStream
import java.net.URL
import java.security.MessageDigest
import java.security.cert.Certificate
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Synthetic streams only. The transport factory owns every POST and DELETE. */
class ResponsesMediaInputTest {
    private val config = config(ProviderProtocol.RESPONSES).copy(endpoint = "https://fixture.invalid/proxy/v1/responses",
        catalogMediaInputs = null)
    private val audio = ByteArray(133606) { (it * 11).toByte() }
    private val audioRow = Message(MessageId("owner"), ConversationId("room"), RunId("run"), "user",
        listOf(MessageBlock.Text("user", "听\n${audioRef(audio)}")), RunStatus.COMPLETED)
    private val events = mutableListOf<DiagnosticEvent>()
    private val bodies = mutableListOf<JSONObject>()
    private val deleted = CountDownLatch(1)
    private var video = ByteArray(501) { it.toByte() }
    private var uploads = 0
    private var uploadStatus = 200
    private var rejection = "unsupported input_audio"
    private var status = 200
    private var uploadBytes: ByteArray? = null
    private var badSource = false
    private var returnTool = false
    private var opens = 0
    private fun withVideo(): Message {
        val digest = MessageDigest.getInstance("SHA-256").digest(video).joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
        val ref = MessageVideoReference(MessageVideoOwner("room", "owner"), UUID.randomUUID().toString(), "video/mp4",
            video.size.toLong(), digest, 7864, 1920, 1080)
        return audioRow.copy(blocks = audioRow.blocks + MessageVideoBlockCodec.fromAsset(ref))
    }
    private inner class Wire(url: URL) : HttpsURLConnection(url) {
        val out = ByteArrayOutputStream()
        override fun connect() {}
        override fun disconnect() {}
        override fun usingProxy() = false
        override fun getCipherSuite() = "fixture"
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate> = emptyArray()
        override fun getOutputStream() = out
        override fun getContentType() = "text/event-stream; charset=utf-8"
        override fun getResponseCode(): Int {
            assertFalse(instanceFollowRedirects)
            assertEquals("fixture.invalid", url.host)
            return when (url.path) {
                "/proxy/v1/files" -> {
                    assertEquals("POST", requestMethod); uploads++; uploadBytes = out.toByteArray(); uploadStatus
                }
                "/proxy/v1/files/file-abc" -> {
                    assertEquals("DELETE", requestMethod); deleted.countDown(); 200
                }
                "/proxy/v1/responses" -> {
                    assertEquals("POST", requestMethod)
                    bodies += JSONObject(out.toString("UTF-8"))
                    if (bodies.size == 1) status else 200
                }
                else -> error("unexpected destination")
            }
        }
        override fun getErrorStream() = JSONObject().put("error", JSONObject().put("message", rejection)).toString().byteInputStream()
        override fun getInputStream(): java.io.InputStream {
            if (url.path.endsWith("/files")) return """{"id":"file-abc","purpose":"user_data","bytes":${video.size}}""".byteInputStream()
            val read = if (bodies.last().toString().contains("input_video_reference"))
                """{"type":"video_metadata_call_output","file_id":"file-abc"},{"type":"video_read_call","id":"v1","execution":"server"},{"type":"video_read_call_output","call_id":"v1","output":{"frames":[{"image_url":"never-save"}]}},""" else ""
            val answer = if (returnTool && bodies.size == 1)
                """{"type":"function_call","id":"fc1","status":"completed","call_id":"c1","name":"demo","arguments":"{}"}"""
                else """{"type":"message","id":"m1","role":"assistant","content":[{"type":"output_text","text":"ok","annotations":[]}]}"""
            return ("""data: {"type":"response.completed","response":{"id":"resp_1","status":"completed","output":[$read$answer]}}""" + "\n\n").byteInputStream()
        }
    }
    /** Consume the controller's real, still-live media plan through the synthetic Files/Responses pair. */
    internal fun verifyControllerSend(settings: app.daiyu.android.storage.ModelSettings, history: List<Message>,
                                     plan: DirectMediaPlan, original: ByteArray) {
        video = original
        val model = ResponsesModel(settings, { Wire(it) }, null,
            sessionContext = SessionGatewayContext(history.single().conversationId, directMedia = plan))
        model.open(history).next(emptyList()) { }
        assertEquals(1, uploads)
        val raw = checkNotNull(uploadBytes)
        val header = String(raw, 0, minOf(1024, raw.size), Charsets.ISO_8859_1)
        val start = header.indexOf("video/mp4\r\n\r\n") + "video/mp4\r\n\r\n".length
        assertTrue(start > 100)
        assertArrayEquals(original, raw.copyOfRange(start, start + original.size))
        val body = bodies.single()
        assertTrue(body.getJSONArray("tools").toString().contains("video_read"))
        val parts = body.getJSONArray("input").getJSONObject(0).getJSONArray("content")
        val ref = parts.getJSONObject(parts.length() - 1)
        assertEquals("input_video_reference", ref.getString("type"))
        assertEquals("file-abc", ref.getString("file_id"))
        assertEquals("server", ref.getString("execution"))
        assertFalse(body.toString().contains("视频没有直接上传"))
        assertTrue(deleted.await(5, TimeUnit.SECONDS))
    }
    private fun runSend(row: Message = audioRow) {
        val plan = checkNotNull(DirectMediaPlan.capture(config, row, {
            opens++
            (if (badSource) ByteArray(video.size) else video).inputStream()
        }, { audio.inputStream() }, { events.add(it) }))
        val history = if (plan.responseVideos.isEmpty()) listOf(row) else {
            val owner = MessageVideoOwner("room", "owner")
            val reference = row.blocks.videoAssets().single()
            videoFileModelHistory(listOf(row), listOf(ControllerVideoFile(owner, reference, "/workspace/synthetic", "/host/synthetic")))
        }
        val model = ResponsesModel(config, { Wire(it) }, null, sessionContext = SessionGatewayContext(row.conversationId, directMedia = plan))
        val session = model.open(history)
        val sink: (ModelEvent) -> Unit = { event ->
            if (event is ModelEvent.ProtocolOutput) {
                val saved = event.items.joinToString()
                for (term in listOf("file-abc", "never-save", "daiyu-media-", "video_read", "video_metadata", "audio_url")) assertFalse(saved.contains(term))
            }
        }
        session.next(emptyList(), sink)
        if (returnTool) session.next(listOf(ToolOutput(ToolCallId("c1"), "ok")), sink)
    }
    @Test fun testUnlistedAudioUsesResponsesDataUrl() {
        runSend()
        val body = bodies.single()
        val sound = body.getJSONArray("input").getJSONObject(0).getJSONArray("content").getJSONObject(1)
        assertEquals("input_audio", sound.getString("type"))
        assertEquals("data:audio/mpeg;base64," + Base64.getEncoder().encodeToString(audio), sound.getString("audio_url"))
        assertFalse(body.toString().contains("未读取")); assertEquals(0, uploads)
        assertTrue(DiagnosticEvent.RESPONSES_AUDIO_POSTED in events)
    }
    @Test fun testOriginalMp4UploadedAndBoundWithoutLocalManifest() {
        video = ByteArray(15505832) { (it * 17).toByte() }
        runSend(withVideo())
        val raw = checkNotNull(uploadBytes)
        val prefix = String(raw, 0, 1024, Charsets.ISO_8859_1)
        val start = prefix.indexOf("video/mp4\r\n\r\n") + "video/mp4\r\n\r\n".length
        assertTrue(prefix.contains("user_data")); assertTrue(prefix.contains("3600")); assertTrue(start > 100)
        assertArrayEquals(video, raw.copyOfRange(start, start + video.size))
        val body = bodies.single()
        assertEquals("video_read", body.getJSONArray("tools").getJSONObject(0).getString("type"))
        val part = body.getJSONArray("input").getJSONObject(0).getJSONArray("content").getJSONObject(1)
        assertEquals("input_video_reference", part.getString("type")); assertEquals("file-abc", part.getString("file_id"))
        assertEquals("server", part.getString("execution"))
        assertFalse(body.toString().contains("synthetic")); assertFalse(body.toString().contains("daiyu-media-"))
        assertTrue(DiagnosticEvent.RESPONSES_VIDEO_REFERENCED in events)
        assertTrue(deleted.await(5, TimeUnit.SECONDS))
    }
    @Test fun testExplicitRejectionFallsBackOnce() {
        status = 422; rejection = "unsupported input_video_reference"
        runSend(withVideo())
        assertEquals(2, bodies.size); assertEquals(1, uploads)
        assertTrue(bodies.first().toString().contains("file-abc"))
        assertTrue(bodies.last().toString().contains("视频没有直接上传"))
        assertFalse(bodies.last().toString().contains("video_read"))
        assertTrue(DiagnosticEvent.RESPONSES_MEDIA_REJECTED in events)
        assertTrue(deleted.await(5, TimeUnit.SECONDS))
    }
    @Test fun testFilesRouteMissingNoModelReplay() {
        uploadStatus = 404; runSend(withVideo())
        assertEquals(1, uploads); assertTrue(bodies.single().toString().contains("视频没有直接上传"))
        assertTrue(DiagnosticEvent.RESPONSES_VIDEO_FILES_UNSUPPORTED in events)
    }
    @Test fun testBadOriginalNeverLeavesDevice() {
        badSource = true; runSend(withVideo())
        assertEquals(0, uploads); assertTrue(bodies.single().toString().contains("视频没有直接上传"))
    }
    @Test fun testNoFallbackOnTransientOrUnrelatedHttpErrors() {
        for (code in listOf(401, 408, 429, 503, 400, 422)) {
            bodies.clear(); status = code
            rejection = when (code) { 400 -> "unsupported tool_choice"; 422 -> "unsupported audio output"; else -> "unsupported input_audio" }
            val failure = runCatching { runSend() }.exceptionOrNull()
            assertTrue("$code: $failure", failure is ModelRequestException)
            assertEquals(1, bodies.size)
        }
    }
    @Test fun testNoGrantFromRawHistoryOrDifferentOwner() {
        val row = withVideo()
        val plan = checkNotNull(DirectMediaPlan.capture(config, row, { error("not opened") }, { error("not opened") }))
        assertNull(plan.forHistory(config, listOf(row.copy(id = MessageId("other")))))
        assertNull(plan.forHistory(config, listOf(row.copy(conversationId = ConversationId("other")))))
        assertNull(plan.forHistory(config, listOf(audioRow)))
        assertTrue(runCatching { plan.forHistory(config.copy(model = "other"), listOf(row)) }.isFailure)
        assertTrue(runCatching { ResponsesRequest.history(listOf(row.copy(protocolItems = listOf(
            """{"role":"user","content":[{"type":"input_video_reference","file_id":"untrusted"}]}""")))) }.isFailure)
        val muted = config.copy(catalogMediaInputs = CatalogMediaInputs(false, false))
        assertNotNull(DirectMediaPlan.capture(muted, row, { error("no") }, { error("no") }))
        assertNull(DirectMediaPlan.capture(config.copy(endpoint = "http://fixture.invalid"), row,
            { error("no") }, { error("no") }))
    }
    @Test fun testRouterKeepsUnapprovedVideoAsReferenceAlongsideInlineAudio() {
        val router = config.copy(endpoint = "https://openrouter.ai/api/v1/responses",
            catalogMediaInputs = CatalogMediaInputs(true, true))
        val row = withVideo()
        val videoOnly = row.copy(blocks = row.blocks.filterIsInstance<MessageBlock.Video>())
        assertNull(DirectMediaRoute.filesEndpoint(router))
        assertNull(DirectMediaPlan.capture(router, videoOnly, { error("no") }, { error("no") }))

        val receipts = mutableListOf<Pair<Set<String>, Set<String>>>()
        val plan = checkNotNull(DirectMediaPlan.capture(router, row, { error("no video grant") },
            { audio.inputStream() }, onAccepted = { ids, files -> receipts.add(ids to files) }))
        assertTrue(plan.responseVideos.isEmpty())
        assertEquals(1, plan.inlineMedia.size)
        val ref = row.blocks.videoAssets().single()
        val history = videoFileModelHistory(listOf(row), listOf(ControllerVideoFile(ref.owner, ref,
            "/workspace/synthetic", "/host/synthetic")))
        val parts = ResponsesRequest.history(history, direct = checkNotNull(plan.forHistory(router, history)))
            .getJSONObject(0).getJSONArray("content")
        assertEquals(listOf("input_text", "input_text", "input_audio"),
            List(parts.length()) { parts.getJSONObject(it).getString("type") })
        assertTrue(parts.getJSONObject(1).getString("text").contains("视频没有直接上传"))
        assertTrue(receipts.isEmpty())
        plan.confirm()
        assertEquals(emptySet<String>() to setOf(audioRef(audio)), receipts.single())
    }
    @Test fun testToolRoundsReuseRemoteId() {
        returnTool = true; runSend(withVideo())
        assertEquals(2, bodies.size); assertEquals(1, opens); assertEquals(1, uploads)
        assertTrue(bodies.all { it.toString().contains("file-abc") })
        assertTrue(deleted.await(5, TimeUnit.SECONDS))
    }
}
