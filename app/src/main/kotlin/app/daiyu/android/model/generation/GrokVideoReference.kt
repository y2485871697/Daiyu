package app.daiyu.android.model.generation

import java.net.URI

/** Pre-existing stricter checks for a documented upstream. Not a lookup or routing requirement. */
internal object GrokVideoReference {
    private const val CAPABILITIES = "/developers/model-capabilities"
    private const val GUIDE = "$CAPABILITIES/video/"
    private val docs = setOf("docs.grok.com", "docs.x.ai")
    // Search hints only: no page path, parameters or URL can be inferred from these.
    val searchSites = docs.joinToString(" 或 ") { "site:$it$CAPABILITIES" }

    // Diagnostic only. Even a catalog URL with a query is not an admissible reference.
    fun isCatalog(link: String): Boolean {
        if (link.length > 2048) return false
        val uri = try { URI(link) } catch (_: java.net.URISyntaxException) { return false }
        return uri.scheme == "https" && uri.host?.lowercase() in docs && uri.rawAuthority == uri.host &&
            uri.rawPath.removeSuffix("/") in setOf("/docs/models", "/developers/models")
    }

    // A publisher scope for old search receipts, never a set of capabilities.
    fun eligible(model: String, video: Boolean) = video &&
        MediaDocumentCatalog.X_VIDEO.matches(model, video)

    fun accepts(url: String, hasImage: Boolean, model: String = ""): Boolean {
        val uri = URI(url)
        if (uri.host?.lowercase() !in docs || uri.rawAuthority != uri.host || uri.scheme != "https" || uri.rawQuery != null) return false
        val path = uri.rawPath.removeSuffix("/").removeSuffix(".md")
        return path == GUIDE + "overview" || path == GUIDE + "generation" || (eligible(model, true) && path == "/developers/models/${model.substringAfterLast('/').lowercase()}") ||
            (hasImage && path == GUIDE + "image-to-video")
    }
}
