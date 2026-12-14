package app.daiyu.android.config

enum class ConversationSwitchMode(val label: String) {
    ON("开启"), CONVERSATION_OFF("当前会话关闭"), ALL_OFF("所有会话关闭")
}

/** A global pause masks individual opt-outs. Enabling restores the selected chat only
 * plus those that were already enabled before the global pause. */
internal data class ConversationSwitch(val paused: Boolean, val disabled: Set<String> = emptySet()) {
    fun mode(id: String?) = when {
        paused -> ConversationSwitchMode.ALL_OFF
        id.orEmpty() in disabled -> ConversationSwitchMode.CONVERSATION_OFF
        else -> ConversationSwitchMode.ON
    }

    fun cycle(id: String?) = when (mode(id)) {
        ConversationSwitchMode.ON -> copy(disabled = disabled + id.orEmpty())
        ConversationSwitchMode.CONVERSATION_OFF -> copy(paused = true)
        ConversationSwitchMode.ALL_OFF -> ConversationSwitch(false, disabled - id.orEmpty())
    }

    // The empty key denotes the unsent composer, not every future new chat.
    fun acceptDraft(id: String) = if ("" in disabled) copy(disabled = disabled - "" + id) else this
}
