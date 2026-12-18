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
 * relay contract. An unresolved or ambiguous example never authorizes adding a field. */
internal data class PublisherShape(val path: String, val types: Map<String, String>) {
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

/** Bounded subset of OpenAPI 3. Read the CURRENT operation, not an unrelated video endpoint.
 * No URL resolution, no remote refs, no inference from the default, examples or prose. */
internal class MediaWireContract(private val spec: JSONObject) {
    private val unsupported = setOf("oneOf", "allOf", "not", "if", "then", "else", "dependentSchemas", "dependentRequired", "discriminator", "patternProperties", "\$dynamicRef")
    private fun resolve(obj: JSONObject): JSONObject {
        var current = obj
        repeat(6) {
            require(unsupported.none(current::has) && current.opt("readOnly") != true)
            when {
                current.has("\$ref") -> {
                    require(current.length() == 1)
                    val name = (current.get("\$ref") as String).removePrefix("#/components/schemas/")
                    require(current.get("\$ref") == "#/components/schemas/$name" && name.matches(Regex("[a-zA-Z0-9_.-]{1,128}")))
                    current = spec.getJSONObject("components").getJSONObject("schemas").getJSONObject(name)
                }
                current.has("anyOf") -> {
                    require(current.keys().asSequence().all { k -> k in setOf("anyOf", "title", "description", "default") })
                    val union = current.getJSONArray("anyOf")
                    require(union.length() == 2)
                    current = (0..1).map(union::getJSONObject).single { item -> item.opt("type") != "null" }
                }
                else -> return current
            }
        }
        error("unsupported reference")
    }
    private fun properties(obj: JSONObject): JSONObject {
        val node = resolve(obj)
        require(node.opt("type") == "object")
        return node.getJSONObject("properties")
    }
    private fun accepts(schema: JSONObject, value: Any) {
        require(schema.keys().asSequence().all { it in setOf("type", "enum", "const", "minimum", "maximum", "default",
            "title", "description", "example", "examples", "nullable", "deprecated", "readOnly", "writeOnly") })
        require(schema.opt("type") == if (value is Int) "integer" else "string")
        if (schema.has("const")) require(schema.opt("const") == value)
        if (schema.has("minimum")) require(value is Int && value >= (schema.get("minimum") as Number).toDouble())
        if (schema.has("maximum")) require(value is Int && value <= (schema.get("maximum") as Number).toDouble())
        if (schema.has("enum")) {
            val choices = schema.getJSONArray("enum")
            require(choices.length() in 1..2048 && (0 until choices.length()).any { choices.opt(it) == value })
        } else if (!schema.has("const")) {
            require(value is Int && value >= (schema.get("minimum") as Number).toDouble() &&
                value <= (schema.get("maximum") as Number).toDouble())
        }
    }
    fun bind(path: String, target: MediaTarget, option: MediaOption, publisher: PublisherShape?): MediaPlacement {
        require((spec.opt("openapi") as? String)?.matches(Regex("3[.][01][.][0-9]+")) == true)
        val route = spec.getJSONObject("paths").getJSONObject(path)
        val post = route.getJSONObject("post")
        for (section in listOf(spec, route, post)) if (section.has("servers")) {
            val servers = section.getJSONArray("servers")
            require(servers.length() == 1 && servers.getJSONObject(0).opt("url") == "/")
        }
        val body = post.getJSONObject("requestBody")
        require(!route.has("\$ref") && !body.has("\$ref"))
        val root = properties(body.getJSONObject("content").getJSONObject("application/json").getJSONObject("schema"))
        val input = when (target.protocol) {
            "responses" -> "input"
            "chat_completions", "messages" -> "messages"
            "gemini" -> "contents"
            else -> error("protocol")
        }
        require(root.has(input))
        if (target.protocol == "gemini") require(path.endsWith("/models/${target.model.removePrefix("models/")}:streamGenerateContent"))
        else accepts(resolve(root.getJSONObject("model")), target.model)
        val candidates = MediaFields.containers.mapNotNull { container ->
            var fields = root
            if (container.isNotEmpty()) for (key in container.split('.')) {
                if (!fields.has(key)) return@mapNotNull null
                fields = properties(fields.getJSONObject(key))
            }
            if (MediaFields.all.none(fields::has)) null else container to fields
        }
        val (container, fields) = candidates.single()
        require(!container.contains(if (target.video) "image" else "video", ignoreCase = true))
        val values = mutableMapOf<String, Any>()
        fun put(name: String, value: Any) {
            val schema = resolve(fields.getJSONObject(name))
            val wire = when {
                value is Int && schema.opt("type") == "string" -> value.toString()
                value is String && name in MediaFields.resolutions && schema.has("enum") -> {
                    val choices = schema.getJSONArray("enum")
                    require(choices.length() in 1..120)
                    (0 until choices.length()).mapNotNull { choices.opt(it) as? String }.single { it.equals(value, true) }
                }
                else -> value
            }
            accepts(schema, wire)
            values[name] = wire
        }
        val names = MediaFields.all.filter(fields::has).toSet()
        val ratio = names.intersect(MediaFields.ratios).singleOrNull()
        val res = names.intersect(MediaFields.resolutions).singleOrNull()
        if ("size" in names) put("size", requireNotNull(option.size))
        if (ratio != null) {
            if (option.ratio == MediaOption.FOLLOW_IMAGE) {
                require(target.hasImage)
                put(ratio, "auto") // only if explicitly enumerated, never serialize the UI label
            } else put(ratio, option.ratio)
        } else require("size" in names)
        if (res != null) put(res, option.resolution)
        else require(option.size == option.resolution && ("size" in names ||
            (ratio == "ratio" && option.ratio.replace(':', 'x') == option.resolution)))
        if (target.video) put(names.intersect(MediaFields.durations).single(), requireNotNull(option.duration))
        require(values.keys == names)
        val original = publisher != null && publisher.path == container &&
            publisher.types == values.mapValues { if (it.value is Int) "integer" else "string" }
        return MediaPlacement(container, values.toMap(), if (original) "接口与原厂字段一致" else "已核对当前接口字段")
    }
}
