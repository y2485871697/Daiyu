package app.daiyu.android.model

import app.daiyu.android.ControllerVideoFile
import app.daiyu.android.diagnostics.DiagnosticEvent
import app.daiyu.android.domain.*
import app.daiyu.android.media.video.MessageVideoOwner
import app.daiyu.android.media.video.MessageVideoReference
import app.daiyu.android.model.sessiongateway.SessionGatewayContext
import app.daiyu.android.storage.*
import app.daiyu.android.videoFileModelHistory
import java.io.ByteArrayOutputStream
import java.net.URL
import java.security.MessageDigest
import java.security.cert.Certificate
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** JVM transport fixture: the very same plan is projected, verified, uploaded and referenced. */
class ResponsesVideoRevisionTest {
    private val config = ModelSettings("https://fixture.invalid/v1", "undocumented-model", "fixture", false)
    private val data = ByteArray(819183) { (it * 17).toByte() }
    private val digest = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it.toInt() and 255) }
    private fun video(id: String) = MessageVideoReference(MessageVideoOwner("room", id), UUID.randomUUID().toString(),
        "video/mp4", data.size.toLong(), digest, 842, 1080, 2344)
    private val clip = video("question")
    private val removed = video("question")
    private val old = video("previous").copy(bytes = 19533309)
    private val marker = SelectedMedia.mark("文件引用（未读取）：/storage/clip.mp3\n附件信息（按需读取）：录音.mp3（123 字节）；共享标识：${"b".repeat(64)}",
        "audio/mpeg", 123L, digest)
    private fun row(id: String, refs: List<MessageVideoReference>, text: String = "watch") = Message(
        MessageId(id), ConversationId("room"), RunId("original"), Message.USER_ROLE,
        listOf(MessageBlock.Text("body", text)) + refs.map(MessageVideoBlockCodec::fromAsset), RunStatus.COMPLETED)
    private val previous = row("previous", listOf(old))
    private fun revision(edit: Boolean, selected: List<MessageVideoReference> = listOf(clip)): MessageRevision {
        val base = row("question", if (edit) listOf(removed, clip) else listOf(clip))
        val targetId = if (edit) base.id else MessageId("reply")
        val target = MessageActionTarget(base.conversationId, targetId, targetId, base.runId,
            if (edit) Message.USER_ROLE else Message.ASSISTANT_ROLE, "snapshot", null)
        val current = if (edit) row("question", selected, "edited\n$marker") else base
        return MessageRevision(target, listOf(previous, base), listOf(previous), current, base,
            current.inlineVideoInputs(), if (edit) null else listOf(previous, base))
    }
    private val events = mutableListOf<DiagnosticEvent>()
    private var opens = 0
    private var uploads = 0
    private var uploadStatus = 200
    private var responseStatus = 200
    private var confirmed = 0
    private var errorBody: String? = null
    private var receipt: String? = null
    private var corrupt = false
    private val deleted = CountDownLatch(1)
    private val requests = mutableListOf<JSONObject>()
    private fun capture(user: Message, revision: MessageRevision?) = DirectMediaPlan.capture(config, user, {
        assertEquals(clip, it); opens++
        (if (corrupt) ByteArray(data.size) else data).inputStream()
    }, { error("must not reopen text references") }, { events.add(it) }, revision) { ids, files ->
        assertEquals(setOf(clip.id), ids); assertTrue(files.isEmpty())
        assertTrue(requests.isNotEmpty()); confirmed++
    }
    private inner class Wire(url: URL) : HttpsURLConnection(url) {
        private val bytes = ByteArrayOutputStream()
        override fun connect() {}
        override fun disconnect() {}
        override fun usingProxy() = false
        override fun getCipherSuite() = "fixture"
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate> = emptyArray()
        override fun getOutputStream() = bytes
        override fun getContentType() = "text/event-stream; charset=utf-8"
        override fun getResponseCode(): Int {
            assertFalse(instanceFollowRedirects)
            assertEquals("fixture.invalid", url.host)
            return when (url.path) {
                "/v1/files" -> {
                    assertEquals("POST", requestMethod); uploads++
                    val raw = bytes.toByteArray()
                    val prefix = String(raw, 0, 1024, Charsets.ISO_8859_1)
                    assertTrue(prefix.contains("name=\"model\"\r\n\r\n${config.model}\r\n"))
                    if (audioUpload) {
                        val header = "audio/mpeg\r\n\r\n"
                        val offset = prefix.indexOf(header) + header.length
                        assertTrue(prefix.contains("filename=\"audio.mp3\"")); assertTrue(offset > 100)
                        assertArrayEquals(large, raw.copyOfRange(offset, offset + large.size))
                        return uploadStatus
                    }
                    val start = prefix.indexOf("video/mp4\r\n\r\n") + "video/mp4\r\n\r\n".length
                    assertTrue(start > 100); assertArrayEquals(data, raw.copyOfRange(start, start + data.size))
                    uploadStatus
                }
                "/v1/responses" -> { assertEquals(0, confirmed); assertEquals("POST", requestMethod); requests.add(JSONObject(bytes.toString("UTF-8"))); if (requests.size == 1) responseStatus else 200 }
                "/v1/files/file-synthetic" -> { assertEquals("DELETE", requestMethod); deleted.countDown(); 200 }
                else -> error("unexpected route")
            }
        }
        override fun getErrorStream() = errorBody?.byteInputStream()
        override fun getInputStream() = receipt?.byteInputStream() ?: if (url.path.endsWith("/files"))
            """{"id":"file-synthetic","purpose":"user_data","bytes":${if (audioUpload) large.size else data.size}}""".byteInputStream()
        else ("""data: {"type":"response.completed","response":{"id":"resp_1","status":"completed","output":[{"type":"message","id":"m1","role":"assistant","content":[{"type":"output_text","text":"ok","annotations":[]}]}]}}""" + "\n\n").byteInputStream()
    }
    private fun send(revision: MessageRevision?) {
        val current = if (revision == null) row("question", listOf(clip)) else if (revision.regenerationRetained == null)
            revision.user.copy(runId = RunId("resend")) else revision.user
        val plan = checkNotNull(capture(current, revision))
        assertTrue(plan.inlineMedia.isEmpty()); assertEquals(1, plan.responseVideos.size)
        val history = videoFileModelHistory(listOf(previous, current), listOf(old, clip).map {
            ControllerVideoFile(it.owner, it, "/workspace/${it.owner.messageId}", "/host/${it.owner.messageId}")
        })
        val model = ResponsesModel(config, { Wire(it) }, null, sessionContext = SessionGatewayContext(current.conversationId, directMedia = plan))
        model.open(history).next(emptyList()) { }
    }
    private fun assertSent(revision: MessageRevision?) {
        send(revision)
        assertEquals(1, confirmed)
        assertEquals(1, opens); assertEquals(1, uploads)
        val input = requests.single().getJSONArray("input")
        val first = input.getJSONObject(0).toString()
        val current = input.getJSONObject(1).toString()
        assertTrue(first.contains("视频没有直接上传")); assertFalse(first.contains("input_video_reference"))
        assertFalse(current.contains("视频没有直接上传")); assertTrue(current.contains("input_video_reference"))
        assertTrue(current.contains("file-synthetic")); assertFalse(current.contains("input_audio"))
        assertTrue(requests.single().getJSONArray("tools").toString().contains("video_read"))
        assertTrue(deleted.await(5, TimeUnit.SECONDS))
        assertEquals(listOf("PLAN_READY", "HISTORY_BOUND", "PREFLIGHT", "VERIFYING", "UPLOAD_STARTED", "UPLOAD_SENT",
            "FILES_RECEIPT", "UPLOADED", "REQUEST_READY", "REFERENCED"), events.map { it.name.removePrefix("RESPONSES_VIDEO_") })
    }
    @Test fun freshSend() = assertSent(null)
    @Test fun regenerateOnlyThisQuestion() = assertSent(revision(false))
    @Test fun editOnlyKeptVideoNotPastedAudio() {
        assertNotNull(DirectMediaRoute.from(config).file(marker))
        assertSent(revision(true))
    }
    @Test fun dropForgedRemovedAndReorderedSelections() {
        for (refs in listOf(emptyList(), listOf(clip.copy(width = 101)), listOf(clip, removed), listOf(clip, clip), listOf(old))) {
            val r = revision(true, refs)
            assertNull(capture(r.user, r))
        }
        val r = revision(false)
        assertNull(capture(previous, r))
        assertNull(capture(r.user.copy(conversationId = ConversationId("other")), r))
        assertEquals(0, opens)
    }
    @Test fun staleHistoryNeverOpensOriginal() {
        val r = revision(true)
        val plan = checkNotNull(capture(r.user, r))
        assertNull(plan.forHistory(config, listOf(r.originalUser)))
        assertNull(plan.forHistory(config, listOf(r.user, r.user)))
        assertEquals(0, opens)
    }
    @Test fun corruptOriginalStaysLocal() {
        corrupt = true; send(revision(false))
        assertEquals(0, uploads); assertTrue(requests.single().toString().contains("视频没有直接上传"))
        assertTrue(DiagnosticEvent.RESPONSES_MEDIA_LOCAL_FALLBACK in events)
    }
    @Test fun filesUnsupportedUsesManifestOnce() {
        uploadStatus = 404; send(revision(true))
        assertEquals(1, uploads); assertTrue(requests.single().toString().contains("视频没有直接上传"))
        assertTrue(DiagnosticEvent.RESPONSES_VIDEO_FILES_UNSUPPORTED in events)
    }
    @Test fun filesRateLimitDoesNotReplay() {
        uploadStatus = 429
        assertTrue(runCatching { send(revision(false)) }.isFailure)
        assertEquals(1, uploads); assertTrue(requests.isEmpty())
        assertTrue(DiagnosticEvent.RESPONSES_VIDEO_FILES_RATE_LIMIT in events)
    }
    private fun rejection(status: Int, body: String?): String {
        uploadStatus = status
        errorBody = body
        val failure = runCatching { send(revision(false)) }.exceptionOrNull() as VideoUploadException
        assertEquals(1, uploads); assertTrue(requests.isEmpty())
        assertFalse(DiagnosticEvent.RESPONSES_VIDEO_UPLOADED in events)
        assertTrue(failure.detailedMessage.contains("视频上传失败"))
        assertTrue(failure.detailedMessage.contains("HTTP $status"))
        return failure.detailedMessage
    }
    private fun assertReferenceFallback(code: Int, reason: String) {
        uploadStatus = code; errorBody = reason
        send(revision(false))
        assertEquals(1, uploads); assertEquals(0, confirmed)
        assertTrue(requests.single().toString().contains("视频没有直接上传"))
        assertTrue(DiagnosticEvent.RESPONSES_VIDEO_FILES_UNSUPPORTED in events)
    }
    @Test fun purposeRejectionFallsBack() {
        assertReferenceFallback(400, """{"error":{"message":"Unsupported purpose", "param":"purpose"}}""")
        assertTrue(DiagnosticEvent.RESPONSES_VIDEO_FILES_FIELD_PURPOSE in events)
    }
    @Test fun nestedValidationFallsBack() {
        assertReferenceFallback(422, """{"detail":[{"loc":["body","expires_after","seconds"],"msg":"Not supported"}]}""")
        assertTrue(DiagnosticEvent.RESPONSES_VIDEO_FILES_FIELD_EXPIRY in events)
    }
    @Test fun oversizedUploadFallsBack() = assertReferenceFallback(413, "")
    @Test fun uploadedButRejectedByModelDoesNotTint() {
        responseStatus = 400; errorBody = """{"error":{"message":"Invalid value: 'input_video_reference'"}}"""
        send(null)
        assertEquals(1, uploads); assertEquals(2, requests.size); assertEquals(0, confirmed)
        assertTrue(requests.last().toString().contains("视频没有直接上传"))
        assertTrue(deleted.await(5, TimeUnit.SECONDS))
    }
    @Test fun modelPayloadLimitFallsBackOnlyOnce() {
        responseStatus = 413; send(null)
        assertEquals(1, uploads); assertEquals(2, requests.size); assertEquals(0, confirmed)
        assertFalse(requests.last().toString().contains("video_read"))
    }
    @Test fun purposeDiagnosticStillRedactedForOtherErrors() {
        val text = rejection(400, """{"error":{"message":"Check account fixture https://hidden.invalid/path", "param":"purpose", "type":"validation_error","code":"bad_account"},"request_id":"req-video-1"}""")
        for (part in listOf("Check account", "涉及字段：purpose", "bad_account", "validation_error", "req-video-1"))
            assertTrue(text, text.contains(part))
        assertFalse(text.contains("fixture")); assertFalse(text.contains("hidden.invalid"))
        assertTrue(DiagnosticEvent.RESPONSES_VIDEO_FILES_HTTP_400 in events)
        assertTrue(DiagnosticEvent.RESPONSES_VIDEO_FILES_REASON_PRESENT in events)
    }
    @Test fun nestedValidationDoesNotEchoInput() {
        val text = rejection(422, """{"detail":[{"loc":["body","expires_after","seconds"],"type":"value_error","msg":"check account","input":"private-media"}]}""")
        assertTrue(text.contains("expires_after[seconds]")); assertTrue(text.contains("check account"))
        assertFalse(text.contains("private-media"))
    }
    @Test fun malformedBodyStillReportsStatus() {
        val text = rejection(400, "<html>not-for-display</html>")
        assertFalse(text.contains("not-for-display"))
        assertTrue(DiagnosticEvent.RESPONSES_VIDEO_FILES_REASON_UNAVAILABLE in events)
    }
    @Test fun oversizedErrorIsNotPartiallyExported() {
        val text = rejection(503, """{"message":"not-for-display","extra":"${"a".repeat(17000)}"}""")
        assertFalse(text.contains("not-for-display"))
        assertTrue(DiagnosticEvent.RESPONSES_VIDEO_FILES_SERVER_ERROR in events)
    }
    @Test fun invalidSuccessReceiptIsNotAChatNetworkFailure() {
        receipt = """{"id":"bad-private-id"}"""
        val text = rejection(200, null)
        assertFalse(text.contains("bad-private-id")); assertTrue(text.contains("回执"))
        assertTrue(DiagnosticEvent.RESPONSES_VIDEO_FILES_RECEIPT_INVALID in events)
    }
    @Test fun relayMissingModelAfterRoutingFieldFallsBackOnce() {
        assertReferenceFallback(400, """{"error":{"type":"new_api_error","message":"Model name not specified, model name cannot be empty (request id: sample123)"}}""")
    }
    @Test fun routingErrorOnModelPostIsNotAnUploadRejection() {
        responseStatus = 400
        errorBody = """{"error":{"type":"new_api_error","message":"Model name not specified, model name cannot be empty"}}"""
        assertTrue(runCatching { send(null) }.exceptionOrNull() is ModelRequestException)
        assertEquals(1, requests.size); assertEquals(1, uploads); assertEquals(0, confirmed)
    }
    @Test fun retainedAudioAndFileVideoSurviveOnlyOwnEditAndRegeneration() {
        for (edit in listOf(false, true)) for (literal in listOf(marker, marker.replace("audio/mpeg", "video/mp4"))) {
            val original = row("question", emptyList(), "original\n$literal")
            val kept = if (!edit) original else row("question", emptyList(), "edited\n$literal")
            val r = revision(edit).copy(user = kept, originalUser = original, videos = emptyList(),
                original = listOf(original), regenerationRetained = if (edit) null else listOf(original))
            fun plan(msg: Message) = DirectMediaPlan.capture(config, msg, { error("not a structured video") },
                { error("must not open during selection") }, revision = r.copy(user = msg))
            val live = checkNotNull(plan(kept))
            assertEquals(1, live.media.size)
            assertNull(plan(row("question", emptyList(), "removed")))
            assertNull(plan(row("question", emptyList(), literal.replace("clip.mp3", "another.mp3"))))
            assertNull(plan(kept.copy(id = previous.id)))
            assertNull(live.forHistory(config, listOf(row("question", emptyList(), "$literal-extra"))))
        }
    }
    private val large by lazy { ByteArray(24_000_123) { (it * 31).toByte() } }
    private val largeDigest by lazy { MessageDigest.getInstance("SHA-256").digest(large).joinToString("") { "%02x".format(it.toInt() and 255) } }
    private val largeAudio get() = marker.replace(",123,$digest", ",${large.size},$largeDigest").replace("123 字节", "${large.size} 字节")

    @Test fun largeAudioIsUploadedAndConfirmedOnlyOnModelSuccess() {
        val literal = largeAudio
        val original = row("question", emptyList(), "listen\n$literal")
        val current = row("question", emptyList(), "edited\n$literal")
        val edit = revision(true).copy(user = current, originalUser = original, videos = emptyList(), original = listOf(original))
        val plan = checkNotNull(DirectMediaPlan.capture(config, current, { error("unexpected video") }, {
            opens++; large.inputStream()
        }, revision = edit) { ids, refs ->
            assertTrue(ids.isEmpty()); assertEquals(setOf(literal), refs); confirmed++
        })
        assertTrue(plan.inlineMedia.isEmpty()); assertTrue(plan.responseVideos.isEmpty()); assertEquals(1, plan.hostedMedia.size)
        audioUpload = true
        ResponsesModel(config, { Wire(it) }, null, sessionContext = SessionGatewayContext(current.conversationId, directMedia = plan))
            .open(listOf(current)).next(emptyList()) { }
        assertEquals(1, opens); assertEquals(1, uploads); assertEquals(1, confirmed)
        val request = requests.single()
        val part = request.getJSONArray("input").getJSONObject(0).getJSONArray("content").getJSONObject(1)
        assertEquals("input_audio", part.getString("type")); assertEquals("file-synthetic", part.getString("file_id"))
        assertFalse(part.has("audio_url")); assertFalse(request.toString().contains("video_read"))
        assertTrue(deleted.await(5, TimeUnit.SECONDS))
    }
    private var audioUpload = false
    private var startLocation = "https://fixture.invalid/upload/v1beta/files?upload_id=test"
    private val resource = "https://fixture.invalid/v1beta/files/test-123"
    private var starts = 0
    private var finalizes = 0
    private var geminiMime = "audio/mpeg"
    private inner class FilesWire(url: URL) : HttpsURLConnection(url) {
        val body = ByteArrayOutputStream()
        override fun connect() {}
        override fun disconnect() {}
        override fun usingProxy() = false
        override fun getCipherSuite() = "fixture"
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate> = emptyArray()
        override fun getOutputStream() = body
        override fun getContentType() = "text/event-stream; charset=utf-8"
        override fun getHeaderField(name: String?) = if (name.equals("X-Goog-Upload-URL", true)) startLocation else null
        override fun getResponseCode(): Int {
            assertEquals("fixture.invalid", url.host); assertFalse(instanceFollowRedirects)
            when {
                requestMethod == "DELETE" -> { assertEquals(resource, url.toString()); deleted.countDown() }
                url.path == "/upload/v1beta/files" && url.query == null -> {
                    starts++; assertEquals("start", getRequestProperty("X-Goog-Upload-Command"))
                    assertEquals(geminiMime, getRequestProperty("X-Goog-Upload-Header-Content-Type"))
                    assertEquals(large.size.toString(), getRequestProperty("X-Goog-Upload-Header-Content-Length"))
                }
                url.toString() == startLocation -> {
                    finalizes++; assertNull(getRequestProperty("x-goog-api-key"))
                    assertEquals("upload, finalize", getRequestProperty("X-Goog-Upload-Command"))
                    assertArrayEquals(large, body.toByteArray())
                }
                url.path.endsWith(":streamGenerateContent") -> {
                    assertEquals(0, confirmed); requests.add(JSONObject(body.toString("UTF-8")))
                }
                else -> error("unexpected Gemini destination")
            }
            return 200
        }
        override fun getInputStream() = (if (url.toString() == startLocation)
            """{"file":{"name":"files/test-123","uri":"$resource","state":"ACTIVE","sizeBytes":"${large.size}","mimeType":"$geminiMime"}}"""
        else """data: {"candidates":[{"index":0,"content":{"role":"model","parts":[{"text":"ok"}]},"finishReason":"STOP"}]}""" + "\n\n").byteInputStream()
    }
    private fun geminiSend(video: Boolean) {
        val settings = config.copy(protocol = ProviderProtocol.GEMINI, endpoint = "https://fixture.invalid")
        val current = if (video) {
            geminiMime = "video/mp4"
            row("question", listOf(clip.copy(bytes = large.size.toLong(), sha256 = largeDigest)))
        } else row("question", emptyList(), "listen\n$largeAudio")
        val plan = checkNotNull(DirectMediaPlan.capture(settings, current, { large.inputStream() }, { large.inputStream() },
            onAccepted = { _, _ -> confirmed++ }))
        assertEquals(1, plan.hostedMedia.size)
        NativeCompletionModel(settings, { FilesWire(it) }, sessionContext = SessionGatewayContext(current.conversationId, directMedia = plan))
            .open(listOf(current)).next(emptyList()) { }
        assertEquals(1, starts); assertEquals(1, finalizes); assertEquals(1, confirmed)
        val item = requests.single().getJSONArray("contents").getJSONObject(0).getJSONArray("parts").getJSONObject(1).getJSONObject("fileData")
        assertEquals(resource, item.getString("fileUri")); assertEquals(geminiMime, item.getString("mimeType"))
        assertTrue(deleted.await(5, TimeUnit.SECONDS))
    }
    @Test fun geminiLargeAudio() = geminiSend(false)
    @Test fun geminiLargeVideo() = geminiSend(true)
    @Test fun geminiForeignUploadLocationNeverReceivesBytes() {
        startLocation = "https://different.invalid/upload/v1beta/files?upload_id=test"
        assertTrue(runCatching { geminiSend(false) }.exceptionOrNull() is VideoUploadException)
        assertEquals(1, starts); assertEquals(0, finalizes); assertTrue(requests.isEmpty()); assertEquals(0, confirmed)
    }
}
