package app.daiyu.android.ui.screens.chat.context

import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import app.daiyu.android.context.CatalogSummaryBindings
import app.daiyu.android.context.ManualCompressionSettings
import app.daiyu.android.context.ContextManagementControllerAdapter
import app.daiyu.android.context.ContextManagementOperation
import app.daiyu.android.context.SummaryModelBinding
import app.daiyu.android.context.ContextManagementSelection
import app.daiyu.android.model.ProviderProtocol
import app.daiyu.android.model.SummaryReasoningLevel
import app.daiyu.android.storage.ProviderCatalogRunTarget
import app.daiyu.android.ui.screens.settings.SettingsModelPicker
import app.daiyu.android.ui.screens.settings.SettingsModelSource

internal class ContextManagementPresentation {
    var draft by mutableStateOf<CompressionDialogDraft?>(null)
    var binding: SummaryModelBinding? = null
    var choosingModel by mutableStateOf(false)
    var notice by mutableStateOf<String?>(null)

    fun retain(draft: CompressionDialogDraft, binding: SummaryModelBinding?) {
        this.binding = binding
        this.draft = draft
    }

    fun reset() {
        draft = null
        binding = null
        choosingModel = false
        notice = null
    }
}

/** The sheet remembers its own choices even when dismissed. A stored ticket is not execution consent. */
internal data class CompressionDialogSeed(val draft: CompressionDialogDraft, val binding: SummaryModelBinding?) {
    fun settings() = ManualCompressionSettings(draft.customModel, binding, draft.modelLabel, draft.protocol, draft.reasoning)

    companion object {
        fun from(saved: ManualCompressionSettings): CompressionDialogSeed {
            val binding = saved.binding
            val target = binding?.let(CatalogSummaryBindings::decode)
            return CompressionDialogSeed(CompressionDialogDraft(saved.customModel, saved.modelLabel,
                target?.let { "${it.editor.slotId}/${it.localIdentity}" }, saved.protocol, saved.reasoning), binding)
        }
    }
}

/** Conversation compression: choosing a model is local; starting a summary is explicit. */
@Composable
internal fun ContextManagementRoute(
    adapter: ContextManagementControllerAdapter?,
    source: SettingsModelSource,
    onClose: () -> Unit,
    presentation: ContextManagementPresentation = remember { ContextManagementPresentation() },
    isCurrent: () -> Boolean = { true },
    onResume: () -> Unit = {},
    seed: CompressionDialogSeed? = null,
    seedLoading: Boolean = false,
    reloadSeed: (() -> Unit)? = null,
    onPreferenceChanged: (CompressionDialogSeed) -> Unit = {},
) {
    val state = adapter?.state?.collectAsState()?.value
    LaunchedEffect(adapter, state?.compressionAccepted) {
        if (state?.compressionAccepted == true && isCurrent()) onClose()
    }
    DisposableEffect(adapter) { onDispose { adapter?.close() } }
    val dismiss = { if (isCurrent()) { adapter?.close(); onClose() } }
    val configurationReady = state != null && state.operation == null && !state.requiresRefresh
    var allowSeed by remember(adapter) { mutableStateOf(true) }
    val pendingInitialRead = adapter != null && (seedLoading || state?.operation == ContextManagementOperation.REFRESH)
    val startingDraft = seed?.takeIf { allowSeed && !seedLoading }
        ?: if (reloadSeed == null && configurationReady && state?.snapshot?.savedConfiguration != null)
            CompressionDialogSeed.from(ManualCompressionSettings()) else null
    val draft = presentation.draft ?: startingDraft?.draft
    val binding = if (presentation.draft == null) startingDraft?.binding else presentation.binding
    SideEffect {
        if (presentation.draft == null && startingDraft != null)
            presentation.retain(startingDraft.draft, startingDraft.binding)
    }
    if (draft == null && pendingInitialRead) {
        BackHandler(onBack = dismiss)
        return
    }
    val operation = state?.operation
    val canEdit = draft != null && adapter != null && state?.confirmingCompression != true &&
        state?.compressionAccepted != true && operation == null
    fun rememberChoice(next: CompressionDialogDraft, target: SummaryModelBinding?) {
        presentation.retain(next, target)
        presentation.notice = null
        // Switching custom mode on before the first selection is not a usable preference.
        if (!next.customModel || target != null) onPreferenceChanged(CompressionDialogSeed(next, target))
    }
    if (presentation.choosingModel && draft != null) {
        SettingsModelPicker("压缩模型", source, draft.modelKey,
            protocols = setOf(ProviderProtocol.RESPONSES, ProviderProtocol.MESSAGES, ProviderProtocol.CHAT_COMPLETIONS),
            onSelect = select@ { choice ->
                if (!isCurrent() || !canEdit || adapter == null || adapter.state.value.compressionAccepted) return@select
                adapter.dismissCompression()
                rememberChoice(draft.copy(modelLabel = choice.label, modelKey = choice.key,
                    reasoning = if (choice.key == draft.modelKey) draft.reasoning else SummaryReasoningLevel.OFF),
                    CatalogSummaryBindings.encode(ProviderCatalogRunTarget(choice.provider,
                        choice.selection.providerIdentity, choice.selection.expectedRevision,
                        choice.selection.record.settings.localIdentity, choice.selection.record.id, choice.protocol)))
            }, onDismiss = { if (isCurrent()) presentation.choosingModel = false })
    } else {
        CompressionConversationDialog(draft, onChange = change@ {
                if (!isCurrent() || !canEdit || adapter == null || draft == null || adapter.state.value.compressionAccepted) return@change
                adapter.dismissCompression()
                rememberChoice(it, binding)
            }, onChooseModel = {
                if (isCurrent() && canEdit && adapter != null && draft != null && !adapter.state.value.compressionAccepted) {
                    adapter.dismissCompression()
                    presentation.retain(draft, binding)
                    presentation.choosingModel = true
                }
            }, onDismiss = dismiss, onConfirm = confirm@ {
                if (!isCurrent() || !canEdit || adapter == null || draft == null) return@confirm
                if (draft.customModel && binding == null) {
                    presentation.notice = "请先选择压缩模型"
                    return@confirm
                }
                if (state?.requiresRefresh == true || adapter.state.value.compressionAccepted) return@confirm
                val selection = ContextManagementSelection(if (draft.customModel) binding else null, draft.protocol,
                    if (draft.customModel) draft.reasoning else SummaryReasoningLevel.OFF)
                if (!adapter.submitCompression(selection))
                    presentation.notice = adapter.state.value.notice ?: "当前有任务占用，请稍后再压缩"
            }, enabled = canEdit,
            notice = presentation.notice ?: state?.notice ?: when {
                adapter == null -> "会话已暂停，请重新读取配置"
                draft == null -> "压缩配置不可用，请重新读取"
                else -> null
            }, requiresRefresh = adapter == null || state?.requiresRefresh == true ||
                draft == null,
            onRefresh = {
                if (isCurrent()) {
                    allowSeed = reloadSeed != null
                    presentation.reset()
                    reloadSeed?.invoke()
                    if (adapter == null) onResume() else if (state?.requiresRefresh == true || reloadSeed == null) adapter.refresh()
                }
            }, operation = state?.operation)
    }
}
