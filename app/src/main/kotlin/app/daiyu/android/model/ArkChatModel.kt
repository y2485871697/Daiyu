package app.daiyu.android.model

import app.daiyu.android.GeneratedVideoLink
import app.daiyu.android.domain.*
import app.daiyu.android.model.generation.ArkParameters
import app.daiyu.android.model.generation.GenerationIo
import app.daiyu.android.model.images.FrozenMessageImagePlan
import app.daiyu.android.model.sessiongateway.SessionGatewayContext
import java.io.ByteArrayOutputStream
import java.net.URL
import java.nio.ByteBuffer
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONObject

/** Dedicated Ark endpoints take the current user turn, not chat history, tools or hidden instructions.
 * Only the original task id may be polled, on the same origin. No resume/retry interface. */
internal class ArkChatModel(private val provider: ProviderSnapshot, private val context: SessionGatewayContext,
    private val connect: (URL) -> ModelHttpConnection = { ModelHttpTransport.open(it, null) },
    private val intervalMs: Long = 3000L) : ModelPort {
    private val permit = requireNotNull(context.mediaSend).also { require(it.arkDirect) }
    private val settings = provider.asModelSettings()
    private val endpoint = ArkParameters.endpoint(settings, permit.video)
    override fun open(history: List<Message>) = session(history, null)
    override fun open(history: List<Message>, definitions: List<ToolDefinition>) = open(history)
    override fun open(history: List<Message>, definitions: List<ToolDefinition>, images: ModelImagePlan) =
        session(history, images as FrozenMessageImagePlan)

    private fun session(history: List<Message>, plan: FrozenMessageImagePlan?): ModelSession {
        plan?.validate(settings, provider.protocol, provider.imageInputSupported, history)
        val messages = FrozenMessageImagePlan.snapshot(history)
        val user = messages.last { it.role == Message.USER_ROLE }
        require(user.conversationId == context.conversationId)
        val text = user.blocks.filterIsInstance<MessageBlock.Text>().joinToString("\n") { it.text }
        val pictures = user.blocks.filterIsInstance<MessageBlock.Image>()
        val media = plan?.media.orEmpty().takeLast(pictures.size)
        require(media.size == pictures.size && (pictures.isEmpty() || user === messages.last { row -> row.blocks.any { it is MessageBlock.Image } }))
        val data = pictures.zip(media).map { (block, source) ->
            require(block.reference.sha256 == source.sha256 && block.reference.bytes.toLong() == source.bytes)
            "data:${block.reference.mime};base64,${source.token}"
        }
        return object : ModelSession {
            private val stop = CountDownLatch(1)
            @Volatile private var active: ModelHttpConnection? = null
            private fun stopped() = stop.count == 0L || Thread.currentThread().isInterrupted
            private fun checkActive() { if (stopped()) throw InterruptedException() }
            override fun cancel() { stop.countDown(); active?.disconnect() }
            private val trace = context.videoChatTrace?.Request(ModelRequestKind.POST)

            override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                require(outputs.isEmpty())
                checkActive()
                val publish = if (!permit.video) requireNotNull(context.publishReplyImage) else null
                val request = permit.arkBody(settings, text, data)
                trace?.inspect(request)
                val event = try {
                    val response = PreparedRequestBody.prepareBound(request, media, !permit.video, ::stopped).use {
                        exchange(endpoint, it)
                    }
                    checkActive()
                    if (publish != null) {
                        val rows = response.getJSONArray("data")
                        require(rows.length() == 1)
                        val raw = rows.getJSONObject(0).get("b64_json") as String
                        require(raw.length in 1..ResponsesImageOutput.MAX_BYTES / 3 * 4)
                        val bytes = Base64.getDecoder().decode(raw)
                        require(bytes.size in 1..ResponsesImageOutput.MAX_BYTES)
                        checkActive()
                        ModelEvent.TextFinal(publish(bytes), ResponsesImageOutput.LABEL)
                    } else poll(response.get("id") as String)
                } catch (e: Exception) {
                    trace?.failure(e)
                    checkActive()
                    throw when (e) {
                        is InterruptedException, is ModelRequestException -> e
                        is java.net.SocketTimeoutException -> ModelRequestException(ModelFailure.TIMEOUT)
                        is java.io.IOException -> ModelRequestException(ModelFailure.NETWORK)
                        else -> ModelRequestException(ModelFailure.PROTOCOL)
                    }
                }
                checkActive()
                sink(event)
                trace?.complete()
            }

            private fun poll(id: String): ModelEvent.TextFinal {
                require(GenerationIo.validTaskId(id))
                val start = System.nanoTime()
                repeat(300) {
                    if (stop.await(intervalMs, TimeUnit.MILLISECONDS)) throw InterruptedException()
                    if (System.nanoTime() - start >= TimeUnit.MINUTES.toNanos(15)) throw ModelRequestException(ModelFailure.TIMEOUT)
                    val row = exchange("$endpoint/$id", null)
                    require(row.opt("id") == id)
                    when (row.opt("status")) {
                        "queued", "running" -> Unit
                        "succeeded" -> {
                            val link = row.getJSONObject("content").get("video_url") as String
                            val video = "<video controls src=\"${link.replace("&", "&amp;")}\"></video>"
                            require(GeneratedVideoLink.parse(video)?.toString() == link)
                            return ModelEvent.TextFinal("ark-video", video)
                        }
                        "failed", "cancelled", "expired" -> throw ModelRequestException(ModelFailure.REQUEST)
                        else -> throw ModelRequestException(ModelFailure.PROTOCOL)
                    }
                }
                throw ModelRequestException(ModelFailure.TIMEOUT)
            }

            private fun exchange(url: String, body: PreparedRequestBody?): JSONObject {
                checkActive()
                val connection = connect(URL(url))
                active = connection
                try {
                    checkActive()
                    connection.instanceFollowRedirects = false
                    connection.requestMethod = if (body == null) "GET" else "POST"
                    connection.doOutput = body != null
                    connection.connectTimeout = 20000
                    connection.readTimeout = if (permit.video) 60000 else 600000
                    connection.setRequestProperty("Authorization", "Bearer ${settings.apiKey}")
                    connection.setRequestProperty("Accept", "application/json")
                    settings.customHeaders.applyTo(connection)
                    if (body != null) {
                        connection.setRequestProperty("Content-Type", "application/json")
                        connection.send(body.size.toLong()) { body.writeTo(it, ::stopped) }
                    }
                    checkActive()
                    val code = connection.responseCode { if (body != null) trace?.sent() }
                    if (body != null) trace?.headers(code)
                    if (code !in 200..299) throw ModelRequestException(when (code) {
                        401 -> ModelFailure.AUTHENTICATION
                        403 -> ModelFailure.PERMISSION
                        429 -> ModelFailure.RATE_LIMIT
                        in 300..399 -> ModelFailure.REDIRECT
                        in 500..599 -> ModelFailure.SERVER
                        else -> ModelFailure.REQUEST
                    }, ModelRequestDiagnostic(httpStatus = code.takeIf { it in 300..599 }))
                    val limit = if (permit.video) 256 * 1024 else ResponsesImageOutput.FRAME_LIMIT
                    val bytes = ByteArrayOutputStream()
                    connection.inputStream.use { stream ->
                        val buffer = ByteArray(16384)
                        while (true) {
                            checkActive()
                            val count = stream.read(buffer)
                            if (count < 0) break
                            require(count > 0 && bytes.size() + count <= limit)
                            bytes.write(buffer, 0, count)
                        }
                    }
                    val json = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes.toByteArray())).toString()
                    return MessagesRequest.jsonObject(json, 16, true).also { require(it.isNull("error")) }
                } finally { active = null; connection.disconnect() }
            }
        }
    }
}
