package app.daiyu.android.model

import app.daiyu.android.model.catalog.CatalogOutput
import app.daiyu.android.model.videos.OpenRouterVideoCapability
import app.daiyu.android.references.PromptReferences
import app.daiyu.android.references.TerminalReference
import app.daiyu.android.storage.ModelSettings

/** Only wire and local storage constraints. Catalog declarations are not delivery evidence. */
internal data class DirectMediaRoute private constructor(
    val protocol: ProviderProtocol, private val video: Boolean,
) {
    fun acceptsVideo(mime: String, bytes: Long): Boolean = video && bytes in 1..MAX_BYTES && mime in videoExtensions

    fun acceptsFile(serialized: String) = file(serialized) != null

    fun file(serialized: String): SelectedMedia? {
        if (this == NONE) return null
        return SelectedMedia.parse(serialized)?.takeIf {
            it.mime in audioFormats || acceptsVideo(it.mime, it.bytes)
        }
    }

    companion object {
        // Match local video storage. Inline data is additionally bounded after Base64 encoding.
        const val MAX_BYTES = 256L * 1024 * 1024
        const val MAX_TOTAL_BYTES = 512L * 1024 * 1024
        const val MAX_ITEMS = 8
        val NONE = DirectMediaRoute(ProviderProtocol.UNKNOWN, false)
        val audioFormats = mapOf("audio/mpeg" to "mp3", "audio/wav" to "wav", "audio/mp4" to "m4a",
            "audio/aac" to "aac", "audio/ogg" to "ogg", "audio/flac" to "flac", "audio/aiff" to "aiff",
            "audio/webm" to "webm", "audio/opus" to "opus")
        val videoExtensions = mapOf("video/mp4" to "mp4", "video/quicktime" to "mov", "video/webm" to "webm",
            "video/3gpp" to "3gp", "video/mpeg" to "mpeg", "video/x-msvideo" to "avi", "video/x-flv" to "flv",
            "video/x-ms-wmv" to "wmv", "video/x-matroska" to "mkv")

        fun canonicalMime(mime: String): String? = when (mime) {
            "audio/x-wav", "audio/wave" -> "audio/wav"
            "audio/mp3", "audio/x-mp3" -> "audio/mpeg"
            "audio/x-m4a", "audio/m4a" -> "audio/mp4"
            "audio/x-flac" -> "audio/flac"
            "video/x-m4v" -> "video/mp4"
            "video/mov" -> "video/quicktime"
            else -> mime.takeIf { it in videoExtensions || it in audioFormats }
        }

        private fun isRouter(endpoint: String) = java.net.URI(endpoint).host.equals(
            java.net.URI(OpenRouterVideoCapability.ENDPOINT).host, true)

        fun filesEndpoint(settings: ModelSettings): String? {
            if (settings.protocol != ProviderProtocol.RESPONSES || settings.oauth != null || settings.apiKey.isBlank()) return null
            val endpoint = settings.requestEndpoint().trimEnd('/')
            val uri = java.net.URI(endpoint)
            if (!uri.scheme.equals("https", true) || isRouter(endpoint) || uri.host.isNullOrBlank() ||
                !uri.rawPath.endsWith("/responses") || uri.rawPath != uri.path || uri.normalize() != uri ||
                uri.rawQuery != null || uri.rawUserInfo != null || uri.rawFragment != null) return null
            return endpoint.removeSuffix("/responses") + "/files"
        }

        fun from(settings: ModelSettings): DirectMediaRoute {
            if (settings.catalogOutput == CatalogOutput.IMAGE || settings.catalogOutput == CatalogOutput.VIDEO ||
                settings.requestOptions.voiceTextOnly) return NONE
            val endpoint = runCatching { settings.requestEndpoint() }.getOrNull() ?: return NONE
            if (!endpoint.startsWith("https://", true)) return NONE
            return when (settings.protocol) {
                ProviderProtocol.GEMINI, ProviderProtocol.CHAT_COMPLETIONS -> DirectMediaRoute(settings.protocol, true)
                // Router video still needs the separately approved plan, never a guessed Files URL.
                ProviderProtocol.RESPONSES -> if (settings.oauth != null || settings.apiKey.isBlank()) NONE
                    else DirectMediaRoute(settings.protocol, filesEndpoint(settings) != null)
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
        private val meta = Regex("([a-z0-9/-]+),([0-9]{1,9}),([0-9a-f]{64})")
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
