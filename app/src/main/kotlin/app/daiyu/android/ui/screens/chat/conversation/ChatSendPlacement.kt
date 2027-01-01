package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf

/** Live read port; no list, message or lifecycle object is retained by a submission. */
internal interface SendWindow {
    val interactive: Boolean
    val retaining: Boolean
    val exiting: Boolean
    val dragging: Boolean
    val serial: Long?
    val tailIndex: Int
    val tailKey: String?

    fun available() = interactive && !retaining && !exiting && !dragging
}

/** The preview cut and the accepted reply can each need a request in their own
 * measure. A request is NOT confirmation of placement. The entrance still waits
 * for the real user row and the actual visible bottom. */
internal class ChatRevisionPlacement(val origin: ScrollOrigin) {
    private val stage = mutableStateOf<Boolean?>(null)
    val requested: State<Boolean?> get() = stage

    fun request(track: MeasureTrack, intent: ChatScrollIntent, window: SendWindow,
        eligible: Boolean, accepted: Boolean, report: (Boolean) -> Unit = {}, beforeRequest: () -> Unit,
    ): Boolean {
        val allowed = eligible && stage.value != accepted && origin.matches(intent, window.serial) &&
            window.available() && window.tailIndex >= 0
        report(allowed)
        if (!allowed) return false
        beforeRequest()
        track.requestScrollToItem(window.tailIndex, Int.MAX_VALUE / 4)
        intent.acceptSend()
        stage.value = accepted
        return true
    }
}

internal fun editAtTail(user: ChatTurnUi.User?, editKey: String, settledId: String?, removed: String?): Boolean =
    user != null && (user.listKey == editKey || user.id == editKey ||
        (settledId != null && user.id == settledId && user.listKey != removed))

/** The failure row can disappear or lose its entitlement during the existing
 * frame wait. It can maintain an existing follower, never reclaim one. */
internal inline fun SendWindow.followFailure(track: MeasureTrack, intent: ChatScrollIntent,
    origin: ScrollOrigin, failure: String, trace: () -> Unit,
) {
    if (!origin.matches(intent, serial) || !available() || !intent.following.value ||
        tailIndex < 0 || tailKey != failure) return
    trace()
    track.requestScrollToItem(tailIndex, Int.MAX_VALUE / 4)
}

/** Spend the opportunity even on a miss. Judge the former reply, not the extra
 * distance added by the new bubble. Only the caller can inspect the measured row. */
internal inline fun SendWindow.resumeSupplement(request: UserMessageEntrance, intent: ChatScrollIntent,
    occupied: (String) -> Boolean, near: (String) -> Boolean, published: (String) -> Boolean,
): Boolean {
    val anchor = request.supplementAnchor ?: return false
    request.supplementAnchor = null
    if (request.claimed || intent.following.value || !available() || occupied(anchor) ||
        !near(anchor) || !published(request.messageId)) return false
    intent.acceptSend()
    return true
}

internal fun supplementNearEnd(offset: Int, size: Int, top: Int, bottom: Int): Boolean {
    val end = offset.toLong() + size
    return size > 0 && offset < bottom && end > top && end - bottom <= bottom.toLong() - top
}

/** Defensively revalidate the chosen live occurrence after the flow suspends.
 * An archive prepend can change its physical index even with identical content. */
internal inline fun SendWindow.releaseEdit(track: MeasureTrack, intent: ChatScrollIntent,
    origin: ScrollOrigin, index: Int, stillAtTarget: () -> Boolean, release: () -> Boolean, cancelAnchor: () -> Unit,
): Boolean {
    if (!origin.matches(intent, serial) || !available() || !stillAtTarget() || !release()) return false
    cancelAnchor()
    track.requestScrollToItem(index)
    return true
}
