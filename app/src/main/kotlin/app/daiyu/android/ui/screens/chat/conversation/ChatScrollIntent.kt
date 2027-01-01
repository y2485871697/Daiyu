package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import app.daiyu.android.diagnostics.synchronousTrace

/** One writer per list. No scroll handles, rows, coordinates or jobs. Separate state
 * cells keep a reader of the saved follow choice independent of gesture and return.
 * The caller still checks the exact physical target before delivering an event. */
internal class ChatScrollIntent(private val saved: MutableState<Boolean> = mutableStateOf(true)) {
    private val drag = mutableStateOf(false)
    private val touch = mutableStateOf(0L)
    private val pending = mutableStateOf(false)
    private val visit = mutableStateOf(0L)
    private val resumeGate = FollowResumeGate()

    val following: State<Boolean> get() = saved
    val dragPending: State<Boolean> get() = drag
    val gesture: State<Long> get() = touch
    val returnPending: State<Boolean> get() = pending
    val epoch: State<Long> get() = visit

    // Geometry can remain pending for the entire time a reader is detached. It
    // cannot double as a one-shot signal when page and lifecycle resume in either order.
    private fun updateGate(ready: Boolean) {
        if (resumeGate.open(ready)) visit.value++
    }

    fun pageChanged(active: Boolean, resumed: Boolean) {
        updateGate(active && resumed)
        if (!active) interrupt()
    }

    fun paused() {
        updateGate(false)
        interrupt()
    }

    fun resumed(active: Boolean) = updateGate(active)

    private fun interrupt() {
        pending.value = true
        drag.value = false
    }

    fun armReturn(handoff: FollowHandoff, layout: FollowLayout) {
        handoff.install(visit.value, layout)
        pending.value = true
    }

    fun finishReturn(current: FollowVisit) {
        if (!current.matches(visit.value, touch.value)) return
        current.finish()
        pending.value = false
    }

    fun press() {
        detach()
        touch.value++
    }

    fun navigate(toBottom: Boolean) {
        touch.value++
        drag.value = false
        saved.value = toBottom
        pending.value = toBottom
    }

    fun detach() {
        saved.value = false
        drag.value = false
    }

    fun resumeFollow() { saved.value = true }
    fun restoreAnchor() { saved.value = false }

    fun acceptSend() {
        saved.value = true
        drag.value = false
    }

    fun beginPlacement(request: ChatScrollRequest?) {
        if (request != null) saved.value = request.followBottom && request.messageId == null && request.listKey == null
        drag.value = false
    }

    // A fling keeps its drag until it settles. Never read the end on every
    // geometry change, and never infer a fresh follow choice from a passive layout.
    fun dragSample(resumed: Boolean, dragged: Boolean, scrolling: Boolean, atEnd: () -> Boolean): Boolean {
        if (!resumed) drag.value = false
        else if (dragged) {
            saved.value = false
            drag.value = true
        } else if (!scrolling && drag.value) {
            drag.value = false
            saved.value = atEnd()
            return true
        }
        return false
    }
}

@Composable
internal fun rememberChatScrollIntent(): ChatScrollIntent {
    // Only the user's follow intent survives recreation, never a press, fling or ticket.
    val saved = rememberSaveable { mutableStateOf(true) }
    return remember(saved) { ChatScrollIntent(saved) }
}

@Composable
internal fun ChatScrollIntent.bindLifecycle(lifecycle: Lifecycle, page: State<Boolean>): State<Boolean> {
    val resumedState = remember(lifecycle) { mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) }
    var scrollResumed by resumedState
    DisposableEffect(lifecycle, this) {
        val observer = LifecycleEventObserver { _, event ->
            synchronousTrace("daiyu.chat.restore-lifecycle") {
                when (event) {
                    Lifecycle.Event.ON_PAUSE -> {
                        scrollResumed = false
                        paused()
                    }
                    Lifecycle.Event.ON_RESUME -> {
                        scrollResumed = true
                        resumed(page.value)
                    }
                    else -> Unit
                }
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    DisposableEffect(page.value, lifecycle, this) {
        pageChanged(page.value, scrollResumed)
        onDispose { }
    }
    return resumedState
}
