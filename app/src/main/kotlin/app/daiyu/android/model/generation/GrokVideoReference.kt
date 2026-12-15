package app.daiyu.android.model.generation

import java.net.URI

/** Narrow exception for documented upstream limits. No routing or inferred combinations. */
internal object GrokVideoReference {
    const val FOLLOW_IMAGE = "跟随原图"
    private const val MODEL = "grok-imagine-video-1.5"
    private const val GUIDE = "/developers/model-capabilities/video/"
    private val docs = setOf("docs.x.ai", "docs.grok.com")
    private val ratios = setOf("1:1", "16:9", "9:16", "4:3", "3:4", "3:2", "2:3", "21:9", "5:2")
    private val resolutions = setOf("480p", "720p", "1080p")

    fun eligible(model: String, video: Boolean) = video && model.lowercase() in setOf(MODEL, "xai/$MODEL")

    fun instructions(hasImage: Boolean): String {
        val mode = if (hasImage) "单张图片生成视频（image-to-video），ratio 只能填字符串“$FOLLOW_IMAGE”" else
            "文字生成视频（text-to-video），ratio 必须是文档支持的数字比例"
        return """
            本次只查 $MODEL。先查 host 自己的接口文档，若有匹配的完整组合，优先返回它。
            仅在找不到该接口的可靠组合时，可在本次搜索内查原厂 xAI 文档作为参考，不要求原厂 host 或协议和中转一致。
            搜索 site:docs.grok.com $MODEL video overview 或 site:docs.x.ai 同名文档。
            原厂仅用 /developers/model-capabilities/video/overview、generation 对应页面或同版本模型页，图生还可用 image-to-video 页。
            原厂参考只允许$mode，不填 size。禁止混用 lite、旧版、参考图生成、编辑或延长模式。
            必须引用搜索实际返回的 HTTPS 原文链接，不可拼接 URL。可只列文档能逐项确认的少量完整组合，禁止排列组合。
        """.trimIndent()
    }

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

    fun validRow(hasImage: Boolean, ratio: String, resolution: String, duration: Int?, size: String?): Boolean =
        (if (hasImage) ratio == FOLLOW_IMAGE else ratio in ratios) && resolution in resolutions &&
            duration != null && duration in 1..15 && size == null
}
