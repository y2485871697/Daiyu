package app.daiyu.android.ui.screens.settings

import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import app.daiyu.android.context.CatalogSummaryBindings
import app.daiyu.android.context.CompressionSettingsEditor
import app.daiyu.android.context.ProductionCompressionSettings
import app.daiyu.android.context.SummaryModelBinding
import app.daiyu.android.context.SummaryPriority
import app.daiyu.android.model.ProviderProtocol
import app.daiyu.android.model.SummaryReasoningLevel
import app.daiyu.android.storage.ProviderCatalogRunTarget
import app.daiyu.android.ui.components.CompressionThinkingPicker
import app.daiyu.android.ui.navigation.PageBackHandler as BackHandler
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

private val summaryProtocols = priorityProtocols.toSet() + ProviderProtocol.MESSAGES

/** Old bindings remain authoritative. Never reconstruct a binding from a visible label. */
private fun CompressionSettingsEditor.Snapshot.displaySettings(source: SettingsModelSource): ProductionCompressionSettings {
    val binding = settings.summaryModel ?: return settings
    if (settings.priorities.isNotEmpty()) return settings
    val target = runCatching { CatalogSummaryBindings.decode(binding) }.getOrNull()
    val key = target?.let { "${it.editor.slotId}/${it.localIdentity}" } ?: "legacy/${binding.modelId}"
    val choice = target?.let { runCatching { source.choices(summaryProtocols).singleOrNull { it.key == key } }.getOrNull() }
    val saved = profile?.provider
    val compatible = when {
        choice != null -> choice.priorityEntry().endpoint != null
        saved != null -> saved.protocol in priorityProtocols && saved.oauth == null && !saved.requestOptions.codex
        else -> target?.protocol in priorityProtocols
    }
    val label = source.label("compression").takeIf { source.key("compression") == key }
    val item = SummaryPriority(binding, key, choice?.providerName ?: label?.substringBefore(" / ") ?: "已保存的模型",
        choice?.selection?.record?.displayName ?: target?.apiModel ?: saved?.model ?: "压缩模型",
        settings.summaryProtocol.takeIf { compatible })
    return settings.copy(priorities = listOf(item))
}

private fun PriorityEntry.summary(existing: Map<String, SummaryPriority>): SummaryPriority {
    val ticket = choice ?: return existing.getValue(key).copy(endpoint = endpoint)
    val selected = ticket.selection
    val binding = CatalogSummaryBindings.encode(ProviderCatalogRunTarget(ticket.provider, selected.providerIdentity,
        selected.expectedRevision, selected.record.settings.localIdentity, selected.record.id, ticket.protocol))
    return SummaryPriority(binding, key, provider, name, endpoint,
        reasoning = existing[key]?.reasoning ?: SummaryReasoningLevel.OFF)
}

@Composable
internal fun CompressionSettingsScreen(
    editor: CompressionSettingsEditor,
    onBack: () -> Unit,
    ownerCurrent: () -> Boolean,
    modifier: Modifier = Modifier,
    source: SettingsModelSource,
) {
    val worker = remember(editor) { Executors.newSingleThreadExecutor() }
    val main = remember { Handler(Looper.getMainLooper()) }
    var confirmed by remember(editor) { mutableStateOf<ProductionCompressionSettings?>(null) }
    var busy by remember(editor) { mutableStateOf(true) }
    var saving by remember(editor) { mutableStateOf(false) }
    var notice by remember(editor) { mutableStateOf<String?>(null) }
    val page = remember(editor) { CompressionPage() }
    val currentOwner by rememberUpdatedState(ownerCurrent)

    var thinkingKey by remember(editor) { mutableStateOf<String?>(null) }
    var requestedEffort by remember(editor) { mutableStateOf<SummaryPriority?>(null) }

    // The editor admits only one save. Keep the latest stop, not every intermediate draft.
    fun prepareEffort(settings: ProductionCompressionSettings): CompressionSettingsEditor.Work? {
        val wanted = requestedEffort ?: return null
        if (settings.summaryModel == null) return null
        val row = settings.priorities.singleOrNull { it.key == wanted.key && it.binding == wanted.binding } ?: return null
        if (row.reasoning == wanted.reasoning) return null
        val rows = settings.priorities.map { if (it == row) it.copy(reasoning = wanted.reasoning) else it }
        return editor.prepareSave(CompressionSettingsEditor.SaveRequest(settings.copy(priorities = rows)))
    }

    fun submit(work: CompressionSettingsEditor.Work, save: Boolean) {
        busy = true
        saving = save
        try {
            worker.execute {
                val result = runCatching {
                    val completed = work.runWorker()
                    val snapshot = when (val outcome = completed.outcome) {
                        is CompressionSettingsEditor.Outcome.Loaded -> outcome.snapshot
                        is CompressionSettingsEditor.Outcome.Saved -> outcome.snapshot
                        else -> null
                    }
                    completed to snapshot?.displaySettings(source)
                }
                main.post {
                    if (!page.active || !currentOwner()) return@post
                    result.onSuccess { (completed, settings) ->
                        if (!editor.isCurrent(completed)) return@onSuccess
                        when (val outcome = completed.outcome) {
                            is CompressionSettingsEditor.Outcome.Loaded, is CompressionSettingsEditor.Outcome.Saved -> {
                                confirmed = settings
                                notice = null
                                // Rebase only after verified read-back. Never retry a failed write.
                                if (outcome is CompressionSettingsEditor.Outcome.Saved && settings != null) {
                                    val next = prepareEffort(settings)
                                    if (next != null) {
                                        submit(next, save = true)
                                        return@onSuccess
                                    }
                                }
                            }
                            is CompressionSettingsEditor.Outcome.Failed -> {
                                thinkingKey = null
                                if (outcome.writesMayHaveOccurred) confirmed = null
                                notice = if (outcome.writesMayHaveOccurred) "无法确认设置是否已保存，请核对后重新保存。"
                                    else "设置读取或保存失败，请重新操作。"
                            }
                            CompressionSettingsEditor.Outcome.Revoked -> return@onSuccess
                        }
                        requestedEffort = null
                        busy = false
                        saving = false
                    }.onFailure {
                        requestedEffort = null
                        thinkingKey = null
                        confirmed = null
                        notice = "设置操作未确认，请核对后重新操作。"
                        busy = false
                        saving = false
                    }
                }
            }
        } catch (_: RejectedExecutionException) {
            editor.revoke()
            page.active = false
            requestedEffort = null
            thinkingKey = null
            busy = false
            saving = false
            notice = "设置页面已结束，请重新进入。"
        }
    }
    DisposableEffect(editor) {
        onDispose {
            editor.revoke()
            page.active = false
            worker.shutdown()
        }
    }
    LaunchedEffect(editor) { editor.prepareLoad()?.let { submit(it, save = false) } }
    val leave: () -> Unit = {
        editor.revoke()
        page.active = false
        onBack()
    }
    BackHandler(onBack = leave)
    val value = confirmed ?: ProductionCompressionSettings()
    val entries = remember(value) { value.priorities.map { PriorityEntry(it.key, it.provider, it.name, it.endpoint) } }
    fun current() = page.active && currentOwner() && !busy && confirmed === value
    fun save(settings: ProductionCompressionSettings) {
        if (current()) editor.prepareSave(CompressionSettingsEditor.SaveRequest(settings))?.let { submit(it, save = true) }
    }
    ModelPriorityPage(title = "上下文压缩", automaticLabel = "自动压缩上下文", automatic = value.automatic,
        customLabel = "自定义压缩模型", custom = value.summaryModel != null, entries = entries, source = source,
        enabled = confirmed != null && !busy, saving = busy && saving, notice = notice,
        modifier = modifier, protocols = summaryProtocols, onBack = leave,
        onModelLongClick = { entry -> if (current()) thinkingKey = entry.key },
        onAutomatic = { save(value.copy(automatic = it)) },
        onCustom = { use -> save(value.copy(summaryModel = value.priorities.firstOrNull()?.binding?.takeIf { use })) },
        onApply = { requested ->
            if (current()) {
                val existing = value.priorities.associateBy { it.key }
                val queue = requested.map { it.summary(existing) }
                val settings = value.copy(summaryModel = queue.firstOrNull()?.binding,
                    summaryProtocol = queue.firstOrNull()?.endpoint ?: ProviderProtocol.CHAT_COMPLETIONS,
                    priorities = queue)
                val added = requested.mapNotNull { it.choice }
                if (added.isEmpty()) save(settings) else editor.prepareSelection(settings) {
                    added.forEach { choice -> source.withModel(choice) { provider ->
                        check(provider.protocol in summaryProtocols)
                    } }
                }?.let { submit(it, save = true) }
            }
        })
    val target = value.priorities.firstOrNull { it.key == thinkingKey }
    if (target != null && value.summaryModel != null) {
        val shown = requestedEffort?.takeIf { it.key == target.key }?.reasoning ?: target.reasoning
        CompressionThinkingPicker(shown, onDismiss = { thinkingKey = null }) { level ->
            if (thinkingKey == target.key && page.active && currentOwner()) {
                requestedEffort = target.copy(reasoning = level)
                if (!busy) {
                    val next = confirmed?.let { prepareEffort(it) }
                    if (next == null) requestedEffort = null else submit(next, save = true)
                }
            }
        }
    }
}

private class CompressionPage { var active = true }

internal fun CompressionSettingsEditor.Snapshot.toDraft(fallbackBinding: SummaryModelBinding): CompressionSettingsDraftUi {
    val value = CompressionSettingsDraftUi(settings.summaryModel ?: fallbackBinding,
        automatic = settings.automatic, summaryProtocol = settings.summaryProtocol,
        window = settings.contextWindowTokens?.toString().orEmpty(),
        reserve = settings.reserveTokens.toString(), trigger = settings.triggerPercent.toString(),
        configureSummary = settings.summaryModel != null)
    val saved = profile ?: return value
    return value.copy(provider = app.daiyu.android.storage.ModelSettings("", saved.provider.model, "", false,
            responsesPath = saved.provider.responsesPath, protocol = saved.provider.protocol), savedProtocol = saved.provider.protocol,
        summaryWindow = saved.budgets.contextWindowTokens.toString(), inputBudget = saved.budgets.inputBudgetTokens.toString(),
        outputBudget = saved.budgets.maxOutputTokens.toString(), reasoningBudget = saved.budgets.reasoningReserveTokens.toString(),
        overheadBudget = saved.budgets.providerOverheadTokens.toString(), deadlineMillis = saved.budgets.deadlineMillis.toString())
}
