package app.daiyu.android.context

import app.daiyu.android.domain.*
import java.util.concurrent.atomic.AtomicReferenceArray

/** Only interrupted summary streams and explicit admission refusals can reconnect.
 * Local closes, completed responses, quota exhaustion and other SSE errors cannot. */
internal fun ModelRequestException.reconnectableSummary(): Boolean {
    val d = diagnostic ?: return false
    val t = d.transport ?: return false
    if (t.requestKind != ModelRequestKind.POST || t.localDisconnectRequested || t.completionReceived ||
        d.providerCode == ProviderErrorCode.INSUFFICIENT_QUOTA || d.providerDetail?.type == "daiyu_pool_error") return false
    // Some gateways open SSE before admitting the POST. Only the exact queue code on
    // the first frame counts; never retry based on prose, a generic 5xx or a later frame.
    if (t.phase == ModelTransportPhase.DECODING) {
        return t.cause == ModelTransportCause.PROVIDER_REJECTION && t.responseHeadersSeen &&
            t.sseFrames == 1L && !t.partialFrame && !t.eofSeen && d.httpStatus == null &&
            (failure == ModelFailure.SERVER || failure == ModelFailure.RATE_LIMIT) &&
            d.providerDetail?.code == "local_queue_timeout"
    }
    if (t.phase == ModelTransportPhase.WAITING_HEADERS && t.sseFrames == 0L && t.cause == ModelTransportCause.HTTP) {
        return (failure == ModelFailure.RATE_LIMIT && d.httpStatus == 429) ||
            (failure == ModelFailure.SERVER && (d.httpStatus ?: 0) in 502..504)
    }
    return failure == ModelFailure.NETWORK && d.httpStatus == null && d.providerCode == null && t.responseHeadersSeen &&
        t.phase == ModelTransportPhase.READING_STREAM && when (t.cause) {
            ModelTransportCause.PREMATURE_EOF, ModelTransportCause.PARTIAL_SSE_FRAME,
            ModelTransportCause.SOCKET, ModelTransportCause.IO -> true
            else -> false
        }
}

/** Owned by one OrderedSummary.summarize invocation and its frozen prefix. No transport,
 * usage port, protocol item or partial provider response crosses a model boundary. */
internal class SummaryRecovery {
    private var checkpointFormat: Boolean? = null
    private var pending: Parts? = null
    var previous: List<String>? = null
        private set
    var layer = 0
        private set
    val hasProgress get() = previous != null || pending?.hasResults == true

    // Only the coordinator changes plans, after all workers on the previous model drained.
    fun bind(model: BoundSummaryModel): BoundSummaryModel {
        if (checkpointFormat != model.requireCheckpointFormat) {
            previous = null
            pending = null
            layer = 0
            checkpointFormat = model.requireCheckpointFormat
        }
        return model.copy().also {
            it.fallback = model.fallback
            it.rebind = model.rebind
            it.recovery = this
        }
    }

    /** Keep the exact old boundaries, even on a larger fallback model. A smaller model
     * need only fit outstanding requests; otherwise replan from the last complete layer. */
    fun reusable(fits: (Int, Int, String) -> Boolean): List<String>? {
        val parts = pending ?: return null
        return parts.bodies.takeIf { bodies -> parts.hasResults && bodies.indices.all { i ->
            parts.results[i] != null || fits(i, bodies.size, bodies[i])
        } }
    }

    fun parts(bodies: List<String>): Parts = pending?.takeIf { it.bodies === bodies }
        ?: Parts(bodies).also { pending = it }

    fun advance(summaries: List<String>) {
        previous = summaries
        pending = null // release the source chunks as soon as the layer is complete
        layer++
    }

    class Parts(val bodies: List<String>) {
        val results = AtomicReferenceArray<String>(bodies.size)
        val hasResults get() = bodies.indices.any { results[it] != null }
    }
}
