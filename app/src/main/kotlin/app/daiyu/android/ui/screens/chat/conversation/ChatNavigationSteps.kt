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
