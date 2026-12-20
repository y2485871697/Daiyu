package app.daiyu.android.ui.screens.settings

import app.daiyu.android.ui.navigation.PageBackStack
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import app.daiyu.android.ui.navigation.PageBackHandler as BackHandler
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.daiyu.android.model.ProviderProtocol
import app.daiyu.android.ChatController
import app.daiyu.android.domain.ConversationId
import app.daiyu.android.ModelSettingsSaveOwner
import app.daiyu.android.model.catalog.CatalogLocalEditResult
import app.daiyu.android.model.catalog.CatalogModelParameters
import app.daiyu.android.model.catalog.SavedModelCatalogPersistence
import app.daiyu.android.storage.*
import app.daiyu.android.ui.components.DaiyuConfirmDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

internal val RetainedProviderConnectionTest =
    SemanticsPropertyKey<Pair<ModelSettingsDraftUi, ModelConnectionTester>>("RetainedProviderConnectionTest")

private class ProviderPagePermit {
    val live = AtomicBoolean(true)
    val save = ModelSettingsSaveOwner()
    fun revoke() { live.set(false); save.revoke() }
}
private class ProviderDetail(
    val editor: ProviderEditorSlot, val name: String, val providerEnabled: Boolean, val editing: EditingSettings,
    val configurationRevision: Long,
    val persistence: SavedModelCatalogPersistence<CatalogModelParameters>, val catalogIdentity: String?,
    initialBalance: app.daiyu.android.balance.BalanceConfiguration?,
    val registry: ProviderRegistrySnapshot,
) {
    var boundModelId by mutableStateOf<String?>(null)
    val live = AtomicBoolean(true)
    var saveOwner = ModelSettingsSaveOwner()
        private set
    var error by mutableStateOf<String?>(null)
    var pageUi = ProviderPageUiState()
    var balanceTestJob: kotlinx.coroutines.Job? = null
    fun revoke() { live.set(false); saveOwner.revoke(); balanceTestJob?.cancel(); balanceTestJob = null }
    fun resume() { saveOwner = ModelSettingsSaveOwner(); live.set(true) }
    var draft by mutableStateOf(editing.settings.providerDraft().copy(providerName = name, providerEnabled = providerEnabled,
        balanceConfiguration = initialBalance,
        balanceOption = initialBalance?.option ?: app.daiyu.android.balance.BalanceOption(enabled = initialBalance != null)))
    var baseline = draft
        private set
    val balanceConfiguration get() = baseline.balanceConfiguration

    fun acceptBalance(value: app.daiyu.android.balance.BalanceConfiguration) {
        val options = checkNotNull(value.option)
        baseline = baseline.copy(balanceConfiguration = value, balanceOption = options)
        draft = draft.copy(balanceConfiguration = value, balanceOption = options)
    }
}
private class PausedProviderDraft(
    val editor: ProviderEditorSlot, val editing: EditingSettings, val configurationRevision: Long,
    val draft: ModelSettingsDraftUi, val balanceConfiguration: app.daiyu.android.balance.BalanceConfiguration?,
    val pageUi: ProviderPageUiState,
)
internal class NewProviderDraft(protocol: ProviderProtocol, val speechOnly: Boolean = false, val oauthOnly: Boolean = false,
    private val discardOAuth: (app.daiyu.android.model.oauth.CodexAuth) -> Unit = app.daiyu.android.model.oauth.CodexOAuthRuntime::discard,
) {
    val pageUi by lazy { ProviderPageUiState() }
    var stSignup = false
    var error by mutableStateOf<String?>(null)
    var draft by mutableStateOf((if (speechOnly) ModelSettingsDraftUi(
        providerName = "豆包语音", endpoint = app.daiyu.android.voice.providers.DoubaoSpeech.BASE_URL,
        model = "seed-tts-2.0", providerEnabled = true,
    ) else if (oauthOnly) ModelSettingsDraftUi(providerName = "OpenAI Codex", endpoint = app.daiyu.android.model.oauth.CodexOAuthProtocol.BASE_URL,
        responsesPath = "/responses") else ModelSettingsDraftUi(providerName = "")).selectProtocol(protocol)
        .copy(sessionGateway = newProviderSessionGateway(protocol, speechOnly)))
    var balanceTestJob: kotlinx.coroutines.Job? = null
    var baseline = draft
        private set
    fun prefill(value: ModelSettingsDraftUi) { draft = value; baseline = value }
    val registration = ProviderRegistrationOwnership { draft.oauth?.let(discardOAuth) }
    fun attachOAuth(auth: app.daiyu.android.model.oauth.CodexAuth) {
        check(oauthOnly && registration.registeredSlot == null)
        val previous = draft.oauth
        draft = draft.copy(oauth = auth, apiKey = "")
        if (previous != null && previous != auth) discardOAuth(previous)
    }
    fun revoke() { balanceTestJob?.cancel(); balanceTestJob = null; registration.revoke() }
}
private class ProviderConfirm(val title: String, val message: String, val destructive: Boolean, val deletionAppearance: Boolean = false,
    val label: String = if (deletionAppearance) "删除" else "确认", val needsMaintenance: Boolean = true, val action: () -> Unit)
private fun ModelSettings.providerDraft() = ModelSettingsDraftUi(oauth = oauth, protocol = protocol, endpoint = endpoint,
    responsesPath = responsesPath, apiKey = apiKey, model = model, batteryEnabled = batteryEnabled,
    deviceStatusEnabled = deviceStatusEnabled, customBody = requestOptions.customBody,
    promptCacheRetention = requestOptions.promptCacheRetention,
    speedMode = requestOptions.speedMode, codex = requestOptions.codex,
    anthropicVersion = requestOptions.anthropicVersion.orEmpty(),
    sessionGateway = requestOptions.sessionGateway,
    customHeaders = if (customHeaders.isEmpty) "" else customHeaders.encode())
private fun ModelSettingsDraftUi.providerSettings(base: ModelSettings): ModelSettings {
    val effective = providerRequestDraft()
    return base.copy(endpoint = endpoint.trim(),
        responsesPath = responsesPath.trim(), model = model.trim(), apiKey = apiKey, oauth = oauth, protocol = protocol,
        batteryEnabled = batteryEnabled, deviceStatusEnabled = deviceStatusEnabled,
        customHeaders = app.daiyu.android.model.ProviderHeaders.parse(effective.customHeaders),
        requestOptions = base.requestOptions.copy(sessionGateway = sessionGateway, customBody = effective.customBody, speedMode = speedMode, codex = codex,
            promptCacheRetention = promptCacheRetention,
            anthropicVersion = anthropicVersion.takeIf { it.isNotEmpty() }))
}

@Composable
internal fun ProviderManagementRoute(controller: ChatController, ownerCurrent: () -> Boolean,
    onBack: () -> Unit, onDetailBack: () -> Unit = onBack, engineeringUi: Boolean = false,
    initialSlot: String? = null, pageTitleOverride: String? = null,
    conversationId: ConversationId? = null,
) = key(conversationId) { ProviderSettingsTheme {
    val repo = controller.providers
    val scope = rememberCoroutineScope()
    val context = androidx.compose.ui.platform.LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val ownerCheck by rememberUpdatedState(ownerCurrent)
    val visit = remember { AtomicBoolean(true) }
    var permit by remember { mutableStateOf(ProviderPagePermit()) }
    var resumed by remember { mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) }
    var registry by remember { mutableStateOf<ProviderRegistrySnapshot?>(null, referentialEqualityPolicy()) }
    var currentProviderSlotId by remember { mutableStateOf<String?>(null) }
    var summaries by remember { mutableStateOf<Map<String, ProviderCardSummary>>(emptyMap()) }
    var query by remember { mutableStateOf("") }
    val directory = remember { ProviderDirectoryState() }
    val directoryListState = rememberLazyListState()
    var authentication by remember { mutableStateOf(false) }
    var selectedSlots by remember { mutableStateOf<Set<String>?>(null) }
    var detail by remember { mutableStateOf<ProviderDetail?>(null) }
    var openingSlot by remember { mutableStateOf<String?>(null) }
    var savedReadbackUi by remember { mutableStateOf<ProviderPageUiState?>(null) }
    var pausedDraft by remember { mutableStateOf<PausedProviderDraft?>(null) }
    var pendingOpen by remember { mutableStateOf(true) }
    var serial by remember { mutableStateOf(0L) }
    var busy by remember { mutableStateOf<Any?>(null) }
    var loading by remember { mutableStateOf(false) }
    var checkingRegistry by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    var creating by remember { mutableStateOf<NewProviderDraft?>(null) }
    var confirmation by remember { mutableStateOf<ProviderConfirm?>(null) }
    var version by remember { mutableStateOf(0L) }
    var oauthAttempt by remember { mutableStateOf<String?>(null) }
    var oauthResult by remember { mutableStateOf<app.daiyu.android.model.oauth.CodexAuth?>(null) }
    var oauthReturned by remember { mutableStateOf(false) }
    var oauthRegistryRevision by remember { mutableStateOf<Long?>(null) }
    var oauthDraft by remember { mutableStateOf<NewProviderDraft?>(null) }
    fun discardOAuth(auth: app.daiyu.android.model.oauth.CodexAuth?) {
        if (auth != null) app.daiyu.android.model.oauth.CodexOAuthRuntime.discard(auth)
    }
    val oauthLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()) { result ->
        val data = result.data
        val auth = data?.getStringExtra("oauth-reference")?.let { runCatching { app.daiyu.android.model.oauth.CodexAuth(it) }.getOrNull() }
        if (oauthAttempt != null && (data == null || data.getStringExtra("attempt") == oauthAttempt) &&
            visit.get() && oauthDraft != null && creating === oauthDraft) {
            if (result.resultCode == android.app.Activity.RESULT_OK) oauthResult = auth else discardOAuth(auth)
            oauthReturned = true
        } else { discardOAuth(auth) }
    }
    fun current(p: ProviderPagePermit) = visit.get() && p.live.get() && permit === p && resumed &&
        lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && ownerCheck()
    fun clearTransientPrompts() { confirmation = null; selectedSlots = null }
    fun clearPrompts() { creating?.revoke(); creating = null; clearTransientPrompts() }
    fun closeDetail() { serial++; loading = false; openingSlot = null; savedReadbackUi = null; detail?.revoke(); detail = null; clearPrompts() }
    fun refresh() {
        val p = permit
        if (!current(p)) return
        val request = ++serial
        val previousDetail = detail
        checkingRegistry = true
        scope.launch {
            val result = withContext(Dispatchers.IO) { runCatching {
                val value = repo.snapshot()
                val detailCurrent = previousDetail == null ||
                    (previousDetail.editor.registryRevision == value.revision && repo.editing(previousDetail.editor) == previousDetail.editing)
                // Keep the credential-bearing editing object on IO. Only publish display fields.
                val binding = runCatching {
                    val (editor, editing) = controller.conversationModelEditing(conversationId)
                    check(editor.registryRevision == value.revision)
                    editor.slotId to ProviderModelCaption(editing.settings.model, editing.settings.contextWindowOverride)
                }.getOrNull()
                val cards = value.providers.associate { registration ->
                    val editor = ProviderEditorSlot(registration.slotId, value.revision)
                    val summary = repo.withEditor(editor) { store ->
                        val fields = store.nonSecretConfiguration()
                        val endpoint = runCatching {
                            val uri = java.net.URI(fields["endpoint"] as? String ?: "")
                            if (uri.host == null) "" else java.net.URI(uri.scheme, null, uri.host, uri.port,
                                uri.path, null, null).toString()
                        }.getOrDefault("")
                        val records = runCatching { store.localModelCatalogSnapshot()?.models }.getOrNull()
                        val names = records.orEmpty().associate { it.id to it.displayName }
                        val bound = binding?.takeIf { it.first == registration.slotId }?.second
                        ProviderCardSummary(endpoint,
                            ProviderProtocol.entries.firstOrNull { it.wireName == fields["protocol"] }
                                ?: if (fields["protocol"] == null) ProviderProtocol.RESPONSES else ProviderProtocol.UNKNOWN,
                            records?.size, names, bound?.let { model ->
                                model.copy(name = names[model.name]?.takeIf { it.isNotBlank() } ?: model.name)
                            })
                    }
                    // Model inference may scan a whole catalog. Finish outside the editor lock,
                    // still on IO, before publishing the directory to the entering page.
                    registration.slotId to summary.copy(preparedName = registration.name)
                }
                val slot = binding?.first
                Triple(value, detailCurrent, cards) to slot
            } }
            if (!current(p) || serial != request) return@launch
            checkingRegistry = false
            result.fold(onSuccess = { (loaded, slot) ->
                val (value, detailCurrent, cards) = loaded
                currentProviderSlotId = slot
                selectedSlots = selectedSlots?.intersect(value.providers.map { it.slotId }.toSet())
                registry = value
                summaries = cards
                if (!detailCurrent && detail === previousDetail) {
                    closeDetail(); notice = "提供商配置已变化，请重新打开详情。"
                }
            }, onFailure = {
                if (detail != null) closeDetail()
                registry = null; currentProviderSlotId = null; notice = "提供商列表读取失败。"
            })
        }
    }
    fun open(slot: String, restore: PausedProviderDraft? = null, newProtocol: ProviderProtocol? = null,
        savedPageUi: ProviderPageUiState? = null,
    ) {
        val p = permit
        if (!current(p) || busy != null) return
        val retained = detail?.takeIf { restore != null && it.editor == restore.editor }
        if (restore == null) pausedDraft = null
        if (savedPageUi != null) {
            // Revoke execution, not presentation. Keep the disabled form mounted until the
            // authoritative readback atomically installs the new editor and its saved baseline.
            detail?.revoke()
            creating?.balanceTestJob?.cancel()
            savedReadbackUi = savedPageUi
            pendingOpen = false
        } else if (retained == null) closeDetail()
        openingSlot = slot; checkingRegistry = false; loading = true; notice = null
        val request = ++serial
        scope.launch {
            val result = withContext(Dispatchers.IO) { runCatching {
                val snapshot = repo.snapshot()
                val registration = checkNotNull(snapshot.providers.singleOrNull { it.slotId == slot })
                val editor = repo.editor(slot)
                check(editor.registryRevision == snapshot.revision)
                val (configurationRevision, editing) = repo.withEditor(editor) { store ->
                    store.modelCatalog.readConfiguration { revision -> revision to store.loadForEditing() }
                }
                val catalog = repo.withEditor(editor) { it.localModelCatalogSnapshot() }
                val identity = catalog?.providerIdentity
                val bound = runCatching { controller.conversationModelEditing(conversationId) }.getOrNull()
                    ?.takeIf { it.first == editor }?.second?.settings?.model
                val balance = controller.providerBalances.get(slot).store.configurationForEditing()
                val sameSavedProvider = restore != null &&
                    restore.editor == editor && restore.editing == editing &&
                    restore.balanceConfiguration == balance &&
                    retained?.catalogIdentity == identity && catalog != null
                val clearedDeletedModel = restore != null && restore.editor == editor &&
                    restore.editing.settings.model.isNotBlank() && editing.settings.model.isEmpty() &&
                    restore.editing.copy(settings = restore.editing.settings.copy(model = "")) == editing &&
                    restore.balanceConfiguration == balance &&
                    retained?.catalogIdentity == identity && catalog != null &&
                    catalog.models.none { it.id == restore.editing.settings.model }
                repo.withEditor(editor) { }
                ProviderDetail(editor, registration.name, registration.enabled, editing, configurationRevision,
                    repo.catalogPersistence(editor), identity, balance, snapshot).also { loaded ->
                    loaded.boundModelId = bound
                    if (savedPageUi != null) loaded.pageUi = savedPageUi
                    else if (clearedDeletedModel || sameSavedProvider) loaded.pageUi = checkNotNull(restore).pageUi
                }
            } }
            if (!current(p) || serial != request) return@launch
            loading = false
            result.fold(onSuccess = { loaded ->
                val sameConfiguration = restore != null && restore.editor == loaded.editor && restore.editing == loaded.editing &&
                    restore.configurationRevision == loaded.configurationRevision && restore.balanceConfiguration == loaded.balanceConfiguration
                val ready = if (sameConfiguration && retained != null) retained.also { it.resume() } else loaded
                ready.boundModelId = loaded.boundModelId
                if (sameConfiguration) {
                    ready.draft = checkNotNull(restore).draft.copy(protocolChangeAuthorized = false, requestOptionsReplacementAuthorized = false, headersReplacementAuthorized = false)
                    ready.pageUi = checkNotNull(restore).pageUi
                }
                if (newProtocol != null) ready.draft = ready.draft.selectProtocol(newProtocol)
                authentication = false
                pausedDraft = null
                registry = ready.registry
                if (savedPageUi != null) {
                    val registered = creating != null
                    if (registered) {
                        query = ""; directory.filter = 0
                        directoryListState.requestScrollToItem(0)
                    }
                    if (savedPageUi.configurationSaveCommitted && (registered || savedPageUi.manageAfterSave)) {
                        if (registered && creating?.stSignup == true) savedPageUi.pendingStImport = true
                        savedPageUi.modelTab.value = true
                        savedPageUi.modelListState.requestScrollToItem(0)
                    }
                    savedPageUi.manageAfterSave = false
                    detail?.revoke()
                    creating?.revoke(); creating = null
                }
                detail = ready
                if (savedPageUi != null) ready.pageUi.configurationSaved.value = savedPageUi.configurationSaveCommitted
                openingSlot = null; savedReadbackUi = null
            }, onFailure = { openingSlot = null;
                (savedPageUi ?: restore?.pageUi)?.configurationSaved?.value = false
                // A successful write is not permission to keep editing an unverified baseline.
                if (savedPageUi != null) closeDetail()
                pausedDraft = null; notice = "详情读取失败或已变化，请刷新后重新打开。"
                retained?.error = notice
            })
        }
    }
    fun submitRegistryMutation(expected: ProviderRegistrySnapshot, p: ProviderPagePermit,
        completed: ((ProviderRegistrySnapshot) -> Unit)? = null,
        reportFailure: (String) -> Unit = { notice = it },
        start: ((ProviderRegistrySnapshot?) -> Unit) -> Unit,
    ) {
        if (!current(p) || registry !== expected || detail != null || loading || busy != null) return
        confirmation = null
        val navigation = serial
        val ticket = Any(); busy = ticket
        try {
            start { result ->
                if (busy === ticket) busy = null
                if (current(p)) {
                    if (result != null) {
                        registry = result; notice = null
                        if (completed != null && serial == navigation) completed(result) else refresh()
                    }
                    else { reportFailure("操作结果未知，请刷新核对。"); refresh() }
                }
            }
        } catch (_: Exception) { if (busy === ticket) busy = null; if (current(p)) reportFailure("请等待当前配置或数据操作结束。") }
    }
    fun mutate(expected: ProviderRegistrySnapshot, p: ProviderPagePermit,
        completed: ((ProviderRegistrySnapshot) -> Unit)? = null,
        action: (ProviderRepository, Long, () -> Unit) -> ProviderRegistrySnapshot,
    ) = submitRegistryMutation(expected, p, completed) { result ->
        controller.mutateProviders(expected.revision, p.save, action) { result(it) }
    }
    fun deletionNotice(slots: Set<String>): String {
        val count = controller.liveProviderIds().count { it in slots }
        val running = if (count > 0) "其中 $count 个正在使用，任务不会中断，相关配置将在任务结束后清理。" else ""
        return "提供商将立即从列表移除。${running}相关会话下次发送前需重新选择模型。"
    }
    fun refreshDirectoryIfIdle() {
        if (busy == null && !loading && detail == null && creating == null && !checkingRegistry) refresh()
    }
    DisposableEffect(controller) {
        var ready = controller.ready
        var dataRevision = controller.dataRevision
        var catalogRevision = controller.modelDeletionRevision
        val listener: () -> Unit = {
            version++
            // Streaming chunks update admission state, not the provider directory. Re-reading on
            // every chunk would repeatedly disable Add while the registry was being checked.
            if (ready != controller.ready || dataRevision != controller.dataRevision || catalogRevision != controller.modelDeletionRevision) {
                ready = controller.ready
                dataRevision = controller.dataRevision
                catalogRevision = controller.modelDeletionRevision
                refreshDirectoryIfIdle()
            }
        }
        controller.observe(listener)
        onDispose { controller.unobserve(listener) }
    }
    LaunchedEffect(repo) {
        repo.changesFlow.drop(1).collect { refreshDirectoryIfIdle() }
    }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) {
                detail?.let {
                    it.pageUi.checkpointModelPositionForResume()
                    pausedDraft = PausedProviderDraft(it.editor, it.editing, it.configurationRevision, it.draft, it.balanceConfiguration, it.pageUi)
                }
                // Pause revokes execution authority, not the user's page or in-memory draft.
                serial++
                resumed = false; permit.revoke(); detail?.revoke(); creating?.balanceTestJob?.cancel()
                creating?.let { it.draft = it.draft.copy(protocolChangeAuthorized = false,
                    requestOptionsReplacementAuthorized = false, headersReplacementAuthorized = false) }
                confirmation = null; checkingRegistry = false
            } else if (event == Lifecycle.Event.ON_RESUME) {
                permit = ProviderPagePermit(); resumed = true
                checkingRegistry = true; pendingOpen = true
            }
        }
        lifecycle.addObserver(observer)
        onDispose { oauthAttempt = null; oauthDraft = null; discardOAuth(oauthResult); oauthResult = null; pausedDraft = null; visit.set(false); permit.revoke(); detail?.revoke(); creating?.revoke(); lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(resumed, permit, oauthReturned) {
        if (resumed && current(permit) && oauthReturned) {
            val auth = oauthResult
            val target = oauthDraft
            val attempt = oauthAttempt
            val revision = oauthRegistryRevision
            val sameRegistry = withContext(Dispatchers.IO) { runCatching { repo.snapshot().revision == revision }.getOrDefault(false) }
            if (oauthAttempt != attempt || oauthDraft !== target || oauthResult != auth || !oauthReturned) {
                discardOAuth(auth)
                return@LaunchedEffect
            }
            if (auth != null && attempt != null && sameRegistry && current(permit) &&
                target != null && creating === target && target.oauthOnly && target.registration.registeredSlot == null) {
                target.attachOAuth(auth)
                target.error = null
                checkingRegistry = false; pendingOpen = false
            } else discardOAuth(auth)
            // Clear the effect key only after the final suspension and credential hand-off.
            oauthResult = null; oauthReturned = false; oauthAttempt = null; oauthRegistryRevision = null; oauthDraft = null
        }
    }
    LaunchedEffect(resumed, permit, busy, initialSlot, pendingOpen, oauthAttempt, oauthReturned) {
        if (current(permit) && busy == null && oauthAttempt == null && !oauthReturned) {
            val registered = creating?.registration?.registeredSlot
            if (registered != null && (pendingOpen || !loading)) {
                open(registered, savedPageUi = checkNotNull(creating).pageUi)
                return@LaunchedEffect
            }
            if (!pendingOpen) return@LaunchedEffect
            val restore = pausedDraft
            val readbackUi = savedReadbackUi
            pendingOpen = false
            if (readbackUi != null && openingSlot != null) open(checkNotNull(openingSlot), savedPageUi = readbackUi)
            else if (restore != null) open(restore.editor.slotId, restore)
            else if (openingSlot != null) open(checkNotNull(openingSlot))
            else if (initialSlot == null) refresh() else open(initialSlot)
        }
    }
    val dirty = creating?.let { it.draft != it.baseline && it.registration.registeredSlot == null }
        ?: detail?.let { it.draft != it.baseline } ?: false
    fun back(discard: Boolean = false) {
        if (selectedSlots != null) { clearTransientPrompts(); return }
        if (!discard && dirty && !loading && busy == null && savedReadbackUi == null) {
            val owner = creating?.pageUi ?: detail?.pageUi
            confirmation = ProviderConfirm("放弃未保存的配置？", "连接配置的改动尚未保存。", true,
                label = "放弃", needsMaintenance = false) {
                if (owner != null && owner === (creating?.pageUi ?: detail?.pageUi)) back(discard = true)
            }
            return
        }
        oauthAttempt = null; oauthRegistryRevision = null; oauthReturned = false; oauthDraft = null
        discardOAuth(oauthResult); oauthResult = null
        if (creating != null) { closeDetail(); refresh(); return }
        if (authentication && !loading) { serial++; authentication = false; clearPrompts(); directory.showTemplates = true; refresh(); return }
        detail?.revoke()
        pausedDraft = null; pendingOpen = false
        if (detail != null || loading) {
            authentication = false
            // The primary provider is entered as the app's model-settings page, not as a
            // separate provider-list visit. Returning from its detail must leave the route;
            // otherwise the next Back press only reveals the provider list.
            if (initialSlot == ProviderRegistry.PRIMARY) {
                permit.revoke(); onDetailBack()
            } else {
                closeDetail(); refresh()
            }
        } else {
            permit.revoke(); onBack()
        }
    }
    PageBackStack(when {
        // ST signup is an overlay. The list keeps its original navigation path until readback.
        creating?.stSignup == true -> null
        creating != null -> "create-provider"
        (detail != null || openingSlot != null) && initialSlot != ProviderRegistry.PRIMARY ->
            "provider:${detail?.editor?.slotId ?: openingSlot}"
        else -> null
    }) {
        // Loading and detail share one visual route; loading must not discard its entry animation.
        BackHandler(previewEnabled = selectedSlots == null && !dirty && !authentication && creating?.stSignup != true) { back() }
        val p = permit
        val configurationEnabled = version.let { current(p) && controller.providerConfigurationAvailable() &&
            busy == null && !loading && !checkingRegistry && (detail == null || detail?.live?.get() == true) }
        val enabled = configurationEnabled
        val modelDeletionEnabled = current(p) && controller.ready && !controller.dataBusy &&
            busy == null && !loading && !checkingRegistry && (detail == null || detail?.live?.get() == true)
        val modelScrollOwner = detail?.pageUi ?: pausedDraft?.pageUi
        val modelScrollBehavior = key(modelScrollOwner) { MiuixScrollBehavior() }
        val d = detail
        val newProvider = creating
        val configurationSavePending = current(p) && (newProvider != null || d != null) &&
            (busy != null || savedReadbackUi != null)
        // A save replaces authority and catalog bindings, not this visual form. The same movable
        // composition spans creation -> catalog detail and subsequent authoritative reloads.
        // A genuine provider switch has a different pageUi and therefore a fresh form.
        val configurationOwner = newProvider?.pageUi ?: d?.pageUi
        val configurationContent = key(configurationOwner) {
            remember { movableContentOf<ProviderConfigurationForm> { it.Content() } }
        }
        if (newProvider != null) key(newProvider) {
            val draft = newProvider.draft
            val creationTitle = if (newProvider.oauthOnly) "新建提供商" else "添加提供商"
            var modelTab by newProvider.pageUi.modelTab
            app.daiyu.android.diagnostics.ObserveFrameContext("provider-tab", if (modelTab) "models" else "connection")
            val tabs: LazyListScope.() -> Unit = {
                if (!newProvider.oauthOnly) item("provider-tabs") { ProviderSettingsTabs(modelTab, configurationEnabled || configurationSavePending) {
                    if (current(p) && configurationEnabled && busy == null && !controller.dataBusy && creating === newProvider) modelTab = it
                } }
            }
            val saveNew: (ModelSettingsDraftUi) -> Unit = { submitted ->
                    val expected = registry
                    if (current(p) && configurationEnabled && creating === newProvider && newProvider.draft === submitted && expected != null) {
                        newProvider.pageUi.configurationSaved.value = false
                        newProvider.pageUi.configurationSaveCommitted = false
                        val value = runCatching {
                            ProviderRegistry.requireValidName(submitted.providerName.orEmpty().trim())
                            require(!newProvider.oauthOnly || submitted.oauth != null)
                            require(!newProvider.speechOnly || app.daiyu.android.voice.providers.DoubaoSpeech.isOpenspeech(submitted.endpoint))
                            submitted.providerBalanceConfiguration()?.validateProviderBinding()
                            require(!submitted.balanceOption.enabled || submitted.providerBalanceConfiguration() != null)
                            require(submitted.providerRequestDraft().let { it.headerFieldsValid && it.bodyFieldsValid })
                            submitted.providerSettings(ModelSettings("", "", "", false)).also { it.validateConnection() }
                        }
                        if (value.isFailure) newProvider.error = "未保存，请检查名称、连接配置及密钥。"
                        else submitRegistryMutation(expected, p, completed = { result ->
                            val added = result.providers.single { candidate -> expected.providers.none { it.slotId == candidate.slotId } }
                            open(added.slotId, savedPageUi = newProvider.pageUi)
                        }, reportFailure = { message ->
                            if (creating === newProvider) newProvider.error = message
                        }) { complete ->
                            controller.registerProvider(expected.revision, p.save, submitted.providerName.orEmpty().trim(),
                                value.getOrThrow(), submitted.protocol != submitted.savedProtocol, submitted.providerEnabled,
                                register = { persist ->
                                    newProvider.registration.beginSave()
                                    try {
                                        persist().also { result ->
                                            val added = result.providers.single { candidate -> expected.providers.none { it.slotId == candidate.slotId } }
                                            newProvider.registration.registered(added.slotId)
                                        }
                                    } finally { newProvider.registration.finishSave() }
                                }, afterRegistration = { created, admit ->
                                    submitted.providerBalanceConfiguration()?.let {
                                        val added = created.providers.single { candidate -> expected.providers.none { it.slotId == candidate.slotId } }
                                        val runtime = kotlinx.coroutines.runBlocking { controller.providerBalances.get(added.slotId) }
                                        repo.withEditor(repo.editor(added.slotId)) { admit(); kotlinx.coroutines.runBlocking { runtime.save(checkNotNull(submitted.providerBalanceConfiguration(added.slotId))) } }
                                    }
                                    newProvider.pageUi.configurationSaveCommitted = true
                                }, completed = complete)
                        }
                    }
                }
            if (newProvider.stSignup) {
                StConnectSheet(configurationEnabled, configurationSavePending, newProvider.error,
                    onDismiss = { if (creating === newProvider && busy == null && !loading) {
                        newProvider.revoke(); creating = null; directory.showTemplates = true
                    } },
                    onVerified = { apiKey ->
                        if (current(p) && configurationEnabled && creating === newProvider && busy == null &&
                            newProvider.draft === draft && newProvider.registration.registeredSlot == null) {
                            newProvider.error = null
                            val names = registry?.providers.orEmpty().map { it.name }.toSet()
                            val name = if ("ST API" !in names) "ST API" else generateSequence(2) { it + 1 }
                                .map { "ST API $it" }.first { it !in names }
                            val verified = draft.copy(providerName = name, apiKey = apiKey, responsesPath = "/v1/responses")
                            newProvider.prefill(verified)
                            saveNew(verified)
                        }
                    })
            } else if (modelTab) ProviderEmptyModelsPage(creationTitle, { back() }, tabs, "请先在配置页保存提供商配置，再添加或拉取模型。",
                onConfigure = { modelTab = false }, listState = newProvider.pageUi.modelListState, queryState = newProvider.pageUi.modelQuery)
            else configurationContent(ProviderConfigurationForm(draft, { if (current(p) && configurationEnabled && busy == null && !controller.dataBusy && creating === newProvider && newProvider.draft === draft) {
                newProvider.balanceTestJob?.cancel(); newProvider.balanceTestJob = null; newProvider.error = null
                newProvider.pageUi.configurationSaved.value = false; newProvider.draft = it
            } },
                onSave = saveNew, onFetchCatalog = {}, onBack = { back() }, pageTitle = creationTitle, providerName = "",
                headerContent = tabs, showCatalog = false, enabled = configurationEnabled && oauthAttempt == null,
                savePending = configurationSavePending, errorText = newProvider.error,
                engineeringUi = engineeringUi,
                onOAuthLogin = if (!newProvider.oauthOnly) null else ({
                    if (current(p) && configurationEnabled && busy == null && !controller.dataBusy && creating === newProvider && newProvider.draft === draft && oauthAttempt == null) {
                        oauthRegistryRevision = registry?.revision
                        oauthDraft = newProvider
                        oauthAttempt = java.util.UUID.randomUUID().toString()
                        try { oauthLauncher.launch(android.content.Intent(context, app.daiyu.android.model.oauth.CodexLoginActivity::class.java)
                            .putExtra("attempt", oauthAttempt)) }
                        catch (_: Exception) {
                            oauthAttempt = null; oauthRegistryRevision = null; oauthDraft = null
                            android.util.Log.w("DaiyuOAuth", "Login activity unavailable")
                        }
                    }
                }), oauthLoginRunning = oauthAttempt != null,
                listState = newProvider.pageUi.configurationListState, speechOnly = newProvider.speechOnly,
                testBalance = { value, requestCancelled, deliver ->
                    val configuration = runCatching { value.providerBalanceConfiguration() }.getOrNull()
                    if (!current(p) || !configurationEnabled || busy != null || controller.dataBusy || creating !== newProvider || newProvider.draft !== draft || draft.copy(balanceOption = value.balanceOption) != value ||
                        requestCancelled() || configuration == null || !configuration.queryEnabled ||
                        runCatching { configuration.validateProviderBinding() }.isFailure) false
                    else {
                        newProvider.balanceTestJob?.cancel()
                        newProvider.balanceTestJob = scope.launch {
                            val result = try { controller.providerBalances.queryDraft(configuration) }
                            catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                            catch (_: Exception) { app.daiyu.android.balance.BalanceResult.Failed(app.daiyu.android.balance.BalanceFailure.NETWORK) }
                            if (current(p) && creating === newProvider && newProvider.draft === draft && !requestCancelled()) deliver(result)
                        }
                        true
                    }
                }, testConnection = if (newProvider.oauthOnly && draft.oauth == null) null else { value, cancelled, deliver ->
                    if (!current(p) || !configurationEnabled || busy != null || controller.dataBusy || creating !== newProvider || newProvider.draft !== value || cancelled()) false
                    else runCatching { value.providerSettings(ModelSettings("", "", "", false)) }.getOrNull()?.let { settings ->
                        controller.testModelConnection(settings,
                            { !current(p) || creating !== newProvider || newProvider.draft !== value || cancelled() }) {
                            if (current(p) && creating === newProvider && newProvider.draft === value && !cancelled()) deliver(it)
                        }
                    } ?: false
                }))
        } else if (d != null) key(d.pageUi) {
            // Readback renews editor authority, not the parent of the attached text fields.
            val live = { current(p) && detail === d && d.live.get() }
            val cancelled = { !p.live.get() || !d.live.get() }
            val draft = d.draft
            val saved = d.editing.settings
            val detailTitle = pageTitleOverride ?: d.name
            val commit: (ModelSettingsDraftUi, Boolean) -> Unit = { submitted, manage ->
                if (live() && configurationEnabled && busy == null && !controller.dataBusy && d.draft === submitted) {
                    d.pageUi.configurationSaved.value = false
                    d.pageUi.configurationSaveCommitted = false
                    val value = runCatching {
                        require(!app.daiyu.android.voice.providers.DoubaoSpeech.isOpenspeech(saved.endpoint) ||
                            app.daiyu.android.voice.providers.DoubaoSpeech.isOpenspeech(submitted.endpoint)) { "请使用豆包语音服务地址" }
                        require(submitted.providerRequestDraft().let { it.headerFieldsValid && it.bodyFieldsValid }) { "请先修正请求头或请求体字段。" }
                        require(submitted.savedProtocol == saved.protocol) { "编辑基线已变化，请重新打开详情。" }
                        require(!d.editing.requestOptionsUnavailable || submitted.requestOptionsReplacementAuthorized) {
                            "请求策略已损坏；替换或重置需要明确确认"
                        }
                        require(!d.editing.headersUnavailable || submitted.headersReplacementAuthorized) {
                            "原请求头不可用；替换或清除需要明确确认"
                        }
                        ProviderRegistry.requireValidName(submitted.providerName.orEmpty().trim())
                        submitted.providerBalanceConfiguration()?.validateProviderBinding()
                        require(!submitted.balanceOption.enabled || submitted.providerBalanceConfiguration() != null) { "请完善余额查询设置" }
                        submitted.providerSettings(saved).also { it.validateConnection() }
                    }
                    if (value.isFailure) {
                        d.error = "未保存，请检查输入和必要确认。"
                    } else {
                        d.error = null
                        d.pageUi.manageAfterSave = manage
                        val ticket = Any(); busy = ticket
                        try {
                            controller.saveProviderSettings(d.editor, value.getOrThrow(), d.editing,
                                submitted.protocol != saved.protocol, submitted.requestOptionsReplacementAuthorized, d.saveOwner,
                                headersReplacementAuthorized = submitted.headersReplacementAuthorized,
                                providerName = submitted.providerName.orEmpty().trim(),
                                providerEnabled = submitted.providerEnabled.takeIf { it != d.providerEnabled },
                                replaceBalanceConfiguration = submitted.providerBalanceConfiguration(d.editor.slotId) != d.balanceConfiguration,
                                balanceConfiguration = submitted.providerBalanceConfiguration(d.editor.slotId), expectedBalanceConfiguration = d.balanceConfiguration) { success ->
                                if (busy === ticket) busy = null
                                if (success && visit.get() && detail === d) {
                                    d.pageUi.configurationSaveCommitted = true
                                    if (!live()) {
                                        savedReadbackUi = d.pageUi; openingSlot = d.editor.slotId; pendingOpen = true
                                    }
                                }
                                if (live()) {
                                    if (success && initialSlot == ProviderRegistry.PRIMARY && d.editor.slotId == ProviderRegistry.PRIMARY) {
                                        d.revoke(); p.revoke(); onDetailBack()
                                    } else if (success) open(d.editor.slotId, savedPageUi = d.pageUi)
                                    else { closeDetail(); notice = "保存未完整确认，请重新打开详情核对名称与配置。"; refresh() }
                                }
                            }
                        } catch (_: Exception) { if (busy === ticket) busy = null; if (live()) d.error = "当前无法保存。" }
                    }
                }
            }
            fun requestSave(value: ModelSettingsDraftUi, manage: Boolean) {
                if (!live() || d.draft !== value || busy != null || !configurationEnabled) return
                val disabling = d.providerEnabled && !value.providerEnabled && d.boundModelId != null
                if (disabling || manage) {
                    confirmation = ProviderConfirm(if (disabling) "停用当前提供商？" else "先保存连接配置？",
                        if (disabling) "正在运行的任务不受影响。下次发送前请重新选择模型。" else "保存后再管理此提供商的模型。",
                        false, label = if (disabling) "停用" else "保存并继续", needsMaintenance = false) {
                        commit(value, manage)
                    }
                } else commit(value, false)
            }
            val save: (ModelSettingsDraftUi) -> Unit = { requestSave(it, false) }
            val change: (ModelSettingsDraftUi) -> Unit = { if (live() && configurationEnabled && busy == null && !controller.dataBusy && d.draft === draft) {
                d.balanceTestJob?.cancel(); d.balanceTestJob = null; d.error = null
                d.pageUi.configurationSaved.value = false; d.draft = it
            } }
            val saveBalance: (ModelSettingsDraftUi) -> Unit = applyBalance@{ value ->
                if (!live() || !configurationEnabled || busy != null || controller.dataBusy || d.draft !== draft ||
                    draft.copy(balanceOption = value.balanceOption) != value || draft.balanceOption == value.balanceOption) return@applyBalance
                // Never send an independent token to a different host, or persist a draft model key.
                if (draft.endpoint.trim() != saved.endpoint.trim() || draft.apiKey != saved.apiKey || d.editing.credentialUnavailable) {
                    d.error = "请先保存或还原 Base URL 和 API Key，再修改余额查询。"
                    return@applyBalance
                }
                val config = runCatching {
                    checkNotNull(value.providerBalanceConfiguration(d.editor.slotId)).also { it.validateProviderBinding() }
                }.getOrNull()
                if (config == null || config.option == null) {
                    d.error = "余额设置未保存，请检查输入。"
                    return@applyBalance
                }
                d.balanceTestJob?.cancel(); d.balanceTestJob = null; d.error = null
                val ticket = Any(); busy = ticket
                try {
                    controller.saveProviderBalance(d.editor, d.configurationRevision, d.balanceConfiguration, config, d.saveOwner) { success ->
                        if (busy === ticket) busy = null
                        if (visit.get() && detail === d && d.draft === draft) {
                            if (success) {
                                d.acceptBalance(config)
                                pausedDraft?.takeIf { it.pageUi === d.pageUi }?.let {
                                    pausedDraft = PausedProviderDraft(d.editor, d.editing, d.configurationRevision, d.draft, config, d.pageUi)
                                }
                            } else if (live()) d.error = "余额设置未确认，请重新打开详情核对。"
                        }
                    }
                } catch (_: Exception) {
                    if (busy === ticket) busy = null
                    if (live()) d.error = "当前无法保存余额设置。"
                }
            }
            val balanceTest: ProviderBalanceTester = { value, requestCancelled, deliver ->
                val configuration = runCatching { value.providerBalanceConfiguration(d.editor.slotId) }.getOrNull()?.takeIf { runCatching { it.validateProviderBinding(); it.queryEnabled }.getOrDefault(false) }
                if (!live() || !configurationEnabled || busy != null || controller.dataBusy || d.draft !== draft || draft.copy(balanceOption = value.balanceOption) != value || requestCancelled() || configuration == null) false
                else {
                    d.balanceTestJob?.cancel()
                    d.balanceTestJob = scope.launch {
                        val result = try {
                            withContext(Dispatchers.IO) {
                                repo.withEditor(d.editor) { store -> store.modelCatalog.readConfiguration { revision ->
                                    check(revision == d.configurationRevision && !cancelled() && !requestCancelled())
                                } }
                            }
                            controller.providerBalances.queryDraft(configuration)
                        } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                        catch (_: Exception) { app.daiyu.android.balance.BalanceResult.Failed(app.daiyu.android.balance.BalanceFailure.NETWORK) }
                        val stillCurrent = withContext(Dispatchers.IO) { runCatching {
                            repo.withEditor(d.editor) { store -> store.modelCatalog.readConfiguration { it == d.configurationRevision } }
                        }.getOrDefault(false) }
                        if (live() && !requestCancelled() && d.draft === draft) {
                            if (stillCurrent) deliver(result)
                            else { closeDetail(); notice = "提供商配置已变化，请重新打开详情。"; refresh() }
                        }
                    }
                    true
                }
            }
            fun connectionSettings(value: ModelSettingsDraftUi): ModelSettings? = try { value.providerSettings(saved) }
                catch (_: IllegalArgumentException) { d.error = "自定义请求头无效，请检查后重试。"; null }
            val connection: ModelConnectionTester = { value, requestCancelled, deliver ->
                if (!live() || !configurationEnabled || value.providerRequestDraft().let { !it.headerFieldsValid || !it.bodyFieldsValid } || requestCancelled() || d.draft !== value) false
                else connectionSettings(value)?.let { settings ->
                    controller.testModelConnection(settings,
                        { cancelled() || requestCancelled() || d.draft !== value }) {
                        if (live() && !requestCancelled() && d.draft === value) deliver(it)
                    }
                } ?: false
            }
            val connectionModifier = if (engineeringUi) Modifier.semantics {
                this[RetainedProviderConnectionTest] = draft to connection
            } else Modifier
            val actions = LocalCatalogModelActions<CatalogModelParameters>(d.boundModelId.orEmpty(),
                providerLayout = true,
                rename = { selection, name, requestCancelled, complete ->
                    if (live() && !requestCancelled()) controller.renameProviderCatalogModel(d.editor, selection, name,
                        { cancelled() || requestCancelled() }) { if (live() && !requestCancelled()) complete(it) }
                    else complete(CatalogLocalEditResult.CANCELLED)
                }, delete = { selection, requestCancelled, complete ->
                    if (live() && !requestCancelled()) controller.deleteProviderCatalogModel(d.editor, selection,
                        { cancelled() || requestCancelled() }) { if (live() && !requestCancelled()) complete(it) }
                    else complete(CatalogLocalEditResult.CANCELLED)
                }, deleteSelected = { selections, requestCancelled, complete ->
                    if (live() && modelDeletionEnabled && !requestCancelled()) controller.deleteProviderCatalogModels(d.editor, selections,
                        { cancelled() || requestCancelled() }, complete)
                    else complete(CatalogLocalEditResult.CANCELLED)
                }, nativeSearchSupported = { model -> app.daiyu.android.model.ModelNativeSearchSupport.supports(saved.protocol, model, saved.endpoint) },
                form = { app.daiyu.android.model.catalog.CatalogModelEdit.from(it) },
                update = { selection, value, requestCancelled, complete ->
                    if (live() && configurationEnabled && !requestCancelled()) controller.updateProviderCatalogModel(d.editor, selection, value,
                        { cancelled() || requestCancelled() }) { if (live() && !requestCancelled()) complete(it) }
                    else complete(CatalogLocalEditResult.CANCELLED)
                }, add = { snapshot, value, requestCancelled, complete ->
                    if (live() && configurationEnabled && !requestCancelled()) controller.addProviderCatalogModel(d.editor,
                        snapshot.providerIdentity, snapshot.revision, value, { cancelled() || requestCancelled() }) {
                        if (live() && !requestCancelled()) complete(it)
                    } else complete(CatalogLocalEditResult.CANCELLED)
                })
            val delete: () -> Unit = {
                if (live() && enabled && busy == null && !controller.dataBusy && registry === d.registry) {
                    confirmation = ProviderConfirm("删除这个提供商？", "“${d.name}”\n" + deletionNotice(setOf(d.editor.slotId)), true, deletionAppearance = true) {
                        if (live() && enabled && busy == null && !controller.dataBusy && registry === d.registry) {
                            closeDetail()
                            mutate(d.registry, p, completed = {
                                if (initialSlot == ProviderRegistry.PRIMARY && d.editor.slotId == ProviderRegistry.PRIMARY) { p.revoke(); onDetailBack() }
                                else refresh()
                            }) { repo, revision, admit -> repo.delete(revision, d.editor.slotId, admit) }
                        }
                    }
                }
            }
            if (d.catalogIdentity == null) {
                var modelTab by d.pageUi.modelTab
                app.daiyu.android.diagnostics.ObserveFrameContext("provider-tab", if (modelTab) "models" else "connection")
                val tabs: LazyListScope.() -> Unit = {
                    item(key = "provider-tabs") {
                        ProviderSettingsTabs(modelTab, configurationEnabled || configurationSavePending) { selected ->
                            if (live() && configurationEnabled && busy == null && !controller.dataBusy && !configurationSavePending) {
                                if (dirty && selected) requestSave(draft, true) else modelTab = selected
                            }
                        }
                    }
                }
                if (modelTab) {
                    ProviderEmptyModelsPage(detailTitle, { back() }, tabs,
                        "请先在配置页保存 Base URL 和 API Key，再添加或拉取模型。",
                        onConfigure = { modelTab = false }, listState = d.pageUi.modelListState, queryState = d.pageUi.modelQuery)
                } else configurationContent(ProviderConfigurationForm(draft, change, save, {}, { back() },
                    modifier = connectionModifier, headerContent = tabs, showCatalog = false,
                    pageTitle = detailTitle, providerName = d.name, enabled = configurationEnabled, deleteEnabled = enabled, savePending = configurationSavePending,
                    hasChanges = dirty, saveSucceeded = d.pageUi.configurationSaved.value && d.live.get(),
                    engineeringUi = engineeringUi, testConnection = connection,
                    credentialUnavailable = d.editing.credentialUnavailable, requestOptionsUnavailable = d.editing.requestOptionsUnavailable,
                    headersUnavailable = d.editing.headersUnavailable,
                    catalogEnabled = false, errorText = d.error?.takeIf { d.live.get() }, testBalance = balanceTest, onSaveBalance = saveBalance, onDelete = delete,
                    listState = d.pageUi.configurationListState,
                    speechOnly = app.daiyu.android.voice.providers.DoubaoSpeech.isOpenspeech(d.editing.settings.endpoint)))
            } else ProviderCatalogSettingsScreen(draft, change, save, { back() }, d.catalogIdentity, d.persistence,
                createModel = { CatalogModelParameters.newModel(it) },
                isRemoteModel = { it.settings.source == app.daiyu.android.model.catalog.CatalogModelSource.REMOTE },
                catalogConnectionSaved = runCatching { draft.providerSettings(saved) == saved }.getOrDefault(false),
                fetchCatalog = { value, requestCancelled, deliver ->
                    if (!live() || !configurationEnabled || value.providerRequestDraft().let { !it.headerFieldsValid || !it.bodyFieldsValid } || requestCancelled() || d.draft !== value) false
                    else connectionSettings(value)?.let { settings ->
                        controller.fetchModelCatalog(settings,
                            { cancelled() || requestCancelled() || d.draft !== value }) {
                            if (live() && !requestCancelled() && d.draft === value) deliver(it)
                        }
                    } ?: false
                }, modifier = connectionModifier, pageTitle = detailTitle, providerName = d.name,
                // A normal list visit uses the configuration/model split for every provider.
                twoTabs = true, ownerCurrent = live, stSlotId = d.editor.slotId,
                stBalance = controller.providerBalances.cached(d.editor.slotId)?.state,
                beforeModels = if (dirty) ({ requestSave(draft, true) }) else null,
                enabled = configurationEnabled, providerDeleteEnabled = enabled, canPruneCatalog = controller::providerMaintenanceAvailable,
                modelDeletionEnabled = modelDeletionEnabled, engineeringUi = engineeringUi, errorText = d.error?.takeIf { d.live.get() },
                credentialUnavailable = d.editing.credentialUnavailable, requestOptionsUnavailable = d.editing.requestOptionsUnavailable,
                headersUnavailable = d.editing.headersUnavailable,
                testConnection = connection, localModelActions = actions, testBalance = balanceTest, onSaveBalance = saveBalance,
                onDelete = delete, pageUi = d.pageUi, modelScrollBehavior = modelScrollBehavior,
                configurationContent = configurationContent, configurationSavePending = configurationSavePending,
                configurationHasChanges = dirty, configurationSaveSucceeded = d.pageUi.configurationSaved.value && d.live.get(),
                speechOnly = app.daiyu.android.voice.providers.DoubaoSpeech.isOpenspeech(d.editing.settings.endpoint))
        } else if (loading) {
            SettingsScaffoldPage("模型提供商", { back() }) { item { SettingsNote("正在读取提供商详情") } }
        }
        // Keep this call at a single composition site, including while the ST dialog is present.
        if (newProvider?.stSignup == true || (newProvider == null && d == null && !loading)) {
            if (authentication) {
                ProviderAuthenticationPage(configurationEnabled && oauthAttempt == null, null, onBack = { back() }, onApiKey = {
                    if (current(p) && configurationEnabled && authentication) {
                        authentication = false
                        val template = providerTemplates.first { it.id == "openai" }
                        creating = NewProviderDraft(ProviderProtocol.RESPONSES).apply {
                            prefill(draft.copy(providerName = template.name, endpoint = template.endpoint))
                        }
                    }
                }, onOAuth = {
                    if (current(p) && configurationEnabled && authentication && oauthAttempt == null) {
                        notice = null
                        creating = NewProviderDraft(ProviderProtocol.RESPONSES, oauthOnly = true)
                        authentication = false
                    }
                })
            }
            val displayedRegistry = registry
            val selection = selectedSlots
            fun setDirectoryEnabled(slots: Set<String>, targetEnabled: Boolean) {
                val expected = displayedRegistry ?: return
                fun canChange() = current(p) && enabled && registry === expected && selectedSlots === selection &&
                    creating == null && !authentication && detail == null && confirmation == null &&
                    !checkingRegistry && !loading && busy == null
                if (slots.isEmpty() || !canChange()) return
                fun change() {
                    if (!canChange()) return
                    mutate(expected, p, completed = {
                        if (selectedSlots === selection) selectedSlots = null
                        refresh()
                    }) { repo, revision, admit -> repo.setSelectedEnabled(revision, slots, targetEnabled, admit) }
                }
                val currentProvider = expected.providers.firstOrNull { provider ->
                    provider.enabled && currentProviderSlotId == provider.slotId && provider.slotId in slots
                }
                if (!targetEnabled && currentProvider != null) {
                    val target = if (slots.size == 1) "“${currentProvider.name}”" else "包括“${currentProvider.name}”在内的 ${slots.size} 个提供商"
                    confirmation = ProviderConfirm("停用当前提供商？",
                        "停用${target}不会中断任务，也不会删除配置和模型。相关会话下次发送前需重新选择模型。", false, label = "停用", action = ::change)
                } else change()
            }
            ProviderDirectoryPage(registry, summaries, query, { query = it }, enabled && registry != null && !authentication,
                notice, onBack = { back() }, directory = directory,
                onAddOpenAi = { if (current(p) && configurationEnabled) authentication = true },
                onAddAnthropic = { if (current(p) && configurationEnabled) creating = NewProviderDraft(ProviderProtocol.MESSAGES).apply {
                    val template = providerTemplates.first { it.id == "claude" }
                    prefill(draft.copy(providerName = template.name, endpoint = template.endpoint))
                } },
                onAddSpeech = { if (current(p) && configurationEnabled) creating = NewProviderDraft(ProviderProtocol.CHAT_COMPLETIONS, speechOnly = true) },
                onTemplate = { template ->
                    if (current(p) && configurationEnabled && registry === displayedRegistry && selectedSlots == null &&
                        creating == null && detail == null && !authentication && displayedRegistry != null) {
                        creating = NewProviderDraft(template.protocol).apply {
                            stSignup = template.id == "st"
                            val value = draft.copy(providerName = template.name, endpoint = template.endpoint)
                            val preset = when (template.id) {
                                "newapi" -> app.daiyu.android.balance.BalanceOption.PRESET_NEW_API
                                "sub2api" -> app.daiyu.android.balance.BalanceOption.PRESET_SUB2API
                                else -> null
                            }
                            prefill(if (preset == null) value else value.copy(balanceOption = value.balanceOption.copy(preset = preset).resolved()))
                        }
                    }
                },
                onManage = {
                    if (current(p) && enabled && registry === displayedRegistry && selectedSlots == null) selectedSlots = emptySet()
                },
                onToggle = { provider ->
                    if (selection == null) setDirectoryEnabled(setOf(provider.slotId), !provider.enabled)
                },
                onSetSelectedEnabled = { targetEnabled ->
                    if (selection != null) setDirectoryEnabled(selection, targetEnabled)
                },
                onOpen = { if (current(p) && modelDeletionEnabled) open(it.slotId) },
                navigationEnabled = modelDeletionEnabled,
                addEnabled = configurationEnabled && registry != null,
                currentProviderSlotId = currentProviderSlotId,
                onSelect = { if (current(p) && enabled && registry === displayedRegistry && selectedSlots == null) selectedSlots = setOf(it.slotId) },
                selectedSlots = selectedSlots,
                onSelectionChange = { if (current(p) && enabled && registry === displayedRegistry && selection != null && selectedSlots === selection) selectedSlots = it },
                onCancelSelection = { if (current(p) && enabled && selectedSlots === selection) clearTransientPrompts() },
                onDeleteSelected = {
                    val expected = displayedRegistry
                    val selected = selection
                    if (current(p) && enabled && registry === expected && selectedSlots === selected && expected != null && !selected.isNullOrEmpty()) {
                        confirmation = ProviderConfirm("删除选中的 ${selected.size} 个提供商？", deletionNotice(selected), true, deletionAppearance = true) {
                            if (selectedSlots === selected) mutate(expected, p, completed = {
                                selectedSlots = null; refresh()
                            }) { repo, revision, admit -> repo.deleteSelected(revision, selected, admit) }
                        }
                    }
                }, modifier = Modifier.testTag("provider-management"), listState = directoryListState)
        }
        if (d != null && !d.live.get()) d.error?.let { message ->
            val dismissError: () -> Unit = {
                if (detail === d && d.error == message) d.error = null
            }
            DaiyuConfirmDialog("提供商设置", message, "知道了", false,
                onConfirm = dismissError, onDismiss = dismissError)
        }
        val confirm = confirmation
        if (confirm != null) DaiyuConfirmDialog(confirm.title, confirm.message, confirm.label, confirm.destructive, deletionAppearance = confirm.deletionAppearance,
            onConfirm = { if (confirmation === confirm && current(p) && (!confirm.needsMaintenance || enabled)) { confirmation = null; confirm.action() } },
            onDismiss = { if (confirmation === confirm) confirmation = null })
    }
} }
