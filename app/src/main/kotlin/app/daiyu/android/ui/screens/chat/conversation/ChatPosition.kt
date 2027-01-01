package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable

/** Only the consumed serial is durable. An empty publication isn't geometry, and
 * interrupting a request isn't a measured landing. Neither may reveal a cold tail. */
internal class ChatPosition(
    private val serial: MutableState<Long?>, initialRequest: ChatScrollRequest?, following: Boolean,
) {
    private val pending = mutableStateOf(initialChatPositionPending(initialRequest, serial.value, following))
    val consumed: State<Long?> get() = serial
    val initial: State<Boolean> get() = pending

    fun interrupt(currentSerial: Long?) { serial.value = currentSerial }

    fun archivePlaced(receipt: Long, currentSerial: Long?, expected: ScrollSlot?, current: ScrollSlot?): Boolean {
        if (receipt != currentSerial || receipt == serial.value || expected == null || expected.live || expected != current) return false
        serial.value = receipt
        return true
    }

    fun begin(following: Boolean) {
        pending.value = retainInitialChatPosition(pending.value, following)
    }

    fun aligned(following: Boolean) {
        pending.value = retainInitialChatPosition(pending.value, following, aligned = true)
    }

    fun placed(request: ChatScrollRequest) {
        serial.value = request.serial
        if (request.viewportOffsetPx != null) pending.value = false
    }
}

@Composable
internal fun rememberChatPosition(request: ChatScrollRequest?, following: State<Boolean>): ChatPosition {
    val serial = rememberSaveable { mutableStateOf<Long?>(null) }
    return remember(serial) { ChatPosition(serial, request, following.value) }
}

/** Exact requests keep the occurrence and offset, bottom requests keep the actual
 * physical tail. The viewport token is scoped to one placement coroutine only. */
internal class PlacementTarget(
    private val serial: Long?, private val gesture: Long, private val requestedIndex: Int,
    private val requestSlot: ScrollSlot?, private val tailIndex: Int,
    private val placementTail: String?, private val placementViewport: Any?, private val epoch: Long,
) {
    fun matches(touchEpoch: Long, currentScrollSerial: Long?, consumedScrollSerial: Long?,
        currentRequestSlot: ScrollSlot?, currentTailIndex: Int, currentTailKey: String?, currentNestedTail: Any, currentEpoch: Long,
    ): Boolean = epoch == currentEpoch && touchEpoch == gesture && currentScrollSerial == serial &&
        (serial == null || consumedScrollSerial != serial) && currentRequestSlot == requestSlot &&
        (if (requestedIndex >= 0) requestSlot != null && requestSlot.index == requestedIndex else
            currentTailIndex == tailIndex && currentTailKey == placementTail && currentNestedTail === placementViewport)
}
