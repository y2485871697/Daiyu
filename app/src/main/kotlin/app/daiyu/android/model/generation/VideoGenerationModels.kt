package app.daiyu.android.model.generation

/** Explicit output metadata wins. A namespace or brand never implies a modality. */
internal object VideoGenerationModels {
    private val video = Regex("(?:^|[-_.:])(?:t2v|i2v|video)(?:$|[-_.:])")
    private val conversation = Regex("(?:^|[-_.:])(?:understanding|analysis|chat|qa|caption|vision|vl)(?:$|[-_.:])")
    fun matches(modelId: String, outputModalities: List<String> = emptyList()): Boolean {
        val id = modelId.substringAfterLast('/').lowercase()
        if (id.isBlank()) return false
        if (outputModalities.isNotEmpty()) return outputModalities.any { it.equals("video",true) } && outputModalities.none { it.equals("text",true) }
        return video.containsMatchIn(id) && !conversation.containsMatchIn(id)
    }
}
