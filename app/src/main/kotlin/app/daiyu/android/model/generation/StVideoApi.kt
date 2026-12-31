package app.daiyu.android.model.generation

import app.daiyu.android.GeneratedReplyVideo
import app.daiyu.android.GenerationHttpStatusException
import app.daiyu.android.GenerationPublicNetworkHttp
import app.daiyu.android.diagnostics.VideoChatTrace
import app.daiyu.android.domain.ModelRequestKind
import app.daiyu.android.model.MessagesRequest
import app.daiyu.android.model.StreamingMedia
import app.daiyu.android.storage.ModelSettings
import java.io.File
import java.io.IOException
import java.net.URI
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.ResponseBody
import okio.BufferedSink
import org.json.JSONArray
import org.json.JSONObject

/** One selected ST connection. No discovery by model, server-supplied URL, redirect or POST retry. */
internal class StVideoApi(
    private val settings: ModelSettings,
    private val revoked: () -> Boolean = { false },
    private val calls: Call.Factory? = null,
    private val trace: VideoChatTrace? = null,
) {
    private val stopped = CountDownLatch(1)
    private val active = AtomicReference<Call?>()
    private val submitted = AtomicBoolean()
    private val host = requireNotNull(URI(settings.endpoint).host).lowercase()
    private val base = "https://$host/v1"
    private val client by lazy { calls ?: GenerationPublicNetworkHttp.clientFor(host, isCancelled = ::cancelled) }
    init {
        require(StVideoSpec.applies(settings) && settings.oauth == null && settings.apiKey.isNotBlank())
    }

    fun verify(ticket: StVideoTask.Ticket) = ticket.verify(settings)

    fun cancel() {
        stopped.countDown()
        active.get()?.cancel()
    }
    private fun cancelled() = stopped.count == 0L || Thread.currentThread().isInterrupted || revoked()
    private fun ensureActive() { if (cancelled()) throw java.util.concurrent.CancellationException() }
    fun pause() {
        ensureActive()
        stopped.await(15, TimeUnit.SECONDS)
        ensureActive()
    }

    private fun <T> request(path: String, post: RequestBody? = null, read: (ResponseBody) -> T): T {
        ensureActive()
        val builder = Request.Builder().url(base + path).header("Authorization", "Bearer ${settings.apiKey}")
            .header("Accept-Encoding", "identity")
        val headers = JSONObject(settings.customHeaders.encode())
        headers.keys().forEach { builder.header(it, headers.getString(it)) }
        if (post != null) builder.post(object : RequestBody() {
            private val started = AtomicBoolean()
            override fun contentType() = post.contentType()
            override fun contentLength() = post.contentLength()
            override fun isOneShot() = true
            override fun writeTo(sink: BufferedSink) {
                ensureActive()
                check(started.compareAndSet(false, true))
                post.writeTo(sink)
            }
        })
        val call = client.newCall(builder.build())
        check(active.compareAndSet(null, call))
        val diagnostic = if (path == "/videos" && post != null) trace?.Request(ModelRequestKind.POST) else null
        try {
            ensureActive()
            diagnostic?.sent()
            call.execute().use { response ->
                if (!response.isSuccessful) throw GenerationHttpStatusException(response.code)
                diagnostic?.headers(response.code)
                require(response.header("Content-Encoding")?.equals("identity", true) != false)
                require(response.code != 206)
                return read(requireNotNull(response.body))
            }
        } catch (error: Exception) {
            if (error is GenerationHttpStatusException) diagnostic?.headers(error.statusCode)
            diagnostic?.failure(error)
            throw error
        } finally {
            active.compareAndSet(call, null)
            diagnostic?.closed(cancelled(), false)
        }
    }

    private fun json(path: String, body: RequestBody? = null) = request(path, body) { response ->
        val max = 512 * 1024L
        require(response.contentLength() <= max && !response.source().request(max + 1))
        MessagesRequest.jsonObject(response.source().readUtf8(), 32, true)
    }

    /** Validate the whole selection before the first upload; preserve the order of local originals. */
    class Picture(val mime: String, val source: StreamingMedia) {
        private val extension get() = when (mime) {
            "image/jpeg" -> "jpg"
            "image/png" -> "png"
            "image/webp" -> "webp"
            "image/gif" -> "gif"
            "image/bmp" -> "bmp"
            else -> error("unsupported picture")
        }
        fun validate(h3: Boolean) {
            require(extension.isNotBlank() && (h3 || mime == "image/jpeg" || mime == "image/png"))
            require(source.bytes in 1L..(if (h3) 20L * 1024 * 1024 else 30_000_000L))
        }
        fun add(builder: MultipartBody.Builder, field: String, guard: () -> Unit) {
            builder.addFormDataPart(field, "frame.$extension", object : RequestBody() {
                override fun contentType() = mime.toMediaType()
                override fun contentLength() = source.bytes
                override fun writeTo(sink: BufferedSink) {
                    val hash = MessageDigest.getInstance("SHA-256")
                    var n = 0L
                    source.open().use { input ->
                        val buffer = ByteArray(32 * 1024)
                        while (true) {
                            guard()
                            val count = input.read(buffer)
                            if (count < 0) break
                            n += count
                            if (count == 0 || n > source.bytes) throw IOException("image length")
                            hash.update(buffer, 0, count)
                            sink.write(buffer, 0, count)
                        }
                    }
                    if (n != source.bytes || !hash.digest().toHexString().equals(source.sha256, true))
                        throw IOException("image changed")
                }
            })
        }
    }
    private fun form() = MultipartBody.Builder().setType(MultipartBody.FORM)
    private fun upload(picture: Picture): String {
        val body = form().addFormDataPart("kind", "image")
        picture.add(body, "file", ::ensureActive)
        val result = json("/h3/uploads", body.build())
        require(result.opt("code") == 0)
        return checkedId(result.getJSONObject("data").opt("ref"))
    }

    /** Only this method may POST. Return an ID even if status is missing; persist before interpreting it. */
    fun submit(prompt: String, pictures: List<Picture>, option: MediaOption): String {
        check(submitted.compareAndSet(false, true))
        val payload = validate(settings, prompt, pictures, option)
        val refs = mutableListOf<String>()
        val body = if (pictures.isEmpty() || settings.model == H3) {
            if (pictures.isNotEmpty()) {
                pictures.forEach { refs.add(upload(it)) }
                payload.put("images", JSONArray(refs))
            }
            payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType())
        } else {
            val form = form()
            payload.keys().forEach { name -> form.addFormDataPart(name, payload.get(name).toString()) }
            pictures.forEachIndexed { i, picture ->
                val field = StVideoSpec.imageField(settings.model, i)
                picture.add(form, field, ::ensureActive)
            }
            form.build()
        }
        val task = json("/videos", body)
        val id = checkedId(task.opt("id"))
        require(id !in refs && (!task.has("model") || task.opt("model") == settings.model))
        return id
    }

    data class State(val status: String, val progress: Int?) {
        val waiting get() = status == "queued" || status == "in_progress"
        val label get() = when (status) {
            "queued" -> "正在排队"
            "in_progress" -> "正在生成" + (progress?.takeIf { it in 1..99 }?.let { " · $it%" } ?: "")
            "completed" -> "视频已生成"
            else -> "视频生成失败"
        }
    }
    private var pollCount = 0
    fun query(id: String): State {
        val start = System.nanoTime()
        val number = ++pollCount
        var result: State? = null
        var failure = "invalid_response"
        var httpCode = -1
        try {
            val row = json("/videos/${checkedId(id)}")
            return parseState(row, id, settings.model).also { result = it }
        } catch (e: Exception) {
            failure = when {
                cancelled() -> "cancelled"
                e is GenerationHttpStatusException -> { httpCode = e.statusCode; "http_error" }
                e is java.io.IOException -> "network_error"
                else -> "invalid_response"
            }
            throw e
        } finally {
            trace?.videoPoll(number, (System.nanoTime() - start) / 1_000_000,
                result?.status ?: failure, result?.progress, httpCode)
        }
    }

    /** Manual §§03,05B: even for H3 the unified task supports authenticated /content.
     * Do not use the optional temporary signed URL or forward a credential to its host. */
    fun download(id: String, file: File) = request("/videos/${checkedId(id)}/content") { body ->
        val type = body.contentType()?.toString()?.substringBefore(';')?.lowercase().orEmpty()
        require(type.startsWith("video/") || type == "application/octet-stream")
        val limit = GenerationRequestPlan.MAX_VIDEO_BYTES
        require(body.contentLength() <= limit)
        file.outputStream().use { GeneratedReplyVideo.copyBounded(body.byteStream(), it, limit, cancelled = ::cancelled) }
        require(body.contentLength() < 0 || file.length() == body.contentLength())
        ensureActive()
        val header = ByteArray(12)
        file.inputStream().buffered().use { java.io.DataInputStream(it).readFully(header) }
        require(GenerationVideoCodec.sniffMime(header) == "video/mp4")
    }

    companion object {
        const val H3 = "Minmax-H3-0.8元/每次"
        fun parseState(row: JSONObject, id: String, model: String): State {
            require(row.opt("id") == checkedId(id) && (!row.has("model") || row.opt("model") == model))
            val status = row.get("status") as String
            require(status in setOf("queued", "in_progress", "completed", "failed"))
            val number = (row.opt("progress") as? Number)?.toDouble()
            return State(status, number?.takeIf { it in 0.0..100.0 && it % 1.0 == 0.0 }?.toInt())
        }
        fun checkedId(value: Any?): String {
            require(value is String && value.matches(Regex("task_[A-Za-z0-9_-]{1,192}")))
            return value
        }
        fun validate(settings: ModelSettings, prompt: String, pictures: List<Picture>, option: MediaOption): JSONObject {
            require(prompt.isNotBlank() && StVideoSpec.applies(settings))
            MediaWirePlan.validateSt(settings)
            require(pictures.size <= StVideoSpec.maxInputs(settings.model))
            pictures.forEach { it.validate(settings.model == H3) }
            val params = StVideoSpec.parameters(settings.model, pictures.isNotEmpty(), option)
            return params.put("model", settings.model).put("prompt", prompt)
        }
    }
}
