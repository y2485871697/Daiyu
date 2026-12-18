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
internal class MediaLookupDocument private constructor(val excerpt: String, private val target: MediaTarget) {
    companion object {
        const val URL = "https://docs.grok.com/developers/model-capabilities/video/generation.md"
        private const val LIMIT = 128 * 1024
        private val exactModel = Regex("(?<![a-zA-Z0-9._-])grok-imagine-video-1\\.5(?![a-zA-Z0-9._-])")

        suspend fun load(target: MediaTarget, http: GenerationHttp, trace: LookupSearchTrace?): MediaLookupDocument {
            require(GrokVideoReference.eligible(target.model, target.video) && GrokVideoReference.accepts(URL, target.hasImage))
            trace?.sourceForm = LookupSearchTrace.SourceForm.DOCUMENT
            trace?.captureLink("DOCUMENT", URL, "Video generation", JSONObject())
            val response = suspendCancellableCoroutine<GenerationHttpResponse> { continuation ->
                val cancel = GenerationCancellation()
                continuation.invokeOnCancellation { cancel.cancel() }
                try {
                    continuation.context.ensureActive()
                    continuation.resume(http.execute(GenerationHttpRequest("GET", URL,
                        mapOf("Accept" to "text/markdown, text/plain"), null, LIMIT), cancel))
                } catch (_: Exception) {
                    continuation.resumeWithException(MediaLookupFailure("无法读取原厂视频文档，未调用查询模型", Code.LOOKUP_DOCUMENT))
                }
            }
            if (response.statusCode != 200) throw MediaLookupFailure(
                "原厂文档请求失败（HTTP ${response.statusCode}），未调用查询模型", Code.LOOKUP_DOCUMENT)
            val excerpt = try {
                require(response.mimeType.substringBefore(';').trim().lowercase() in setOf("text/markdown", "text/plain"))
                val bytes = response.bytes
                require(bytes.size in 1..LIMIT)
                val text = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString().replace("\r\n", "\n")
                require('\u0000' !in text && !text.trimStart().startsWith('<'))
                val lines = text.lines()
                val title = lines.indexOf("# Video generation")
                val start = lines.indices.single { lines[it] == "## Configuration" }
                val end = (start + 1 until lines.size).first { lines[it].startsWith("## ") }
                require(title in 0 until start)
                // Keep the common parameter table and mode exceptions, not credentials, request code or polling.
                val config = lines.subList(start, end).takeWhile { it != "### Audio" && it != "### Example" }
                    .joinToString("\n").trim()
                require(config.length in 100..16_384 && exactModel.containsMatchIn(config))
                require(listOf("### Duration", "### Aspect ratio", "### Resolution",
                    if (target.hasImage) "image-to-video" else "text-to-video").all { config.contains(it, ignoreCase = true) })
                require("```" !in config && "<html" !in config.lowercase())
                "# Video generation\n$config"
            } catch (_: Exception) {
                throw MediaLookupFailure("原厂文档格式或配置章节已变化，未调用查询模型", Code.LOOKUP_DOCUMENT)
            }
            trace?.sourceCount = 1
            return MediaLookupDocument(excerpt, target)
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
            throw MediaLookupFailure("已读取原厂配置，但查询模型未提取出${mediaInputMode(true, target.hasImage)}参数", Code.LOOKUP_OPTIONS)
        }
        if (root.has("source")) throw MediaLookupFailure("查询模型不应自行指定文档来源，未采用", Code.LOOKUP_SOURCE)
        stage(Code.LOOKUP_OPTIONS)
        trace?.check = LookupSearchTrace.Check.ANSWER_RULES
        require(root.has("parameters"))
        val raw = root.put("source", URL).toString()
        require(raw.toByteArray().size <= 24 * 1024)
        val caps = MediaCapabilities.parse(raw, target)
        // Check actual page evidence as well as the existing per-model safety limits.
        val ratios = excerpt.substringAfter("### Aspect ratio", "").substringBefore("### Resolution")
        val resolutions = excerpt.substringAfter("### Resolution", "")
        val duration = excerpt.substringAfter("### Duration", "").substringBefore("### Aspect ratio")
        val bounds = Regex("(?i)\\bduration`? from (\\d+) to (\\d+) seconds").find(duration)?.groupValues
        val axes = caps.parameters
        val supported = axes.ratios.all { value ->
            if (value == MediaOption.FOLLOW_IMAGE) ratios.contains("matches the input image", true)
            else "`$value`" in ratios
        } && axes.resolutions.all { "| `$it` |" in resolutions } && axes.durations.all {
            bounds != null && it in bounds[1].toInt()..bounds[2].toInt()
        }
        val defaults = root.optJSONObject("defaults")
        val explicitDefaults = defaults == null || (
            (!defaults.has("ratio") || "default: `${defaults.getString("ratio")}`" in ratios) &&
            (!defaults.has("resolution") || resolutions.lineSequence().any {
                "| `${defaults.getString("resolution")}` |" in it && "(default)" in it
            }) && (!defaults.has("duration") || Regex("default is (\\d+)").find(duration)?.groupValues?.get(1) == defaults.getInt("duration").toString()))
        if (!supported || !explicitDefaults) throw MediaLookupFailure("提取值与本次原厂配置不一致，未采用", Code.LOOKUP_OPTIONS)
        trace?.check = null
        return MediaLookupEvidence(target, caps, byCitation = false, document = true)
    }
}
