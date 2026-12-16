package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.runtime.SnapshotMutationPolicy
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.daiyu.android.domain.RunStatus
import java.lang.ref.WeakReference

/** The same immutable snapshots are checked by layout, projection and reveal, often
 * several times per draw. Share one exact comparison across those reads and writes.
 * Weak keys don't pin superseded tool payloads. Losing an entry only costs a comparison. */
internal class ReplyRevisionPolicy : SnapshotMutationPolicy<ChatTurnUi.Assistant?> {
    private class Comparison(a: ChatTurnUi.Assistant, b: ChatTurnUi.Assistant, val equal: Boolean) {
        val left = WeakReference(a)
        val right = WeakReference(b)
        fun matches(a: ChatTurnUi.Assistant, b: ChatTurnUi.Assistant) = left.get() === a && right.get() === b
    }

    // Ready, laid out and revealed can each hold a different, equal publication.
    // Keep at most three exact ordered pairs. Concurrent eviction only costs a miss.
    @Volatile private var last: Comparison? = null
    @Volatile private var second: Comparison? = null
    @Volatile private var third: Comparison? = null

    override fun equivalent(a: ChatTurnUi.Assistant?, b: ChatTurnUi.Assistant?): Boolean {
        if (a === b) return true
        if (a == null || b == null) return false
        val cached = last
        if (cached != null && cached.matches(a, b)) return cached.equal
        val previous = second
        if (previous != null && previous.matches(a, b)) return previous.equal
        val older = third
        if (older != null && older.matches(a, b)) return older.equal
        // Assistant.equals visits workProcess before the answer and content. Reject
        // append/status changes first. Matching these hints never grants a receipt.
        val equal = a.status == b.status && a.isStreaming == b.isStreaming &&
            a.stopRequested == b.stopRequested && a.finalText.length == b.finalText.length &&
            a.content.size == b.content.size && a.reportedReasoning.size == b.reportedReasoning.size &&
            a.workProcess?.segments?.size == b.workProcess?.segments?.size && a == b
        third = previous
        second = cached
        last = Comparison(a, b, equal)
        return equal
    }
}

/** Reading one row's receipt must not subscribe its layout to every other row. */
internal class ReplyRowReceipt {
    val revision = ReplyRevisionPolicy()
    var ready by mutableStateOf<ChatTurnUi.Assistant?>(null, revision)
    var resumeSectionsLaidOut by mutableStateOf<ChatTurnUi.Assistant?>(null, revision)
    var revealed by mutableStateOf<ChatTurnUi.Assistant?>(null, revision)
    var admissionRevision by mutableStateOf<Long?>(null)

    fun readyFor(turn: ChatTurnUi.Assistant) = revision.equivalent(ready, turn)
    fun laidOutFor(turn: ChatTurnUi.Assistant) = revision.equivalent(resumeSectionsLaidOut, turn)
    fun revealedFor(turn: ChatTurnUi.Assistant) = revision.equivalent(revealed, turn)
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
