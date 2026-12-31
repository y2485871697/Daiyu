package app.daiyu.android.domain.delegation

import app.daiyu.android.domain.*
import app.daiyu.android.domain.runtime.ReconnectPolicy
import app.daiyu.android.domain.runtime.TransportReconnectBudget

/** Carry only the selected route's policy. No authority to dispatch another task or open a session. */
class ChildRecoveryPort(delegate: ModelPort, val policy: ReconnectPolicy) : ModelPort by delegate

/** ChatRunner owns continuation, attempt fencing, budget and backoff. This adapter keeps the
 * original transport and the child's pause/configuration/queue checks on every attempt. */
internal abstract class ChildRecoverySession(
    port: ModelPort, private val delegateSession: ModelSession, private val pause: ChildTaskPauseControl,
) : RequestRebindingModelSession, RequestRetryModelSession {
    val policy = (port as? ChildRecoveryPort)?.policy ?: ReconnectPolicy()
    protected val automatic = policy.budgetFactory != null || policy.maxAttempts > 0
    private var prepared = false
    private var revision = 0L
    protected var rejectedEvent = false
    override fun needsRebind() = false
    override val canResume: Boolean get() = automatic && !rejectedEvent &&
        delegateSession !is CheckpointedResumableModelSession && (delegateSession as? ResumableModelSession)?.canResume == true
    override val retriesCurrentRequest: Boolean get() = (delegateSession as? RequestRetryModelSession)?.retriesCurrentRequest == true
    override fun prepareContinuation(continuation: RequestContinuation) {
        check(canResume && retriesCurrentRequest)
        (delegateSession as RequestRetryModelSession).prepareContinuation(continuation)
        prepared = true
    }
    override fun disconnectTransport() { (delegateSession as? RequestRetryModelSession)?.disconnectTransport() }
    fun boundary(budget: TransportReconnectBudget?) {
        if (pause.snapshot() == ChildTaskPauseState.ACTIVE) return
        budget?.setPaused(true, ++revision)
        try { check(pause.awaitBoundary()) } finally { budget?.setPaused(false, ++revision) }
    }
    open fun waiting(attempt: Int, delay: Long) {}
    final override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
        prepared = false
        rejectedEvent = false
        read(outputs, sink, false)
    }
    final override fun resume(sink: (ModelEvent) -> Unit) {
        check(canResume && retriesCurrentRequest == prepared)
        prepared = false
        read(emptyList(), sink, true)
    }
    abstract fun read(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit, recovering: Boolean)
}

internal fun ModelRequestException.confirmedChildFailure() = !transportInterrupted && !hasUnconfirmedTerminalTools &&
    failure in setOf(ModelFailure.AUTHENTICATION, ModelFailure.PERMISSION, ModelFailure.ENDPOINT,
        ModelFailure.REDIRECT, ModelFailure.RATE_LIMIT, ModelFailure.SERVER, ModelFailure.CONFIGURATION,
        ModelFailure.REQUEST, ModelFailure.CONTEXT_LIMIT)

internal const val CHILD_OUTPUT_LIMIT = "子任务输出超过 64 KiB，结果不完整"
internal const val CHILD_EMPTY = "子任务未返回有效正文"
