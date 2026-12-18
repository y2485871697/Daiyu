package app.daiyu.android.title

import app.daiyu.android.domain.*
import app.daiyu.android.domain.runtime.RequestCheckpoint
import app.daiyu.android.domain.runtime.RequestOperation
import app.daiyu.android.model.ModelFactory
import app.daiyu.android.model.ProviderProtocol
import app.daiyu.android.model.ProviderRequestOptions
import app.daiyu.android.model.ProviderSnapshot
import app.daiyu.android.model.usage.UsageRecorder
import java.util.Timer
import java.util.TimerTask
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

enum class TitleOutcome {
    SAVED, DISABLED, BINDING_UNAVAILABLE, STALE, INELIGIBLE,
    INVALID_INPUT, MODEL_FAILED, INVALID_TITLE, OWNER_REVOKED, ALREADY_STARTED,
}

internal class TitleAttempt(val binding: TitleModelBinding?, val provider: ProviderSnapshot) {
    val request = RequestCheckpoint("title:${UUID.randomUUID()}", UUID.randomUUID().toString(),
        UUID.randomUUID().toString(), RequestOperation.NEXT)
}

class TitleJob internal constructor(
    internal val coordinatorIdentity: Any,
    internal val original: TitleRevision,
    internal val attempts: List<TitleAttempt>,
    internal val configurationRevision: String?,
    val parentRunId: RunId,
) {
    internal val binding get() = attempts.first().binding
    internal val provider get() = attempts.first().provider
    val requestId get() = attempts.first().request.requestId
    internal var started = false
    internal var revoked = false
    internal var session: ModelSession? = null
    val conversationId: ConversationId get() = original.conversationId
}

data class TitlePreparation(val outcome: TitleOutcome?, val job: TitleJob? = null)

/** Worker-only production coordinator, fixed to the preserved ConversationTitleModel algorithm.
 * Both preparation and generation follow the accepted-send commit; no assistant completion is required.
 * Only distinct, explicitly selected candidates may be attempted; never replay a paid request. */
class TitleModelCoordinator internal constructor(
    private val settings: TitleModelSettingsStore,
    private val commits: SqliteTitleCommitAdapter,
    private val createModel: (ProviderSnapshot) -> ModelPort,
) : AutoCloseable {
    constructor(settings: TitleModelSettingsStore, commits: SqliteTitleCommitAdapter) :
        this(settings, commits, { frozen ->
            ModelFactory.create(requestSnapshot(frozen), ConversationTitleModel.INSTRUCTIONS)
        })

    private val gate = settings.admissionGate
    private val identity = Any()
    private var closed = false
    private val jobs = mutableSetOf<TitleJob>()
    init {
        settings.observeRevocation(identity) {
            // Called under the shared settings/admission monitor, never cancel a transport here.
            jobs.forEach { it.revoked = true }
            jobs.mapNotNull { it.session }.also { jobs.clear() }
        }
    }

    fun prepare(conversationId: ConversationId, parentRunId: RunId,
        currentProvider: ProviderSnapshot? = null): TitlePreparation = synchronized(gate) {
        if (closed) return@synchronized TitlePreparation(TitleOutcome.OWNER_REVOKED)
        val config = try { settings.snapshot() } catch (_: Exception) {
            return@synchronized TitlePreparation(TitleOutcome.BINDING_UNAVAILABLE)
        }
        if (!config.automatic) return@synchronized TitlePreparation(TitleOutcome.DISABLED)
        if (!config.enabled && currentProvider == null) return@synchronized TitlePreparation(TitleOutcome.BINDING_UNAVAILABLE)
        val original = commits.capture(conversationId) ?: return@synchronized TitlePreparation(TitleOutcome.STALE)
        // Host eligibility, not a replacement title heuristic: only the admitted first run and
        // the unchanged ConversationDatabase initial title may be automatically named.
        if (original.titleTouched || original.originalTitle != "新会话" || original.firstRunId != parentRunId.value)
            return@synchronized TitlePreparation(TitleOutcome.INELIGIBLE)
        // Freeze once. A missing directory target cannot authorize a different provider,
        // nor can a subsequently repaired/replaced target join an already admitted job.
        val attempts = if (!config.enabled) listOf(TitleAttempt(null, checkNotNull(currentProvider)))
        else settings.freezeQueue(config.revision)
        if (attempts.isEmpty()) return@synchronized TitlePreparation(TitleOutcome.BINDING_UNAVAILABLE)
        val job = TitleJob(identity, original, attempts, config.revision, parentRunId)
        jobs.add(job)
        TitlePreparation(null, job)
    }

    fun generate(job: TitleJob, committedUser: Message): TitleOutcome {
        synchronized(gate) {
            if (closed || job.coordinatorIdentity !== identity || job.revoked) return TitleOutcome.OWNER_REVOKED
            if (job.started) return TitleOutcome.ALREADY_STARTED
            job.started = true
        }
        try {
            if (committedUser.conversationId != job.conversationId || committedUser.runId != job.parentRunId ||
                committedUser.status != RunStatus.COMPLETED || committedUser.role != Message.USER_ROLE ||
                committedUser.id.value != job.original.firstMessageId)
                return TitleOutcome.INVALID_INPUT
            val question = commits.firstQuestion(job.original) ?: return TitleOutcome.STALE
            if (question.isBlank()) return TitleOutcome.INVALID_INPUT
            val request = ConversationTitleModel.request(question, job.conversationId, job.parentRunId)
            var outcome = TitleOutcome.BINDING_UNAVAILABLE
            for ((index, attempt) in job.attempts.withIndex()) {
                // firstQuestion already checked the first attempt's revision.
                if (index > 0 && !commits.isCurrent(job.original)) return TitleOutcome.STALE
                synchronized(gate) {
                    if (cancelled(job)) return TitleOutcome.OWNER_REVOKED
                    settings.whileCurrent(attempt.binding, attempt.provider, job.configurationRevision) {}
                }
                outcome = runAttempt(job, attempt, request)
                if (outcome != TitleOutcome.MODEL_FAILED && outcome != TitleOutcome.INVALID_TITLE) return outcome
            }
            return outcome
        } catch (_: TitleModelUnavailableException) {
            return TitleOutcome.BINDING_UNAVAILABLE
        } finally {
            synchronized(gate) { jobs.remove(job) }
        }
    }

    private fun cancelled(job: TitleJob) = closed || job.revoked || Thread.currentThread().isInterrupted

    /** Only factory/transport failures and unusable answers allow failover. Admission,
     * usage and commit failures are terminal, even if SQLite's exit was uncertain. */
    private fun runAttempt(job: TitleJob, attempt: TitleAttempt, request: List<Message>): TitleOutcome {
        val provider = attempt.provider
        val timedOut = AtomicBoolean(false)
        fun failed(failure: Exception): TitleOutcome {
            if (failure is TitleUsagePersistenceException) throw failure
            val cancellation = generateSequence<Throwable>(failure) { it.cause }.take(16).firstOrNull {
                if (it is PersistenceException || it is TitleUsagePersistenceException || it is android.database.sqlite.SQLiteException) throw it
                it is CancellationException || it is InterruptedException || it is android.os.OperationCanceledException ||
                    it is ModelDeliveryRejectedException || it is ModelPreparationChangedException ||
                    it is app.daiyu.android.model.generation.GenerationCancelledException
            }
            // The deadline cancels this session, not the worker. Native transports signal
            // cancel() with InterruptedException even when nobody interrupted the thread.
            val expired = timedOut.get()
            if (!expired && cancellation is InterruptedException) Thread.currentThread().interrupt()
            return synchronized(gate) {
                // Never clear a real interrupt or continue after revocation, even at the deadline.
                if (cancelled(job) || (!expired && cancellation != null))
                    TitleOutcome.OWNER_REVOKED else TitleOutcome.MODEL_FAILED
            }
        }
        // Factory, open, next and cancel must never run under the admission monitor.
        val session = try {
            UsageRecorder.wrap(createModel(provider), provider, job.conversationId.value)
                .open(request, emptyList<ToolDefinition>())
        } catch (failure: Exception) { return failed(failure) }
        var deadline: Timer? = null
        var admitted = false
        var saved = false
        var reported: ModelEvent.Usage? = null
        var usageFailure: Exception? = null
        fun receipt() = ParentTitleUsage(attempt.request.requestId, job.conversationId, job.parentRunId,
            reported, attempt.request)
        try {
            synchronized(gate) {
                if (cancelled(job)) return TitleOutcome.OWNER_REVOKED
                settings.whileCurrent(attempt.binding, provider, job.configurationRevision) { job.session = session }
            }
            if (!commits.beginIfCurrent(job.original, receipt())) return TitleOutcome.STALE
            admitted = true
            synchronized(gate) {
                if (cancelled(job)) return TitleOutcome.OWNER_REVOKED
                settings.whileCurrent(attempt.binding, provider, job.configurationRevision) {}
            }
            deadline = Timer("title-model-deadline", true).also { timer ->
                timer.schedule(object : TimerTask() {
                    override fun run() {
                        synchronized(gate) {
                            if (job.session !== session) return
                            timedOut.set(true)
                        }
                        try { session.cancel() } catch (_: Exception) { }
                    }
                }, ConversationTitleModel.TIMEOUT_MS)
            }
            val finals = linkedMapOf<String, String>()
            try {
                session.next(emptyList()) { event ->
                    // Preserve the last actual usage even on cancellation/deadline.
                    if (event is ModelEvent.Usage) {
                        reported = event
                        try { commits.observeRequestUsage(receipt()) }
                        catch (failure: Exception) { usageFailure = failure; throw failure }
                    }
                    synchronized(gate) { check(!cancelled(job) && !timedOut.get()) }
                    when (event) {
                        is ModelEvent.TextFinal -> {
                            finals[event.itemId] = event.text
                            require(finals.size <= 32 && finals.values.sumOf { it.length.toLong() } <= ConversationTitleModel.OUTPUT_LIMIT)
                        }
                        is ModelEvent.ToolReady, is ModelEvent.NativeSearch -> error("标题模型不能调用工具")
                        else -> Unit
                    }
                }
            } catch (failure: Exception) {
                usageFailure?.let { throw it }
                return failed(failure)
            }
            usageFailure?.let { throw it }
            return synchronized(gate) {
                if (cancelled(job)) return@synchronized TitleOutcome.OWNER_REVOKED
                if (timedOut.get()) return@synchronized TitleOutcome.MODEL_FAILED
                val title = try { ConversationTitleModel.normalize(finals.values.joinToString("")) }
                    catch (_: IllegalArgumentException) { return@synchronized TitleOutcome.INVALID_TITLE }
                settings.whileCurrent(attempt.binding, provider, job.configurationRevision) {
                    saved = commits.commit(job.original, title, receipt())
                    if (saved) TitleOutcome.SAVED else TitleOutcome.STALE
                }
            }
        } catch (failure: TitleUsagePersistenceException) {
            usageFailure = failure
            throw failure
        } finally {
            deadline?.cancel()
            synchronized(gate) { job.session = null }
            try { session.cancel() } catch (_: Exception) { }
            if (admitted && !saved && usageFailure == null) commits.recordRequestUsage(receipt())
        }
    }

    fun revoke(job: TitleJob) {
        val session = synchronized(gate) {
            if (job.coordinatorIdentity !== identity) return
            job.revoked = true
            jobs.remove(job)
            job.session
        }
        try { session?.cancel() } catch (_: Exception) { }
    }

    override fun close() {
        val sessions = synchronized(gate) {
            closed = true
            settings.removeRevocation(identity)
            jobs.forEach { it.revoked = true }
            jobs.mapNotNull { it.session }.also { jobs.clear() }
        }
        sessions.forEach { try { it.cancel() } catch (_: Exception) { } }
    }

    companion object {
        /** Fixed transport budget only; no caller-supplied body can override model/tools/prompt. */
        internal fun requestSnapshot(provider: ProviderSnapshot): ProviderSnapshot {
            val limit = ConversationTitleModel.OUTPUT_LIMIT
            val body = when (provider.protocol) {
                ProviderProtocol.RESPONSES -> "{\"max_output_tokens\":$limit}"
                ProviderProtocol.MESSAGES -> "{\"max_tokens\":$limit}"
                ProviderProtocol.CHAT_COMPLETIONS -> "{\"max_completion_tokens\":$limit}"
                ProviderProtocol.GEMINI -> "{\"generationConfig\":{\"maxOutputTokens\":$limit}}"
                ProviderProtocol.UNKNOWN -> throw TitleModelUnavailableException()
            }
            return provider.asModelSettings().copy(
                model = app.daiyu.android.model.ReasoningRequestPolicy.requestModel(provider.model, provider.requestOptions),
                requestOptions = ProviderRequestOptions(
                    customBody = body, codex = provider.requestOptions.codex,
                    anthropicVersion = provider.requestOptions.anthropicVersion,
                    promptCacheRetention = provider.requestOptions.promptCacheRetention),
                batteryEnabled = false, deviceStatusEnabled = false).requestSnapshot()
        }
    }
}
