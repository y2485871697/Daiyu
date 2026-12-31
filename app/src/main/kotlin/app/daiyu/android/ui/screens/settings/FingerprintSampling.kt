package app.daiyu.android.ui.screens.settings

import app.daiyu.android.delegation.ReasoningEffort
import app.daiyu.android.domain.ModelEvent
import app.daiyu.android.domain.ModelFailure
import app.daiyu.android.domain.ModelRequestException
import app.daiyu.android.domain.ModelSession
import app.daiyu.android.model.openFingerprintSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal data class FingerprintReply(val text: String, val inputTokens: Long?) {
    override fun toString() = "FingerprintReply(text=<redacted>, inputTokens=$inputTokens)"
}

internal fun fingerprintEfforts(choice: SettingsModelChoice?): List<ReasoningEffort> =
    ReasoningEffort.textChoices(choice?.selection?.record?.id.orEmpty())

internal suspend fun sampleFingerprint(
    source: SettingsModelSource,
    choice: SettingsModelChoice,
    effort: ReasoningEffort,
    prompt: String,
    probe: Boolean,
): FingerprintReply = withContext(Dispatchers.IO) {
    try {
        withTimeoutOrNull(600_000L) {
            val session = source.withModel(choice) { openFingerprintSession(it, effort, prompt) }
            // Never hold the provider registry or catalog lock over network I/O.
            try {
                session.sampleOnce(probe)
            } finally {
                session.cancel()
            }
        } ?: throw ModelRequestException(ModelFailure.TIMEOUT)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        ensureActive()
        // Do not propagate provider diagnostics, response bodies or configuration details.
        throw ModelRequestException((failure as? ModelRequestException)?.failure ?: ModelFailure.CONFIGURATION)
    }
}

private suspend fun ModelSession.sampleOnce(probe: Boolean): FingerprintReply =
    suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { cancel() }
        continuation.resumeWith(runCatching {
            continuation.context.ensureActive()
            val parts = linkedMapOf<String, StringBuilder>()
            var inputTokens: Long? = null
            // Usage may follow the last text event. A probe needs the terminal receipt, not an estimate.
            next(emptyList()) { event ->
                continuation.context.ensureActive()
                when (event) {
                    is ModelEvent.Usage -> inputTokens = event.inputTokens
                    is ModelEvent.TextDelta -> if (!probe) parts.getOrPut(event.itemId) { StringBuilder() }.append(event.text)
                    is ModelEvent.TextFinal -> if (!probe) parts[event.itemId] = StringBuilder(event.text)
                    is ModelEvent.ToolReady, is ModelEvent.NativeSearch -> throw ModelRequestException(ModelFailure.PROTOCOL)
                    else -> Unit
                }
            }
            FingerprintReply(parts.values.joinToString(""), inputTokens)
        })
    }
