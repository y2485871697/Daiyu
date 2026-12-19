package app.daiyu.android.model.generation

internal object ImageGenerationModels {
    private val VIDEO_MARKERS = listOf("video", "t2v", "i2v")
    private val NON_IMAGE_SPECIALTY_MARKERS = listOf(
        "asr", "whisper", "paraformer", "sensevoice", "gummy",
        "tts", "speech", "voice", "cosyvoice", "sambert",
        "embedding", "rerank",
        "ocr", "music", "moderation",
    )


    // Picking a candidate in the catalogue may use loose substrings. Changing a live
    // request needs stronger evidence: use the final model, not a vendor name or an alias.
    private val imageToken = Regex("(?:^|[-_.:])(?:image|t2i|i2i)(?:$|[-_.:])")
    private val textToken = Regex("(?:^|[-_.:])(?:chat|assistant|instruct|understanding|analysis|caption|reader|qa|text|vl|vision)(?:$|[-_.:])")
    internal fun dedicated(modelId: String, configured: Boolean = false): Boolean {
        val id = modelId.substringAfterLast('/').lowercase()
        if (id.isBlank() || isVisionChatId(id) || textToken.containsMatchIn(id) ||
            VIDEO_MARKERS.any { it in id } || VideoGenerationModels.matches(id) ||
            NON_IMAGE_SPECIALTY_MARKERS.any { it in id }) return false
        return configured || imageToken.containsMatchIn(id)
    }

    fun matches(modelId: String, outputModalities: List<String> = emptyList()): Boolean {
        if (modelId.isBlank()) return false
        if (outputModalities.isNotEmpty()) return outputModalities.any { it.equals("image", true) } && outputModalities.none { it.equals("text",true) || it.equals("video",true) }
        return dedicated(modelId)
    }

    private fun isVisionChatId(id: String): Boolean =
        "vision" in id ||
            "-vl" in id ||
            "_vl" in id ||
            "vl-" in id ||
            "vl_" in id ||
            id.endsWith("vl")
}
