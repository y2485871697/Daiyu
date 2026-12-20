package app.daiyu.android.model

import app.daiyu.android.domain.Message
import app.daiyu.android.domain.ModelEvent
import app.daiyu.android.diagnostics.DiagnosticEvent
import app.daiyu.android.domain.MessageBlock
import app.daiyu.android.domain.MessageId
import app.daiyu.android.media.video.MessageVideoReference
import app.daiyu.android.model.images.FrozenMessageImagePlan
import app.daiyu.android.storage.MessageRevision
import app.daiyu.android.storage.ModelSettings
import app.daiyu.android.storage.videoAssets
import java.io.InputStream
import org.json.JSONArray
import org.json.JSONObject

internal class DirectSourceUnavailable : Exception()

/** Created only by the main interactive send, never from a model/tool transcript.
 * Re-opening a session may project this user again, not a different user or older files. */
class DirectMediaPlan private constructor(
    private val onAccepted: (Set<String>, Set<String>) -> Unit,
    private val endpoint: String,
    private val diagnostic: (DiagnosticEvent) -> Unit,
    private val model: String,
    private val protocol: ProviderProtocol,
    private val conversation: String,
    private val owner: MessageId,
    private val hostedTokens: Set<String>,
    private val videos: Map<MessageVideoReference, StreamingMedia>,
    private val files: Map<String, Pair<SelectedMedia, StreamingMedia>>,
) {
    private val accepted = java.util.concurrent.atomic.AtomicBoolean()
    @Volatile private var referenceOnly = false
    internal fun useReferences() { referenceOnly = true }
    internal fun observe(event: ModelEvent) {
        // Headers, input estimates, usage and file registration alone are not confirmation.
        if (event is ModelEvent.TextDelta || event is ModelEvent.TextFinal || event is ModelEvent.ToolReady ||
            event is ModelEvent.ReasoningDelta || event is ModelEvent.ReasoningFinal || event is ModelEvent.OutputDelta) confirm()
    }
    internal fun confirm() {
        if (!referenceOnly && accepted.compareAndSet(false, true)) {
            // An unavailable local badge store must not turn a successful POST into a retry.
            try { onAccepted(videos.keys.mapTo(mutableSetOf()) { it.id }, files.keys.toSet()) }
            catch (_: Exception) { /* presentation only */ }
        }
    }
    internal fun mediaMime(token: String): String = videos.entries.firstOrNull { it.value.token == token }?.key?.mime
        ?: files.values.single { it.second.token == token }.first.mime

    internal val media = videos.values + files.values.map { it.second }
    internal val hostedMedia = media.filter { it.token in hostedTokens }
    internal val responseVideos = hostedMedia.filter {
        protocol == ProviderProtocol.RESPONSES && mediaMime(it.token).startsWith("video/")
    }
    internal val inlineMedia = media.filterNot { it.token in hostedTokens }
    internal val hasAudio = files.values.any { it.first.mime.startsWith("audio/") }
    internal fun record(event: DiagnosticEvent) = diagnostic(event)

    internal fun matches(row: Message) = row.id == owner && row.conversationId.value == conversation &&
        row.role == Message.USER_ROLE && row.protocolItems.isEmpty()

    internal fun forHistory(settings: ModelSettings, history: List<Message>): DirectMediaPlan? {
        require(settings.protocol == protocol && settings.model == model && settings.requestEndpoint() == endpoint)
        if (referenceOnly) return null
        val row = history.singleOrNull(::matches) ?: return null
        if (videos.isNotEmpty() && row.blocks.videoAssets() != videos.keys.toList()) return null
        return takeIf { files.isEmpty() || row.selectionLiterals().containsAll(files.keys) }
    }

    private fun part(mime: String, stream: StreamingMedia): JSONObject = when {
        protocol == ProviderProtocol.GEMINI && stream.token in hostedTokens -> JSONObject().put("fileData",
            JSONObject().put("mimeType", mime).put("fileUri", stream.token))
        protocol == ProviderProtocol.GEMINI -> JSONObject().put("inlineData",
            JSONObject().put("mimeType", mime).put("data", stream.token))
        protocol == ProviderProtocol.RESPONSES && mime.startsWith("video/") -> JSONObject()
            .put("type", "input_video_reference").put("execution", "server").put("file_id", stream.token)
        protocol == ProviderProtocol.RESPONSES && stream.token in hostedTokens -> JSONObject()
            .put("type", "input_audio").put("file_id", stream.token)
        protocol == ProviderProtocol.RESPONSES -> JSONObject().put("type", "input_audio")
            .put("audio_url", "data:$mime;base64,${stream.token}")
        mime.startsWith("video/") -> JSONObject().put("type", "video_url").put("video_url",
            JSONObject().put("url", "data:$mime;base64,${stream.token}"))
        else -> JSONObject().put("type", "input_audio").put("input_audio", JSONObject()
            .put("format", DirectMediaRoute.audioFormats.getValue(mime)).put("data", stream.token))
    }

    internal fun project(row: Message, index: Int, images: FrozenMessageImagePlan?): JSONObject {
        check(matches(row))
        val parts = JSONArray()
        row.blocks.forEachIndexed { position, block -> when (block) {
            is MessageBlock.Text -> if (videos.isEmpty() || block.itemId != "local-video-files") {
                var text = block.text
                for ((ref, input) in files) text = text.replace(ref, "[随附原件：${input.first.path.substringAfterLast('/')}]")
                if (text.isNotEmpty()) parts.put(JSONObject().put("text", text).apply {
                    if (protocol == ProviderProtocol.CHAT_COMPLETIONS) put("type", "text")
                    if (protocol == ProviderProtocol.RESPONSES) put("type", "input_text")
                })
            }
            is MessageBlock.Image -> parts.put(requireNotNull(images).block(index, position))
            is MessageBlock.Video -> Unit
            is MessageBlock.Tool -> error("Unexpected tool in user message")
        } }
        for ((ref, stream) in videos) parts.put(part(ref.mime, stream))
        for ((ref, stream) in files.values) parts.put(part(ref.mime, stream))
        return JSONObject().put("role", Message.USER_ROLE)
            .put(if (protocol == ProviderProtocol.GEMINI) "parts" else "content", parts)
    }

    internal fun explicitlyRejected(message: String): Boolean {
        val video = videos.isNotEmpty() || files.values.any { it.first.mime.startsWith("video/") }
        val audio = files.values.any { it.first.mime.startsWith("audio/") }
        val terms = buildList {
            if (video) addAll(listOf("video_url", "input_video", "video"))
            if (audio) addAll(listOf("input_audio", "audio"))
            if (responseVideos.isNotEmpty()) addAll(listOf("input_video_reference", "video_read"))
            if (protocol == ProviderProtocol.RESPONSES && audio) add("audio_url")
            if (protocol == ProviderProtocol.GEMINI) {
                if (inlineMedia.isNotEmpty()) addAll(listOf("inlinedata", "inline_data"))
                if (hostedMedia.isNotEmpty()) addAll(listOf("filedata", "file_data", "fileuri", "file_uri"))
            }
        }.joinToString("|")
        // A mention of output audio/video, a quoted request or unrelated parameter is not a rejection of input.
        if (message.any { it == '{' || it == '[' } || message.contains("output", true) || "输出" in message) return false
        if (video && Regex("不支持(?:上传|输入)?视频|视频(?:输入|格式|大小)?(?:不支持|过大|超限)").containsMatchIn(message)) return true
        if (audio && Regex("不支持(?:上传|输入)?音频|音频(?:输入|格式|大小)?(?:不支持|过大|超限)").containsMatchIn(message)) return true
        val field = """['"]?(?:$terms)['"]?(?: inputs?| format| modality| files?| size)?"""
        val before = """\b(?:unsupported|does not support|not supported|unknown field|invalid (?:type|value))[: ]+\s*$field(?=\s*(?:[.:,;]|$|for\b|on\b|in\b|by\b))"""
        val after = """(?<!\w)$field (?:is |are )?(?:not supported|unsupported|too large|exceeds the maximum)\b"""
        return Regex("$before|$after", RegexOption.IGNORE_CASE).containsMatchIn(message)
    }

    internal companion object {
        // Match entire adjacent lines, not paths or substrings. The opener still has to verify
        // the retained SAF grant/import, length and digest. A new marker is not a retained file.
        private fun Message.selectionLiterals(): Set<String> = buildSet {
            for (block in blocks) {
                if (block !is MessageBlock.Text || "；媒体原件：" !in block.text) continue
                var previous = ""
                for (line in block.text.lineSequence()) {
                    if (previous.startsWith("文件引用（未读取）：") && "；媒体原件：" in line &&
                        previous.length + line.length < 16384) add("$previous\n$line")
                    previous = line
                }
            }
        }

        /** Bound by prepareRegeneration to one logical user. An edit changes runId, not ownership. */
        private fun MessageRevision.retainsAttachmentsOf(current: Message): Boolean {
            if (regenerationRetained == null) {
                if (target.role != Message.USER_ROLE || target.messageId != current.id) return false
            } else if (target.role != Message.ASSISTANT_ROLE) return false
            if (current.role != Message.USER_ROLE || originalUser.role != Message.USER_ROLE ||
                current.conversationId != target.conversationId || current.conversationId != originalUser.conversationId ||
                current.id != originalUser.id || current.id != user.id || current.conversationId != user.conversationId ||
                user.role != Message.USER_ROLE || originalUser.protocolItems.isNotEmpty() || user.protocolItems.isNotEmpty() ||
                current.selectionLiterals() != user.selectionLiterals()) return false
            if (videos.isEmpty()) return current.blocks.videoAssets().isEmpty() && user.blocks.videoAssets().isEmpty() &&
                (regenerationRetained == null || originalUser.blocks.videoAssets().isEmpty())
            val input = videos.singleOrNull() ?: return false
            if (input.owner.conversationId != current.conversationId.value || input.owner.messageId != current.id.value) return false
            val refs = input.references
            if (refs.isEmpty() || refs.size > DirectMediaRoute.MAX_ITEMS ||
                refs.any { it.owner != input.owner } || refs.distinctBy { it.id }.size != refs.size ||
                refs != current.blocks.videoAssets() || refs != user.blocks.videoAssets()) return false
            val originals = originalUser.blocks.videoAssets()
            return if (regenerationRetained != null) refs == originals else originals.filter { it in refs } == refs
        }

        fun capture(settings: ModelSettings, user: Message, openVideo: (MessageVideoReference) -> InputStream,
                    openFile: (SelectedMedia) -> InputStream,
                    diagnostic: (DiagnosticEvent) -> Unit = {},
                    revision: MessageRevision? = null,
                    onAccepted: (Set<String>, Set<String>) -> Unit = { _, _ -> }): DirectMediaPlan? {
            val trace = settings.protocol == ProviderProtocol.RESPONSES && user.blocks.any {
                it is MessageBlock.Video || (it is MessageBlock.Text && "；媒体原件：" in it.text)
            }
            if (settings.protocol !in setOf(ProviderProtocol.GEMINI, ProviderProtocol.CHAT_COMPLETIONS, ProviderProtocol.RESPONSES) ||
                user.role != Message.USER_ROLE || user.protocolItems.isNotEmpty()) {
                if (trace) diagnostic(DiagnosticEvent.RESPONSES_MEDIA_INVALID_USER)
                return null
            }
            if (revision != null && !revision.retainsAttachmentsOf(user)) {
                if (trace) diagnostic(DiagnosticEvent.RESPONSES_MEDIA_REVISION)
                return null
            }
            val route = DirectMediaRoute.from(settings)
            if (route == DirectMediaRoute.NONE) {
                if (trace) diagnostic(DiagnosticEvent.RESPONSES_MEDIA_ROUTE_DISABLED)
                return null
            }
            var budget = DirectMediaRoute.MAX_TOTAL_BYTES
            // Hosted files never consume the inline JSON envelope. Exact wire size is checked at preflight.
            var inlineBudget = ImageRequestPreflight.MAX_REQUEST_BYTES / 4L * 3L
            val responses = settings.protocol == ProviderProtocol.RESPONSES
            val geminiFiles = GeminiMediaFiles.root(settings) != null
            val hosted = responses || geminiFiles
            val hostedTokens = mutableSetOf<String>()
            // Reserve room for JSON, tool schemas and history; exact preflight remains authoritative.
            if (geminiFiles || responses && DirectMediaRoute.filesEndpoint(settings) != null) inlineBudget = 14_000_000L
            fun reserve(stream: StreamingMedia, remote: Boolean) {
                budget -= stream.bytes
                if (remote) hostedTokens.add(stream.token) else inlineBudget -= stream.bytes
            }
            val videos = linkedMapOf<MessageVideoReference, StreamingMedia>()
            val refs = user.blocks.videoAssets()
            // The local fallback manifest describes the complete video set. Don't hide it for a partial set.
            // Report the actual gate, not a second reconstruction from a possibly different UI selection.
            val videoBlock = when {
                refs.size > DirectMediaRoute.MAX_ITEMS -> DiagnosticEvent.RESPONSES_VIDEO_COUNT_LIMIT
                refs.any { it.owner.messageId != user.id.value || it.owner.conversationId != user.conversationId.value } ->
                    DiagnosticEvent.RESPONSES_VIDEO_OWNER_MISMATCH
                refs.any { it.bytes !in 1..DirectMediaRoute.MAX_BYTES } ||
                    refs.sumOf { it.bytes } > (if (hosted) budget else inlineBudget) -> DiagnosticEvent.RESPONSES_VIDEO_SIZE_LIMIT
                refs.any { !route.acceptsVideo(it.mime, it.bytes) } -> when {
                    refs.any { it.mime !in DirectMediaRoute.videoExtensions } -> DiagnosticEvent.RESPONSES_VIDEO_FORMAT
                    else -> DiagnosticEvent.RESPONSES_VIDEO_FILES_ROUTE
                }
                else -> null
            }
            if (videoBlock != null) {
                if (trace) diagnostic(videoBlock)
            } else {
                for (ref in refs) {
                    val stream = StreamingMedia(ref.bytes, ref.sha256) { openVideo(ref) }
                    videos[ref] = stream
                    reserve(stream, responses || geminiFiles && ref.bytes > inlineBudget)
                }
            }
            val files = linkedMapOf<String, Pair<SelectedMedia, StreamingMedia>>()
            val retained = revision?.originalUser?.selectionLiterals()
            for (literal in user.selectionLiterals()) {
                if (files.size + videos.size >= DirectMediaRoute.MAX_ITEMS) break
                if (retained != null && literal !in retained) continue
                val selected = route.file(literal) ?: continue
                if (selected.bytes > budget) continue
                val remote = when {
                    responses && selected.mime.startsWith("video/") -> true
                    selected.bytes <= inlineBudget -> false
                    geminiFiles -> true
                    responses && DirectMediaRoute.filesEndpoint(settings) != null -> true
                    else -> continue
                }
                val stream = StreamingMedia(selected.bytes, selected.digest) {
                    try { openFile(selected) } catch (failure: Exception) {
                        if (failure is InterruptedException || failure is java.util.concurrent.CancellationException ||
                            failure is java.io.InterruptedIOException || Thread.currentThread().isInterrupted) throw failure
                        throw DirectSourceUnavailable()
                    }
                }
                files[literal] = selected to stream
                reserve(stream, remote)
            }
            if (videos.isEmpty() && files.isEmpty()) {
                if (trace && videoBlock == null) diagnostic(DiagnosticEvent.RESPONSES_MEDIA_FILE_SKIPPED)
                return null
            }
            return DirectMediaPlan(onAccepted, settings.requestEndpoint(), diagnostic, settings.model, settings.protocol,
                user.conversationId.value, user.id, hostedTokens, videos, files).also {
                if (trace && it.responseVideos.isNotEmpty()) diagnostic(DiagnosticEvent.RESPONSES_VIDEO_PLAN_READY)
            }
        }
    }
}
