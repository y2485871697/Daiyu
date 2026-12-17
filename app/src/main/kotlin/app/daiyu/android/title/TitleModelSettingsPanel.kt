package app.daiyu.android.title

import androidx.compose.foundation.layout.padding
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.*
import app.daiyu.android.ui.screens.settings.*
import androidx.compose.ui.Modifier
import app.daiyu.android.model.ProviderProtocol
import app.daiyu.android.storage.ModelSettings

/** The host creates a new opaque binding ONCE per edit draft, not on every recomposition.
 * No rememberSaveable, main-model copy, credential logging, provider probe or network action. */
data class TitleModelDraft(
    val binding: TitleModelBinding,
    val endpoint: String = "",
    val model: String = "",
    val apiKey: String = "",
    val protocol: ProviderProtocol = ProviderProtocol.RESPONSES,
    val responsesPath: String = "",
    val protocolChangeAuthorized: Boolean = false,
    val requestOptionsReplacementAuthorized: Boolean = false,
) {
    fun profile(): TitleModelProfile = TitleModelProfile(binding, ModelSettings(endpoint, model, apiKey,
        batteryEnabled = false, responsesPath = responsesPath, deviceStatusEnabled = false, protocol = protocol))
    override fun toString(): String = "TitleModelDraft(binding=$binding, protocol=$protocol, apiKey=<redacted>)"
}

@Composable
fun TitleModelSettingsPanel(
    settings: TitleModelSettings,
    draft: TitleModelDraft,
    onDraftChange: (TitleModelDraft) -> Unit,
    onSave: (TitleModelDraft) -> Unit,
    onDisable: () -> Unit,
    busy: Boolean,
    notice: String? = null,
    modifier: Modifier = Modifier,
    onBack: () -> Unit = {},
    modelLabel: String? = null,
    onChooseModel: () -> Unit = {},
    saving: Boolean = false,
    onEnableModel: () -> Unit = onChooseModel,
) {
    SettingsScaffoldPage(title = "标题模型", onBack = onBack, modifier = modifier) {
        notice?.let { item("title-model-status") { SettingsNote(it) } }
        item("title-model-summary") {
            SettingsCard(Modifier.padding(top = 12.dp)) {
                SettingsSwitchRow("使用自定义模型", settings.enabled, !busy || saving,
                    busy = busy && saving, tag = "title-model-enabled") { requested -> if (requested) onEnableModel() else onDisable() }
                SettingsRow("选择模型", summary = if (settings.enabled) modelLabel ?: "选择模型" else "当前使用的模型", tag = "title-model-configure",
                    showChevron = true, onClick = if (busy) null else onChooseModel)
            }
        }
    }
}

@Composable
internal fun TitleModelSettingsPanel(
    settings: TitleModelSettings,
    source: SettingsModelSource,
    enabled: Boolean,
    saving: Boolean,
    notice: String?,
    onBack: () -> Unit,
    onAutomatic: (Boolean) -> Unit,
    onCustom: (Boolean) -> Unit,
    onApply: (List<PriorityEntry>) -> Unit,
    modifier: Modifier = Modifier,
) {
    val entries = remember(settings.entries) {
        settings.entries.map { PriorityEntry(it.key, it.provider, it.name, it.endpoint) }
    }
    ModelPriorityPage(
        title = "标题模型", automaticLabel = "自动生成标题", automatic = settings.automatic,
        customLabel = "自定义标题模型", custom = settings.enabled,
        entries = entries, source = source, enabled = enabled, saving = saving, notice = notice,
        onBack = onBack, onAutomatic = onAutomatic, onCustom = onCustom,
        onApply = onApply, modifier = modifier,
    )
}
