package app.daiyu.android.ui.components

import androidx.compose.runtime.*
import app.daiyu.android.delegation.*
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.collect

internal data class SubAgentParallelLimitChange(val model: SubAgentParallelModel, val value: Int, val expected: Int)
internal sealed interface SubAgentEditorState {
    data object Loading : SubAgentEditorState
    data class Loaded(val config: ConversationSubAgentConfig) : SubAgentEditorState
    data class Error(val reason: String) : SubAgentEditorState
}

internal fun SubAgentModel.selectableFor(profile: SubAgentProfile): Boolean =
    isEnabled && !supportsSpeechSynthesis && profile.acceptsModel(supportsImageGeneration, supportsVideoGeneration) &&
        (!profile.isPeer || (id.isNotBlank() && modelId.isNotBlank()))

// Peer identities must be unique in the raw catalog, before disabled/incompatible rows are removed.
private fun SubAgentProvider.selectedModelFor(profile: SubAgentProfile): SubAgentModel? {
    if (id != profile.providerId || !isEnabled || (profile.isPeer && id.isBlank())) return null
    return models.singleOrNull { it.id == profile.modelId && (profile.isPeer || it.isEnabled) }
        ?.takeIf { it.selectableFor(profile) }
}

internal fun resolveSubAgentProfileConfig(profile: SubAgentProfile, providers: List<SubAgentProvider>): SubAgentModelConfig? {
    val provider = providers.singleOrNull { it.id == profile.providerId && (profile.isPeer || it.isEnabled) } ?: return null
    val model = provider.selectedModelFor(profile) ?: return null
    return runCatching { buildSubAgentModelConfig(provider, model) }.getOrNull()
}

/** A lookup-only editor has no synchronous directory. A real directory going empty is not that case. */
internal fun SubAgentModelSource?.allowsPeerModel(profile: SubAgentProfile, binding: SubAgentParallelModel? = null): Boolean {
    if (!profile.isPeer || this == null || this === SubAgentModelSource.Empty) return true
    if (refreshing.value) return false
    val provider = providers.value.singleOrNull { it.id == profile.providerId } ?: return false
    val current = provider.selectedModelFor(profile) ?: return false
    return binding == null || (binding.providerId == provider.id && binding.apiModel == current.modelId)
}

/** Capture this object when opening a picker: callbacks must never retarget the currently selected owner. */
internal class ConversationSubAgentEditor(
    val owner: SubAgentConfigKey,
    val repository: ConversationSubAgentPreferences,
    private val providerLookup: suspend (String) -> SubAgentProvider?,
    val canEdit: () -> Boolean,
) {
    constructor(owner: SubAgentConfigKey, repository: ConversationSubAgentPreferences,
        modelSource: SubAgentModelSource, canEdit: () -> Boolean) :
        this(owner, repository, { id -> modelSource.providers.value.singleOrNull { it.id == id } }, canEdit) {
        this.modelSource = modelSource
    }
    private var modelSource: SubAgentModelSource? = null
    private var buffer: ConversationEditBuffer? = null
    private var sessionRoot = false
    private fun snapshot() = buffer?.value ?: repository.snapshot(owner)
    private fun version() = buffer?.version() ?: repository.ownerState(owner)
    private fun attach(draft: ConversationEditBuffer?) {
        buffer = draft
        if (draft != null) storedState = SubAgentEditorState.Loaded(draft.value)
    }
    fun beginSession(): ConversationSubAgentEditor {
        require(owner is SubAgentConfigKey.Conversation && buffer == null)
        val root = this
        return ConversationSubAgentEditor(owner, repository, providerLookup) { !root.isDisposed && root.canEdit() }.also {
            it.modelSource = modelSource
            it.sessionRoot = true
            try { it.attach(ConversationEditBuffer(repository, owner, modelSource)) } catch (failure: Exception) { it.fail(failure) }
        }
    }
    fun switchMode(mode: CollaborationKind): ConversationSubAgentPreferences.WriteResult {
        if (buffer == null) return ConversationSubAgentPreferences.WriteResult.Rejected
        return update { it.switchTo(mode) }
    }
    fun saveSession(): ConversationSubAgentPreferences.WriteResult = try {
        buffer?.save { enabled } ?: ConversationSubAgentPreferences.WriteResult.Rejected
    } catch (failure: Exception) { fail(failure); ConversationSubAgentPreferences.WriteResult.Rejected }
    val modelRefreshing get() = modelSource?.refreshing ?: SubAgentModelSource.Empty.refreshing
    val modelDisplayProviders get() = modelSource?.displayProviders
    private class LostOwner : RuntimeException()
    private var storedState: SubAgentEditorState by mutableStateOf(SubAgentEditorState.Loading)
    private var lifecycleFailure: (() -> String?)? = null
    val state: SubAgentEditorState get() = lifecycleFailure?.invoke()?.let { SubAgentEditorState.Error(it) }
        ?: if (storedState is SubAgentEditorState.Loaded && buffer != null) SubAgentEditorState.Loaded(snapshot()) else storedState
    private var retryVersion by mutableIntStateOf(0)
    private var disposed = false
    val isDisposed: Boolean get() = disposed
    val enabled: Boolean get() = !disposed && state is SubAgentEditorState.Loaded && canEdit()
    fun dispose() { disposed = true }
    fun scoped(applicationToken: String?, gate: () -> Boolean = { true }): ConversationSubAgentEditor {
        val root = this
        return ConversationSubAgentEditor(owner, repository, providerLookup,
            { root.enabled && gate() && root.applicationMatches(applicationToken) }).also { it.modelSource = modelSource; it.attach(buffer) }
    }
    private fun applicationMatches(token: String?): Boolean = try { snapshot().presetApplicationToken == token } catch (_: Exception) { false }
    fun applyPreset(id: String, canApply: () -> Boolean = { true }): ConversationSubAgentPreferences.WriteResult {
        if (!enabled || !canApply()) return ConversationSubAgentPreferences.WriteResult.Rejected
        return try {
            (buffer?.select(id) { enabled && canApply() }
                ?: repository.applyPreset(owner, id) {
                    enabled && canApply() && repository.presetExists(id) &&
                        repository.snapshot(SubAgentConfigKey.Preset(id)).profiles.all { modelSource.allowsPeerModel(it) }
                }).also { result ->
                if (result is ConversationSubAgentPreferences.WriteResult.Saved) storedState = SubAgentEditorState.Loaded(result.config)
            }
        } catch (failure: Exception) { fail(failure); ConversationSubAgentPreferences.WriteResult.Rejected }
    }
    private fun fail(failure: Exception) {
        if (failure is CancellationException) throw failure
        storedState = SubAgentEditorState.Error(failure.message ?: failure.javaClass.simpleName)
    }
    private var lifecycleRecovery: (() -> Boolean)? = null
    init { try { storedState = SubAgentEditorState.Loaded(repository.snapshot(owner)) } catch (failure: Exception) { fail(failure) } }
    fun bindLifecycleState(reason: () -> String?, recovery: () -> Boolean) { lifecycleFailure = reason; lifecycleRecovery = recovery }
    fun retry() {
        try {
            check(repository.recoverDurability()) { "子代理配置恢复失败；请重试" }
            if (lifecycleFailure?.invoke() != null) check(lifecycleRecovery?.invoke() == true) { "会话配置尚未恢复，原配置已保留" }
            if (sessionRoot && buffer == null) attach(ConversationEditBuffer(repository, owner as SubAgentConfigKey.Conversation, modelSource))
            storedState = SubAgentEditorState.Loading; retryVersion++
        } catch (failure: Exception) { fail(failure) }
    }
    @Composable fun observe(): SubAgentEditorState {
        val version = retryVersion
        LaunchedEffect(this, version) {
            if (state is SubAgentEditorState.Error) return@LaunchedEffect
            try {
                storedState = SubAgentEditorState.Loaded(snapshot())
                if (buffer != null) return@LaunchedEffect
                repository.flow(owner).collect { config -> if (state !is SubAgentEditorState.Error) storedState = SubAgentEditorState.Loaded(config) }
            } catch (failure: Exception) { fail(failure) }
        }
        return state
    }
    fun update(change: (ConversationSubAgentConfig) -> ConversationSubAgentConfig): ConversationSubAgentPreferences.WriteResult {
        if (!enabled) return ConversationSubAgentPreferences.WriteResult.Rejected
        val observedToken = (state as? SubAgentEditorState.Loaded)?.config?.presetApplicationToken
        return try { updateValue { old ->
            if (!enabled || old.presetApplicationToken != observedToken) throw LostOwner()
            val next = change(old)
            // Session edits are provisional (including switching to a broken group to repair it).
            if (buffer == null && !next.allowsPeerBindings(modelSource, old)) {
                // Settings must still allow removing broken members one at a time.
                val removingOnly = next.profiles.size < old.profiles.size && old.profiles.containsAll(next.profiles) &&
                    next == old.copy(profiles = next.profiles)
                if (!removingOnly) throw LostOwner()
            }
            next
        } } catch (_: LostOwner) { ConversationSubAgentPreferences.WriteResult.Rejected }
        catch (failure: Exception) { fail(failure); ConversationSubAgentPreferences.WriteResult.Rejected }
    }
    // API identity for stale-limit checks only; settings belong to the profile.
    private val resolvedBindings = mutableMapOf<Pair<String, String>, SubAgentParallelModel>()
    private fun boundModel(profile: SubAgentProfile): SubAgentModel? = modelSource?.providers?.value
        ?.singleOrNull { it.id == profile.providerId }?.models?.singleOrNull { it.id == profile.modelId }
    fun newProfileDraft(): SubAgentProfile {
        val current = buffer?.value ?: repository.previewSnapshot(owner)
        val peer = current.mode == CollaborationKind.PEER
        val prefix = if (peer) "成员" else "子代理"
        var number = current.profiles.size + 1
        while (current.profiles.any { it.name == "$prefix $number" }) number++
        return SubAgentProfile(UUID.randomUUID().toString(), "$prefix $number",
            role = if (peer) "peer" else "implementation", parallelLimit = 1)
    }
    fun changeProfileModel(profile: SubAgentProfile, selection: ModelFeatureSelection): SubAgentProfile {
        require(selection.providerId.isNotBlank() && selection.modelId.isNotBlank()) { "A model selection is required" }
        if (profile.providerId == selection.providerId && profile.modelId == selection.modelId) return profile
        val next = withSelectedModel(profile, selection)
        return if (profile.isPeer && (!selection.enabled || !modelSource.allowsPeerModel(next))) profile else next
    }
    // Preserve the displayed effort even when it came from the previous model's default.
    private fun withSelectedModel(profile: SubAgentProfile, selection: ModelFeatureSelection) = profile.copy(
        providerId = selection.providerId, modelId = selection.modelId,
        reasoning = profile.reasoning ?: boundModel(profile)?.defaultReasoning)
    suspend fun commitProfileDraft(draft: SubAgentProfile, expectedProfile: SubAgentProfile?, expectedApplicationToken: String?,
        parallelLimitChange: SubAgentParallelLimitChange?, canCommit: () -> Boolean = { true }): ConversationSubAgentPreferences.WriteResult {
        if (!enabled || !canCommit()) return ConversationSubAgentPreferences.WriteResult.Rejected
        return try {
            val capturedOwnerState = version()
            if (owner is SubAgentConfigKey.Draft && !capturedOwnerState.exists) throw LostOwner()
            if (draft.providerId.isBlank() || draft.modelId.isBlank()) throw LostOwner()
            val binding = run {
                val provider = providerLookup(draft.providerId) ?: throw LostOwner()
                currentCoroutineContext().ensureActive()
                val model = provider.selectedModelFor(draft) ?: throw LostOwner()
                if (model.modelId.isBlank()) throw LostOwner()
                SubAgentParallelModel(provider.id, model.modelId)
            }
            if (parallelLimitChange != null && (parallelLimitChange.model != binding || parallelLimitChange.value < 0 || parallelLimitChange.expected < 0)) throw LostOwner()
            updateConfirmed(draft.id, binding, { enabled && canCommit() }, capturedOwnerState) { old ->
                if (!enabled || !canCommit() || old.presetApplicationToken != expectedApplicationToken) throw LostOwner()
                val current = old.profiles.singleOrNull { it.id == draft.id }
                if (expectedProfile == null) { if (current != null || old.profiles.any { it.name == draft.name }) throw LostOwner() }
                else if (expectedProfile.id != draft.id || current != expectedProfile) throw LostOwner()
                if (parallelLimitChange != null && old.parallelLimit(draft.id, parallelLimitChange.model) != parallelLimitChange.expected) throw LostOwner()
                val confirmed = draft.copy(parallelLimit = parallelLimitChange?.value ?: draft.parallelLimit ?: old.parallelLimit(draft.id, binding))
                old.copy(profiles = if (expectedProfile == null) old.profiles + confirmed else old.profiles.map { if (it.id == draft.id) confirmed else it })
            }.also { result -> if (result is ConversationSubAgentPreferences.WriteResult.Saved) {
                resolvedBindings[draft.providerId to draft.modelId] = binding
                storedState = SubAgentEditorState.Loaded(result.config)
            } }
        } catch (_: LostOwner) { ConversationSubAgentPreferences.WriteResult.Rejected }
        catch (failure: Exception) { fail(failure); ConversationSubAgentPreferences.WriteResult.Rejected }
    }
    fun removeProfileDraft(expectedProfile: SubAgentProfile, expectedApplicationToken: String?,
        canCommit: () -> Boolean = { true }): ConversationSubAgentPreferences.WriteResult {
        if (!enabled || !canCommit()) return ConversationSubAgentPreferences.WriteResult.Rejected
        return try {
            val draft = buffer
            val removed = if (draft == null) {
                repository.removeProfile(owner, expectedProfile, expectedApplicationToken) { enabled && canCommit() }
            } else draft.update({ enabled && canCommit() }) { old ->
                if (old.presetApplicationToken != expectedApplicationToken || expectedProfile !in old.profiles) throw LostOwner()
                old.copy(profiles = old.profiles.filterNot { it.id == expectedProfile.id })
            }
            removed.also { result ->
                if (result is ConversationSubAgentPreferences.WriteResult.Saved) storedState = SubAgentEditorState.Loaded(result.config)
            }
        } catch (_: LostOwner) { ConversationSubAgentPreferences.WriteResult.Rejected }
        catch (failure: Exception) { fail(failure); ConversationSubAgentPreferences.WriteResult.Rejected }
    }
    fun add(): ConversationSubAgentPreferences.WriteResult { val draft = newProfileDraft(); return update { old -> old.copy(profiles = old.profiles + draft) } }
    private fun updateValue(change: (ConversationSubAgentConfig) -> ConversationSubAgentConfig) =
        buffer?.update({ enabled }, change = change) ?: repository.update(owner, change)
    private fun updateConfirmed(id: String, binding: SubAgentParallelModel?, canCommit: () -> Boolean,
        expected: ConversationSubAgentPreferences.OwnerState? = null,
        change: (ConversationSubAgentConfig) -> ConversationSubAgentConfig): ConversationSubAgentPreferences.WriteResult {
        // Both writers re-run the gate after the change, immediately before publishing it.
        var candidate: SubAgentProfile? = null
        val allowed = { canCommit() && candidate?.let { modelSource.allowsPeerModel(it, binding) } != false }
        val checked = { old: ConversationSubAgentConfig ->
            val next = change(old)
            val profile = next.profiles.singleOrNull { it.id == id } ?: throw LostOwner()
            if (profile.isPeer != (old.mode == CollaborationKind.PEER)) throw LostOwner()
            if (binding != null && binding.providerId != profile.providerId) throw LostOwner()
            candidate = profile
            next
        }
        return buffer?.update(allowed, expected, checked)
            ?: repository.updateConfirmedProfile(owner, id, binding, allowed, expected, checked)
    }
    private fun confirmedUpdate(id: String, binding: SubAgentParallelModel? = null,
        change: (ConversationSubAgentConfig) -> ConversationSubAgentConfig): ConversationSubAgentPreferences.WriteResult {
        if (!enabled) return ConversationSubAgentPreferences.WriteResult.Rejected
        val token = (state as? SubAgentEditorState.Loaded)?.config?.presetApplicationToken
        return try { updateConfirmed(id, binding, { enabled }) { old ->
            if (!enabled || old.presetApplicationToken != token) throw LostOwner(); change(old)
        }.also { result -> if (result is ConversationSubAgentPreferences.WriteResult.Saved) storedState = SubAgentEditorState.Loaded(result.config) }
        } catch (_: LostOwner) { ConversationSubAgentPreferences.WriteResult.Rejected }
        catch (failure: Exception) { fail(failure); ConversationSubAgentPreferences.WriteResult.Rejected }
    }
    fun updateProfile(id: String, change: (SubAgentProfile) -> SubAgentProfile): ConversationSubAgentPreferences.WriteResult = confirmedUpdate(id) { old ->
        if (old.profiles.none { it.id == id }) throw LostOwner()
        old.copy(profiles = old.profiles.map { profile -> if (profile.id != id) profile else change(profile).normalizedTaskTier().also { require(it.id == id) } })
    }
    fun remove(id: String) = update { old ->
        if (old.profiles.none { it.id == id }) throw LostOwner(); old.copy(profiles = old.profiles.filterNot { profile -> profile.id == id })
    }
    fun setEnabled(value: Boolean) = if (owner is SubAgentConfigKey.Preset) ConversationSubAgentPreferences.WriteResult.Rejected
        else update { it.copy(enabled = value) }
    fun saveParallelLimit(expectedProfile: SubAgentProfile, apiModel: String, limit: Int,
        expectedApplicationToken: String?, expectedLimit: Int): ConversationSubAgentPreferences.WriteResult {
        val id = expectedProfile.id; val providerId = expectedProfile.providerId; val modelId = expectedProfile.modelId
        if (limit < 0 || expectedLimit < 0 || providerId.isBlank() || apiModel.isBlank()) return ConversationSubAgentPreferences.WriteResult.Rejected
        val binding = SubAgentParallelModel(providerId, apiModel)
        return confirmedUpdate(id, binding) { old ->
            val profile = old.profiles.singleOrNull { it.id == id } ?: throw LostOwner()
            if (profile != expectedProfile || old.presetApplicationToken != expectedApplicationToken ||
                old.parallelLimit(id, binding) != expectedLimit) throw LostOwner()
            val known = boundModel(profile)?.modelId?.takeIf { it.isNotBlank() }?.let { SubAgentParallelModel(providerId, it) }
                ?: resolvedBindings[providerId to modelId]
            if (known != null && known != binding) throw LostOwner()
            old.copy(profiles = old.profiles.map { if (it.id == id) it.copy(parallelLimit = limit) else it })
        }.also { result -> if (result is ConversationSubAgentPreferences.WriteResult.Saved) resolvedBindings[providerId to modelId] = binding }
    }
    suspend fun cycleGptSpeed(id: String, providerId: String, modelId: String, expected: SubAgentProfile? = null): ConversationSubAgentPreferences.WriteResult {
        if (!enabled) return ConversationSubAgentPreferences.WriteResult.Rejected
        return try {
            val capturedConfig = snapshot(); val capturedToken = capturedConfig.presetApplicationToken
            if ((state as? SubAgentEditorState.Loaded)?.config?.presetApplicationToken != capturedToken) throw LostOwner()
            val captured = capturedConfig.profiles.singleOrNull { it.id == id } ?: throw LostOwner()
            if (captured.providerId != providerId || captured.modelId != modelId || (expected != null && captured != expected)) throw LostOwner()
            val resolvedProvider = providerLookup(providerId); currentCoroutineContext().ensureActive()
            val provider = resolvedProvider?.takeIf { it.id == providerId } ?: throw LostOwner()
            val model = provider.models.singleOrNull { it.id == modelId } ?: throw LostOwner()
            if (!enabled || !supportsGptSpeedBinding(provider, model)) throw LostOwner()
            val binding = SubAgentParallelModel(providerId, model.modelId)
            confirmedUpdate(id, binding) { config ->
                if (config.presetApplicationToken != capturedToken) throw LostOwner()
                val old = config.profiles.singleOrNull { it.id == id } ?: throw LostOwner()
                if (old != (expected ?: captured) || old.providerId != providerId || old.modelId != modelId || !supportsGptSpeedBinding(provider, model)) throw LostOwner()
                config.copy(profiles = config.profiles.map { profile -> if (profile.id != id) profile else old.copy(gptSpeed = old.gptSpeedForModel(fallback = model.defaultGptSpeed).next()) })
            }.also { result -> if (result is ConversationSubAgentPreferences.WriteResult.Saved) resolvedBindings[providerId to modelId] = binding }
        } catch (_: LostOwner) { ConversationSubAgentPreferences.WriteResult.Rejected }
        catch (failure: Exception) { fail(failure); ConversationSubAgentPreferences.WriteResult.Rejected }
    }
    fun saveModel(id: String, selection: ModelFeatureSelection, expected: SubAgentProfile? = null) = confirmedUpdate(id) { config ->
        if (selection.providerId.isBlank() || selection.modelId.isBlank()) throw LostOwner()
        val old = config.profiles.singleOrNull { it.id == id } ?: throw LostOwner()
        if (expected != null && old != expected) throw LostOwner()
        if (old.isPeer && !selection.enabled) throw LostOwner()
        if (old.providerId == selection.providerId && old.modelId == selection.modelId) config else {
            val previousBinding = boundModel(old)?.modelId?.takeIf { it.isNotBlank() }
                ?.let { SubAgentParallelModel(old.providerId, it) } ?: resolvedBindings[old.providerId to old.modelId]
            val limit = old.parallelLimit ?: previousBinding?.let { config.parallelLimit(old.id, it) } ?: 1
            val changed = changeProfileModel(old, selection).copy(parallelLimit = limit)
            if (changed.providerId != selection.providerId || changed.modelId != selection.modelId) throw LostOwner()
            config.copy(profiles = config.profiles.map { if (it.id == id) changed else it })
        }
    }
}
internal val LocalConversationSubAgentEditor = compositionLocalOf<ConversationSubAgentEditor?> { null }
