package app.daiyu.android.context

import app.daiyu.android.diagnostics.SummaryTrace
import app.daiyu.android.domain.Message
import app.daiyu.android.domain.ModelDeliveryRejectedException
import app.daiyu.android.domain.ModelPreparationChangedException
import app.daiyu.android.domain.ModelRequestException
import app.daiyu.android.domain.PersistenceException
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicReference

/** Cancellation and ownership/storage failures are never provider selection failures. */
internal fun Exception.checkSummaryFailure() {
    if (Thread.currentThread().isInterrupted) throw this
    var failure: Throwable? = this
    // A transport may wrap a cancellation or a rejected host callback.
    for (depth in 0..15) {
        val cause = failure ?: return
        if (cause is CancellationException || cause is InterruptedException || cause is PersistenceException ||
            cause is app.daiyu.android.model.generation.GenerationCancelledException ||
            cause is ModelDeliveryRejectedException || cause is ModelPreparationChangedException ||
            cause is android.os.OperationCanceledException || cause is android.database.sqlite.SQLiteException ||
            cause is CompressionSettingsWriteUnconfirmed) throw this
        failure = cause.cause
    }
    if (failure != null) throw this
}

/** One fence shared by the model's shards. A peer may fail while the batch is draining. */
internal class SummaryFallback(val next: (BoundSummaryUsagePort?) -> BoundSummaryModel) {
    private val blocked = AtomicReference<Throwable?>(null)
    fun check() { blocked.get()?.let { throw it } }
    fun <T> accounting(block: () -> T): T {
        check()
        try { return block() } catch (failure: Throwable) {
            blocked.compareAndSet(null, failure)
            throw failure
        }
    }
}

/** Resolve only as far as necessary. A failed local lookup never claims a request identity. */
internal fun <T> resolveSummaryQueue(items: List<T>, usage: BoundSummaryUsagePort?, checkCurrent: () -> Unit,
    resolve: (T, BoundSummaryUsagePort?) -> BoundSummaryModel): BoundSummaryModel {
    fun from(start: Int, port: BoundSummaryUsagePort?): BoundSummaryModel {
        for (index in start..items.lastIndex) {
            checkCurrent()
            val fallback = if (index == items.lastIndex) null else SummaryFallback { next ->
                check(port == null || next != null) { "摘要回退需要独立用量准入" }
                from(index + 1, next)
            }
            val model = try { resolve(items[index], if (fallback == null) port else port?.guarded(fallback)) }
            catch (failure: Exception) {
                failure.checkSummaryFailure()
                fallback?.check() ?: throw failure
                continue
            }
            checkCurrent()
            if (fallback == null) return model.copy().also {
                it.rebind = model.rebind
                it.queuePosition = index + 1
            }
            // Do not mutate a resolver's cached model. Every shard retains this same failure fence.
            fun bind(source: BoundSummaryModel): BoundSummaryModel = source.copy().also { bound ->
                bound.queuePosition = index + 1
                bound.fallback = fallback
                bound.rebind = source.rebind?.let { rebind ->
                    { fresh: BoundSummaryUsagePort -> bind(rebind(fresh.guarded(fallback))) }
                }
            }
            return bind(model)
        }
        error("压缩模型队列为空")
    }
    return from(0, usage)
}

/** Marks only failures inside the provider request/response boundary, not archive or commit errors. */
internal class SummaryResponseFailure(cause: Exception) : RuntimeException(cause)

/** Change models only after draining all workers. Reuse validated text, never an old request.
 * The caller owns history validation, reduction, publication and accounting finalization exactly once. */
internal class OrderedSummary(
    private var model: BoundSummaryModel,
    private val checkCurrent: () -> Unit,
    private val nextUsage: (() -> BoundSummaryUsagePort)?,
    private val onModel: (BoundSummaryModel) -> Unit = {},
    private val automatic: Boolean? = null,
    private val create: (BoundSummaryModel, (() -> BoundSummaryModel)?) -> ContextSummarizer,
) : ContextSummarizer {
    override val displayIdentity get() = model.displayIdentity

    override fun summarize(input: CompressionInput): String {
        val recovery = if (model.fallback != null && nextUsage != null) SummaryRecovery() else null
        var switches = 0
        while (true) {
            checkCurrent()
            input.traceBatch?.selection = SummaryTrace.Selection(automatic, model.queuePosition, switches,
                model.outputPolicy?.diagnosticRoute ?: SummaryTrace.Route.UNKNOWN)
            val current = recovery?.bind(model) ?: model
            val next = nextUsage?.let { usage -> current.rebind?.let { rebind ->
                { current.fallback?.accounting { rebind(usage()) } ?: rebind(usage()) }
            } }
            val summarizer = create(current, next)
            try {
                val result = summarizer.summarize(input)
                current.fallback?.check()
                checkCurrent()
                return result
            } catch (failure: Exception) {
                val fallback = current.fallback ?: throw failure
                fallback.check()
                failure.checkSummaryFailure()
                if (failure !is ModelRequestException && failure !is SummaryResponseFailure &&
                    failure !is SummaryCapacityFailure) throw failure
                checkCurrent()
                model = fallback.next(nextUsage?.invoke())
                checkCurrent()
                switches++
                onModel(model)
            }
        }
    }
}

/** The frozen prefix is the same on retry. Never publish another tool archive for the same row. */
internal fun summaryArchiveOnce(archive: ((Message, ContextPreparationCancellation) -> String)?):
    ((Message, ContextPreparationCancellation) -> String)? {
    if (archive == null) return null
    val ids = mutableMapOf<Message, String>()
    return { row, cancellation ->
        cancellation.check()
        ids.getOrPut(row) { archive(row, cancellation) }
    }
}
