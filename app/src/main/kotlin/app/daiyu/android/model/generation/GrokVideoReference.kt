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
        if (!hasImage) return """
            仅查 $MODEL 的文字生成视频（text-to-video，无输入图片）。必须使用原生网页搜索，按以下顺序在本次请求内核对：
            1. 先查 host 的官方接口文档。只有这里要求 host、protocol、模型版本和输入方式全部匹配。有完整组合就只用该文档。
            2. 若未找到中转文档或没有完整组合，必须继续核对 xAI 原厂参考。此步不要求中转 host、protocol 匹配，也不要求原厂证明中转支持。
            用原生搜索打开 https://docs.grok.com${GUIDE}generation ，或搜索 site:docs.x.ai "$MODEL" "Video generation" 的同一文档。
            查 Quick start 或 Configuration 的 Example，核对同一条文生视频请求：model 必须是 $MODEL，只有文字提示，不能有输入图片、参考图或视频。
            将同一请求中明写的 aspect_ratio 原样作为 ratio，照录 resolution 和整数秒 duration，不填 size。不混用 lite、旧版或其他模式。
            一条完整示例就是一项依据，不必覆盖全部支持范围。只返回实际核对到的组合，不拼接不同示例，不混合中转和原厂。
            上述地址仅供定位，source 必须来自本次检索回执。只有两步都没有可核对的组合时才返回 {}。
        """.trimIndent()
        return """
            本次只查 $MODEL。先查 host 自己的接口文档，若有匹配的完整组合，优先返回它。
            仅在找不到该接口的可靠组合时，可在本次搜索内查原厂 xAI 文档作为参考，不要求原厂 host 或协议和中转一致。
            搜索 site:docs.grok.com $MODEL video overview 或 site:docs.x.ai 同名文档。
            原厂仅用 /developers/model-capabilities/video/overview、generation 对应页面或同版本模型页，图生还可用 image-to-video 页。
            原厂参考只允许单张图片生成视频（image-to-video），ratio 只能填字符串“$FOLLOW_IMAGE”，不填 size。禁止混用 lite、旧版、参考图生成、编辑或延长模式。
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
