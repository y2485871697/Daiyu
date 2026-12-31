package app.daiyu.android.model.generation

import app.daiyu.android.model.catalog.CatalogOutput
import app.daiyu.android.model.catalog.isStModelEndpoint
import app.daiyu.android.storage.ModelSettings
import org.json.JSONObject

/** ST manual §§02–05. Exact wire IDs only on the explicitly supported connection.
 * Never use a normalized registry alias to choose an upload or billing protocol. */
internal object StVideoSpec {
    fun applies(settings: ModelSettings) = settings.generationOutput == CatalogOutput.VIDEO && isStModelEndpoint(settings.endpoint)
    // The service, not the four examples in the manual, owns the video transport.
    // Other IDs use the normal, mode-specific catalogue for control values.
    fun hasManualOptions(model: String) = model in setOf("happywan", "kling-4.5-preview", "seedance-2.5", StVideoApi.H3)
    fun maxInputs(model: String) = when (model) {
        StVideoApi.H3 -> 8
        "kling-4.5-preview" -> 2
        else -> 1
    }
    fun imageField(model: String, index: Int) = when (model) {
        "kling-4.5-preview" -> if (index == 0) "first_frame" else "last_frame"
        "happywan", "seedance-2.5" -> "reference_image"
        else -> "first_frame"
    }
    private const val OMIT = "不指定"
    private const val TEMPLATE = "模板固定"
    private val ratios = listOf("16:9", "9:16", "1:1")
    private val levels = listOf("480p", "720p", "1080p")
    private fun choices(model: String, image: Boolean): List<MediaOption> = buildList {
        fun group(times: Iterable<Int>, tiers: List<String>, shapes: List<String> = ratios) {
            for (shape in shapes) for (tier in tiers) for (time in times) add(MediaOption(shape, tier, time))
        }
        when (model) {
            "happywan" -> group(2..45, levels)
            "kling-4.5-preview" -> group(3..45, listOf("480p", "1080p"),
                if (image) listOf(MediaOption.FOLLOW_IMAGE) else ratios)
            "seedance-2.5" -> group(4..30, levels)
            StVideoApi.H3 -> {
                group(2..8, listOf("480p"))
                group(9..15, listOf(OMIT))
                group(listOf(20, 30), listOf(TEMPLATE))
            }
            else -> throw MediaLookupFailure("该服务的视频接口未列出此模型，请核对完整模型 ID。未发送。")
        }
    }
    fun capabilities(target: MediaTarget) = MediaCapabilities.fromVideoChoices(choices(target.model, target.hasImage))
    fun parameters(model: String, hasImage: Boolean, option: MediaOption): JSONObject {
        if (hasManualOptions(model)) require(option in choices(model, hasImage))
        else {
            require(option.size == null && option.preset == null && requireNotNull(option.duration) in 1..120)
            require(option.ratio.isEmpty() || option.ratio.matches(Regex("[1-9][0-9]{0,2}:[1-9][0-9]{0,2}")))
            require(option.resolution.isEmpty() || option.resolution.matches(Regex("[1-9][0-9]{1,3}[pP]")))
        }
        return JSONObject().put("seconds", requireNotNull(option.duration)).apply {
            if (option.ratio.isNotEmpty() && option.ratio != MediaOption.FOLLOW_IMAGE) put("ratio", option.ratio)
            if (option.resolution.isNotEmpty() && option.resolution != OMIT && option.resolution != TEMPLATE) put("resolution", option.resolution.lowercase())
        }
    }
}
