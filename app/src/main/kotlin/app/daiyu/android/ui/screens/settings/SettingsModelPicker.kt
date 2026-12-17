package app.daiyu.android.ui.screens.settings

import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import app.daiyu.android.model.ProviderProtocol
import app.daiyu.android.ui.screens.chat.conversation.ChatModelPicker
import app.daiyu.android.ui.screens.chat.conversation.ChatModelPickerSelection
import app.daiyu.android.ui.screens.chat.conversation.ChatModelPickerState
import app.daiyu.android.ui.screens.chat.conversation.ChatModelProviderUi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal val SettingsModelProtocols = setOf(ProviderProtocol.RESPONSES, ProviderProtocol.MESSAGES,
    ProviderProtocol.CHAT_COMPLETIONS, ProviderProtocol.GEMINI)

@Composable
internal fun SettingsModelPicker(title: String, source: SettingsModelSource, selectedKey: String?,
    onSelect: (SettingsModelChoice) -> Unit, onDismiss: () -> Unit,
    protocols: Set<ProviderProtocol> = SettingsModelProtocols,
    showStatusMessages: Boolean = true, onLoadFailure: () -> Unit = {}) {
    SettingsModelPickerSheet(title, source, selectedKey, onSelect, onDismiss, protocols,
        showStatusMessages, onLoadFailure)
}

@Composable
internal fun PriorityModelPicker(
    title: String,
    source: SettingsModelSource,
    selectedKey: String?,
    excludedKeys: Set<String>,
    multiple: Boolean,
    protocols: Set<ProviderProtocol>,
    onApply: (List<SettingsModelChoice>) -> Unit,
    onDismiss: () -> Unit,
) {
    val batch = multiple && selectedKey == null
    // Keep the original tickets in tap order, independently of the visible provider/search results.
    val checked = remember(source, protocols, selectedKey, batch) { mutableStateListOf<SettingsModelChoice>() }
    val pending = checked.filterNot { it.key in excludedKeys }
    val selection = ChatModelPickerSelection(
        excludedIds = excludedKeys,
        checkedIds = pending.mapTo(mutableSetOf()) { it.key },
        onAdd = if (batch) ({ if (pending.isNotEmpty()) onApply(pending) }) else null,
    )
    SettingsModelPickerSheet(title, source, selectedKey, onSelect = { choice ->
        if (choice.key !in excludedKeys) {
            if (!batch) onApply(listOf(choice))
            else if (!checked.remove(choice)) checked.add(choice)
        }
    }, onDismiss = onDismiss, protocols = protocols, selection = selection)
}

@Composable
private fun SettingsModelPickerSheet(
    title: String, source: SettingsModelSource, selectedKey: String?,
    onSelect: (SettingsModelChoice) -> Unit, onDismiss: () -> Unit,
    protocols: Set<ProviderProtocol>, showStatusMessages: Boolean = true,
    onLoadFailure: () -> Unit = {}, selection: ChatModelPickerSelection? = null,
) {
    var choices by remember(source, protocols) { mutableStateOf<List<SettingsModelChoice>?>(null) }
    var failed by remember(source, protocols) { mutableStateOf(false) }
    LaunchedEffect(source, protocols) {
        try { choices = withContext(Dispatchers.IO) { source.choices(protocols) } }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { failed = true; onLoadFailure() }
    }
    val loading = choices == null && !failed
    val displayed = if (failed) emptyList() else choices.orEmpty()
    val selected = displayed.singleOrNull { it.key == selectedKey }
    val providerId = selected?.provider?.slotId.orEmpty()
    // Priority IDs are slot-qualified local identities; search and brand icons still use the API ID.
    val priority = selection != null
    fun pickerId(choice: SettingsModelChoice) = if (priority) choice.key else choice.selection.record.id
    val providers = remember(displayed, priority) {
        displayed.groupBy { it.provider.slotId }.map { (id, models) ->
            ChatModelProviderUi(id, models.first().providerName,
                models.map { ModelCatalogEntryUi(pickerId(it), it.selection.record.displayName, it.selection.record.id) })
        }
    }
    val state = ChatModelPickerState(
        current = selected?.let { pickerId(it) }.orEmpty(), providerId = providerId,
        models = providers.singleOrNull { it.id == providerId }?.models.orEmpty(), providers = providers,
        loading = loading, enabled = !loading && !failed && displayed.isNotEmpty(),
        message = when {
            failed -> "模型列表读取失败，请重新打开。"
            loading -> null
            displayed.isEmpty() -> "暂无可选模型，请先在供应商中添加模型。"
            else -> null
        },
    )
    // Return this visit's original ticket; identical model IDs in different slots never cross.
    fun select(slot: String, id: String) {
        if (!loading && !failed) displayed.singleOrNull {
            it.provider.slotId == slot && pickerId(it) == id
        }?.let(onSelect)
    }
    ChatModelPicker(state, { select(providerId, it) }, onDismiss,
        onSelectOtherProvider = { slot, id -> select(slot, id) }, title = title, selection = selection,
        modifier = Modifier.testTag("settings-model-picker"), showStatusMessages = showStatusMessages)
}
