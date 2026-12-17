package app.daiyu.android.model.generation

import java.net.URI

/** Pre-existing stricter checks for a documented upstream. Not a lookup or routing requirement. */
internal object GrokVideoReference {
    private const val MODEL = "grok-imagine-video-1.5"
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

    private val ratios = setOf("1:1", "16:9", "9:16", "4:3", "3:4", "3:2", "2:3", "21:9", "5:2")
    private val resolutions = setOf("480p", "720p", "1080p")

    fun eligible(model: String, video: Boolean) = video && model.lowercase() in setOf(MODEL, "xai/$MODEL")

    fun accepts(url: String, hasImage: Boolean): Boolean {
        val uri = URI(url)
        if (uri.host?.lowercase() !in docs || uri.rawAuthority != uri.host || uri.scheme != "https" || uri.rawQuery != null) return false
        val path = uri.rawPath.removeSuffix("/").removeSuffix(".md")
        return path == GUIDE + "overview" || path == GUIDE + "generation" || path == "/developers/models/$MODEL" ||
            (hasImage && path == GUIDE + "image-to-video")
    }

    // Recompute from the target and verified URL even on cache restore. Never accept a model-written flag.
    fun isRelayReference(target: MediaTarget, source: String): Boolean = eligible(target.model, target.video) &&
        target.host.lowercase() !in setOf("api.x.ai", "api.grok.com", "x.ai", "grok.com") && accepts(source, target.hasImage)

    fun validAxes(hasImage: Boolean, axes: MediaAxes) =
        axes.ratios.all { if (hasImage) it == MediaOption.FOLLOW_IMAGE else it in ratios } &&
            axes.resolutions.all { it in resolutions } && axes.durations.all { it in 1..15 }

    fun validRow(hasImage: Boolean, ratio: String, resolution: String, duration: Int?, size: String?): Boolean =
        (if (hasImage) ratio == MediaOption.FOLLOW_IMAGE else ratio in ratios) && resolution in resolutions &&
            duration != null && duration in 1..15 && size == null
}
