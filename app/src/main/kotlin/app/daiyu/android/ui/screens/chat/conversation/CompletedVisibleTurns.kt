package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.daiyu.android.domain.RunStatus

/** Reading one row's receipt must not subscribe its layout to every other row. */
internal class ReplyRowReceipt {
    var ready by mutableStateOf<ChatTurnUi.Assistant?>(null)
    var resumeSectionsLaidOut by mutableStateOf<ChatTurnUi.Assistant?>(null)
    var revealed by mutableStateOf<ChatTurnUi.Assistant?>(null)
    var admissionRevision by mutableStateOf<Long?>(null)
}

/** Scroll samples inspect only measured visible keys, not the whole loaded history. */
internal fun completedVisibleTurns(
    visibleKeys: Set<Any>,
    turns: Map<String, ChatTurnUi.Assistant>,
    ready: (ChatTurnUi.Assistant) -> Boolean,
    revealed: (ChatTurnUi.Assistant) -> Boolean,
): List<ChatTurnUi.Assistant> = visibleKeys.mapNotNull { key ->
    val turn = turns[key] ?: return@mapNotNull null
    turn.takeIf { it.status == RunStatus.COMPLETED && ready(it) && revealed(it) }
}
