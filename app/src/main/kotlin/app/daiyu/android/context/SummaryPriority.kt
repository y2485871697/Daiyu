package app.daiyu.android.context

import app.daiyu.android.model.ProviderProtocol
import app.daiyu.android.model.SummaryReasoningLevel
import org.json.JSONArray
import org.json.JSONObject

/** Only the binding identifies a model. Labels are retained even if its catalog entry disappears. */
data class SummaryPriority(
    val binding: SummaryModelBinding,
    val key: String,
    val provider: String,
    val name: String,
    val endpoint: ProviderProtocol?,
    val reasoning: SummaryReasoningLevel = SummaryReasoningLevel.OFF,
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
                .put("endpoint", item.endpoint?.wireName ?: JSONObject.NULL)
                .apply { if (item.reasoning != SummaryReasoningLevel.OFF) put("reasoning", item.reasoning.name) })
        }
    })
}

internal fun JSONObject.readPriorities(): List<SummaryPriority> {
    if (!has("priorities")) return emptyList()
    val items = getJSONArray("priorities")
    return List(items.length()) { index ->
        val item = items.getJSONObject(index)
        val fields = setOf("binding", "key", "provider", "name", "endpoint")
        item.requireFields(if (item.has("reasoning")) fields + "reasoning" else fields)
        val reasoning = if (item.has("reasoning")) SummaryReasoningLevel.valueOf(item.configurationString("reasoning"))
            else SummaryReasoningLevel.OFF
        val endpoint = if (item.isNull("endpoint")) null else
            ProviderProtocol.entries.single { it.wireName == item.configurationString("endpoint") }
        SummaryPriority(decodeBinding(item.getJSONObject("binding")), item.configurationString("key"),
            item.configurationString("provider"), item.configurationString("name"), endpoint, reasoning)
    }.also { rows ->
        require(rows.distinctBy { it.key }.size == rows.size)
        require(rows.distinctBy { it.binding }.size == rows.size)
    }
}

/** Freeze the same ascending ladder for every fresh usage admission, before queue fallback is attached. */
internal fun BoundSummaryModel.startingAt(level: SummaryReasoningLevel): BoundSummaryModel {
    if (level == SummaryReasoningLevel.OFF) return this
    // On/off protocols collapse all enabled choices to the same request body in SummaryProviderFactory.
    val levels = if (reasoningLevels == listOf(SummaryReasoningLevel.OFF, SummaryReasoningLevel.MINIMAL))
        listOf(level) else reasoningLevels.dropWhile { it < level }
    return copy(reasoningLevels = levels).also { bound ->
        bound.rebind = rebind?.let { resolve -> { fresh -> resolve(fresh).startingAt(level) } }
    }
}
