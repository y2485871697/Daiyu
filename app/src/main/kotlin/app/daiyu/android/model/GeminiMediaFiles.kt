package app.daiyu.android.model

import app.daiyu.android.diagnostics.DiagnosticEvent
import app.daiyu.android.domain.VideoUploadException
import app.daiyu.android.storage.ModelSettings
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.URL
import java.util.Base64
import java.util.concurrent.Executors
import javax.net.ssl.HttpsURLConnection
import org.json.JSONObject

/** Session-only Gemini Files handles. Never follow redirects, switch origins, or persist the
 * signed upload URL. Only a GET for an already uploaded file can be polled. */
internal class GeminiMediaFiles(
    private val settings: ModelSettings,
    private val connect: ((URL) -> HttpsURLConnection)?,
    private val beforeConnect: () -> Unit,
    private val cancelled: () -> Boolean,
    private val connection: (ModelHttpConnection?) -> Unit,
) {
    private val handles = linkedMapOf<String, String>()
    private val base by lazy { checkNotNull(root(settings)) }
    private fun active() { if (cancelled() || Thread.currentThread().isInterrupted) throw InterruptedException() }

    fun resolve(request: JSONObject, plan: DirectMediaPlan) {
        val sources = plan.hostedMedia.associateBy { it.token }
        val slots = linkedMapOf<String, JSONObject>()
        val rows = request.getJSONArray("contents")
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            val parts = row.getJSONArray("parts")
            for (j in 0 until parts.length()) {
                val part = parts.getJSONObject(j)
                require(!part.has("file_data"))
                if (!part.has("fileData")) continue
                val file = part.getJSONObject("fileData")
                val token = file.getString("fileUri")
                require(row.optString("role") == "user" && part.length() == 1 && file.length() == 2 &&
                    token in sources && slots.put(token, file) == null && file.opt("mimeType") == plan.mediaMime(token))
            }
        }
        require(sources.keys == slots.keys)
        for ((token, slot) in slots) {
            active()
            val uri = synchronized(handles) { handles[token] } ?: withVerifiedMedia(sources.getValue(token), ::active) { frozen ->
                plan.record(DiagnosticEvent.GEMINI_MEDIA_UPLOAD_STARTED)
                upload(token, frozen, plan.mediaMime(token)).also { plan.record(DiagnosticEvent.GEMINI_MEDIA_ACTIVE) }
            }
            active()
            slot.put("fileUri", uri)
        }
    }

    private fun upload(token: String, source: StreamingMedia, mime: String): String {
        val audio = mime.startsWith("audio/")
        var status: Int? = null
        fun <T> exchange(url: String, method: String, signed: Boolean = false,
                         prepare: (ModelHttpConnection) -> Unit = {}, read: (ModelHttpConnection) -> T): T {
            active(); status = null
            val conn = ModelHttpTransport.open(URL(url), connect, beforeConnect)
            try {
                connection(conn); active()
                conn.requestMethod = method; conn.doOutput = method == "POST"; conn.instanceFollowRedirects = false
                conn.connectTimeout = 20_000; conn.readTimeout = 90_000
                if (!signed) {
                    conn.setRequestProperty("x-goog-api-key", settings.apiKey)
                    settings.customHeaders.applyTo(conn)
                }
                prepare(conn); active()
                val code = conn.responseCode(); status = code; active()
                if (method == "POST" && code in setOf(404, 405, 413, 415, 501)) throw MediaFilesUnsupported(audio)
                if (method == "POST" && code in setOf(400, 422)) {
                    val failure = ProviderHttpFailure.videoUpload(conn, code, cancelled, listOf(settings.apiKey, url, source.sha256))
                    if (failure.rejectsUpload()) throw MediaFilesUnsupported(audio)
                }
                check(code in 200..299)
                return read(conn)
            } finally { connection(null); conn.disconnect() }
        }
        try {
            val start = "$base/upload/v1beta/files"
            val url = exchange(start, "POST", prepare = { conn ->
                conn.setRequestProperty("X-Goog-Upload-Protocol", "resumable")
                conn.setRequestProperty("X-Goog-Upload-Command", "start")
                conn.setRequestProperty("X-Goog-Upload-Header-Content-Length", source.bytes.toString())
                conn.setRequestProperty("X-Goog-Upload-Header-Content-Type", mime)
                conn.setRequestProperty("Content-Type", "application/json")
                val body = """{"file":{"display_name":"attachment"}}""".toByteArray()
                conn.send(body.size.toLong()) { it.write(body) }
            }) { checkNotNull(it.responseHeader("X-Goog-Upload-URL")) }
            val target = URI(url)
            require(target.rawQuery?.isNotEmpty() == true && target.rawFragment == null &&
                url.substringBefore('?') == start && url.length <= 8192)
            var file = exchange(url, "POST", signed = true, prepare = { conn ->
                conn.setRequestProperty("X-Goog-Upload-Offset", "0")
                conn.setRequestProperty("X-Goog-Upload-Command", "upload, finalize")
                conn.setRequestProperty("Content-Type", mime)
                conn.send(source.bytes) { out ->
                    source.open().use { input ->
                        val buf = ByteArray(65536); var total = 0L
                        while (true) {
                            active(); val n = input.read(buf); if (n < 0) break
                            total += n; check(n > 0 && total <= source.bytes); out.write(buf, 0, n)
                        }
                        check(total == source.bytes)
                    }
                }
            }) { json(it).getJSONObject("file") }
            val name = file.getString("name")
            require(name.matches(Regex("files/[a-z0-9-]{1,63}")))
            val uri = "$base/v1beta/$name"
            require(file.opt("uri") == uri)
            synchronized(handles) { handles[token] = uri }
            var polls = 0
            while (file.optString("state") == "PROCESSING") {
                active(); check(++polls <= 60)
                Thread.sleep(2000)
                file = exchange(uri, "GET") { json(it) }
                require(file.opt("name") == name && file.opt("uri") == uri)
            }
            require(file.opt("state") == "ACTIVE" && file.optLong("sizeBytes", -1L) == source.bytes &&
                DirectMediaRoute.canonicalMime(file.optString("mimeType")) == mime)
            if (file.has("sha256Hash")) {
                val hash = Base64.getDecoder().decode(file.getString("sha256Hash"))
                require(hash.joinToString("") { "%02x".format(it.toInt() and 255) } == source.sha256)
            }
            return uri
        } catch (e: Exception) {
            if (e is InterruptedException || e is java.util.concurrent.CancellationException || e is MediaFilesUnsupported) throw e
            active()
            throw VideoUploadException(status, audio = audio, gemini = true)
        }
    }

    private fun json(conn: ModelHttpConnection): JSONObject = conn.inputStream.use { input ->
        val out = ByteArrayOutputStream(); val buf = ByteArray(4096)
        while (true) {
            active(); val n = input.read(buf); if (n < 0) break
            require(n > 0 && out.size() + n <= 32768); out.write(buf, 0, n)
        }
        JSONObject(out.toString("UTF-8"))
    }

    fun closeAsync() {
        val uris = synchronized(handles) { handles.values.toSet().also { handles.clear() } }
        if (uris.isEmpty()) return
        cleanup.execute {
            for (uri in uris) runCatching {
                val conn = ModelHttpTransport.open(URL(uri), connect)
                try {
                    conn.requestMethod = "DELETE"; conn.instanceFollowRedirects = false
                    conn.connectTimeout = 3000; conn.readTimeout = 3000
                    conn.setRequestProperty("x-goog-api-key", settings.apiKey); settings.customHeaders.applyTo(conn)
                    conn.responseCode()
                } finally { conn.disconnect() }
            }
        }
    }

    companion object {
        private val cleanup = Executors.newSingleThreadExecutor { Thread(it, "gemini-file-cleanup").apply { isDaemon = true } }
        fun root(settings: ModelSettings): String? {
            if (settings.protocol != ProviderProtocol.GEMINI || settings.apiKey.isBlank() || settings.oauth != null) return null
            val uri = URI(settings.requestEndpoint())
            if (uri.scheme != "https" || uri.host.isNullOrBlank() || uri.rawUserInfo != null || uri.rawFragment != null ||
                uri.rawQuery != "alt=sse" || uri.normalize() != uri || uri.rawPath != uri.path) return null
            val suffix = "/v1beta/models/${settings.model.removePrefix("models/")}:streamGenerateContent"
            if (!uri.path.endsWith(suffix)) return null
            return "https://${uri.rawAuthority}${uri.path.removeSuffix(suffix)}"
        }
    }
}
