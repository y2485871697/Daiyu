package app.daiyu.android.context

import android.content.Context
import app.daiyu.android.model.ProviderProtocol
import org.json.JSONObject

/** Defaults for the conversation sheet, never read by automatic compression. Keep the model
 * choice when switching custom mode off so it can be restored without reselecting it. */
internal data class ManualCompressionSettings(
    val customModel: Boolean = false,
    val binding: SummaryModelBinding? = null,
    val modelLabel: String? = null,
    val protocol: ProviderProtocol = ProviderProtocol.CHAT_COMPLETIONS,
    val priorities: List<SummaryPriority> = emptyList(),
) {
    init {
        require(!customModel || binding != null)
        if (priorities.isEmpty()) require(binding == null || CatalogSummaryBindings.decode(binding) != null)
        else require(binding == priorities.first().binding)
        require(protocol == ProviderProtocol.CHAT_COMPLETIONS || protocol == ProviderProtocol.RESPONSES)
    }
}

internal class ManualCompressionSettingsStore(private val context: Context) {
    private val prefs = context.getSharedPreferences("manual-context-compression", Context.MODE_PRIVATE)

    // An explicit copy into the local draft, not a live link or automatic consent.
    fun importPriorities(): List<SummaryPriority> = ProductionCompressionSettingsStore(context).snapshot().priorities.toList()

    fun snapshot(): ManualCompressionSettings {
        val raw = prefs.getString("selection-v1", null) ?: return ManualCompressionSettings()
        val json = configurationObject(raw)
        val fields = setOf("custom", "binding", "label", "protocol")
        json.requireFields(if (json.has("priorities")) fields + "priorities" else fields)
        return ManualCompressionSettings(json.configurationBoolean("custom"),
            if (json.isNull("binding")) null else decodeBinding(json.getJSONObject("binding")),
            if (json.isNull("label")) null else json.configurationString("label"),
            ProviderProtocol.entries.single { it.wireName == json.configurationString("protocol") },
            json.readPriorities())
    }

    fun save(value: ManualCompressionSettings) {
        val json = JSONObject().put("custom", value.customModel)
            .put("binding", value.binding?.let(::encodeBinding) ?: JSONObject.NULL)
            .put("label", value.modelLabel ?: JSONObject.NULL).put("protocol", value.protocol.wireName)
            .putPriorities(value.priorities)
        check(prefs.edit().putString("selection-v1", json.toString()).commit()) { "手动压缩设置保存未确认" }
    }
}
