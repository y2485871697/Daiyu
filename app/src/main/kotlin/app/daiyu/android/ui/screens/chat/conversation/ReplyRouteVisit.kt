package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.daiyu.android.domain.RunStatus
import java.lang.ref.WeakReference

/** A route can return in the very same commit as a matched Activity stop. Only
 * a matched stop with an actual workflow to restore may request alignment. */
internal class ReplyReturnPlan(
    val route: Boolean,
    val activityRevision: Long?,
    val restore: ChatTurnUi.Assistant?,
) {
    val alignAfterRestore get() = activityRevision != null && restore != null
}

/** One presentation, not one route name. Planning has no writes: only an applied
 * visit may consume the cover or change the baseline. No list or screen is kept. */
internal class ReplyRouteVisit(initial: ChatTurnUi.Assistant?) {
    var snapshot = initial
        private set
    private var covered = false
    private var applied: WeakReference<ChatTurnUi.Assistant>? = null

    fun cover() { covered = true }

    fun applied(reply: ChatTurnUi.Assistant?) {
        if (reply == null) applied = null
        else if (applied?.get() !== reply) applied = WeakReference(reply)
    }

    fun resumeInPlace(reply: ChatTurnUi.Assistant?, activityReturn: Boolean): Boolean =
        !activityReturn && covered && reply != null && applied?.get() === reply &&
            reply.isStreaming && reply.status == RunStatus.RUNNING && !reply.stopRequested &&
            !reply.workflowPrefixSealed && !reply.cleanupUnconfirmed && reply.reconnectSource == null

    fun plan(ready: Boolean, bound: Boolean, phase: ComposerPhase, reply: ChatTurnUi.Assistant?,
        control: ReplyPresentationControl, activity: ReplyReturn?,
    ): ReplyReturnPlan? {
        if (!ready || !covered && activity == null) return null
        // A cover alone must not promote the unpainted suffix of the same publication.
        val same = covered && bound && phase == ComposerPhase.RUNNING && !control.pauseRequested &&
            !control.stopped && !control.finished && resumeInPlace(reply, activity != null)
        // The Activity has already checked the ticket owner and revision. A foreground
        // failure without a matching ticket must drain normally; never skip its reveal.
        val failedOnStop = activity != null && phase == ComposerPhase.IDLE &&
            reply?.status == RunStatus.FAILED && !reply.isStreaming
        val restore = if (same) null else (activity?.snapshot ?: reply)?.takeIf {
            bound && reply != null && it.status == reply.status &&
                (failedOnStop || phase == ComposerPhase.RUNNING && it.status == RunStatus.RUNNING) &&
                !it.stopRequested && !it.reasoningStopped && !control.pauseRequested &&
                !reply.stopRequested && !reply.reasoningStopped && !control.stopped &&
                !control.finished && it.hasSourceSteps()
        }
        return ReplyReturnPlan(covered, activity?.revision, restore)
    }

    fun commit(plan: ReplyReturnPlan) {
        if (plan.restore != null) snapshot = plan.restore
        covered = false
    }
}

// Keep lifecycle reads in the caller's restart scope. The screen remains responsible
// for authorizing a page; the visit never grants input or declares a draw complete.
@Composable
internal fun ReplyRouteVisit.bindReturn(
    state: ChatScreenState, reply: ChatTurnUi.Assistant?, control: ReplyPresentationControl,
    activity: ChatActivityReturns?, ready: Boolean, routeActive: Boolean, ownsInput: Boolean,
    hasPresentedPage: () -> Boolean,
): ReplyReturnPlan? {
    val phase = state.composer.phase
    val noPreview = state.submissionPreview == null
    val bound = noPreview && state.conversationKey != null
    val ticket = if (activity != null) activity.bind(state, reply, ready)
        else if (routeActive && ownsInput && phase == ComposerPhase.RUNNING && reply != null && bound)
            returnedFromStop(this, reply.ownerMessageId, ready) else null
    val result = plan(ready, bound, phase, reply, control, ticket)
    SideEffect {
        if (result != null) commit(result)
        else if (!routeActive && !ownsInput && hasPresentedPage()) cover()
        if (ready) applied(reply?.takeIf {
            phase == ComposerPhase.RUNNING && noPreview && !control.pauseRequested && !control.stopped && !control.finished
        })
    }
    return result
}

// Standalone hosts publish directly in composition. The production Activity owns
// its stop and post-refresh snapshot independently of the measured child's lifecycle.
@Composable
private fun returnedFromStop(visit: ReplyRouteVisit, owner: String, ready: Boolean): ReplyReturn? {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var pending by remember(lifecycle, visit, owner) { mutableStateOf<ReplyReturn?>(null) }
    DisposableEffect(lifecycle, visit, owner) {
        var stopped = false
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_STOP -> {
                    stopped = true
                    pending = null
                }
                Lifecycle.Event.ON_RESUME -> if (stopped) {
                    stopped = false
                    pending = ReplyReturn(0L, null)
                }
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    val entry = pending ?: return null
    if (!ready) return null
    SideEffect { if (pending === entry) pending = null }
    return entry
}
