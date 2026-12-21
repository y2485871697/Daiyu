package app.daiyu.android.model.generation

import app.daiyu.android.diagnostics.RuntimeDiagnostics.Code
import app.daiyu.android.model.LookupBrowserTrace
import app.daiyu.android.model.LookupBrowserTrace.IndexStage
import app.daiyu.android.model.LookupBrowserTrace.ReadTarget
import app.daiyu.android.model.LookupBrowserTrace.ReadReject
import app.daiyu.android.PublicReadFailure
import app.daiyu.android.model.LookupSearchTrace
import app.daiyu.android.model.MessagesRequest
import app.daiyu.android.model.ProviderProtocol
import java.nio.ByteBuffer
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import org.json.JSONObject

/** A document cannot be constructed from a model answer, search hit or user-supplied address. */
internal class MediaLookupDocument private constructor(
    private val target: MediaTarget, private val guide: MediaPublicGuide,
) {
    val excerpt get() = guide.excerpt
    val source get() = guide.source
    fun direct() = MediaParameterTable.read(target, guide) ?: MediaFieldTable.read(target, guide)
        ?: MediaTypedFields.read(target, guide)
    companion object {
        fun rendered(t: MediaTarget, url: String, text: String, sensitive: (String) -> Boolean) =
            MediaLookupDocument(t, MediaPublicGuide.rendered(t, url, text, sensitive))

        suspend fun fromIndex(target: MediaTarget, http: GenerationHttp, progress: () -> Unit,
            sensitive: (String) -> Boolean): MediaLookupEvidence {
            val result = try {
                val guide = MediaPublicGuide.find(target, http, progress, sensitive, indexOnly = true)
                currentCoroutineContext().ensureActive()
                val trace = currentCoroutineContext()[LookupBrowserTrace]
                trace?.indexStage = IndexStage.TABLE
                MediaLookupDocument(target, guide).direct()?.takeIf { it.selectable }.also {
                    if (it == null) trace?.indexStage = IndexStage.NO_OPTIONS
                }
            } catch (_: MediaLookupFailure) {
                // The ordinary direct reader's error says no model ran. Selection already ran here.
                null
            }
            currentCoroutineContext().ensureActive()
            return result ?: throw MediaLookupFailure("查询模型未选定接口页，公开索引也未能核实可用参数", Code.LOOKUP_DOCUMENT)
        }

        suspend fun load(target: MediaTarget, http: GenerationHttp, trace: LookupSearchTrace?,
            progress: () -> Unit = {}, sensitive: (String) -> Boolean = { false }): MediaLookupDocument {
            trace?.sourceForm = LookupSearchTrace.SourceForm.DOCUMENT
            val guide = MediaPublicGuide.find(target, http, progress, sensitive)
            trace?.captureLink("DOCUMENT", guide.source, mediaInputMode(target.video, target.hasImage), JSONObject())
            trace?.sourceCount = 1
            return MediaLookupDocument(target, guide)
        }

        internal suspend fun read(http: GenerationHttp, url: String, limit: Int, kind: String,
            search: Boolean = false, guide: Boolean = false): String {
            val trace = currentCoroutineContext()[LookupBrowserTrace]?.takeIf { it.indexStage != null }
            val target = when {
                search -> ReadTarget.SEARCH
                url.substringAfter("://").substringAfter('/', "").isEmpty() -> ReadTarget.HOME
                url.substringAfter("://").substringAfter('/', "") == "llms.txt" -> ReadTarget.ROOT_INDEX
                url.endsWith("/llms.txt") -> ReadTarget.CHILD_INDEX
                else -> ReadTarget.DOCUMENT
            }
            val response = suspendCancellableCoroutine<GenerationHttpResponse> { continuation ->
                val cancel = GenerationCancellation()
                continuation.invokeOnCancellation { cancel.cancel() }
                try {
                    continuation.context.ensureActive()
                    continuation.resume(http.execute(GenerationHttpRequest("GET", url,
                        mapOf("Accept" to when {
                            search -> "application/rss+xml, application/xml, text/xml"
                            guide -> "text/html, text/markdown, text/plain"
                            else -> "text/markdown, text/plain"
                        }), null, limit), cancel))
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    continuation.resumeWithException(cancelled)
                } catch (error: Exception) {
                    if (continuation.isActive && error !is GenerationCancelledException)
                        trace?.readFailed(target, ReadReject.TRANSPORT, network = PublicReadFailure.classify(error))
                    continuation.resumeWithException(MediaLookupFailure("无法读取原厂${kind}，未调用查询模型", Code.LOOKUP_DOCUMENT))
                }
            }
            currentCoroutineContext().ensureActive()
            val status = response.statusCode
            if (status != 200) {
                trace?.readFailed(target, if (status in 300..399) ReadReject.REDIRECT else ReadReject.HTTP, status)
                throw MediaLookupFailure("原厂${kind}请求失败（HTTP $status），未调用查询模型", Code.LOOKUP_DOCUMENT)
            }
            fun reject(reason: ReadReject): Nothing {
                trace?.readFailed(target, reason, status)
                throw MediaLookupFailure("原厂${kind}格式或大小不符合要求，未调用查询模型", Code.LOOKUP_DOCUMENT)
            }
            val mime = response.mimeType.substringBefore(';').trim().lowercase()
            val accepted = when {
                search -> mime in setOf("application/rss+xml", "application/xml", "text/xml")
                guide -> mime in setOf("text/html", "text/markdown", "text/plain")
                else -> mime in setOf("text/markdown", "text/plain")
            }
            if (!accepted) reject(ReadReject.MIME)
            val bytes = response.bytes
            if (bytes.isEmpty()) reject(ReadReject.EMPTY)
            if (bytes.size > limit) reject(ReadReject.SIZE)
            val text = try {
                Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString().replace("\r\n", "\n")
            } catch (_: java.nio.charset.CharacterCodingException) {
                reject(ReadReject.TEXT)
            }
            if ('\u0000' in text || !search && !guide && text.trimStart().startsWith('<')) reject(ReadReject.TEXT)
            return text
        }
    }

    /** Only the terminal protocol message counts. Neither streamed prose nor search metadata can supply data. */
    fun extract(protocol: ProviderProtocol, items: List<String>, trace: LookupSearchTrace?, stage: (Code) -> Unit): MediaLookupEvidence {
        stage(Code.LOOKUP_RECEIPT)
        val root = documentReply(protocol, items, trace, stage)
        if (root.length() == 0) {
            trace?.check = LookupSearchTrace.Check.EMPTY_ANSWER
            throw MediaLookupFailure("已读取原厂配置，但查询模型未提取出${mediaInputMode(target.video, target.hasImage)}参数", Code.LOOKUP_OPTIONS)
        }
        if (root.has("source")) throw MediaLookupFailure("查询模型不应自行指定文档来源，未采用", Code.LOOKUP_SOURCE)
        stage(Code.LOOKUP_OPTIONS)
        trace?.check = LookupSearchTrace.Check.ANSWER_RULES
        require(root.has("parameters"))
        val binding = root.remove("binding")
        val raw = root.put("source", source).toString()
        require(raw.toByteArray().size <= 24 * 1024)
        val caps = MediaCapabilities.parse(raw, target)
        val shape = MediaDiscovery.binding(binding, target, caps)
        guide.check(root, caps, shape, target)
        trace?.check = null
        return MediaLookupEvidence(target, caps, byCitation = false, document = true, publisher = shape)
    }
}

/** Both the index selection and extraction must be a completed, tool-free JSON reply. */
internal fun documentReply(protocol: ProviderProtocol, items: List<String>, trace: LookupSearchTrace?,
    stage: (Code) -> Unit): JSONObject {
    val text = documentText(protocol, items, trace)
    stage(Code.LOOKUP_JSON)
    return MessagesRequest.jsonObject(text, 7, rejectDuplicateKeys = true)
}

/** Read only completed protocol text, never the display projection or its appended citations. */
internal fun documentText(protocol: ProviderProtocol, items: List<String>, trace: LookupSearchTrace?): String {
    val rows = items.map { MessagesRequest.jsonObject(it, 24, rejectDuplicateKeys = true) }
    val text = StringBuilder()
    fun append(value: Any?) {
        require(value is String && value.length <= 24 * 1024 - text.length)
        trace?.captureAnswer(value)
        text.append(value)
    }
    when (protocol) {
        ProviderProtocol.RESPONSES -> {
            val message = rows.filterNot { it.opt("type") == "reasoning" }.single()
            require(message.opt("type") == "message" && message.opt("role") == "assistant")
            require(!message.has("status") || message.opt("status") == "completed")
            val parts = message.getJSONArray("content")
            repeat(parts.length()) { i ->
                val part = parts.getJSONObject(i)
                require(part.opt("type") == "output_text")
                append(part.opt("text"))
            }
        }
        ProviderProtocol.MESSAGES -> {
            val row = rows.single()
            require(row.opt("role") == "assistant")
            val parts = row.getJSONArray("content")
            repeat(parts.length()) { i ->
                val part = parts.getJSONObject(i)
                when (part.opt("type")) {
                    "text" -> append(part.opt("text"))
                    "thinking", "redacted_thinking" -> Unit
                    else -> error("unexpected document block")
                }
            }
        }
        ProviderProtocol.GEMINI -> {
            val row = rows.single()
            require(row.opt("role") == "model" && !row.has("groundingMetadata"))
            val parts = row.getJSONArray("parts")
            repeat(parts.length()) { i ->
                val part = parts.getJSONObject(i)
                require(!part.has("functionCall"))
                if (part.opt("thought") != true) append(part.opt("text"))
            }
        }
        ProviderProtocol.CHAT_COMPLETIONS -> {
            val row = rows.single()
            require(row.opt("role") == "assistant" && !row.has("tool_calls") && !row.has("function_call"))
            append(row.opt("content"))
        }
        else -> error("unsupported document protocol")
    }
    return text.toString()
}
