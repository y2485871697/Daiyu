package app.daiyu.android.model.generation

import app.daiyu.android.diagnostics.RuntimeDiagnostics.Code

/** Catalog roots belong to publishers, never the configured relay. Only a link in this
 * request's index can be opened; neither the model id nor an answer supplies a URL. */
internal enum class MediaDocumentCatalog(
    val index: String, private val vendor: String, private val family: Regex, private val video: Boolean?,
    private val page: Regex, val limitKiB: Int = 128,
) {
    X_VIDEO("https://docs.grok.com/llms.txt", "xai", Regex("grok-imagine-video(?:-[a-z0-9.-]+)?"), true,
        Regex("/developers/model-capabilities/video/generation[.]md")),
    X_IMAGE("https://docs.grok.com/llms.txt", "xai", Regex("grok-imagine-image(?:-[a-z0-9.-]+)?"), false,
        Regex("/developers/model-capabilities/images/(?:generation|editing)[.]md")),
    GEMINI("https://aistudio.google.com/llms.txt", "google", Regex("gemini-[a-z0-9.-]+"), false,
        Regex("/docs/image-generation[.]md"), 512),
    VEO("https://aistudio.google.com/llms.txt", "google", Regex("veo-[a-z0-9.-]+"), true,
        Regex("/docs/veo[.]md")),
    GPT_IMAGE("https://developers.openai.com/api/docs/llms.txt", "openai", Regex("gpt-image-[a-z0-9.-]+"), false,
        Regex("/api/docs/guides/image-generation[.]md"), 256),
    RUNWAY("https://docs.dev.runwayml.com/llms.txt", "runway", Regex("gen[0-9][a-z0-9._-]+"), null,
        Regex("/api[.]md"), 512),
    MINIMAX("https://platform.minimax.io/docs/llms.txt", "minimax", Regex("minimax-[a-z0-9.-]+"), null,
        Regex("/docs/guides/(?:video|image)-generation[.]md"));

    fun matches(model: String, isVideo: Boolean): Boolean = (video == null || video == isVideo) &&
        family.matches(model.lowercase().removePrefix("$vendor/"))

    companion object {
        fun forTarget(t: MediaTarget): MediaDocumentCatalog = entries.singleOrNull { it.matches(t.model, t.video) } ?: throw MediaLookupFailure("未找到该型号的可信${mediaInputMode(t.video, t.hasImage)}文档目录，未调用查询模型", Code.LOOKUP_DOCUMENT)
    }

    fun select(t: MediaTarget, directory: String): String {
        val origin = "https://" + index.removePrefix("https://").substringBefore('/')
        val link = Regex("^- \\[[^\\]\\r\\n]{1,200}\\]\\((https://[a-zA-Z0-9./_-]{1,512})\\)(?::.*)?$")
        return directory.lineSequence().mapNotNull { link.matchEntire(it.trim())?.groupValues?.get(1) }
            .filter { it.startsWith("$origin/") && page.matches(it.removePrefix(origin)) && MediaCapabilityLookup.safeSource(it) }
            .filter { when (this) {
                X_IMAGE -> it.endsWith(if (t.hasImage) "/editing.md" else "/generation.md")
                MINIMAX -> it.endsWith(if (t.video) "/video-generation.md" else "/image-generation.md")
                else -> true
            } }.singleOrNull() ?: throw MediaLookupFailure("原厂目录中没有唯一匹配的${mediaInputMode(t.video, t.hasImage)}文档，未调用查询模型", Code.LOOKUP_DOCUMENT)
    }
}
