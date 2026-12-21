package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.daiyu.android.ui.components.subagent.SubAgentModelOptionUi
import app.daiyu.android.ui.components.subagent.SubAgentModelPickerUiState

internal val SubAgentModelOptionUi.lookupEffortKey: String
    get() = "lookup-effort:${providerId.length}:$providerId:$id"

/** Refreshing this local catalog must not re-enter the parameter card's initial loading state. */
@Stable
internal class MediaLookupPicker {
    private enum class Stage { IDLE, REFRESHING, MODELS, THINKING }
    private var stage by mutableStateOf(Stage.IDLE)
    var catalog by mutableStateOf<SubAgentModelPickerUiState?>(null)
        private set
    val idle get() = stage == Stage.IDLE
    val showModels get() = stage == Stage.MODELS
    val thinking get() = stage == Stage.THINKING

    suspend fun refresh(open: Boolean, read: suspend () -> SubAgentModelPickerUiState) {
        if (!idle) return
        stage = Stage.REFRESHING
        try {
            catalog = read()
            if (open) stage = Stage.MODELS
        } finally {
            if (stage == Stage.REFRESHING) stage = Stage.IDLE
        }
    }

    fun select(provider: String, id: String): SubAgentModelOptionUi? {
        if (!showModels) return null
        val current = catalog ?: return null
        val selected = current.providerGroups.singleOrNull { it.providerId == provider }
            ?.models?.singleOrNull { it.id == id } ?: return null
        catalog = current.copy(selectedModel = selected)
        return selected
    }

    fun openThinking() {
        if (idle && catalog?.selectedModel != null) stage = Stage.THINKING
    }

    fun dismiss() {
        if (showModels || thinking) stage = Stage.IDLE
    }
}
