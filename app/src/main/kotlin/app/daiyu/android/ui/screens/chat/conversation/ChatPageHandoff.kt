package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.withFrameNanos
import app.daiyu.android.diagnostics.ReplayFrameProbe

/** A visit owns the captures of one binding, not a composable lambda slot. Compose can
 * update a slot's captures in place when its caller changes owners. A SAM object is
 * an ordinary value: replacing the requested renderer cannot retarget the front one. */
internal fun interface ChatPageContent {
    @Composable operator fun invoke(presented: Boolean, report: (Boolean) -> Unit)
}

/** The sole write port for the requested body. A visit is never recycled for another owner. */
internal class ChatPageVisit(val owner: Any?) {
    private val content = mutableStateOf<ChatPageContent?>(null, referentialEqualityPolicy())
    val body: ChatPageContent get() = checkNotNull(content.value)
    var applied: ChatLayoutReceipt? = null

    fun publish(next: ChatPageContent, retained: Boolean) {
        ReplayFrameProbe.sink?.let { probe ->
            probe.source(ReplayFrameProbe.Source.VISIT_CONTENT, content)
            if (retained) ReplayFrameProbe.point(ReplayFrameProbe.Work.VISIT_RETAINED)
            val previous = Snapshot.withoutReadObservation { content.value }
            val kind = ReplayFrameProbe.binding(retained, previous === next)
            val at = System.nanoTime()
            probe.sample(kind, at, at)
            probe.rebinds.publish(at, this, previous, next, kind)
        }
        // Same Compose snapshot as the reader. An abandoned composition publishes nothing.
        content.value = next
    }
}

/** The list and layout have independent write ports. No screen data or visit is captured
 * by the report function: a late event can only mutate its own obsolete receipt. */
internal class ChatLayoutReceipt(val epoch: Any) {
    var ready by ReplayFrameProbe.tag(ReplayFrameProbe.Source.PAGE, mutableStateOf(false))
        private set
    var placed by ReplayFrameProbe.tag(ReplayFrameProbe.Source.PAGE, mutableStateOf(false))
        private set
    val report: (Boolean) -> Unit = { ready = it }
    fun placedAt(width: Int, height: Int) { placed = width > 0 && height > 0 }
    val complete get() = ready && placed
}

/** Host approval is still published by composition, never inferred by the list. Only the
 * draw reads it: a ready/placed edge on a retained page must not recompose the message
 * list. A replaced receipt, request or revoked route cannot retarget a previous reader. */
@Composable
internal fun rememberChatDrawLanding(receipt: ChatLayoutReceipt, landing: ChatPageLanding?): State<ChatPageLanding?>? {
    if (landing == null) return null
    val approved = remember(receipt, landing) { mutableStateOf<ChatPageLanding?>(null) }
    DisposableEffect(approved) { onDispose { approved.value = null } }
    approved.value = if (receipt.complete) landing else null
    return approved
}

internal data class ChatHandoff(
    val front: ChatPageVisit?, val wanted: ChatPageVisit, val receipt: ChatLayoutReceipt,
    val direct: Boolean, val retained: Boolean,
)

/**
 * At most two visits: committed and requested. A retained return keeps the visit, not
 * evidence from its previous activation. A candidate needs its own current publication
 * placed and ready. The body, speech controls and image callbacks are not inputs.
 */
@Composable
internal fun rememberChatHandoff(
    owner: Any?, window: ChatPageWindow?, completeSidebarWindow: Boolean,
    visible: Boolean, resumed: State<Boolean>,
): ChatHandoff {
    var committed by remember { mutableStateOf<ChatPageVisit?>(null) }
    val retained = committed
    val wanted = remember(owner) { retained?.takeIf { it.owner == owner } ?: ChatPageVisit(owner) }
    val staying = retained === wanted
    // Committed pages observe lifecycle at draw time. Pending pages must also retire
    // their admission across a pause even when their owner and request are unchanged.
    val accepting = visible && (staying || resumed.value)
    val epoch = remember(wanted, window?.request, accepting) { Any() }
    // Updates of an already committed page are not new transitions. While waiting,
    // replacing a provisional window invalidates BOTH signals, even if rows compare equal.
    val receipt = wanted.applied?.takeIf { staying && it.epoch === epoch }
        ?: remember(epoch, window) { ChatLayoutReceipt(epoch) }
    val eligible = !staying && accepting && receipt.complete &&
        ChatPageHostProbe.observer?.allowReady?.invoke(owner) != false
    val direct = eligible && retained != null && completeSidebarWindow &&
        ChatPageHostProbe.observer?.waitForFrame?.invoke(owner) != true
    // A frame waiter may finish just before a new request is composed. It can only
    // mark its own turn, never change the foreground. Both paths commit on apply.
    val promote = if (eligible && !direct) {
        var passed by remember(receipt) { mutableStateOf(false) }
        LaunchedEffect(receipt) { withFrameNanos { passed = true } }
        passed
    } else direct
    val front = if (promote) wanted else retained
    SideEffect {
        wanted.applied = receipt
        if (promote) committed = wanted
    }
    return ChatHandoff(front, wanted, receipt, direct, staying)
}
