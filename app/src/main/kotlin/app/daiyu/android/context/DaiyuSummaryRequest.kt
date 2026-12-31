package app.daiyu.android.context

import app.daiyu.android.diagnostics.SummaryTrace
import app.daiyu.android.diagnostics.RuntimeDiagnostics
import app.daiyu.android.diagnostics.RuntimeDiagnostics.Stage
import app.daiyu.android.domain.*
import app.daiyu.android.model.ProviderProtocol
import app.daiyu.android.model.SummaryReasoningLevel
import java.util.concurrent.CancellationException

internal interface DaiyuSummaryOutputPolicy {
    val diagnosticRoute: SummaryTrace.Route get() = SummaryTrace.Route.UNKNOWN
    val protocol: ProviderProtocol? get() = null
    val initialOutputLimit: Int
    fun retryLimit(current: Int): Int?
    fun openSummary(history: List<Message>, tools: List<ToolDefinition>, systemPrompt: String?,
        deadline: SummaryRequestDeadline, reasoning: SummaryReasoningLevel,
        cancellation: ContextPreparationCancellation, outputLimit: Int, inputBytes: Long): ModelSession
}

/** Every transport attempt has its own admitted usage identity. A multi-shard operation
 * supplies a shared idle deadline and a bounded transport retry queue. */
internal class DaiyuSummaryRequest(
    private val bound: BoundSummaryModel,
    private val cancellation: ContextPreparationCancellation,
    private val initialDeadline: SummaryRequestDeadline,
    private val nextModel: (() -> BoundSummaryModel)?,
    private val batch: SummaryBatch? = null,
) {
    // A worker is lane-local; the sequential fallback rebinds its part on every checkpoint.
    var part: SummaryTrace.Part? = null
    var attempts = 0
        private set
    private var requests = 0

    fun startRequest(): SummaryRequestDeadline =
        if (requests++ == 0 || batch?.sharesDeadline == true) initialDeadline else bound.startDeadline()

    fun complete(history: List<Message>, inputBytes: Long, tools: List<ToolDefinition> = emptyList(),
        systemPrompt: String? = null, initialReasoning: Int = 0): String =
        complete(startRequest(), history, inputBytes, tools, systemPrompt, initialReasoning)

    fun complete(deadline: SummaryRequestDeadline, history: List<Message>, inputBytes: Long,
        tools: List<ToolDefinition> = emptyList(), systemPrompt: String? = null, initialReasoning: Int = 0): String {
        if (inputBytes !in 0..bound.inputLimitBytes) throw SummaryCapacityFailure("摘要输入超过字节上限")
        var reasoning = initialReasoning
        var increased = false
        var reconnects = 0
        val policy = bound.outputPolicy
        var outputLimit = policy?.initialOutputLimit ?: 0
        fun checkLive() { cancellation.check(); deadline.check() }
        while (true) {
            checkLive()
            val level = bound.reasoningLevels[reasoning]
            val probe = part?.let { SummaryTrace.Attempt(it, attempts + 1, inputBytes, batch?.sharesDeadline == true, level = level) }
            var requeue = false
            fun attempt(): String {
                probe?.admitted()
                val model = if (attempts++ == 0) bound else bound.replacement(nextModel)
                var session: ModelSession? = null
                var registration: AutoCloseable? = null
                try {
                    val opened = RuntimeDiagnostics.measure(Stage.SUMMARY_OPEN, revision = attempts.toLong(), size = reasoning.toLong()) {
                        model.outputPolicy?.openSummary(history, tools, systemPrompt, deadline, level,
                            cancellation, outputLimit, inputBytes) ?: if (systemPrompt == null)
                            model.transport.openWithoutTools(history, deadline, level, cancellation)
                        else model.transport.openReplay(history, tools, systemPrompt, deadline, level, cancellation)
                    }
                    session = opened
                    probe?.opened()
                    if (opened is SummaryTraceSession) opened.probe = probe
                    registration = cancellation.register { opened.cancel() }
                    val text = linkedMapOf<String, StringBuilder>()
                    RuntimeDiagnostics.measure(Stage.SUMMARY_SESSION, revision = attempts.toLong()) {
                        opened.next(emptyList()) { event ->
                            checkLive()
                            when (event) {
                                is ModelEvent.TextDelta -> text.getOrPut(event.itemId) { StringBuilder() }.append(event.text)
                                is ModelEvent.TextFinal -> text[event.itemId] = StringBuilder(event.text)
                                is ModelEvent.ToolReady -> error("摘要模型返回了工具调用")
                                else -> Unit
                            }
                        }
                    }
                    checkLive()
                    return text.values.joinToString("\n").trim().also { require(it.isNotBlank()) { "摘要为空；原文保留" } }
                } catch (failure: Exception) {
                    bound.fallback?.check()
                    failure.checkSummaryFailure()
                    if (failure is ModelRequestException) {
                        // Only a live, opened summary session can reconnect. The next loop
                        // discards partial text, closes the old session and claims a fresh port.
                        if (session != null && nextModel != null && batch != null && failure.reconnectableSummary()) {
                            val limit = when {
                                bound.fallback == null -> 2
                                failure.failure == ModelFailure.NETWORK -> 1
                                // Only the guest's whole-model admission signal gets the same
                                // reduced-width attempt as a first-frame queue refusal.
                                failure.diagnostic?.httpStatus == 429 &&
                                    failure.diagnostic?.providerDetail?.code == "daiyu_pool_busy" -> 1
                                // A first-frame queue refusal gets one reduced-width attempt before fallback.
                                failure.diagnostic?.transport?.phase == ModelTransportPhase.DECODING -> 1
                                else -> 0 // pre-stream HTTP rejection: prefer the next configured route
                            }
                            requeue = reconnects < limit && (failure.diagnostic?.retryAfterMillis ?: 0L) < deadline.remainingMillis()
                        }
                        throw failure
                    }
                    if (bound.fallback == null) throw failure
                    throw SummaryResponseFailure(failure)
                } finally {
                    registration?.close()
                    session?.let { runCatching { it.cancel() } }
                }
            }
            var outcome: Throwable? = null
            try {
                return if (batch == null) attempt() else batch.request(deadline, { requeue }, ::attempt)
            } catch (interrupted: InterruptedException) {
                outcome = interrupted
                Thread.currentThread().interrupt()
                throw CancellationException("摘要准备已取消").also { it.initCause(interrupted) }
            } catch (failure: ModelRequestException) {
                outcome = failure
                checkLive()
                bound.fallback?.check()
                if (requeue) {
                    reconnects++
                    continue
                }
                // nextModel re-admits this same frozen model. Only OrderedSummary can switch routes.
                if (nextModel == null) throw failure
                when {
                    failure.failure == ModelFailure.REQUEST && failure.diagnostic?.reasoningLevelRejected == true &&
                        reasoning < bound.reasoningLevels.lastIndex -> reasoning++
                    bound.fallback != null -> throw failure
                    failure.failure == ModelFailure.INCOMPLETE && failure.diagnostic?.confirmedOutputLimit == true && !increased -> {
                        outputLimit = policy?.retryLimit(outputLimit) ?: throw failure
                        increased = true
                    }
                    else -> throw failure
                }
            } catch (failure: Throwable) {
                outcome = failure
                throw failure
            } finally {
                probe?.finish(outcome, deadline.idleExpired)
            }
        }
    }
}
