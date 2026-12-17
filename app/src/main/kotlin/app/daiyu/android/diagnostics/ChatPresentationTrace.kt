package app.daiyu.android.diagnostics

internal enum class ChatPresentationPhase {
    PAGE, LIST, DRAW, RECORD, WINDOW_STATE, WINDOW_DRAW, WINDOW_COMMIT, CONTENT_STATE, CONTENT_DRAW, CONTENT_COMMIT,
}

internal data class ChatPresentationSnapshot(
    val flags: Long, val rows: Int = 0, val width: Int = 0, val height: Int = 0, val missing: Int = 0,
    val epoch: Int = 0, val parent: Long = 0,
) {
    val historyGap: Boolean get() = flags and LIST_HISTORY_GAP != 0L
    companion object { const val LIST_HISTORY_GAP = 1024L }
}

internal typealias ChatPresentationObserver = (ChatPresentationPhase, ChatPresentationSnapshot) -> Unit

internal class ChatPresentationTrace(
    private val visit: Int,
    private val emit: (ChatPresentationPhase, Int, ChatPresentationSnapshot) -> Unit = RuntimeDiagnostics::chatPresentation,
) {
    private val last = java.util.EnumMap<ChatPresentationPhase, ChatPresentationSnapshot>(ChatPresentationPhase::class.java)
    var epoch: Int = 0
        private set
    fun nextEpoch() { epoch++ }
    fun record(phase: ChatPresentationPhase, snapshot: ChatPresentationSnapshot) {
        if (last[phase] == snapshot) return
        last[phase] = snapshot
        emit(phase, visit, snapshot)
    }
}
