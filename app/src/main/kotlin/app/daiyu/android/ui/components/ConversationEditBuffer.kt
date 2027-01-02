package app.daiyu.android.ui.components

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.daiyu.android.delegation.*
import app.daiyu.android.delegation.ConversationSubAgentPreferences.OwnerState
import app.daiyu.android.delegation.ConversationSubAgentPreferences.WriteResult

/** Validate the active team and any edits parked by switching tabs/groups. Don't make an
 * untouched, inactive peer group a prerequisite for saving delegate settings. */
internal fun ConversationSubAgentConfig.allowsPeerBindings(source: SubAgentModelSource?, initial: ConversationSubAgentConfig): Boolean {
    if (source == null || source === SubAgentModelSource.Empty) return true
    if (mode == CollaborationKind.PEER && !profiles.all { it.isPeer && source.allowsPeerModel(it) }) return false
    fun allowed(selection: GroupSelection): Boolean {
        if (selection.group.mode != CollaborationKind.PEER) return true
        val previous = initial.takeIf { it.mode == CollaborationKind.PEER && it.appliedPresetId == selection.id }?.profiles
            ?: initial.parked?.takeIf { it.id == selection.id && it.group.mode == CollaborationKind.PEER }?.group?.profiles
            ?: initial.localGroups.singleOrNull { it.id == selection.id }?.group?.profiles.orEmpty()
        return selection.group.profiles.all { it in previous || source.allowsPeerModel(it) }
    }
    return parked?.let(::allowed) != false && localGroups.all(::allowed)
}

/** Only the open sheet and its scoped pickers share this buffer. No disk-backed temporary owner. */
internal class ConversationEditBuffer(
    private val repository: ConversationSubAgentPreferences,
    private val owner: SubAgentConfigKey.Conversation,
    private val modelSource: SubAgentModelSource? = null,
) {
    private val opened = repository.ownerState(owner)
    private val initial = repository.snapshot(owner)
    var value by mutableStateOf(initial.detached())
        private set
    private var revision = 0L
    private var saved = false
    private val selections = mutableMapOf<String, SubAgentPreset>()

    fun version() = OwnerState(revision, true)
    fun update(canCommit: () -> Boolean, expected: OwnerState? = null,
        change: (ConversationSubAgentConfig) -> ConversationSubAgentConfig): WriteResult {
        if (saved || (expected != null && version() != expected) || !canCommit()) return WriteResult.Rejected
        val next = change(value.detached()).detached()
        next.validate()
        if (!canCommit()) return WriteResult.Rejected
        value = next
        return WriteResult.Saved(++revision, next)
    }

    fun select(id: String, canCommit: () -> Boolean): WriteResult {
        val preset = repository.presets().singleOrNull { it.id == id && it.config.mode == value.mode }
            ?: return WriteResult.Rejected
        // A conversation-local copy can differ from the directory in either direction.
        val next = value.applying(preset, restoreLocal = true)
        return update({ canCommit() && next.profiles.all { modelSource.allowsPeerModel(it) } }) { next }.also {
            if (it is WriteResult.Saved) selections[id] = preset
        }
    }

    fun save(canCommit: () -> Boolean): WriteResult {
        val next = value
        val allowed = { !saved && canCommit() && value === next && next.allowsPeerBindings(modelSource, initial) }
        if (!allowed()) return WriteResult.Rejected
        return repository.commitSession(owner, opened, initial, next, selections.values.toList(), allowed).also {
            if (it is WriteResult.Saved) saved = true
        }
    }
}
