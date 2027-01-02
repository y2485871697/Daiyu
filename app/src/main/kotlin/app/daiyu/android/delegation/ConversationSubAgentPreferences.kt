package app.daiyu.android.delegation

import android.content.SharedPreferences
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject

internal sealed class SubAgentConfigKey {
    abstract val value: String
    data class Conversation(override val value: String) : SubAgentConfigKey() { init { require(value.isNotBlank()) } }
    data class Draft(override val value: String) : SubAgentConfigKey() { init { require(value.isNotBlank()) } }
    data class Preset(override val value: String) : SubAgentConfigKey() { init { require(value.isNotBlank()) } }
}
internal data class SubAgentParallelModel(val providerId: String, val apiModel: String) {
    init { require(providerId.isNotBlank() && apiModel.isNotBlank()) }
    fun legacyKey(): String = "agent_model_parallel_" + MessageDigest.getInstance("SHA-256")
        .digest((providerId + "\u0000" + apiModel).toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
}
internal data class ConversationSubAgentConfig(
    val profiles: List<SubAgentProfile>,
    val enabled: Boolean = false,
    val parallelLimits: Map<SubAgentParallelModel, Int> = emptyMap(),
    val legacyParallelLimits: Map<String, Int> = emptyMap(),
    val appliedPresetId: String? = null,
    val appliedPresetName: String? = null,
    val presetApplicationToken: String? = null,
    val mode: CollaborationKind = CollaborationKind.DELEGATE,
    val parkedEnabled: Boolean = false,
    val parked: GroupSelection? = null,
    val localGroups: List<GroupSelection> = emptyList(),
) {
    fun detached(): ConversationSubAgentConfig = copy(
        profiles = profiles.toList(), parked = parked?.detached(), localGroups = localGroups.map { it.detached() },
        parallelLimits = parallelLimits.toMap(), legacyParallelLimits = legacyParallelLimits.toMap())
    fun parallelLimit(model: SubAgentParallelModel): Int = parallelLimits[model] ?: legacyParallelLimits[model.legacyKey()] ?: 1
    fun parallelLimit(profileId: String, model: SubAgentParallelModel): Int =
        profiles.singleOrNull { it.id == profileId }?.parallelLimit ?: parallelLimit(model)
    fun validate() {
        group().validate()
        require(parked == null || parked.group.mode == mode.other)
        parked?.validate()
        require(localGroups.distinctBy { it.id }.size == localGroups.size)
        localGroups.forEach { require(it.id != null && it.id != appliedPresetId && it.id != parked?.id); it.validate() }
        require(listOf(appliedPresetId, appliedPresetName, presetApplicationToken).all { it == null || it.isNotBlank() }) { "Invalid preset application metadata" }
    }
    fun parallelLimitForPool(owner: SubAgentConfigKey.Conversation, key: String,
        resolveApiModel: (SubAgentProfile) -> String? = { null }): Int? {
        val prefix = "subagent:v2:c:" + Base64.getUrlEncoder().withoutPadding()
            .encodeToString(owner.value.toByteArray(Charsets.UTF_8)) + ":"
        if (!key.startsWith(prefix)) return null
        return runCatching {
            val profileId = String(Base64.getUrlDecoder().decode(key.removePrefix(prefix)), Charsets.UTF_8)
            if (poolKey(owner, profileId) != key) return null
            val profile = profiles.singleOrNull { it.id == profileId } ?: return null
            profile.parallelLimit ?: resolveApiModel(profile)?.let { parallelLimit(SubAgentParallelModel(profile.providerId, it)) }
                ?: if (parallelLimits.isEmpty() && legacyParallelLimits.isEmpty()) 1 else null
        }.getOrNull()
    }
    fun poolKey(owner: SubAgentConfigKey, profileId: String): String {
        require(profileId.isNotBlank())
        return "subagent:v2:" + when (owner) {
            is SubAgentConfigKey.Conversation -> "c:"
            is SubAgentConfigKey.Draft -> "d:"
            is SubAgentConfigKey.Preset -> error("Presets cannot own runtime pools")
        } + Base64.getUrlEncoder().withoutPadding().encodeToString(owner.value.toByteArray(Charsets.UTF_8)) + ":" +
            Base64.getUrlEncoder().withoutPadding().encodeToString(profileId.toByteArray(Charsets.UTF_8))
    }
}

/** Instances using the same preferences share a lock, durability fence, and per-owner versions. */
internal class ConversationSubAgentPreferences(
    private val preferences: SharedPreferences,
    private val canEdit: (SubAgentConfigKey) -> Boolean = { true },
) {
    companion object {
        internal const val SEED_KEY = "agent_conversation_child_seed_v1"
        internal const val OWNER_PREFIX = "agent_conversation_child_owner_v1_"
        internal const val BIND_PREFIX = "agent_conversation_child_binding_v1_"
        internal const val RESET_MARKER_KEY = "agent_subagent_configuration_reset_v2"
        internal const val UI_DRAFT_KEY = "agent_conversation_child_ui_draft_v1"
        private const val VERSION = 1
        private val lock = Any()
        private class SharedState {
            val changes = MutableStateFlow(0L)
            val owners = mutableMapOf<SubAgentConfigKey, MutableStateFlow<Long>>()
            var pending: Map<String, Any?>? = null
            val lifetimes = mutableMapOf<Pair<SubAgentConfigKey, String>, Long>()
            val journals = mutableMapOf<SubAgentConfigKey, OwnerJournal>()
            val observers = linkedSetOf<(SubAgentConfigKey, ConversationSubAgentConfig?) -> Unit>()
        }
        private val states = java.util.WeakHashMap<SharedPreferences, SharedState>()
        private fun stateFor(preferences: SharedPreferences): SharedState = synchronized(lock) { states.getOrPut(preferences) { SharedState() } }
    }
    enum class CommitKind { EDIT, APPLY_PRESET, RESET }
    data class CommittedTransition(val revision: Long, val kind: CommitKind, val after: ConversationSubAgentConfig?)
    class CommitNode(val transition: CommittedTransition) { @Volatile var next: CommitNode? = null }
    class OwnerJournal(@Volatile var tail: CommitNode)
    class RuntimeCursor(private val journal: OwnerJournal, private var position: CommitNode) {
        fun drain(consume: (CommittedTransition) -> Unit) {
            val end = journal.tail
            while (position !== end) { val next = checkNotNull(position.next); consume(next.transition); position = next }
        }
    }
    class RuntimeStart(val revision: Long, val config: ConversationSubAgentConfig,
        private val journal: OwnerJournal, private val position: CommitNode) {
        fun cursor() = RuntimeCursor(journal, position)
    }
    fun openRuntime(owner: SubAgentConfigKey.Conversation): RuntimeStart = synchronized(lock) {
        ensureClean()
        val config = read(owner).detached()
        val journal = state.journals.getOrPut(owner) {
            OwnerJournal(CommitNode(CommittedTransition(revision(owner).value, CommitKind.EDIT, config)))
        }
        RuntimeStart(journal.tail.transition.revision, config, journal, journal.tail)
    }
    private fun publishCommitted(owner: SubAgentConfigKey, revision: Long, kind: CommitKind, config: ConversationSubAgentConfig?) {
        val journal = state.journals[owner] ?: return
        val next = CommitNode(CommittedTransition(revision, kind, config))
        journal.tail.next = next; journal.tail = next
    }
    sealed class WriteResult {
        data class Saved(val revision: Long, val config: ConversationSubAgentConfig) : WriteResult()
        object Rejected : WriteResult()
    }
    private val state = stateFor(preferences)
    val revision: StateFlow<Long> get() = state.changes
    /** Receives every durable owner revision, including transient removals before a later edit. */
    fun observeChanges(observer: (SubAgentConfigKey, ConversationSubAgentConfig?) -> Unit): AutoCloseable {
        synchronized(lock) { state.observers.add(observer) }
        return AutoCloseable { synchronized(lock) { state.observers.remove(observer) } }
    }
    fun profileLifetime(owner: SubAgentConfigKey, profile: String): Long = synchronized(lock) {
        state.lifetimes[owner to profile] ?: 0L
    }
    fun revision(owner: SubAgentConfigKey): StateFlow<Long> = synchronized(lock) { state.owners.getOrPut(owner) { MutableStateFlow(0L) } }
    data class OwnerState(val revision: Long, val exists: Boolean)
    fun ownerState(owner: SubAgentConfigKey): OwnerState = synchronized(lock) {
        ensureClean(); OwnerState(revision(owner).value, stored(key(owner)) != null)
    }
    fun flow(owner: SubAgentConfigKey) = state.changes.map { snapshot(owner) }.distinctUntilChanged()
    private fun key(owner: SubAgentConfigKey): String = OWNER_PREFIX + when (owner) {
        is SubAgentConfigKey.Conversation -> "c_"
        is SubAgentConfigKey.Draft -> "d_"
        is SubAgentConfigKey.Preset -> "p_"
    } + Base64.getUrlEncoder().withoutPadding().encodeToString(owner.value.toByteArray(Charsets.UTF_8))
    private fun binding(conversation: SubAgentConfigKey.Conversation) = BIND_PREFIX + key(conversation).removePrefix(OWNER_PREFIX)
    private fun ensureClean() { check(state.pending == null) { "Sub-agent storage durability unknown; call recoverDurability() before accessing configs" } }
    fun recoverDurability(): Boolean = synchronized(lock) {
        val original = state.pending ?: return@synchronized true
        val restored = try {
            val edit = preferences.edit()
            original.forEach { (name, value) -> putRaw(edit, name, value) }
            edit.commit() && original.all { (name, value) -> preferences.all[name] == value }
        } catch (_: Exception) { false }
        if (restored) state.pending = null
        restored
    }
    private fun storedUnchecked(name: String): String? {
        if (!preferences.contains(name)) return null
        return preferences.getString(name, null) ?: error("Invalid config value type: $name")
    }
    private fun stored(name: String): String? { ensureClean(); return storedUnchecked(name) }
    private fun putRaw(edit: SharedPreferences.Editor, name: String, value: Any?) {
        when (value) {
            null -> edit.remove(name)
            is String -> edit.putString(name, value)
            is Boolean -> edit.putBoolean(name, value)
            is Int -> edit.putInt(name, value)
            is Long -> edit.putLong(name, value)
            is Float -> edit.putFloat(name, value)
            is Set<*> -> { require(value.all { it is String }) { "Invalid preference set: $name" }; edit.putStringSet(name, value.map { it as String }.toSet()) }
            else -> error("Unsupported preference type: $name")
        }
    }
    private fun transaction(changes: Map<String, String?>, vararg owners: SubAgentConfigKey, kind: CommitKind = CommitKind.EDIT) {
        ensureClean()
        val values = preferences.all
        val old = changes.keys.associateWith { name -> values[name].let { if (it is Set<*>) it.toSet() else it } }
        val previous = owners.distinct().associateWith { owner -> stored(key(owner))?.let { decodeFor(owner, it) } }
        val after = owners.distinct().associateWith { owner ->
            if (changes.containsKey(key(owner))) changes[key(owner)]?.let { decodeFor(owner, it) }?.detached() else previous[owner]?.detached()
        }
        try {
            val edit = preferences.edit()
            changes.forEach { (name, value) -> if (value == null) edit.remove(name) else edit.putString(name, value) }
            check(edit.commit()) { "Sub-agent config commit failed" }
        } catch (failure: Exception) {
            state.pending = old
            try { val rollback = preferences.edit(); old.forEach { (name, value) -> putRaw(rollback, name, value) }; rollback.commit() }
            catch (_: Exception) { /* pending originals still held */ }
            throw failure
        }
        owners.distinct().forEach { owner ->
            val flow = state.owners.getOrPut(owner) { MutableStateFlow(0L) }
            publishCommitted(owner, flow.value + 1, kind, after[owner]); flow.value = flow.value + 1
        }
        state.changes.value = state.changes.value + 1
        owners.distinct().forEach { owner ->
            val configuration = after[owner]
            previous[owner]?.profiles?.filter { oldProfile ->
                configuration?.profiles?.singleOrNull { it.id == oldProfile.id }?.role != oldProfile.role
            }?.forEach { profile ->
                val identity = owner to profile.id
                state.lifetimes[identity] = (state.lifetimes[identity] ?: 0L) + 1
            }
            state.observers.toList().forEach { observer -> runCatching { observer(owner, configuration) } }
        }
    }
    fun isConfigurationResetComplete(): Boolean = synchronized(lock) {
        stored(RESET_MARKER_KEY)?.let { require(it == "1") { "Invalid sub-agent reset marker" }; true } ?: false
    }
    fun resetLegacyConfigurationOnce(): Boolean = synchronized(lock) {
        ensureClean()
        if (isConfigurationResetComplete()) return@synchronized true
        val names = preferences.all.keys.filter { name ->
            name == SEED_KEY || name == SubAgentPreferences.PROFILES_KEY || name == SubAgentPresetCatalog.KEY ||
                name == UI_DRAFT_KEY || name == SubAgentModelDefaults.KEY ||
                name.startsWith(OWNER_PREFIX + "c_") || name.startsWith(OWNER_PREFIX + "d_") || name.startsWith(OWNER_PREFIX + "p_") || name.startsWith(BIND_PREFIX) ||
                name.matches(Regex("agent_child_[0-3]_(provider|model|reasoning|task_tier|image_resolution|enabled)")) ||
                name.matches(Regex("agent_model_parallel_[0-9a-f]{64}")) || name.startsWith("agent_collaboration_")
        }
        val changes = names.associateWith { null as String? }.toMutableMap()
        changes[RESET_MARKER_KEY] = "1"
        changes[UI_DRAFT_KEY] = ""
        changes[SubAgentPreferences.PROFILES_KEY] = JSONObject().put("version", 1).put("agents", JSONArray()).toString()
        changes[SEED_KEY] = encode(ConversationSubAgentConfig(emptyList(), enabled = false))
        changes[SubAgentPresetCatalog.KEY] = SubAgentPresetCatalog.encode(emptyList())
        transaction(changes, *state.owners.keys.toTypedArray(), kind = CommitKind.RESET)
        true
    }
    private fun seed(): ConversationSubAgentConfig = stored(SEED_KEY)?.let(::decode) ?: ConversationSubAgentConfig(emptyList(), enabled = false)
    private fun initial(owner: SubAgentConfigKey): ConversationSubAgentConfig {
        require(owner !is SubAgentConfigKey.Preset) { "Presets have no seed fallback" }; return seed().detached().withSwitchesOff()
    }
    private fun catalog(): List<SubAgentPresetCatalog.Entry>? = stored(SubAgentPresetCatalog.KEY)?.let(SubAgentPresetCatalog::decode)
    private fun catalogForWrite(): Pair<List<SubAgentPresetCatalog.Entry>, Map<String, String?>> {
        catalog()?.let { entries -> validatePresetOwners(entries); return entries to emptyMap() }
        validatePresetOwners(emptyList()); return emptyList<SubAgentPresetCatalog.Entry>() to emptyMap()
    }
    private fun validatePresetOwners(entries: List<SubAgentPresetCatalog.Entry>) {
        val expected = entries.map { key(SubAgentConfigKey.Preset(it.id)) }.toSet()
        val actual = preferences.all.keys.filter { it.startsWith(OWNER_PREFIX + "p_") }.toSet()
        require(expected == actual) { "Preset catalog and payloads disagree" }
        expected.forEach { decodeGroup(stored(it) ?: error("Missing preset payload")) }
    }
    fun presets(): List<SubAgentPreset> = synchronized(lock) {
        val (entries, migration) = catalogForWrite(); check(migration.isEmpty())
        // Rewrite legacy payloads atomically, without ever importing their automatic switch.
        val upgrades = mutableMapOf<String, String>()
        val result = entries.map { entry ->
            val path = key(SubAgentConfigKey.Preset(entry.id))
            val raw = checkNotNull(stored(path))
            val group = decodeGroup(raw)
            if (JSONObject(raw).has("enabled")) upgrades[path] = encodeGroup(group).toString()
            SubAgentPreset(entry.id, entry.name, group)
        }
        if (upgrades.isNotEmpty()) transaction(upgrades)
        result
    }
    fun presetsFlow() = state.changes.map { presets() }.distinctUntilChanged()
    fun presetExists(id: String): Boolean = synchronized(lock) {
        ensureClean()
        if (id.isBlank() || catalog()?.none { it.id == id } != false) return@synchronized false
        val payload = stored(key(SubAgentConfigKey.Preset(id))) ?: return@synchronized false
        decodeGroup(payload); true
    }
    fun addPreset(name: String, mode: CollaborationKind = CollaborationKind.DELEGATE): SubAgentPreset = synchronized(lock) {
        SubAgentPresetCatalog.validateName(name)
        val (entries, migration) = catalogForWrite()
        val id = UUID.randomUUID().toString(); val owner = SubAgentConfigKey.Preset(id)
        val config = CollaborationGroup(mode, emptyList())
        val next = entries + SubAgentPresetCatalog.Entry(id, name)
        transaction(migration + mapOf(SubAgentPresetCatalog.KEY to SubAgentPresetCatalog.encode(next), key(owner) to encodeGroup(config).toString()),
            *(migration.keys.filter { it.startsWith(OWNER_PREFIX) }.map { ownerFromSuffix(it.removePrefix(OWNER_PREFIX)) } + owner).toTypedArray())
        SubAgentPreset(id, name, config.detached())
    }
    fun renamePreset(id: String, name: String): Boolean = synchronized(lock) {
        ensureClean(); val entries = catalog() ?: return@synchronized false
        if (entries.none { it.id == id }) return@synchronized false
        SubAgentPresetCatalog.validateName(name); validatePresetOwners(entries)
        val owner = SubAgentConfigKey.Preset(id)
        transaction(mapOf(SubAgentPresetCatalog.KEY to SubAgentPresetCatalog.encode(entries.map { if (it.id == id) it.copy(name = name) else it })), owner)
        true
    }
    fun removePreset(id: String): Boolean = synchronized(lock) {
        ensureClean(); val entries = catalog() ?: return@synchronized false
        if (entries.none { it.id == id }) return@synchronized false
        validatePresetOwners(entries)
        val owner = SubAgentConfigKey.Preset(id)
        transaction(mapOf(SubAgentPresetCatalog.KEY to SubAgentPresetCatalog.encode(entries.filterNot { it.id == id }), key(owner) to null), owner)
        true
    }
    fun applyPreset(owner: SubAgentConfigKey, presetId: String, canApply: () -> Boolean = { true }): WriteResult = synchronized(lock) {
        ensureClean()
        if (owner is SubAgentConfigKey.Preset || !canEdit(owner) || !canApply()) return@synchronized WriteResult.Rejected
        val entry = catalog()?.firstOrNull { it.id == presetId } ?: return@synchronized WriteResult.Rejected
        val payload = stored(key(SubAgentConfigKey.Preset(entry.id))) ?: return@synchronized WriteResult.Rejected
        val preset = SubAgentPreset(entry.id, entry.name, decodeGroup(payload))
        val current = read(owner)
        if (current.mode != preset.config.mode || !canApply()) return@synchronized WriteResult.Rejected
        val next = current.applying(preset)
        transaction(mapOf(key(owner) to encodeFor(owner, next)), owner, kind = CommitKind.APPLY_PRESET)
        WriteResult.Saved(revision(owner).value, next.detached())
    }
    private fun read(owner: SubAgentConfigKey): ConversationSubAgentConfig {
        if (owner is SubAgentConfigKey.Preset) {
            require(catalog()?.any { it.id == owner.value } == true) { "Preset is absent: ${owner.value}" }
            return decodeGroup(stored(key(owner)) ?: error("Preset payload is absent: ${owner.value}")).forEditing()
        }
        return stored(key(owner))?.let(::decode) ?: initial(owner)
    }
    fun runtimeOwners(): Set<SubAgentConfigKey> = synchronized(lock) {
        ensureClean()
        preferences.all.keys.filter { it.startsWith(OWNER_PREFIX + "c_") || it.startsWith(OWNER_PREFIX + "d_") }
            .map { ownerFromSuffix(it.removePrefix(OWNER_PREFIX)) }.toSet()
    }

    /** The predicate is based on committed catalog identities, not on UI editing permissions. */
    fun removeDeletedModels(deleted: Set<Pair<String, String>>, live: Set<Pair<String, String>>): Int = synchronized(lock) {
        var removed = 0
        runtimeOwners().forEach { owner ->
            val current = read(owner)
            val next = current.retainingProfiles { profile ->
                (profile.providerId to profile.modelId) !in deleted || (owner.value to profile.id) in live
            }
            if (next != current) {
                transaction(mapOf(key(owner) to encodeFor(owner, next)), owner)
                removed += current.allProfiles().size - next.allProfiles().size
            }
        }
        removed
    }

    fun snapshot(owner: SubAgentConfigKey): ConversationSubAgentConfig = synchronized(lock) { read(owner).detached() }
    fun previewSnapshot(owner: SubAgentConfigKey): ConversationSubAgentConfig = synchronized(lock) {
        (if (owner is SubAgentConfigKey.Preset) read(owner) else stored(key(owner))?.let(::decode) ?: initial(owner)).detached()
    }
    fun existingDraftOrNull(owner: SubAgentConfigKey.Draft): ConversationSubAgentConfig? = synchronized(lock) { stored(key(owner))?.let { decode(it).detached() } }
    private fun ConversationSubAgentConfig.withSwitchesOff() = copy(enabled = false, parkedEnabled = false)
    fun createConversation(owner: SubAgentConfigKey.Conversation, source: SubAgentConfigKey? = null): ConversationSubAgentConfig = synchronized(lock) {
        require(source !is SubAgentConfigKey.Preset) { "Use applyPreset to copy presets" }
        stored(key(owner))?.let { return@synchronized decode(it).detached() }
        val config = (source?.let { read(it) } ?: initial(owner)).detached().withSwitchesOff()
        transaction(mapOf(key(owner) to encode(config)), owner); config.detached()
    }
    fun createDraft(source: SubAgentConfigKey? = null): SubAgentConfigKey.Draft = synchronized(lock) {
        require(source !is SubAgentConfigKey.Preset) { "Use applyPreset to copy presets" }
        val config = (source?.let { read(it) } ?: seed()).detached().withSwitchesOff()
        val owner = SubAgentConfigKey.Draft(UUID.randomUUID().toString())
        transaction(mapOf(key(owner) to encode(config)), owner); owner
    }
    private fun bindings(): Map<String, String> = preferences.all.keys.filter { it.startsWith(BIND_PREFIX) }.associateWith { stored(it) ?: error("Missing binding") }
    private fun assertUnshared(draft: SubAgentConfigKey.Draft, conversation: SubAgentConfigKey.Conversation) {
        require(bindings().none { (name, value) -> value == draft.value && name != binding(conversation) }) { "Draft is already bound to a different conversation" }
    }
    fun bindDraft(draft: SubAgentConfigKey.Draft, conversation: SubAgentConfigKey.Conversation): ConversationSubAgentConfig = synchronized(lock) {
        ensureClean(); assertUnshared(draft, conversation)
        val existingBinding = stored(binding(conversation))
        if (existingBinding != null) require(existingBinding == draft.value) { "Conversation bound to another draft" }
        stored(key(conversation))?.let {
            require(existingBinding == draft.value) { "Existing conversation is not bound to this draft" }
            require(stored(key(draft)) != null) { "Bound draft missing" }; return@synchronized decode(it).detached()
        }
        require(existingBinding == null) { "Bound conversation config missing" }
        val data = stored(key(draft)) ?: error("Draft is absent: ${draft.value}")
        val config = decode(data)
        transaction(mapOf(key(conversation) to encode(config), binding(conversation) to draft.value), conversation); config.detached()
    }
    fun confirmBoundDraft(draft: SubAgentConfigKey.Draft, conversation: SubAgentConfigKey.Conversation): Boolean = synchronized(lock) {
        ensureClean()
        if (stored(binding(conversation)) != draft.value) return@synchronized false
        assertUnshared(draft, conversation)
        decode(stored(key(conversation)) ?: error("Bound conversation config missing"))
        decode(stored(key(draft)) ?: error("Draft config missing"))
        transaction(mapOf(key(draft) to null, binding(conversation) to null), draft, conversation); true
    }
    /** Compare both version and content: a closed, replaced, restored or concurrently edited owner may not be overwritten. */
    fun commitSession(owner: SubAgentConfigKey.Conversation, expected: OwnerState, initial: ConversationSubAgentConfig,
        value: ConversationSubAgentConfig, selections: List<SubAgentPreset>, canCommit: () -> Boolean): WriteResult = synchronized(lock) {
        ensureClean()
        if (!canEdit(owner) || !canCommit() || ownerState(owner) != expected || read(owner) != initial)
            return@synchronized WriteResult.Rejected
        if (selections.isNotEmpty()) {
            val directory = catalog().orEmpty().associateBy { it.id }
            if (selections.any { directory[it.id]?.name != it.name || read(SubAgentConfigKey.Preset(it.id)).group() != it.config })
                return@synchronized WriteResult.Rejected
        }
        val next = value.detached()
        val changedGroup = next.presetApplicationToken != initial.presetApplicationToken
        if (next != initial) {
            val encoded = encode(next)
            if (!canCommit() || ownerState(owner) != expected) return@synchronized WriteResult.Rejected
            transaction(mapOf(key(owner) to encoded), owner, kind = if (changedGroup) CommitKind.APPLY_PRESET else CommitKind.EDIT)
        }
        WriteResult.Saved(revision(owner).value, next)
    }
    fun update(owner: SubAgentConfigKey, change: (ConversationSubAgentConfig) -> ConversationSubAgentConfig): WriteResult = synchronized(lock) {
        ensureClean()
        if (owner is SubAgentConfigKey.Preset && !presetExists(owner.value)) return@synchronized WriteResult.Rejected
        if (owner !is SubAgentConfigKey.Preset && !canEdit(owner)) return@synchronized WriteResult.Rejected
        val current = read(owner).detached()
        val changed = change(current.detached()).detached()
        val next = if (owner is SubAgentConfigKey.Preset) {
            require(current.mode == changed.mode)
            changed.group().forEditing()
        } else changed
        if (owner is SubAgentConfigKey.Preset && !presetExists(owner.value)) return@synchronized WriteResult.Rejected
        next.validate(); transaction(mapOf(key(owner) to encodeFor(owner, next)), owner)
        WriteResult.Saved(revision(owner).value, next.detached())
    }
    fun removeProfile(owner: SubAgentConfigKey, expectedProfile: SubAgentProfile, expectedApplicationToken: String?,
        canCommit: () -> Boolean = { true }): WriteResult = synchronized(lock) {
        ensureClean()
        fun allowed(): Boolean = canCommit() &&
            (if (owner is SubAgentConfigKey.Preset) presetExists(owner.value) else canEdit(owner)) &&
            (owner !is SubAgentConfigKey.Draft || stored(key(owner)) != null)
        if (!allowed()) return@synchronized WriteResult.Rejected
        val current = read(owner).detached()
        if (current.presetApplicationToken != expectedApplicationToken ||
            current.profiles.singleOrNull { it.id == expectedProfile.id } != expectedProfile) return@synchronized WriteResult.Rejected
        val next = current.copy(profiles = current.profiles.filterNot { it.id == expectedProfile.id })
        next.validate()
        if (!allowed()) return@synchronized WriteResult.Rejected
        transaction(mapOf(key(owner) to encodeFor(owner, next)), owner)
        WriteResult.Saved(revision(owner).value, next.detached())
    }
    fun updateConfirmedProfile(owner: SubAgentConfigKey, profileId: String, binding: SubAgentParallelModel? = null,
        canCommit: () -> Boolean = { true }, expectedOwnerState: OwnerState? = null,
        change: (ConversationSubAgentConfig) -> ConversationSubAgentConfig): WriteResult = synchronized(lock) {
        ensureClean()
        if (!canCommit() || (owner !is SubAgentConfigKey.Preset && !canEdit(owner)) ||
            (owner is SubAgentConfigKey.Draft && stored(key(owner)) == null) ||
            (expectedOwnerState != null && ownerState(owner) != expectedOwnerState) ||
            (owner is SubAgentConfigKey.Preset && !presetExists(owner.value))) return@synchronized WriteResult.Rejected
        val current = read(owner).detached()
        val changed = change(current.detached()).detached()
        val next = if (owner is SubAgentConfigKey.Preset) {
            require(current.mode == changed.mode)
            changed.group().forEditing()
        } else changed; next.validate()
        val profile = next.profiles.singleOrNull { it.id == profileId } ?: return@synchronized WriteResult.Rejected
        require(binding == null || binding.providerId == profile.providerId) { "Profile/provider binding mismatch" }
        val changes = mapOf(key(owner) to encodeFor(owner, next))
        if (!canCommit() || (owner !is SubAgentConfigKey.Preset && !canEdit(owner)) ||
            (owner is SubAgentConfigKey.Draft && stored(key(owner)) == null) ||
            (expectedOwnerState != null && ownerState(owner) != expectedOwnerState) ||
            (owner is SubAgentConfigKey.Preset && !presetExists(owner.value))) return@synchronized WriteResult.Rejected
        transaction(changes, owner); WriteResult.Saved(revision(owner).value, next.detached())
    }
    fun legacyProfiles(): List<SubAgentProfile> = synchronized(lock) {
        val raw = stored(SubAgentPreferences.PROFILES_KEY) ?: return@synchronized emptyList()
        if (raw.isBlank()) return@synchronized emptyList()
        val json = JSONObject(raw); require(int(json, "version") == VERSION) { "Invalid legacy profile version" }
        val agents = array(json, "agents"); val profiles = (0 until agents.length()).map { profile(agents.getJSONObject(it)) }
        ConversationSubAgentConfig(profiles).validate(); profiles
    }
    fun delete(owner: SubAgentConfigKey): Boolean = synchronized(lock) {
        ensureClean()
        if (owner is SubAgentConfigKey.Preset) return@synchronized removePreset(owner.value)
        if (owner is SubAgentConfigKey.Draft) require(bindings().values.none { it == owner.value }) { "Draft still bound" }
        if (stored(key(owner)) == null) return@synchronized false
        val names = mutableMapOf(key(owner) to null as String?)
        if (owner is SubAgentConfigKey.Conversation && stored(binding(owner)) != null) names[binding(owner)] = null
        transaction(names, owner); true
    }
    fun export(owner: SubAgentConfigKey): String = synchronized(lock) { encodeFor(owner, read(owner)) }
    fun exportForBranch(owner: SubAgentConfigKey.Conversation): String = synchronized(lock) {
        encode(read(owner).withSwitchesOff())
    }
    fun validateArchive(raw: String) { decode(raw) }
    fun importOwner(owner: SubAgentConfigKey, archive: String, overwrite: Boolean = false): Boolean = synchronized(lock) {
        ensureClean(); require(owner !is SubAgentConfigKey.Preset) { "Preset imports must not bypass the catalog" }
        val config = decode(archive)
        if (!overwrite && stored(key(owner)) != null) { decode(stored(key(owner))!!); return@synchronized false }
        transaction(mapOf(key(owner) to encode(config.detached())), owner); true
    }
    private fun ownerFromSuffix(suffix: String): SubAgentConfigKey {
        require(suffix.take(2) in setOf("c_", "d_", "p_")) { "Invalid owner key" }
        val encoded = suffix.substring(2); val value = String(Base64.getUrlDecoder().decode(encoded), Charsets.UTF_8)
        require(value.isNotBlank() && Base64.getUrlEncoder().withoutPadding().encodeToString(value.toByteArray(Charsets.UTF_8)) == encoded)
        return when (suffix.take(2)) {
            "c_" -> SubAgentConfigKey.Conversation(value); "d_" -> SubAgentConfigKey.Draft(value); "p_" -> SubAgentConfigKey.Preset(value)
            else -> error("Invalid owner key")
        }
    }
    fun validatePreferenceArchives(values: Map<String, String>) {
        values[RESET_MARKER_KEY]?.let { require(it == "1") { "Invalid sub-agent reset marker" } }
        values[SubAgentModelDefaults.KEY]?.let(SubAgentModelDefaults::validate); values[SEED_KEY]?.let(::decode)
        val entries = values[SubAgentPresetCatalog.KEY]?.let(SubAgentPresetCatalog::decode).orEmpty()
        val expected = entries.map { key(SubAgentConfigKey.Preset(it.id)) }.toSet(); val presets = mutableSetOf<String>()
        values.filterKeys { it.startsWith(OWNER_PREFIX) }.forEach { (name, payload) ->
            val owner = ownerFromSuffix(name.removePrefix(OWNER_PREFIX)); decodeFor(owner, payload)
            if (owner is SubAgentConfigKey.Preset) presets.add(name)
        }
        require(expected == presets) { "Preset catalog and payloads disagree" }
        val boundDrafts = mutableSetOf<String>()
        values.filterKeys { it.startsWith(BIND_PREFIX) }.forEach { (name, draftId) ->
            val owner = ownerFromSuffix(name.removePrefix(BIND_PREFIX))
            require(owner is SubAgentConfigKey.Conversation && values.containsKey(key(owner))) { "Bound conversation missing" }
            require(draftId.isNotBlank() && boundDrafts.add(draftId) && values.containsKey(key(SubAgentConfigKey.Draft(draftId)))) { "Invalid or shared bound draft association" }
        }
    }
    fun validateRestoredPreferences() = synchronized(lock) {
        ensureClean()
        val values = preferences.all.keys.filter {
            it == SEED_KEY || it == SubAgentPresetCatalog.KEY || it == SubAgentModelDefaults.KEY || it == RESET_MARKER_KEY || it.startsWith(OWNER_PREFIX) || it.startsWith(BIND_PREFIX)
        }.associateWith { stored(it) ?: error("Missing sub-agent value: $it") }
        validatePreferenceArchives(values)
    }
    fun refreshAfterRestore() = synchronized(lock) {
        validateRestoredPreferences()
        state.owners.forEach { (owner, flow) ->
            publishCommitted(owner, flow.value + 1, CommitKind.RESET, null); flow.value = flow.value + 1
        }
        state.changes.value = state.changes.value + 1
    }
    private fun encodeFor(owner: SubAgentConfigKey, config: ConversationSubAgentConfig) =
        if (owner is SubAgentConfigKey.Preset) encodeGroup(config.group()).toString() else encode(config)
    private fun decodeFor(owner: SubAgentConfigKey, raw: String) =
        if (owner is SubAgentConfigKey.Preset) decodeGroup(raw).forEditing() else decode(raw)

    private fun encodeGroup(group: CollaborationGroup): JSONObject {
        group.validate()
        return JSONObject().put("version", VERSION).put("mode", group.mode.name)
            .put("agents", JSONArray(group.profiles.map { profile ->
                profile.toJson().apply {
                    if (profile.isPeer) {
                        remove("role"); remove("tier"); remove("image_resolution"); remove("enabled")
                    }
                }
            }))
            .put("parallel_limits", JSONArray(group.parallelLimits.map { (model, limit) -> JSONObject().put("provider", model.providerId).put("api_model", model.apiModel).put("limit", limit) }))
            .put("legacy_parallel_limits", JSONArray(group.legacyParallelLimits.map { (hash, limit) -> JSONObject().put("hash", hash).put("limit", limit) }))
    }
    private fun encodeSelection(selected: GroupSelection): JSONObject = encodeGroup(selected.group)
        .put("applied_preset_id", selected.id ?: JSONObject.NULL).put("applied_preset_name", selected.name ?: JSONObject.NULL)
    private fun encode(config: ConversationSubAgentConfig): String {
        config.validate()
        return encodeGroup(config.group()).put("enabled", config.enabled).put("parked_enabled", config.parkedEnabled)
            .put("applied_preset_id", config.appliedPresetId ?: JSONObject.NULL)
            .put("applied_preset_name", config.appliedPresetName ?: JSONObject.NULL)
            .put("preset_application_token", config.presetApplicationToken ?: JSONObject.NULL)
            .put("parked", config.parked?.let(::encodeSelection))
            .put("local_groups", JSONArray(config.localGroups.map(::encodeSelection))).toString()
    }
    private fun string(j: JSONObject, name: String): String { require(j.has(name) && j.opt(name) is String) { "Invalid string: $name" }; return j.getString(name) }
    private fun optionalString(j: JSONObject, name: String): String? {
        if (!j.has(name) || j.isNull(name)) return null
        return string(j, name).also { require(it.isNotBlank()) { "Invalid preset metadata: $name" } }
    }
    private fun bool(j: JSONObject, name: String): Boolean { require(j.has(name) && j.opt(name) is Boolean) { "Invalid boolean: $name" }; return j.getBoolean(name) }
    private fun int(j: JSONObject, name: String): Int { require(j.has(name) && j.opt(name) is Int) { "Invalid integer: $name" }; return j.getInt(name) }
    private fun array(j: JSONObject, name: String): JSONArray { require(j.has(name) && j.opt(name) is JSONArray) { "Invalid array: $name" }; return j.getJSONArray(name) }
    private fun profile(j: JSONObject): SubAgentProfile {
        require(string(j, "id").isNotBlank() && string(j, "name").isNotBlank())
        require(string(j, "role") in setOf("implementation", "review", "image_generation", "video_generation"))
        bool(j, "enabled"); string(j, "provider"); string(j, "model")
        val tier = string(j, "tier"); require(tier.isEmpty() || (j.getString("role") == "implementation" && SubAgentTaskTier.fromWireValue(tier) != null))
        val effort = string(j, "reasoning"); require(effort.isEmpty() || ReasoningEffort.fromWireValue(effort) != null)
        val resolution = string(j, "image_resolution"); require(resolution.isEmpty() || resolution in ImageResolutionTier.values)
        val memory = array(j, "reasoning_memory"); val pairs = mutableSetOf<Pair<String, String>>()
        for (i in 0 until memory.length()) {
            val item = memory.getJSONObject(i); val provider = string(item, "provider"); val model = string(item, "model")
            require(provider.isNotBlank() && model.isNotBlank() && '\u0000' !in provider && '\u0000' !in model)
            require(pairs.add(provider to model)); require(ReasoningEffort.fromWireValue(string(item, "reasoning")) != null)
        }
        if (j.has("gpt_speed_memory")) {
            val speeds = array(j, "gpt_speed_memory"); val speedPairs = mutableSetOf<Pair<String, String>>()
            for (i in 0 until speeds.length()) {
                val item = speeds.getJSONObject(i); val provider = string(item, "provider"); val model = string(item, "model")
                require(provider.isNotBlank() && model.isNotBlank() && '\u0000' !in provider && '\u0000' !in model)
                require(speedPairs.add(provider to model)); val speed = string(item, "speed")
                require(app.daiyu.android.model.GptSpeedMode.entries.any { it.name == speed })
            }
        }
        return SubAgentProfile.fromJson(j)
    }
    private fun decodeGroup(raw: String): CollaborationGroup = groupPayload(JSONObject(raw))
    private fun groupPayload(json: JSONObject): CollaborationGroup {
        require(int(json, "version") == VERSION) { "Unsupported sub-agent config version" }
        val agents = array(json, "agents"); val limits = array(json, "parallel_limits")
        val models = (0 until limits.length()).map { index -> val item = limits.getJSONObject(index); SubAgentParallelModel(string(item, "provider"), string(item, "api_model")) to int(item, "limit") }
        require(models.map { it.first }.distinct().size == models.size)
        val legacy = if (json.has("legacy_parallel_limits")) array(json, "legacy_parallel_limits") else JSONArray()
        val hashes = (0 until legacy.length()).map { index -> val item = legacy.getJSONObject(index); string(item, "hash") to int(item, "limit") }
        require(hashes.map { it.first }.distinct().size == hashes.size)
        val mode = if (json.has("mode")) CollaborationKind.valueOf(string(json, "mode")) else CollaborationKind.DELEGATE
        val profiles = (0 until agents.length()).map { index ->
            val item = agents.getJSONObject(index)
            if (mode == CollaborationKind.DELEGATE) profile(item) else {
                require(!item.has("role") && !item.has("tier") && !item.has("image_resolution"))
                val effort = string(item, "reasoning")
                require(effort.isEmpty() || ReasoningEffort.fromWireValue(effort) != null)
                string(item, "provider"); string(item, "model"); string(item, "id"); string(item, "name")
                SubAgentProfile.fromJson(item.put("role", "peer"))
            }
        }
        return CollaborationGroup(mode, profiles, models.toMap(), hashes.toMap()).also { it.validate() }
    }
    private fun decodeSelection(json: JSONObject) = GroupSelection(groupPayload(json),
        optionalString(json, "applied_preset_id"), optionalString(json, "applied_preset_name"))
    private fun decode(raw: String): ConversationSubAgentConfig {
        val json = JSONObject(raw)
        val local = if (json.has("local_groups")) array(json, "local_groups") else JSONArray()
        val config = groupPayload(json).forEditing().copy(enabled = bool(json, "enabled"),
            parkedEnabled = json.has("parked_enabled") && bool(json, "parked_enabled"),
            parked = if (json.has("parked")) decodeSelection(json.getJSONObject("parked")) else null,
            localGroups = (0 until local.length()).map { decodeSelection(local.getJSONObject(it)) },
            appliedPresetId = optionalString(json, "applied_preset_id"), appliedPresetName = optionalString(json, "applied_preset_name"),
            presetApplicationToken = optionalString(json, "preset_application_token"))
        config.validate(); return config.detached()
    }
}
