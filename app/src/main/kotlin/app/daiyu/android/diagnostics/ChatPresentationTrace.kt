package app.daiyu.android.diagnostics

internal enum class ChatPresentationPhase { PAGE, LIST, DRAW }

internal data class ChatPresentationSnapshot(
    val flags: Long, val rows: Int = 0, val width: Int = 0, val height: Int = 0, val missing: Int = 0,
)

internal class ChatPresentationTrace(
    private val visit: Int,
    private val emit: (ChatPresentationPhase, Int, ChatPresentationSnapshot) -> Unit = RuntimeDiagnostics::chatPresentation,
) {
    private val last = java.util.EnumMap<ChatPresentationPhase, ChatPresentationSnapshot>(ChatPresentationPhase::class.java)
    fun record(phase: ChatPresentationPhase, snapshot: ChatPresentationSnapshot) {
        if (last[phase] == snapshot) return
        last[phase] = snapshot
        emit(phase, visit, snapshot)
    }
}
