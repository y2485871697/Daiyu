package app.daiyu.android.context

import app.daiyu.android.model.ProviderProtocol
import org.json.JSONArray
import org.json.JSONObject

/** Only the binding identifies a model. Labels are retained even if its catalog entry disappears. */
data class SummaryPriority(
    val binding: SummaryModelBinding,
    val key: String,
    val provider: String,
    val name: String,
    val endpoint: ProviderProtocol?,
) {
    init {
        require(key.isNotBlank() && provider.isNotBlank() && name.isNotBlank())
        require(endpoint == null || endpoint == ProviderProtocol.CHAT_COMPLETIONS || endpoint == ProviderProtocol.RESPONSES)
    }
}

internal fun JSONObject.putPriorities(values: List<SummaryPriority>): JSONObject = apply {
    // Keep the original strict record shape for single-model legacy callers.
    if (values.isNotEmpty()) put("priorities", JSONArray().apply {
        values.forEach { item ->
            put(JSONObject().put("binding", encodeBinding(item.binding)).put("key", item.key)
                .put("provider", item.provider).put("name", item.name)
                .put("endpoint", item.endpoint?.wireName ?: JSONObject.NULL))
        }
    })
}

internal fun JSONObject.readPriorities(): List<SummaryPriority> {
    if (!has("priorities")) return emptyList()
    val items = getJSONArray("priorities")
    return List(items.length()) { index ->
        val item = items.getJSONObject(index)
        item.requireFields(setOf("binding", "key", "provider", "name", "endpoint"))
        val endpoint = if (item.isNull("endpoint")) null else
            ProviderProtocol.entries.single { it.wireName == item.configurationString("endpoint") }
        SummaryPriority(decodeBinding(item.getJSONObject("binding")), item.configurationString("key"),
            item.configurationString("provider"), item.configurationString("name"), endpoint)
    }.also { rows ->
        require(rows.distinctBy { it.key }.size == rows.size)
        require(rows.distinctBy { it.binding }.size == rows.size)
    }
}
