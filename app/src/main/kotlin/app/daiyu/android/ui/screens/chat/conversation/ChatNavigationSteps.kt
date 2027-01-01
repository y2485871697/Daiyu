package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** A step belongs to the exact order, not just its index. Publish its destination
 * before launching so that repeated taps advance from the intended row. No row
 * list, layout, view or screen is retained as navigation state. */
internal class ChatNavigationSteps {
    var anchor by mutableStateOf<ScrollSlot?>(null)
        private set
    private var job by mutableStateOf<Job?>(null)
    val running get() = job != null
    val active get() = job?.isActive == true
    var interaction by mutableLongStateOf(0L)
        private set

    fun note(time: Long) { interaction = time }

    private fun cancelStep() {
        val previous = job
        job = null // A cancelled step's finally must not clear its successor.
        previous?.cancel()
    }

    fun interrupt(disabled: Boolean = false) {
        cancelStep()
        anchor = null
        if (disabled) interaction = 0L
    }

    fun select(destination: ScrollSlot) {
        cancelStep()
        anchor = destination
    }

    fun revalidate(slotAt: (Int) -> ScrollSlot?) {
        val target = anchor ?: return
        if (slotAt(target.index) != target) interrupt()
    }

    fun animate(scope: CoroutineScope, track: MessageStepTrack, destination: ScrollSlot,
        eligible: () -> Boolean, slotAt: (Int) -> ScrollSlot?, onSettled: () -> Unit,
    ) {
        fun ownsStep() = eligible() && anchor == destination && slotAt(destination.index) == destination
        if (job != null || anchor != destination) return
        val step = scope.launch(start = CoroutineStart.LAZY) {
            var landed = false
            try {
                if (ownsStep()) {
                    track.animateScrollToItem(destination.index)
                    landed = ownsStep()
                }
            } finally {
                if (job === coroutineContext[Job]) {
                    job = null
                    if (!landed) anchor = null
                    onSettled()
                }
            }
        }
        job = step
        step.start()
    }
}

/** Message steps address a live/archive occurrence. Bottom alone addresses the
 * physical tail (which may be a status row). Neither a button nor its callbacks
 * can launch a second writer or reuse an animation from a previous activation. */
internal fun ChatNavigationSteps.move(action: MessageNavigationAction, targets: MessageNavigationTargets,
    physicalEnd: Int, track: NavigationTrack, scope: CoroutineScope, position: ChatPosition,
    intent: ChatScrollIntent, serial: () -> Long?, enabled: () -> Boolean, slotAt: (Int) -> ScrollSlot?,
    cancelAnchors: () -> Unit, bottom: () -> Unit, reset: (String) -> Unit, note: () -> Unit,
) {
    if (!enabled() || !targets.enabled(action)) return
    val index = when (action) {
        MessageNavigationAction.TOP -> 0
        MessageNavigationAction.PREVIOUS -> targets.anchor - 1
        MessageNavigationAction.NEXT -> targets.anchor + 1
        MessageNavigationAction.BOTTOM -> physicalEnd
    }
    if (index < 0) return
    val toBottom = action == MessageNavigationAction.BOTTOM
    val destination = slotAt(if (toBottom) targets.lastMessageIndex else index) ?: return
    select(destination)
    cancelAnchors()
    position.interrupt(serial())
    intent.navigate(toBottom)
    if (toBottom) {
        bottom()
        track.requestScrollToItem(index, Int.MAX_VALUE / 4)
    } else {
        if (destination.live && destination.assistant) reset(destination.key)
        if (action == MessageNavigationAction.TOP) {
            track.requestScrollToItem(index)
        } else {
            val origin = intent.origin(serial())
            animate(scope, track, destination,
                eligible = { enabled() && origin.matches(intent, serial()) }, slotAt = slotAt, onSettled = note)
        }
    }
    note()
}
