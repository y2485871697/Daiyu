package app.daiyu.android

import java.net.URI

internal data class GeneratedVideoSource(val uri: URI) {
    override fun toString() = "GeneratedVideoSource(<redacted>)"
}

/** Only a complete, standalone player returned as text. No HTML rendering or automatic navigation. */
internal object GeneratedVideoLink {
    private const val SOURCE = """src\s*=\s*(["'])(https://[^\s<>"']+)\1"""
    private val direct = Regex("""<video\s+(?:controls\s+)?$SOURCE(?:\s+controls)?\s*>\s*</video\s*>""", RegexOption.IGNORE_CASE)
    private val nested = Regex("""<video(?:\s+controls)?\s*>\s*<source\s+$SOURCE(?:\s+type\s*=\s*["']video/(?:mp4|webm)["'])?\s*/?>\s*</video\s*>""", RegexOption.IGNORE_CASE)

    fun parse(text: String): URI? {
        if (text.length !in 24..8192) return null
        val tag = text.trim()
        if (!tag.startsWith("<video", ignoreCase = true)) return null
        val match = direct.matchEntire(tag) ?: nested.matchEntire(tag) ?: return null
        // Keep the original signed path and query intact; only undo HTML ampersand escaping.
        val url = match.groupValues[2].replace("&amp;", "&")
        if (!url.startsWith("https://") || !MarkdownText.isSafeLink(url)) return null
        return URI(url)
    }
}
