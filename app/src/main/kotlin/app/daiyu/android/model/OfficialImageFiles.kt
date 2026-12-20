package app.daiyu.android.model

import app.daiyu.android.model.images.FrozenMessageImagePlan
import app.daiyu.android.storage.ModelSettings
import app.daiyu.android.diagnostics.DiagnosticEvent
import app.daiyu.android.domain.VideoUploadException
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.URL
import java.util.UUID
import javax.net.ssl.HttpsURLConnection

/** Independent, session-local registries. Image uploads are still official-only. Hosted
 * audio/video uses only the configured Responses endpoint's HTTPS sibling and never OAuth. */
internal class OfficialImageFiles(
    private val settings: ModelSettings,
    private val connect: ((URL) -> HttpsURLConnection)?,
    private val cancelled: () -> Boolean,
    private val mediaRegistry: Boolean = false,
    private val beforeConnect: () -> Unit = {},
    private val onConnection: (ModelHttpConnection?) -> Unit,
) {
    private val files = linkedMapOf<String, String>()
    private val filesUrl: String get() = if (mediaRegistry) checkNotNull(DirectMediaRoute.filesEndpoint(settings)) else FILES

    fun resolveMedia(request: JSONObject, plan: DirectMediaPlan) {
        check(mediaRegistry && plan.hostedMedia.isNotEmpty())
        val sources = plan.hostedMedia.associateBy { it.token }
        val input = request.getJSONArray("input")
        val slots = linkedMapOf<String, JSONObject>()
        for (i in 0 until input.length()) {
            val row = input.optJSONObject(i) ?: continue
            if (row.opt("role") != "user") continue
            val parts = row.optJSONArray("content") ?: continue
            for (j in 0 until parts.length()) {
                val node = parts.optJSONObject(j) ?: continue
                val audio = node.opt("type") == "input_audio" && node.has("file_id")
                if (!audio && node.opt("type") != "input_video_reference") continue
                val token = node.getString("file_id")
                require(token in sources && slots.put(token, node) == null)
                require(audio == plan.mediaMime(token).startsWith("audio/"))
                require(if (audio) node.length() == 2 else node.length() == 3 && node.opt("execution") == "server")
            }
        }
        require(sources.keys == slots.keys && request.opt("model") == settings.model)
        if (plan.responseVideos.isNotEmpty()) {
            val tools = request.optJSONArray("tools") ?: JSONArray().also { request.put("tools", it) }
            require((0 until tools.length()).none { tools.optJSONObject(it)?.opt("type") == "video_read" })
            tools.put(JSONObject().put("type", "video_read").put("execution", "server"))
        }
        for ((token, node) in slots) {
            active()
            val id = synchronized(files) { files[token] } ?: run {
                val audio = plan.mediaMime(token).startsWith("audio/")
                if (!audio) plan.record(DiagnosticEvent.RESPONSES_VIDEO_VERIFYING)
                withVerifiedMedia(sources.getValue(token), ::active) { frozen ->
                    plan.record(if (audio) DiagnosticEvent.RESPONSES_AUDIO_UPLOAD_STARTED else DiagnosticEvent.RESPONSES_VIDEO_UPLOAD_STARTED)
                    upload(frozen, plan.mediaMime(token), if (audio) null else plan::record).also { newId ->
                        synchronized(files) { files[token] = newId }
                        plan.record(if (audio) DiagnosticEvent.RESPONSES_AUDIO_UPLOADED else DiagnosticEvent.RESPONSES_VIDEO_UPLOADED)
                    }
                }
            }
            active()
            node.put("file_id", id)
        }
    }

    fun resolve(request: JSONObject, images: FrozenMessageImagePlan?): Set<String> {
        check(!mediaRegistry)
        if (images == null || !supported(settings)) return emptySet()
        val sources = images.media.associateBy { it.token }
        val replaced = mutableSetOf<String>()
        val input = requireNotNull(request.optJSONArray("input"))
        val slots = mutableListOf<Pair<JSONObject, StreamingMedia>>()
        for (row in 0 until input.length()) {
            val message = input.optJSONObject(row) ?: continue
            if (message.optString("role") != "user") continue
            val content = message.optJSONArray("content") ?: continue
            for (index in 0 until content.length()) {
                val node = content.optJSONObject(index) ?: continue
                if (node.optString("type") != "input_image") continue
                val url = node.opt("image_url") as? String ?: continue
                val source = sources[url.substringAfter("base64,", "")] ?: continue
                require(url.matches(Regex("data:image/(png|jpeg|webp);base64,${source.token}")))
                require(replaced.add(source.token)) { "Duplicate frozen image input" }
                slots += node to source
            }
        }
        require(replaced == sources.keys) { "Frozen image inputs changed before upload" }
        for ((node, source) in slots) {
            active()
            val mime = node.getString("image_url").substringAfter("data:").substringBefore(';')
            val id = synchronized(files) { files[source.token] } ?: upload(source, mime).also { newId ->
                synchronized(files) { files[source.token] = newId }
            }
            active()
            node.remove("image_url"); node.put("file_id", id)
        }
        require(replaced == sources.keys) { "Frozen image inputs changed before upload" }
        return replaced
    }

    private fun upload(source: StreamingMedia, mime: String, videoEvent: ((DiagnosticEvent) -> Unit)? = null): String {
        active()
        val audio = mime in DirectMediaRoute.audioFormats
        check(mediaRegistry == (audio || mime in DirectMediaRoute.videoExtensions))
        val purpose = if (mediaRegistry) "user_data" else "vision"
        val filename = when (mime) {
            in DirectMediaRoute.audioFormats -> "audio.${DirectMediaRoute.audioFormats.getValue(mime)}"
            in DirectMediaRoute.videoExtensions -> "video.${DirectMediaRoute.videoExtensions.getValue(mime)}"
            "image/png" -> "image.png"
            "image/webp" -> "image.webp"
            else -> "image.jpg"
        }
        val boundary = "daiyu-${UUID.randomUUID()}"
        // Compatible gateways can route /files by model. Send it before the binary part,
        // never as a URL parameter, and leave the official endpoint and image path unchanged.
        val routing = if (mediaRegistry && !URI(filesUrl).host.equals("api.openai.com", true)) {
            require(settings.model.isNotBlank() && settings.model.none { it.isISOControl() })
            "--$boundary\r\nContent-Disposition: form-data; name=\"model\"\r\n\r\n${settings.model}\r\n"
        } else ""
        val prefix = (routing + "--$boundary\r\nContent-Disposition: form-data; name=\"purpose\"\r\n\r\n$purpose\r\n" +
            "--$boundary\r\nContent-Disposition: form-data; name=\"expires_after[anchor]\"\r\n\r\ncreated_at\r\n" +
            "--$boundary\r\nContent-Disposition: form-data; name=\"expires_after[seconds]\"\r\n\r\n3600\r\n" +
            "--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"$filename\"\r\n" +
            "Content-Type: $mime\r\n\r\n").toByteArray(Charsets.UTF_8)
        val suffix = "\r\n--$boundary--\r\n".toByteArray(Charsets.UTF_8)
        var received: Int? = null
        val connection = ModelHttpTransport.open(URL(filesUrl), connect, beforeConnect)
        try {
            onConnection(connection); active()
            configure(connection, "POST")
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            connection.send(prefix.size.toLong() + source.bytes + suffix.size) { output ->
                output.write(prefix)
                source.open().use { input ->
                    val digest = java.security.MessageDigest.getInstance("SHA-256")
                    val buffer = ByteArray(64 * 1024)
                    var count = 0L
                    while (true) {
                        active()
                        val read = input.read(buffer)
                        if (read < 0) break
                        if (read == 0) continue
                        count += read
                        require(count <= source.bytes)
                        digest.update(buffer, 0, read); output.write(buffer, 0, read)
                    }
                    require(count == source.bytes && digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) } == source.sha256)
                }
                output.write(suffix)
            }
            val status = connection.responseCode { videoEvent?.invoke(DiagnosticEvent.RESPONSES_VIDEO_UPLOAD_SENT) }
            received = status.takeIf { it in 100..599 }
            videoEvent?.invoke(when (status) {
                in 200..299 -> DiagnosticEvent.RESPONSES_VIDEO_FILES_RECEIPT
                401, 403 -> DiagnosticEvent.RESPONSES_VIDEO_FILES_DENIED
                413 -> DiagnosticEvent.RESPONSES_VIDEO_FILES_TOO_LARGE
                400 -> DiagnosticEvent.RESPONSES_VIDEO_FILES_HTTP_400
                422 -> DiagnosticEvent.RESPONSES_VIDEO_FILES_HTTP_422
                429 -> DiagnosticEvent.RESPONSES_VIDEO_FILES_RATE_LIMIT
                in 500..599 -> DiagnosticEvent.RESPONSES_VIDEO_FILES_SERVER_ERROR
                else -> DiagnosticEvent.RESPONSES_VIDEO_FILES_HTTP_ERROR
            })
            if (mediaRegistry && status in setOf(404, 405, 413, 415, 501)) throw MediaFilesUnsupported(audio)
            if (mediaRegistry && status !in 200..299) {
                val failure = if (status in 300..599) ProviderHttpFailure.videoUpload(connection, status, cancelled,
                    listOf(settings.apiKey, boundary, source.sha256)) else VideoUploadException(received)
                active()
                when (failure.uploadField) {
                    VideoUploadException.Field.FILE -> DiagnosticEvent.RESPONSES_VIDEO_FILES_FIELD_FILE
                    VideoUploadException.Field.PURPOSE -> DiagnosticEvent.RESPONSES_VIDEO_FILES_FIELD_PURPOSE
                    null -> null
                    else -> DiagnosticEvent.RESPONSES_VIDEO_FILES_FIELD_EXPIRY
                }?.let { videoEvent?.invoke(it) }
                videoEvent?.invoke(if (failure.provider?.message != null) DiagnosticEvent.RESPONSES_VIDEO_FILES_REASON_PRESENT
                    else DiagnosticEvent.RESPONSES_VIDEO_FILES_REASON_UNAVAILABLE)
                if (failure.rejectsUpload()) throw MediaFilesUnsupported(audio)
                if (audio) throw VideoUploadException(failure.status, failure.provider, failure.uploadField, audio = true)
                throw failure
            }
            require(status in 200..299) { "文件上传失败（HTTP $status）" }
            val response = connection.inputStream.use { input ->
                val out = ByteArrayOutputStream(); val buffer = ByteArray(4096)
                while (true) {
                    active(); val count = input.read(buffer)
                    if (count < 0) break
                    require(out.size() + count <= 32768)
                    out.write(buffer, 0, count)
                }
                JSONObject(out.toString("UTF-8"))
            }
            val id = response.opt("id") as? String ?: error("无效文件上传回执")
            if (mediaRegistry) {
                require(!response.has("purpose") || response.opt("purpose") == "user_data")
                require(!response.has("bytes") || response.optLong("bytes", -1) == source.bytes)
            }
            require(id.matches(Regex("file-[A-Za-z0-9_-]{1,200}"))) { "无效文件上传回执" }
            return id
        } catch (failure: Exception) {
            if (!mediaRegistry || failure is MediaFilesUnsupported || failure is VideoUploadException ||
                failure is InterruptedException || failure is java.util.concurrent.CancellationException ||
                failure is DirectSourceUnavailable) throw failure
            active()
            videoEvent?.invoke(if (received == null) DiagnosticEvent.RESPONSES_VIDEO_FILES_TRANSPORT_FAILED
                else DiagnosticEvent.RESPONSES_VIDEO_FILES_RECEIPT_INVALID)
            throw VideoUploadException(received, audio = audio)
        } finally { onConnection(null); connection.disconnect() }
    }

    /** Cleanup never changes the already received model result or retries an upload. */
    fun close() {
        val ids = synchronized(files) { files.values.toList().also { files.clear() } }
        ids.forEach { id ->
            try {
                val connection = ModelHttpTransport.open(URL("$filesUrl/$id"), connect)
                try { configure(connection, "DELETE"); connection.connectTimeout = 3000; connection.readTimeout = 3000; connection.responseCode() }
                finally { connection.disconnect() }
            } catch (_: Exception) { /* The remote file may expire or require manual deletion. */ }
        }
    }
    fun closeAsync() {
        // One bounded cleanup worker; cancel itself never waits for remote DELETE.
        if (synchronized(files) { files.isEmpty() }) return
        CLEANUP.execute { close() }
    }
    private fun configure(connection: ModelHttpConnection, method: String) {
        connection.requestMethod = method
        connection.instanceFollowRedirects = false
        connection.connectTimeout = 20_000; connection.readTimeout = 60_000
        if (mediaRegistry) settings.customHeaders.applyTo(connection)
        connection.setRequestProperty("Authorization", "Bearer ${settings.apiKey}")
    }
    private fun active() { if (cancelled() || Thread.currentThread().isInterrupted) throw InterruptedException() }

    companion object {
        private val CLEANUP = java.util.concurrent.Executors.newSingleThreadExecutor { task ->
            Thread(task, "daiyu-file-cleanup").apply { isDaemon = true }
        }
        private const val FILES = "https://api.openai.com/v1/files"
        fun supported(settings: ModelSettings): Boolean {
            if (settings.protocol != ProviderProtocol.RESPONSES || settings.oauth != null ||
                !settings.customHeaders.isEmpty || settings.apiKey.isBlank()) return false
            val endpoint = URI(settings.requestEndpoint())
            return endpoint.scheme == "https" && endpoint.host == "api.openai.com" &&
                endpoint.port == -1 && endpoint.rawUserInfo == null && endpoint.rawPath == "/v1/responses" &&
                endpoint.rawQuery == null && endpoint.rawFragment == null
        }
    }
}

// Only an explicit upload contract rejection may fall back. A bare 400/422 may be billing or auth.
internal fun VideoUploadException.rejectsUpload(): Boolean {
    if (status != 400 && status != 422) return false
    val reason = provider?.message.orEmpty()
    // The relay received the routing field but cannot parse this multipart endpoint.
    if (provider?.type == "new_api_error" && provider?.code.isNullOrBlank() &&
        Regex("""Model name not specified, model name cannot be empty(?:\s*\(request id: [A-Za-z0-9._:-]{1,128}\))?\.?""",
            RegexOption.IGNORE_CASE).matches(reason.trim())) return true
    val field = """(?:purpose|expires_after|file (?:type|format|size)|(?:video|audio)(?: file| format)?|mime type|media type)"""
    val denied = """(?:unsupported|not supported|unknown|unrecognized|not allowed|too large|invalid|不支持|过大|超限)"""
    return provider?.code in setOf("unsupported_file_type", "file_too_large", "invalid_purpose", "unsupported_media_type") ||
        (uploadField != null && Regex(denied, RegexOption.IGNORE_CASE).matches(reason.trim().trimEnd('.'))) ||
        Regex("""\b$denied[: '\"]+$field\b|\b$field (?:is )?$denied\b|不支持(?:上传)?(?:视频|音频)|(?:视频|音频)(?:格式不支持|过大)""",
            RegexOption.IGNORE_CASE).containsMatchIn(reason)
}
