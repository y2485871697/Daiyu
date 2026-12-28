package app.daiyu.android.context

import app.daiyu.android.domain.*

internal object TokenTailCompression {
    // Compatibility for child timeline callers until they pass null directly.
    @Suppress("UNUSED_PARAMETER")
    fun messageTokens(message: Message): Long? = null

    // A terminal abandoned turn has no batch left to wait for. Its unresolved calls are
    // represented as UNKNOWN in summary evidence, without changing the archived original.
    fun hasAbandonedToolCall(message: Message): Boolean = message.role == Message.ASSISTANT_ROLE &&
        (message.status == RunStatus.STOPPED || message.status == RunStatus.FAILED || message.status == RunStatus.INTERRUPTED) &&
        app.daiyu.android.storage.ColdHistoryList.unresolved(message.blocks)

    fun isSafeCut(history: List<Message>, cut: Int): Boolean = cut in availableCuts(history)

    // The same per-message barrier is used when checking a streamed archive prefix.
    internal fun blocksCut(message: Message): Boolean = !hasAbandonedToolCall(message) &&
        app.daiyu.android.storage.ColdHistoryList.unresolved(message.blocks)

    fun availableCuts(history: List<Message>): List<Int> {
        val cuts = mutableListOf(0)
        var blocked = false
        history.forEachIndexed { index, message ->
            if (blocksCut(message)) {
                blocked = true
            }
            if (!blocked) cuts.add(index + 1)
        }
        return cuts
    }
}
