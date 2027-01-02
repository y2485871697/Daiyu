package app.daiyu.android.delegation

import java.util.UUID

internal enum class CollaborationKind(val title: String) {
    DELEGATE("主从委派"), PEER("平级协作");
    val other: CollaborationKind get() = if (this == PEER) DELEGATE else PEER
}

/** This is the entire template payload. Switches, application tickets and grants are not group data. */
internal data class CollaborationGroup(
    val mode: CollaborationKind,
    val profiles: List<SubAgentProfile>,
    val parallelLimits: Map<SubAgentParallelModel, Int> = emptyMap(),
    val legacyParallelLimits: Map<String, Int> = emptyMap(),
) {
    fun detached() = copy(profiles = profiles.toList(), parallelLimits = parallelLimits.toMap(),
        legacyParallelLimits = legacyParallelLimits.toMap())

    // View for the existing, shared member editor. Never use it to replace a conversation.
    fun forEditing() = ConversationSubAgentConfig(
        profiles = profiles.toList(),
        enabled = false,
        parallelLimits = parallelLimits.toMap(),
        legacyParallelLimits = legacyParallelLimits.toMap(),
        mode = mode,
    )

    fun validate() {
        require(profiles.distinctBy { it.id }.size == profiles.size) { "Duplicate profile IDs" }
        profiles.forEach { profile ->
            require(profile.isPeer == (mode == CollaborationKind.PEER)) { "Member type does not match group" }
            require(profile.supportsTaskTier || profile.tier == null)
            require(profile.imageResolution == null || (!profile.isPeer && profile.imageResolution in ImageResolutionTier.values))
        }
        require(parallelLimits.values.all { it >= 0 })
        require(legacyParallelLimits.all { (key, limit) -> key.matches(Regex("agent_model_parallel_[0-9a-f]{64}")) && limit >= 0 })
    }
}

internal data class GroupSelection(val group: CollaborationGroup, val id: String? = null, val name: String? = null) {
    fun detached() = copy(group = group.detached())
    fun validate() {
        require(id == null || id.isNotBlank())
        require(name == null || name.isNotBlank())
        group.validate()
    }
}

internal fun ConversationSubAgentConfig.group() = CollaborationGroup(mode, profiles, parallelLimits, legacyParallelLimits).detached()
private fun ConversationSubAgentConfig.selection() = GroupSelection(group(), appliedPresetId, appliedPresetName)

/** Active and parked modes belong to the conversation, not the settings directory. */
internal fun ConversationSubAgentConfig.switchTo(target: CollaborationKind): ConversationSubAgentConfig {
    if (mode == target) return this
    val next = parked ?: GroupSelection(CollaborationGroup(target, emptyList()))
    require(next.group.mode == target)
    return next.group.forEditing().copy(enabled = parkedEnabled, parkedEnabled = enabled, parked = selection(),
        appliedPresetId = next.id, appliedPresetName = next.name, presetApplicationToken = UUID.randomUUID().toString(),
        localGroups = localGroups)
}

/** Explicit re-application reads the template. Switching in the dialog restores conversation-local edits. */
internal fun ConversationSubAgentConfig.applying(preset: SubAgentPreset, restoreLocal: Boolean = false): ConversationSubAgentConfig {
    require(preset.config.mode == mode)
    if (restoreLocal && appliedPresetId == preset.id) return this
    val next = (if (restoreLocal) localGroups.singleOrNull { it.id == preset.id }?.group else null) ?: preset.config
    require(next.mode == mode)
    val saved = localGroups.filterNot { it.id == preset.id || it.id == appliedPresetId }.toMutableList()
    if (restoreLocal && appliedPresetId != null) saved.add(selection())
    return copy(profiles = next.profiles.toList(), parallelLimits = next.parallelLimits.toMap(),
        legacyParallelLimits = next.legacyParallelLimits.toMap(), appliedPresetId = preset.id,
        appliedPresetName = preset.name, presetApplicationToken = UUID.randomUUID().toString(), localGroups = saved)
}

internal fun ConversationSubAgentConfig.allProfiles(): List<SubAgentProfile> =
    profiles + parked?.group?.profiles.orEmpty() + localGroups.flatMap { it.group.profiles }

internal fun ConversationSubAgentConfig.retainingProfiles(keep: (SubAgentProfile) -> Boolean): ConversationSubAgentConfig {
    fun GroupSelection.clean() = copy(group = group.copy(profiles = group.profiles.filter(keep)))
    return copy(profiles = profiles.filter(keep), parked = parked?.clean(), localGroups = localGroups.map { it.clean() })
}
