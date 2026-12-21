package app.daiyu.android.model.generation

import app.daiyu.android.model.MessagesRequest
import app.daiyu.android.model.ProviderProtocol
import app.daiyu.android.storage.ModelSettings
import org.json.JSONObject
import java.security.MessageDigest

/** Read only the transport's own metadata during the existing model-list GET. Never probe a POST.
 * Nothing in the third-party inventory can choose a host, protocol, container or additional key. */
internal object MediaServiceFields {
    private val allowed = setOf("aspect_ratio", "ratio", "aspectRatio", "resolution", "imageSize", "duration",
        "seconds", "duration_seconds", "durationSeconds", "image_size", "size", "width", "height")
    private val containers = listOf("", "parameters", "video_config", "image_config")
    internal class Field(val path: String, val type: String, val values: List<Any>, val min: Int?, val max: Int?) {
        fun encode(value: Any): Any {
            if (type == "integer") {
                require(value is Int && (min == null || value >= min) && (max == null || value <= max))
                require(values.isEmpty() || value in values)
                return value
            }
            require(type == "string")
            if (values.isEmpty()) return value.toString()
            return values.filterIsInstance<String>().single { it.equals(value.toString(), true) || value is Int && it == "${value}s" }
        }
    }
    internal class Contract(val fields: Map<String,Field>)
    private class Catalogue(val saved: Long, val models: Map<String,Contract>, val invalid: Boolean)
    private val cache = linkedMapOf<String,Catalogue>()
    private fun key(base: String, credential: String): String = MessageDigest.getInstance("SHA-256")
        .digest((base.trimEnd('/') + "\u0000" + credential).toByteArray()).joinToString("") { "%02x".format(it) }

    fun observed(base: String, credential: String, body: String) {
        val key = key(base,credential)
        val models = linkedMapOf<String,Contract>()
        var invalid = false
        if ("input_schema" in body || "supported_parameters" in body || "\\u" in body) try {
            val root = MessagesRequest.jsonObject(body, 24, true)
            val rows = root.optJSONArray("data") ?: root.getJSONArray("models")
            val seen = hashSetOf<String>()
            for (i in 0 until rows.length()) {
                val item = rows.optJSONObject(i) ?: continue
                val id = item.opt("id") as? String ?: continue
                if (id.length !in 1..200) continue
                if (!seen.add(id)) { models[id] = Contract(emptyMap()); continue }
                val schema = item.optJSONObject("input_schema")
                val contract = if (item.has("input_schema")) {
                    try { parse(requireNotNull(schema)) } catch (_: Exception) { Contract(emptyMap()) }
                } else {
                    if (!item.has("supported_parameters")) continue
                    val names = item.getJSONArray("supported_parameters")
                    val supported = (0 until names.length()).map { names.get(it) as String }.toSet()
                    val flat = allowed.intersect(supported)
                    Contract(flat.associateWith { name -> Field(name, when (name) {
                        "duration", "duration_seconds", "durationSeconds", "width", "height" -> "integer"
                        else -> "string"
                    }, emptyList(), null,null) })
                }
                models[id] = contract
                require(models.size <= 2000)
            }
        } catch (_: Exception) { models.clear(); invalid = true }
        synchronized(cache) {
            cache.remove(key)
            if (invalid || models.isNotEmpty()) cache[key] = Catalogue(System.nanoTime(),models,invalid)
            if (cache.size > 8) cache.remove(cache.keys.first())
        }
    }
    fun lookup(settings: ModelSettings): Contract? {
        if (settings.protocol !in setOf(ProviderProtocol.CHAT_COMPLETIONS,ProviderProtocol.RESPONSES)) return null
        if (settings.responsesPath.isNotBlank() || settings.oauth != null) return null
        val key = key(settings.endpoint,settings.apiKey)
        val item = synchronized(cache) { cache[key] } ?: return null
        return (if (item.invalid) Contract(emptyMap()) else item.models[settings.model])?.takeIf { System.nanoTime() - item.saved in 0L..86_400_000_000_000L }
    }
    internal fun parse(root: JSONObject): Contract {
        val fields = mutableMapOf<String,Field>()
        fun simple(obj: JSONObject) {
            require(listOf("anyOf","oneOf","allOf","if","then","else","not","\$ref","dependentSchemas","dependencies",
                "exclusiveMinimum","exclusiveMaximum","multipleOf","const","pattern","minLength","maxLength","dependentRequired").none(obj::has))
        }
        simple(root)
        require(!root.has("type") || root.opt("type") == "object")
        val properties = root.getJSONObject("properties")
        for (container in containers) {
            val props = if (container.isEmpty()) properties else {
                if (!properties.has(container)) continue
                val obj = properties.getJSONObject(container)
                simple(obj)
                require(!obj.has("type") || obj.opt("type") == "object")
                obj.getJSONObject("properties")
            }
            for (name in allowed) {
                if (!props.has(name)) continue
                val f = props.getJSONObject(name)
                simple(f)
                val path = if (container.isEmpty()) name else "$container.$name"
                val values = if (f.has("enum")) f.getJSONArray("enum").let { arr ->
                    require(arr.length() in 1..256)
                    List(arr.length()) { arr.get(it).also { v -> require(v is Int || v is String && v.length <= 64) } }
                } else emptyList()
                val type = f.get("type") as String
                require(type == "integer" || type == "string")
                fun bound(k: String) = if (f.has(k)) f.get(k) as Int else null
                require(fields.put(name, Field(path, type, values, bound("minimum"), bound("maximum"))) == null)
            }
        }
        require(fields.values.map { it.path.substringBeforeLast('.',"") }.distinct().size <= 1)
        return Contract(fields)
    }
}
