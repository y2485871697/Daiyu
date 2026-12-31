package app.daiyu.android.model.generation

import app.daiyu.android.model.catalog.CatalogOutput
import app.daiyu.android.storage.ModelSettings
import org.json.JSONArray
import org.json.JSONObject

/** A parent can select values, never an endpoint, field path or an arbitrary API payload. */
internal class AgentMediaChoices private constructor(private val target: MediaTarget,
    private val saved: ModelSettings, private val fields: RegistryFields?, private val capabilities: MediaCapabilities) {
    private val station = StVideoSpec.applies(saved)
    private val service = if (station) null else MediaServiceFields.lookup(saved)
    private val axes = capabilities.parameters
    val maxInputs get() = if (station) StVideoSpec.maxInputs(target.model) else 1

    fun matches(id: String, connection: ModelSettings, video: Boolean, image: Boolean) =
        video == target.video && target == MediaTarget.from(id, connection.copy(generationOutput = saved.generationOutput), image)

    fun station(connection: ModelSettings, options: JSONObject) = if (station)
        AgentStation(connection.copy(generationOutput = CatalogOutput.VIDEO), select(options)) else null

    fun describe(): JSONObject {
        val groups = JSONArray()
        fun group(ratios: List<String>, tiers: List<String>, seconds: List<Int>) {
            groups.put(JSONObject().put("aspect_ratio", JSONArray(ratios))
                .put("resolution", JSONArray(tiers)).put("duration", JSONArray(seconds)))
        }
        if (fields == null) {
            val rows = capabilities.options.groupBy { it.ratio to it.resolution }
            rows.entries.groupBy { it.value.mapNotNull { row -> row.duration } }.forEach { (seconds, entries) ->
                entries.groupBy { it.key.first }.entries.groupBy { it.value.map { e -> e.key.second } }
                    .forEach { (tiers, shapes) -> group(shapes.map { it.key }, tiers, seconds) }
            }
        } else group(axes.ratios, axes.resolutions, axes.durations)
        return JSONObject().put("mode", (if (target.hasImage) "image" else "text") +
            (if (target.video) "_to_video" else "_to_image")).put("groups", groups)
            .put("max_inputs", if (target.hasImage) maxInputs else 0)
            .put("instruction", "同一组内每个非空数组选一个值，空数组省略。duration 单位秒；原样传递跟随原图、不指定、模板固定及尺寸标签。")
    }

    fun select(options: JSONObject): MediaOption {
        require(options.keys().asSequence().all { it in setOf("aspect_ratio", "resolution", "duration") })
        require(!options.has("duration") || options.opt("duration") is Int || options.opt("duration") is Long)
        require(!options.has("aspect_ratio") || options.opt("aspect_ratio") is String)
        require(!options.has("resolution") || options.opt("resolution") is String)
        val ratio = options.opt("aspect_ratio") as? String
        val tier = options.opt("resolution") as? String
        val duration = if (options.has("duration")) options.get("duration").toString().toInt() else null
        val chosen = capabilities.choice(ratio, tier, duration)
        return requireNotNull(chosen) { "generation_invalid_combination" }
    }

    fun parameters(options: JSONObject): Map<String,String> {
        val selected = select(options)
        if (station) {
            MediaWirePlan.resolve(target, selected, saved, null, fields?.let { MediaRegistryWire(it, null) })
            return selected.encode().strings()
        }
        if (!target.video) {
            val canvas = selected.size ?: selected.preset?.canvas()
            val params = JSONObject(options.toString())
            if (canvas != null) {
                params.remove("resolution")
                params.put("size", canvas)
            }
            return params.strings()
        }
        require(service === MediaServiceFields.lookup(saved))
        val placement = MediaRegistryWire(requireNotNull(fields), service).placement(target, selected, saved)
        val body = JSONObject()
        placement.write(body)
        return body.strings()
    }

    private fun JSONObject.strings() = keys().asSequence().associateWith { get(it).toString() }

    companion object {
        fun resolve(id: String, connection: ModelSettings, video: Boolean, image: Boolean,
            registry: () -> MediaRegistryIndex): AgentMediaChoices {
            val saved = connection.copy(generationOutput = if (video) CatalogOutput.VIDEO else CatalogOutput.IMAGE)
            val target = requireNotNull(MediaTarget.from(id, saved, image))
            if (StVideoSpec.applies(saved)) {
                MediaWirePlan.validateSt(saved)
                if (StVideoSpec.hasManualOptions(saved.model))
                    return AgentMediaChoices(target, saved, null, StVideoSpec.capabilities(target))
            }
            val fields = requireNotNull(registry().find(target).fields)
            return AgentMediaChoices(target, saved, fields, MediaCapabilities.fromRegistry(fields))
        }
    }
}

internal class AgentStation(val settings: ModelSettings, val option: MediaOption) {
    // Grant only the fixed, authenticated result of this connection, never a provider URL.
    fun permitsContent(url: String): Boolean {
        if (!StVideoSpec.applies(settings)) return false
        val base = "https://${java.net.URI(settings.endpoint).host.lowercase()}/v1/videos/"
        return url.startsWith(base) && url.endsWith("/content") && runCatching {
            StVideoApi.checkedId(url.removePrefix(base).removeSuffix("/content"))
        }.isSuccess
    }
}
