package app.daiyu.android.context

import android.content.Context
import app.daiyu.android.model.ProviderProtocol
import app.daiyu.android.model.SummaryReasoningLevel
import org.json.JSONObject

/** Defaults for the conversation sheet, never read by automatic compression. Keep the model
 * choice when switching custom mode off so it can be restored without reselecting it. */
internal data class ManualCompressionSettings(
    val customModel: Boolean = false,
    val binding: SummaryModelBinding? = null,
    val modelLabel: String? = null,
    val protocol: ProviderProtocol = ProviderProtocol.CHAT_COMPLETIONS,
    val reasoning: SummaryReasoningLevel = SummaryReasoningLevel.OFF,
) {
    init {
        require(!customModel || binding != null)
        require(binding == null || CatalogSummaryBindings.decode(binding) != null)
        require(protocol == ProviderProtocol.CHAT_COMPLETIONS || protocol == ProviderProtocol.RESPONSES)
    }
}

internal class ManualCompressionSettingsStore(context: Context) {
    private val prefs = context.getSharedPreferences("manual-context-compression", Context.MODE_PRIVATE)

    fun snapshot(): ManualCompressionSettings {
        val raw = prefs.getString("selection-v1", null) ?: return ManualCompressionSettings()
        val json = configurationObject(raw)
        val fields = setOf("custom", "binding", "label", "protocol")
        json.requireFields(when {
            json.has("priorities") -> fields + "priorities"
            json.has("reasoning") -> fields + "reasoning"
            else -> fields
        })
        val reasoning = if (json.has("reasoning")) SummaryReasoningLevel.valueOf(json.configurationString("reasoning"))
            else SummaryReasoningLevel.OFF
        val custom = json.configurationBoolean("custom")
        val binding = if (json.isNull("binding")) null else decodeBinding(json.getJSONObject("binding"))
        val label = if (json.isNull("label")) null else json.configurationString("label")
        val protocol = ProviderProtocol.entries.single { it.wireName == json.configurationString("protocol") }
        // Compatibility with a previously confirmed import. Only the displayed model may run.
        val first = json.readPriorities().firstOrNull() ?: return ManualCompressionSettings(custom, binding, label, protocol, reasoning)
        require(binding == first.binding)
        // Legacy profiles outside the catalog cannot be selected by the single-model picker.
        if (CatalogSummaryBindings.decode(first.binding) == null) return ManualCompressionSettings(protocol = protocol)
        return ManualCompressionSettings(custom, first.binding, "${first.provider} / ${first.name}", first.endpoint ?: protocol)
    }

    fun save(value: ManualCompressionSettings) {
        val json = JSONObject().put("custom", value.customModel)
            .put("binding", value.binding?.let(::encodeBinding) ?: JSONObject.NULL)
            .put("label", value.modelLabel ?: JSONObject.NULL).put("protocol", value.protocol.wireName)
        if (value.reasoning != SummaryReasoningLevel.OFF) json.put("reasoning", value.reasoning.name)
        check(prefs.edit().putString("selection-v1", json.toString()).commit()) { "手动压缩设置保存未确认" }
    }
}
