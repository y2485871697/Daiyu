package app.daiyu.android.model.generation

import app.daiyu.android.model.MessagesRequest
import org.json.JSONObject

/** Closed vocabulary. Neither a web document nor the extractor may choose arbitrary JSON paths. */
internal object MediaFields {
    val ratios = setOf("aspect_ratio", "aspectRatio", "ratio")
    val resolutions = setOf("resolution", "resolution_name", "imageSize", "area")
    val durations = setOf("duration", "duration_seconds", "durationSeconds", "seconds", "video_length")
    val all = ratios + resolutions + durations + "size"
    val containers = listOf("", "video_config", "videoConfig", "image_config", "imageConfig", "parameters",
        "generationConfig.videoConfig", "generationConfig.imageConfig")
    fun at(root: JSONObject, path: String, create: Boolean = false): JSONObject? {
        var node = root
        if (path.isNotEmpty()) for (key in path.split('.')) {
            if (create && !node.has(key)) node.put(key, JSONObject())
            node = node.optJSONObject(key) ?: return null
        }
        return node
    }
}

/** Extract only typed field names from complete JSON examples in the already fetched page.
 * No values, URLs or code enter the lookup model or the cache. A publisher example is NOT a
 * relay contract. Only a complete, unambiguous shape can supply a publisher default. */
internal data class PublisherShape(val path: String, val types: Map<String, String>,
    val tiers: Map<String, String> = emptyMap()) {
    companion object {
        fun read(page: String, target: MediaTarget): PublisherShape? {
            val shapes = mutableSetOf<PublisherShape>()
            val id = target.model.substringAfterLast('/')
            var fence = false
            var block = StringBuilder()
            for (line in page.lineSequence()) {
                if (line.trimStart().startsWith("```")) {
                    if (fence && block.length in 2..16384) {
                        val code = block.toString()
                        val start = code.indexOf('{'); val end = code.lastIndexOf('}')
                        if (start >= 0 && end > start) {
                            val body = try { MessagesRequest.jsonObject(code.substring(start, end+1), 12, true) }
                                catch (_: Exception) { null }
                            if (body != null && body.opt("model") == id && body.has("prompt") &&
                                target.hasImage == listOf("image", "images", "image_url", "first_frame_image", "referenceImages").any(body::has)) {
                                for (path in MediaFields.containers) {
                                    val node = MediaFields.at(body, path) ?: continue
                                    val types = MediaFields.all.mapNotNull { key -> when (node.opt(key)) {
                                        is String -> key to "string"
                                        is Int -> key to "integer"
                                        else -> null
                                    } }.toMap()
                                    if (types.keys.any { it in MediaFields.resolutions || it == "size" } &&
                                        types.keys.any { it in MediaFields.durations } == target.video)
                                        shapes.add(PublisherShape(path, types))
                                }
                            }
                        }
                    }
                    block = StringBuilder(); fence = !fence
                } else if (fence && block.length <= 16384) block.appendLine(line)
            }
            return shapes.singleOrNull()
        }
    }
}
