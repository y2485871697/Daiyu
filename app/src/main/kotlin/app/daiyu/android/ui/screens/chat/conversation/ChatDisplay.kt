package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.remember
import app.daiyu.android.diagnostics.ReplayFrameProbe
import app.daiyu.android.domain.RunStatus

/**
 * Two outputs from the same snapshot. Only the body reads [publication]. The host gets
 * a small [window] with no messages, editor, actions, or rendering lambda. There is no
 * registry of previously opened pages. A detached readiness callback cannot pin a page.
 */
internal class ChatDisplay(val publication: State<ChatScreenState>, val window: ChatPageWindow)

/** A request survives publications, never editor replacement, route changes or a new seek. */
internal class ChatPageRequest(val landing: ChatPageLanding?)

/** Only live controls of this request can receive a new speech key. The covered
 * host may hold a previous renderer, so its speech snapshot must be immutable. */
@Composable
internal fun rememberChatSpeechKey(request: ChatPageRequest, live: Boolean, id: String?): State<String?> {
    if (!live) return remember(request, id) { mutableStateOf(id) }
    return remember(request) { mutableStateOf(id) }.apply { value = id }
}

// Only the selected list owns these readers. Keep the page's original cells
// disjoint: a covered or replaced request cannot write through a previous one.
// Changing the source with the same scalar need not invalidate the lazy provider.
@Composable
internal fun rememberListSpeechSource(input: State<String?>?): State<String?> {
    val key = remember { mutableStateOf<String?>(null) }
    BindListSpeechKey(key, input)
    return key
}

// Subscribe in a separate restart scope. Publish the current scalar synchronously,
// not a State<State<...>>: replacing the request with an equal key must not write
// anything observed by a row. A missing source clears the key in this composition.
@Composable
private fun BindListSpeechKey(key: MutableState<String?>, input: State<String?>?) {
    key.value = input?.value
}

internal data class ChatRowSpeech(val speaking: Boolean, val preparing: Boolean)

// No message or screen capture: a speech transition only invalidates rows whose
// flags change. Recent rows use the action key; indexed replies accept all aliases.
@Composable
internal fun rowSpeech(playing: State<String?>?, preparing: State<String?>?,
    listKey: String, id: String, actionKey: String,
): ChatRowSpeech {
    return remember(playing, preparing, listKey, id, actionKey) {
        derivedStateOf(structuralEqualityPolicy()) {
            fun matches(key: String?) = key == listKey || key == id || key == actionKey
            ChatRowSpeech(matches(playing?.value), matches(preparing?.value))
        }
    }.value
}

/** One provisional window of that request. Identity, not payload equality, distinguishes windows. */
internal class ChatPageWindow(val request: ChatPageRequest, val completeSidebarWindow: Boolean)

@Composable
internal fun rememberChatDisplay(snapshot: ChatPageSnapshotKey, generation: Long, live: Boolean): ChatDisplay {
    val state = snapshot.state
    val landing = rememberChatPageLanding(state, generation, live)
    val cell = rememberChatPagePublication(snapshot, generation, live, landing)
    val request = remember(state.conversationKey, generation, state.scrollRequest, state.historyReady, live, landing) {
        ChatPageRequest(landing)
    }
    // Window identity is still the exact publication. No borrowed placement, even
    // for an equal list. Only the already presented renderer may keep its binding.
    val reader = rememberPresentedReader(request, cell, state, generation)
    return remember(request, cell, reader) {
        ChatDisplay(reader, ChatPageWindow(request, state.completeSidebarWindow()))
    }
}

// A full remap produces a *new* frozen publication even for a continuation of
// the same reply. Route that exact publication to the current screen reader,
// not through a new host/content closure. Never alter an old frozen cell.
private class PresentedReader(initial: State<ChatScreenState>) : State<ChatScreenState> {
    val source = mutableStateOf(initial, referentialEqualityPolicy())
    override val value get() = source.value.value
}

@Composable
private fun rememberPresentedReader(request: ChatPageRequest, cell: State<ChatScreenState>,
    state: ChatScreenState, generation: Long,
): State<ChatScreenState> {
    // An unconfirmed, covered or provisional reader stays frozen. Inspect the
    // one-shot draw only on a new cell, never trigger a bind just for approval.
    val landing = request.landing ?: return cell
    if (state.turns is StreamingTurns || state.submissionPreview != null ||
        state.acceptedMediaPreviews.isNotEmpty() || state.indexedHistory?.preview == true) return cell
    val tail = state.turns.lastOrNull() as? ChatTurnUi.Assistant ?: return cell
    if (!remember(request, cell) { landing.matches(state, generation) }) return cell
    // Request changes on visit, editor, route, seek or readiness change. Tail
    // ownership is only a lifetime fence; never use it to compare payloads.
    val reader = remember(request, tail.listKey, tail.ownerMessageId) { PresentedReader(cell) }
    ReplayFrameProbe.sink?.source(ReplayFrameProbe.Source.PAGE_PUBLICATION, reader.source)
    reader.source.value = cell
    return reader
}

// A bookmark or exact hit never uses the direct sidebar path. A partial window must
// also have its own complete, non-preview index. Neither path grants list readiness.
private fun ChatScreenState.completeSidebarWindow(): Boolean {
    val request = scrollRequest ?: return false
    if (!historyReady || !request.allowPendingProjection || !request.followBottom ||
        request.messageId != null || request.snapToTarget || request.viewportOffsetPx != null ||
        request.listKey != null || request.ownerMessageId != null || request.segmentIndex != null) return false
    if (!request.bottomAlignRecentWindow) return true
    val history = indexedHistory ?: return false
    if (indexedPrefixSize <= 0 || history.preview || history.index.conversation.value != conversationKey) return false
    val tail = turns.lastOrNull() as? ChatTurnUi.Assistant ?: return false
    return tail.status == RunStatus.COMPLETED && !tail.isStreaming && !tail.stopRequested &&
        !tail.cleanupUnconfirmed && tail.workProcess?.running != true && tail.reconnectSource == null && tail.error == null
}

/** The host copies chrome state on each binding. Compare that state only within one
 * immutable rows publication: a fresh list must invalidate even if its contents are equal. */
internal class ChatPageSnapshotKey(val state: ChatScreenState) {
    override fun equals(other: Any?): Boolean {
        if (other !is ChatPageSnapshotKey) return false
        val start = ReplayFrameProbe.beginSample()
        val sameTurns = state.turns === other.state.turns
        val equal = sameTurns && state == other.state
        if (start != 0L) ReplayFrameProbe.finishSample(when {
            !sameTurns -> ReplayFrameProbe.Work.KEY_TURNS
            equal -> ReplayFrameProbe.Work.KEY_SAME
            else -> ReplayFrameProbe.Work.KEY_OTHER
        }, start)
        return equal
    }
    override fun hashCode() = System.identityHashCode(state.turns)
}

/** A sidebar request stays on the state after its one-shot landing. Evidence belongs to
 * one exact visit. The UI-thread draw only records a fact; it must not request a frame,
 * change readiness, or mutate the immutable publication held by a previous reader. */
internal class ChatPageLanding(private val owner: String, private val generation: Long, private val serial: Long) {
    var drawn = false
        private set
    fun confirm(request: Long?, consumed: Long?) {
        if (!drawn && request == serial && consumed == serial) {
            drawn = true
            ReplayFrameProbe.point(ReplayFrameProbe.Work.LANDING_DRAWN)
        }
    }
    fun matches(state: ChatScreenState, editor: Long) = drawn && owner == state.conversationKey &&
        generation == editor && state.scrollRequest?.serial == serial
}

@Composable
internal fun rememberChatPageLanding(state: ChatScreenState, generation: Long, live: Boolean): ChatPageLanding? {
    val request = state.scrollRequest
    val owner = state.conversationKey
    if (!live || !state.historyReady || owner == null || request?.allowPendingProjection != true) return null
    return remember(owner, generation, request) {
        ReplayFrameProbe.point(ReplayFrameProbe.Work.LANDING_NEW)
        ChatPageLanding(owner, generation, request.serial)
    }
}

/** Only the live screen subscribes to this cell. An inactive, unconfirmed or
 * switchable page must still capture a frozen publication: an outgoing reader must
 * never observe the next visit through a reused cell.
 * A stamp identifies the publisher, NOT equality of the published tail. */
@Composable
internal fun rememberChatPagePublication(snapshot: ChatPageSnapshotKey, generation: Long,
    live: Boolean, landing: ChatPageLanding? = null,
): State<ChatScreenState> {
    // Canonical only within this visit. A new turns reference always selects its own state.
    val current = remember(generation, landing, snapshot) { snapshot.state }
    val stream = current.turns as? StreamingTurns
    val sidebar = current.scrollRequest?.allowPendingProjection == true
    val pending = sidebar && landing?.matches(current, generation) != true
    val stamp = if (live && stream != null && current.historyReady &&
        current.conversationKey == stream.runOwner.conversationId && !pending &&
        current.submissionPreview == null && current.acceptedMediaPreviews.isEmpty()) stream.stamp else null
    if (ReplayFrameProbe.sink != null) ReplayFrameProbe.point(when {
        pending -> ReplayFrameProbe.Work.PAGE_PENDING
        stamp == null -> ReplayFrameProbe.Work.PAGE_FROZEN
        sidebar -> ReplayFrameProbe.Work.PAGE_LANDED
        else -> ReplayFrameProbe.Work.PAGE_STREAM
    })
    // Disjoint slots: returning after a cover, an editor change or a different
    // publisher cannot write through a cell held by the outgoing visit.
    // The frozen key already compared the entire snapshot above. Compare only the
    // selected object here, never ChatScreenState.equals on two different lists.
    val cell = remember(current.conversationKey, generation, landing, stamp ?: NavigationInput(current)) {
        ReplayFrameProbe.point(ReplayFrameProbe.Work.PAGE_CELL_CREATED)
        ReplayFrameProbe.point(if (stamp == null) ReplayFrameProbe.Work.CELL_SNAPSHOT
            else ReplayFrameProbe.Work.CELL_STREAM)
        mutableStateOf(current, referentialEqualityPolicy())
    }
    // Same mutable snapshot as the readers; no post-apply delivery or equality
    // comparison of tool payloads. Even an equal fresh list reaches the screen.
    ReplayFrameProbe.sink?.source(ReplayFrameProbe.Source.PAGE_PUBLICATION, cell)
    if (stamp != null) cell.value = current
    return cell
}
