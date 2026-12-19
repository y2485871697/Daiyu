package app.daiyu.android.model.generation

import app.daiyu.android.diagnostics.RuntimeDiagnostics.Code
import app.daiyu.android.model.LookupSearchTrace
import app.daiyu.android.model.MessagesRequest
import app.daiyu.android.model.ProviderProtocol
import java.nio.ByteBuffer
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import org.json.JSONObject

/** A document cannot be constructed from a model answer, search hit or user-supplied address. */
internal class MediaLookupDocument private constructor(
    private val facts: MediaDocumentFacts?, private val target: MediaTarget, val source: String,
    private val publisher: PublisherShape?, private val guide: MediaPublicGuide? = null,
) {
    val excerpt get() = facts?.excerpt ?: requireNotNull(guide).excerpt
    companion object {
        fun fromGuide(target: MediaTarget, publicGuide: MediaPublicGuide) =
            MediaLookupDocument(null, target, publicGuide.source, null, publicGuide)

        suspend fun load(target: MediaTarget, http: GenerationHttp, trace: LookupSearchTrace?,
            progress: () -> Unit = {}, sensitive: (String) -> Boolean = { false }): MediaLookupDocument {
            trace?.sourceForm = LookupSearchTrace.SourceForm.DOCUMENT
            val catalog = MediaDocumentCatalog.forTarget(target)
            require(!sensitive(catalog.index))
            val directory = read(http, catalog.index, 128 * 1024, "目录")
            val source = catalog.select(target, directory)
            require(!sensitive(source))
            if (GrokVideoReference.eligible(target.model, target.video)) require(GrokVideoReference.accepts(source, target.hasImage, target.model))
            progress()
            trace?.captureLink("DOCUMENT", source, mediaInputMode(target.video, target.hasImage), JSONObject())
            val page = read(http, source, catalog.limitKiB * 1024, "文档")
            val facts = try {
                MediaDocumentSections.read(catalog, target, page)
            } catch (_: Exception) {
                throw MediaLookupFailure("文档未能核实该型号的${mediaInputMode(target.video, target.hasImage)}参数，未调用查询模型", Code.LOOKUP_DOCUMENT)
            }
            require(!sensitive(facts.excerpt))
            trace?.sourceCount = 1
            return MediaLookupDocument(facts, target, source, PublisherShape.read(page, target))
        }

        internal suspend fun read(http: GenerationHttp, url: String, limit: Int, kind: String,
            search: Boolean = false, guide: Boolean = false): String {
            val html = url == HappyWan.PAGE
            val response = suspendCancellableCoroutine<GenerationHttpResponse> { continuation ->
                val cancel = GenerationCancellation()
                continuation.invokeOnCancellation { cancel.cancel() }
                try {
                    continuation.context.ensureActive()
                    continuation.resume(http.execute(GenerationHttpRequest("GET", url,
                        mapOf("Accept" to when {
                            search -> "application/rss+xml, application/xml, text/xml"
                            guide -> "text/html, text/markdown, text/plain"
                            html -> "text/html"
                            else -> "text/markdown, text/plain"
                        }), null, limit), cancel))
                } catch (_: Exception) {
                    continuation.resumeWithException(MediaLookupFailure("无法读取原厂${kind}，未调用查询模型", Code.LOOKUP_DOCUMENT))
                }
            }
            if (response.statusCode != 200) throw MediaLookupFailure(
                "原厂${kind}请求失败（HTTP ${response.statusCode}），未调用查询模型", Code.LOOKUP_DOCUMENT)
            return try {
                val mime = response.mimeType.substringBefore(';').trim().lowercase()
                require(when {
                    search -> mime in setOf("application/rss+xml", "application/xml", "text/xml")
                    guide -> mime in setOf("text/html", "text/markdown", "text/plain")
                    html -> mime == "text/html"
                    else -> mime in setOf("text/markdown", "text/plain")
                })
                val bytes = response.bytes
                require(bytes.size in 1..limit)
                val text = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString().replace("\r\n", "\n")
                require('\u0000' !in text && (search || guide || html || !text.trimStart().startsWith('<')))
                text
            } catch (_: Exception) {
                throw MediaLookupFailure("原厂${kind}格式或大小不符合要求，未调用查询模型", Code.LOOKUP_DOCUMENT)
            }
        }
    }

    /** Only the terminal protocol message counts. Neither streamed prose nor search metadata can supply data. */
    fun extract(protocol: ProviderProtocol, items: List<String>, trace: LookupSearchTrace?, stage: (Code) -> Unit): MediaLookupEvidence {
        stage(Code.LOOKUP_RECEIPT)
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
        stage(Code.LOOKUP_JSON)
        val root = MessagesRequest.jsonObject(text.toString(), 4, rejectDuplicateKeys = true)
        if (root.length() == 0) {
            trace?.check = LookupSearchTrace.Check.EMPTY_ANSWER
            throw MediaLookupFailure("已读取原厂配置，但查询模型未提取出${mediaInputMode(target.video, target.hasImage)}参数", Code.LOOKUP_OPTIONS)
        }
        if (root.has("source")) throw MediaLookupFailure("查询模型不应自行指定文档来源，未采用", Code.LOOKUP_SOURCE)
        stage(Code.LOOKUP_OPTIONS)
        trace?.check = LookupSearchTrace.Check.ANSWER_RULES
        require(root.has("parameters"))
        val binding = if (guide != null) root.remove("binding") else null
        val raw = root.put("source", source).toString()
        require(raw.toByteArray().size <= 24 * 1024)
        val caps = MediaCapabilities.parse(raw, target)
        val shape = guide?.let { page ->
            val fields = MediaDiscovery.binding(binding, target, caps)
            page.check(root, caps, fields, target)
            fields
        } ?: publisher
        if (facts != null && !facts.supports(root, target)) throw MediaLookupFailure("提取值与本次原厂配置不一致，未采用", Code.LOOKUP_OPTIONS)
        trace?.check = null
        return MediaLookupEvidence(target, caps, byCitation = false, document = true, publisher = shape)
    }
}
