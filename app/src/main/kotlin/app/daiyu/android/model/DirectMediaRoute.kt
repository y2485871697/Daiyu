package app.daiyu.android.model

import app.daiyu.android.model.catalog.CatalogOutput
import app.daiyu.android.model.videos.OpenRouterVideoCapability
import app.daiyu.android.model.videos.VideoRequestPolicy
import app.daiyu.android.references.PromptReferences
import app.daiyu.android.references.TerminalReference
import app.daiyu.android.storage.ModelSettings

/** No credentials or I/O. A tint represents input eligibility, never a delivery receipt. */
internal data class DirectMediaRoute private constructor(
    val protocol: ProviderProtocol, private val audio: Boolean, private val video: Boolean,
) {
    fun acceptsVideo(mime: String, bytes: Long): Boolean = video && bytes in 1..MAX_BYTES && when (protocol) {
        ProviderProtocol.GEMINI -> mime in geminiVideo
        ProviderProtocol.CHAT_COMPLETIONS -> mime in chatVideo
        ProviderProtocol.RESPONSES -> mime == "video/mp4"
        else -> false
    }

    fun acceptsFile(serialized: String) = file(serialized) != null

    fun file(serialized: String): SelectedMedia? {
        if (protocol != ProviderProtocol.GEMINI && protocol != ProviderProtocol.CHAT_COMPLETIONS) return null
        val selected = SelectedMedia.parse(serialized) ?: return null
        return selected.takeIf {
            if (it.mime.startsWith("video/")) acceptsVideo(it.mime, it.bytes)
            else audio && it.mime in (if (protocol == ProviderProtocol.GEMINI) geminiAudio else chatAudio)
        }
    }

    companion object {
        const val MAX_BYTES = 16L * 1024 * 1024
        const val MAX_ITEMS = 4
        val NONE = DirectMediaRoute(ProviderProtocol.UNKNOWN, false, false)
        private val chatAudio = setOf("audio/mpeg", "audio/wav")
        private val geminiAudio = chatAudio + setOf("audio/aac", "audio/ogg", "audio/flac", "audio/mp4", "audio/aiff", "audio/webm")
        private val chatVideo = setOf("video/mp4", "video/webm", "video/quicktime")
        private val geminiVideo = chatVideo + setOf("video/3gpp", "video/mpeg", "video/x-msvideo", "video/x-flv", "video/x-ms-wmv")

        fun canonicalMime(mime: String): String? = when (mime) {
            "audio/x-wav", "audio/wave" -> "audio/wav"
            "audio/mp3", "audio/x-mp3" -> "audio/mpeg"
            "audio/x-m4a", "audio/m4a" -> "audio/mp4"
            "audio/x-flac" -> "audio/flac"
            "video/mov" -> "video/quicktime"
            else -> mime.takeIf { it in geminiVideo || it in geminiAudio }
        }

        fun from(settings: ModelSettings): DirectMediaRoute {
            if (settings.catalogOutput == CatalogOutput.IMAGE || settings.catalogOutput == CatalogOutput.VIDEO ||
                settings.requestOptions.voiceTextOnly) return NONE
            val declared = settings.catalogMediaInputs
            return when (settings.protocol) {
                // generateContent has native inlineData even when ListModels omits modalities.
                ProviderProtocol.GEMINI -> DirectMediaRoute(settings.protocol, declared?.audio ?: true, declared?.video ?: true)
                ProviderProtocol.CHAT_COMPLETIONS -> if (declared == null) NONE else
                    DirectMediaRoute(settings.protocol, declared.audio == true, declared.video == true)
                // The existing Responses path must still get fresh evidence and one-shot approval.
                ProviderProtocol.RESPONSES -> if (declared?.video == true && runCatching {
                    VideoRequestPolicy.preflight(settings)
                    settings.requestEndpoint() == OpenRouterVideoCapability.ENDPOINT
                }.getOrDefault(false)) DirectMediaRoute(settings.protocol, false, true) else NONE
                else -> NONE
            }
        }
    }
}

/** Metadata added at selection, BEFORE the grant tag (used by grant collection). The
 * literal isn't authority: re-open only through the exact retained grant or import index. */
internal data class SelectedMedia(val path: String, val tag: String, val mime: String, val bytes: Long, val digest: String) {
    companion object {
        private const val MARK = "；媒体原件："
        private val meta = Regex("([a-z0-9/-]+),([0-9]{1,8}),([0-9a-f]{64})")
        private val hash = Regex("[0-9a-f]{64}")
        fun mark(reference: String, mime: String, bytes: Long, digest: String): String {
            val tag = reference.lastIndexOf(TerminalReference.MARK)
            if (tag < 0 || bytes !in 1..DirectMediaRoute.MAX_BYTES) return reference
            return reference.substring(0, tag) + MARK + "$mime,$bytes,$digest" + reference.substring(tag)
        }
        fun parse(serialized: String): SelectedMedia? {
            if (MARK !in serialized || serialized.length > 16384) return null
            val ref = PromptReferences.attachment(serialized.substringBefore('\n'), serialized.substringAfter('\n', "")) ?: return null
            if (ref.kind != "文件" || !ref.value.startsWith('/')) return null
            val details = ref.details ?: return null
            val tag = details.substringAfterLast(TerminalReference.MARK, "")
            if (!hash.matches(tag)) return null
            val fields = details.substringBeforeLast(TerminalReference.MARK).substringAfterLast(MARK, "")
            val (mime, count, digest) = meta.matchEntire(fields)?.destructured ?: return null
            val bytes = count.toLong().takeIf { it in 1..DirectMediaRoute.MAX_BYTES } ?: return null
            return SelectedMedia(ref.value, tag, mime, bytes, digest)
        }
    }
}
