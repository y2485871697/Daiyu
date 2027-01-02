package app.daiyu.android.ui.components

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.daiyu.android.delegation.*
import app.daiyu.android.delegation.ConversationSubAgentPreferences.OwnerState
import app.daiyu.android.delegation.ConversationSubAgentPreferences.WriteResult

/** Only the open sheet and its scoped pickers share this buffer. No disk-backed temporary owner. */
internal class ConversationEditBuffer(
    private val repository: ConversationSubAgentPreferences,
    private val owner: SubAgentConfigKey.Conversation,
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
        return update(canCommit) { it.applying(preset, restoreLocal = true) }.also {
            if (it is WriteResult.Saved) selections[id] = preset
        }
    }

    fun save(canCommit: () -> Boolean): WriteResult {
        if (saved || !canCommit()) return WriteResult.Rejected
        return repository.commitSession(owner, opened, initial, value, selections.values.toList(), canCommit).also {
            if (it is WriteResult.Saved) saved = true
        }
    }
}
