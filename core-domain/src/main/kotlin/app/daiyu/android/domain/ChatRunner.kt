package app.daiyu.android.domain

import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.LockSupport
import app.daiyu.android.domain.runtime.*
import app.daiyu.android.domain.tools.DispatchOutcome
import app.daiyu.android.domain.tools.ToolDispatchResult
import app.daiyu.android.domain.tools.jsonQuote
import app.daiyu.android.domain.tools.BarrierOffer
import app.daiyu.android.domain.tools.ToolFailureStage
import app.daiyu.android.domain.tools.toolFailureCode
import app.daiyu.android.domain.tools.toolFailureDiagnostic
import app.daiyu.android.domain.tools.ExecutionReceipt
import app.daiyu.android.domain.tools.ReceiptBatchStart
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.coroutines.suspendCoroutine

sealed interface RunSlice {
    data class Completed(val message: Message) : RunSlice
    data class Suspended(val offer: BarrierOffer) : RunSlice
}

/** One owner thread applies events. Cancellation only signals and closes transport. */
class ChatRunner private constructor(private val model: ModelPort, private val store: ConversationStore,
    private val tool: BatteryTool, private val publish: (Message) -> Unit,
    private val options: RunnerOptions) {
    constructor(model: ModelPort, store: ConversationStore, tool: BatteryTool, publish: (Message) -> Unit) :
        this(model, store, tool, publish, RunnerOptions())
    constructor(model: ModelPort, store: ConversationStore, tool: BatteryTool, options: RunnerOptions,
        publish: (Message) -> Unit) : this(model, store, tool, publish, options)
    private inline fun <T> diagnostic(stage: RunDiagnosticStage, work: () -> T): T {
        val span = try { options.diagnostics?.begin(stage) } catch (_: Throwable) { null }
        var failure: Throwable? = null
        try { return work() }
        catch (caught: Throwable) { failure = caught; throw caught }
        finally { try { span?.end(failure) } catch (_: Throwable) { } }
    }

    private val stopped = AtomicBoolean(false)
    /** Control state only. No I/O, callbacks, cancellation, or waits may run under this lock. */
    private val terminalLock = Object()
    private val eventLock = Any()
    private val toolWaiters = java.util.concurrent.ConcurrentHashMap.newKeySet<Thread>()
    private val toolStarts = ToolStartControl { admit ->
        val thread = Thread.currentThread()
        toolWaiters.add(thread)
        try {
            var started = false
            while (!started) {
                val epoch = synchronized(terminalLock) {
                    if (stopped.get() || terminalReserved || terminal || thread.isInterrupted) return@ToolStartControl false
                    pauseEpoch.takeUnless { pauseRequested }
                }
                if (epoch == null) {
                    LockSupport.park(this)
                    continue
                }
                // Admission may block; recheck the pause epoch after it, outside all I/O.
                if (!admit()) return@ToolStartControl false
                started = synchronized(terminalLock) {
                    if (stopped.get() || terminalReserved || terminal || thread.isInterrupted) return@ToolStartControl false
                    !pauseRequested && epoch == pauseEpoch
                }
            }
            true
        } finally { toolWaiters.remove(thread) }
    }
    private fun wakeToolWaiters() { toolWaiters.forEach { LockSupport.unpark(it) } }
    @Volatile private var terminal = false
    @Volatile private var terminalReserved = false
    private var started = false
    // One slot per runner, guarded by terminalLock. Unlike the legacy direct-write gate (compacting),
    // it also covers the wait for a safe boundary and delivery of the last progress callback.
    private sealed interface CompactionSlot
    private class CompactRequest(val create: (RunContextRuntime) -> RunContextRuntime,
        val completed: (Boolean, String?) -> Unit) : CompactionSlot
    private object AutomaticWait : CompactionSlot
    private object Claimed : CompactionSlot
    private data class CloudPressure(val input: Long, val threshold: Long)
    private var compactionSlot: CompactionSlot? = null
    private val pendingCompact: CompactRequest? get() = compactionSlot as? CompactRequest
    @Volatile private var compactingRuntime: RunContextRuntime? = null
    private var compacting = false
    fun isCompacting(): Boolean = synchronized(terminalLock) { compacting }
    private fun compactionAvailableLocked() = compactionSlot == null && !terminal && !terminalReserved && !stopped.get()
    fun canAcceptCompactionRequest(): Boolean = synchronized(terminalLock) {
        options.contextRuntime?.canCompact == true && compactionAvailableLocked()
    }

    /** Maintenance only: never cancel the streaming response or an executing tool batch. */
    fun requestCompaction(create: (RunContextRuntime) -> RunContextRuntime, completed: (Boolean, String?) -> Unit = { _, _ -> }): Boolean {
        val waiter = synchronized(terminalLock) {
            if (options.contextRuntime?.canCompact != true || !compactionAvailableLocked()) return false
            compactionSlot = CompactRequest(create, completed)
            boundaryWaiter
        }
        waiter?.let { LockSupport.unpark(it) }
        return true
    }

    fun requestCompaction(completed: (Boolean, String?) -> Unit = { _, _ -> }): Boolean =
        requestCompaction({ it }, completed)

    @Volatile private var pauseRequested = false
    @Volatile private var contextLimited = false
    @Volatile private var reasoningInterruptedAtNanos: Long? = null
    @Volatile private var breakStream = false
    @Volatile private var generation = 0L
    @Volatile private var boundaryWaiter: Thread? = null
    @Volatile private var requestOpening = false
    private val supplements = mutableListOf<Message>()
    private val supplementIds = mutableSetOf<MessageId>()
    private val sourceMessageIds = mutableSetOf<MessageId>()
    private data class PendingSupplement(val message: Message, val complete: (SupplementAdmission) -> Unit)
    private val pendingSupplements = java.util.ArrayDeque<PendingSupplement>()
    private var admittingSupplement: Message? = null
    private fun queuedSupplementMessages(): List<Message> = supplements + pendingSupplements.map { it.message } +
        listOfNotNull(admittingSupplement)
    @Volatile private var execution = ExecutionState()
    @Volatile private var committedToolReceipts: CommittedToolReceipts? = null
    @Volatile private var targetOwner: RunExecutionOwner? = null
    @Volatile private var session: ModelSession? = null
    @Volatile private var reconnectBudget: TransportReconnectBudget? = null
    @Volatile private var transportInterruption: (() -> Unit)? = null
    private var attemptDelivery: ProviderEventDeliveryGate? = null
    @Volatile private var pauseEpoch = 0L
    private var pauseRevision = 0L
    private fun syncReconnectPause() {
        val snapshot = synchronized(terminalLock) { Triple(reconnectBudget, pauseRequested, pauseRevision) }
        snapshot.first?.setPaused(snapshot.second, snapshot.third)
    }
    private fun retainsTransportOnPause(): Boolean =
        (session is CheckpointedResumableModelSession || session is RequestRetryModelSession) && options.reconnect.budgetFactory != null
    @Volatile private var identity: Message? = null
    private class WaitingSlice(
        val offer: BarrierOffer,
        val generation: Long,
        val continuation: Continuation<ExecutionReceipt>,
        val isCurrent: () -> Boolean
    )
    private var waitingSlice: WaitingSlice? = null
    private var sliceCompletion: Result<Message>? = null
    private var revision = 0L // Single-use runner. Also bounds the last uncertain commit after exit.

    /** Proof of an exited slice, not a continuation. Never retain the failed coroutine, transport,
     * exception or live execution owner while waiting for memory to become available. The host
     * must separately confirm physical tool/question cleanup before using this proof. */
    class MemoryStop internal constructor(val initial: Message, val ownerId: String?,
        val revision: Long, val runtime: AtomicRuntimeStore)

    fun stoppedMemoryFailure(): MemoryStop? = synchronized(terminalLock) {
        if (sliceCompletion?.exceptionOrNull() !is OutOfMemoryError || waitingSlice != null ||
            session != null || !(stopped.get() || terminalReserved || terminal)) return null
        val initial = identity ?: return null
        val runtime = options.runtimeStore as? AtomicRuntimeStore ?: return null
        MemoryStop(initial, targetOwner?.ownerId, revision, runtime)
    }

    /** These entry points belong to the parent's serialized worker slot, never a UI callback. */
    fun startSlice(initial: Message, history: List<Message>): RunSlice =
        startInternal(initial, history, allowBarrier = true)

    fun resumeSlice(offer: BarrierOffer, receipt: ExecutionReceipt): RunSlice {
        val waiting = synchronized(terminalLock) {
            check(!terminal && !terminalReserved && !stopped.get()) { "Runner已停止" }
            val held = checkNotNull(waitingSlice) { "没有待恢复的工具" }
            check(held.offer === offer && offer.waitingCommitted &&
                held.generation == generation && held.isCurrent()) { "过期或不属于本轮的offer" }
            waitingSlice = null
            sliceCompletion = null
            held
        }
        waiting.continuation.resumeWith(Result.success(receipt))
        return collectSlice()
    }

    /** Call only after the parent has durably stopped the Question session and its waiter. */
    fun drainStoppedSlice(): RunSlice {
        val waiting = synchronized(terminalLock) {
            check(stopped.get()) { "必须先停止Runner" }
            waitingSlice.also {
                if (it != null) {
                    waitingSlice = null
                    sliceCompletion = null
                }
            }
        }
        if (waiting != null) {
            waiting.continuation.resumeWith(Result.failure(InterruptedException()))
        }
        return collectSlice()
    }

    private fun collectSlice(): RunSlice {
        sliceCompletion?.let { return RunSlice.Completed(it.getOrThrow()) }
        return synchronized(terminalLock) {
            RunSlice.Suspended(checkNotNull(waitingSlice) { "Runner未完成且没有Continuation" }.offer)
        }
    }

    private fun startInternal(initial: Message, history: List<Message>, allowBarrier: Boolean): RunSlice {
        require(initial.status == RunStatus.RUNNING && initial.role == "assistant")
        synchronized(terminalLock) {
            check(!started) { "Runner只能启动一次" }
            started = true
            identity = initial
            fun recordIds(row: Message) {
                sourceMessageIds.add(row.id)
                row.historySegments.forEach { sourceMessageIds.add(it.messageId) }
            }
            history.forEach(::recordIds)
            recordIds(initial)
        }
        val body: suspend () -> Message = { runBody(initial, history, allowBarrier) }
        body.startCoroutine(object : Continuation<Message> {
            override val context = EmptyCoroutineContext
            override fun resumeWith(result: Result<Message>) { sliceCompletion = result }
        })
        return collectSlice()
    }

    fun committedToolReceipts(): CommittedToolReceipts? = committedToolReceipts

    private fun cacheToolReceipts(checkpoint: RunCheckpoint) {
        committedToolReceipts = checkpoint.tools.takeIf { it.isNotEmpty() }
            ?.let { CommittedToolReceipts(checkpoint.message, it) }
    }

    fun state(): ExecutionState = execution.copy(
        terminalTargets = targetOwner?.terminalTargets.orEmpty(),
        waitTimings = targetOwner?.waitTimings.orEmpty(),
    )
    fun stop() {
        // Reserve the terminal outcome before observing the session. The object captured here is
        // the one that may be cancelled; never read session again after leaving the lock.
        val captured = synchronized(terminalLock) {
            if (terminal || terminalReserved) return
            terminalReserved = true
            stopped.set(true)
            execution = execution.copy(batchPreparationNs = null)
            if (reasoningInterruptedAtNanos == null) reasoningInterruptedAtNanos = System.nanoTime()
            generation++
            Pair(session, boundaryWaiter)
        }
        captured.second?.let { LockSupport.unpark(it) }
        wakeToolWaiters()
        options.replyAdmission?.wake()
        reconnectBudget?.finish("stopped")
        cancelSession(captured.first)
        options.contextRuntime?.cancel()
        compactingRuntime?.cancel()
    }
    /** Nonblocking control call. Already started tools finish; new calls wait for resume. */
    fun pause(): Boolean = requestPause(requireRunning = false) != null
    fun pauseForBrowser(): Long? = requestPause(requireRunning = true)
    private fun requestPause(requireRunning: Boolean): Long? {
        val captured = synchronized(terminalLock) {
            if (terminal || terminalReserved || stopped.get() || contextLimited || requireRunning && pauseRequested) return null
            pauseRequested = true
            if (reasoningInterruptedAtNanos == null) reasoningInterruptedAtNanos = System.nanoTime()
            pauseRevision++
            pauseEpoch++
            // Control-only invalidation is synchronous: a quick resume cannot revive this gate.
            attemptDelivery?.expire()
            execution = execution.copy(pauseRequested = true, batchPreparationNs = null)
            if (requestOpening || execution.phase == ExecutionPhase.STREAMING || execution.phase == ExecutionPhase.RECONNECTING) {
                if (!retainsTransportOnPause()) { breakStream = true; generation++ }
                Triple(session, boundaryWaiter, transportInterruption) to pauseEpoch
            } else Triple(null, boundaryWaiter, null) to pauseEpoch
        }
        val (control, epoch) = captured
        control.second?.let { LockSupport.unpark(it) }
        val retained = control.first
        if (options.reconnect.budgetFactory != null &&
            (retained is CheckpointedResumableModelSession || retained is RequestRetryModelSession)) {
            syncReconnectPause()
            control.third?.invoke() ?: when (retained) {
                is CheckpointedResumableModelSession -> retained.disconnectTransport()
                is RequestRetryModelSession -> retained.disconnectTransport()
                else -> Unit
            }
        } else cancelSession(retained)
        options.contextRuntime?.cancel()
        compactingRuntime?.cancel()
        return epoch
    }
    /** Releases the user pause without changing the running owner. */
    fun resume(): Boolean = resumePause(null)
    fun resumeBrowserPause(epoch: Long): Boolean = resumePause(epoch)
    private fun resumePause(expectedEpoch: Long?): Boolean {
        val waiter = synchronized(terminalLock) {
            if (terminal || terminalReserved || stopped.get() || !pauseRequested || contextLimited ||
                expectedEpoch != null && expectedEpoch != pauseEpoch) return false
            pauseRequested = false
            pauseRevision++
            execution = execution.copy(pauseRequested = false)
            boundaryWaiter
        }
        wakeToolWaiters()
        syncReconnectPause()
        waiter?.let { LockSupport.unpark(it) }
        return true
    }
    /** Caller persists the user message first, on its own writer. Identity checked, not re-saved here. */
    fun supplement(message: Message): Boolean {
        val captured = synchronized(terminalLock) {
            val owner = identity ?: return false
            if (compacting || terminal || terminalReserved || stopped.get() || message.role != "user" || message.status != RunStatus.COMPLETED ||
                message.conversationId != owner.conversationId || message.runId != owner.runId ||
                message.id == owner.id || message.error != null || message.historySegments.isNotEmpty() ||
                message.blocks.any { it is MessageBlock.Tool } || message.id in supplementIds) return false
            supplementIds.add(message.id)
            supplements.add(message)
            execution = execution.copy(queuedSupplements = supplements.size)
            if (requestOpening || (!pauseRequested && (execution.phase == ExecutionPhase.STREAMING || execution.phase == ExecutionPhase.RECONNECTING))) {
                breakStream = true
                generation++
                Pair(session, boundaryWaiter)
            } else Pair(null, boundaryWaiter)
        }
        captured.second?.let { LockSupport.unpark(it) }
        cancelSession(captured.first)
        return true
    }
    /** Steers the same run at its next sampling boundary, after the current tool batch.
     * Pending messages may join during compaction: they do not enter the summary snapshot
     * or its cancellation predicate. Only awaitPause can promote them after the capacity check. */
    fun admitSupplement(message: Message, complete: (SupplementAdmission) -> Unit): Boolean {
        val frozen = message.copy(blocks = message.blocks.toList(), protocolItems = message.protocolItems.toList(),
            historySegments = message.historySegments.toList())
        val pending = PendingSupplement(frozen, complete)
        val (accepted, waiter) = synchronized(terminalLock) {
            val owner = identity
            val rawText = frozen.blocks.filterIsInstance<MessageBlock.Text>().joinToString("\n") { it.text }
            val text = rawText.trim()
            val queued = queuedSupplementMessages()
            if (owner == null || terminal || terminalReserved || stopped.get() ||
                options.runtimeStore !is AtomicSupplementRuntimeStore || !options.runtimeStore.durable ||
                frozen.role != Message.USER_ROLE || frozen.status != RunStatus.COMPLETED ||
                frozen.conversationId != owner.conversationId || frozen.runId != owner.runId || frozen.id == owner.id ||
                frozen.error != null || frozen.historySegments.isNotEmpty() || frozen.protocolItems.isNotEmpty() ||
                frozen.blocks.isEmpty() || frozen.blocks.any { it !is MessageBlock.Text && it !is MessageBlock.Image && it !is MessageBlock.Video } ||
                runCatching { MessageImages.validate(frozen) }.isFailure ||
                text.isBlank() && frozen.blocks.none { it is MessageBlock.Image || it is MessageBlock.Video } ||
                rawText.length > 64_000 || queued.size >= 16 ||
                queued.sumOf { it.blocks.filterIsInstance<MessageBlock.Text>().sumOf { block -> block.text.length } } + rawText.length > 192_000 ||
                queued.any { previous ->
                    previous.blocks == frozen.blocks ||
                        frozen.blocks.all { it is MessageBlock.Text } && previous.blocks.all { it is MessageBlock.Text } &&
                        previous.blocks.filterIsInstance<MessageBlock.Text>().joinToString("\n") { it.text }.trim() == text
                } ||
                frozen.id in supplementIds || frozen.id in sourceMessageIds) false to null
            else {
                supplementIds.add(frozen.id)
                pendingSupplements.addLast(pending)
                if (pauseRequested) { pauseRequested = false; pauseRevision++ }
                execution = execution.copy(pauseRequested = false)
                true to boundaryWaiter
            }
        }
        if (!accepted) {
            completeAdmission(pending, SupplementAdmission.Rejected(message.id))
            return false
        }
        wakeToolWaiters()
        syncReconnectPause()
        waiter?.let { LockSupport.unpark(it) }
        return true
    }
    /** Cancellation wins only while the message is still waiting, never during a durable commit. */
    fun cancelSupplement(messageId: MessageId): Boolean {
        val pending = synchronized(terminalLock) {
            val item = pendingSupplements.firstOrNull { it.message.id == messageId } ?: return false
            pendingSupplements.remove(item)
            item
        }
        completeAdmission(pending, SupplementAdmission.Rejected(messageId))
        options.replyAdmission?.wake()
        return true
    }

    private fun completeAdmission(pending: PendingSupplement, result: SupplementAdmission) {
        try { pending.complete(result) } catch (_: Exception) { /* Observers cannot undo a committed admission. */ }
    }
    /** Public recovery entry point; never opens a model or executes a tool. */
    fun recover(checkpoint: RunCheckpoint): Message {
        val runtime = requireNotNull(options.runtimeStore) { "恢复需要检查点存储" }
        return ProcessRecovery.recover(checkpoint, store, runtime, publish).message
    }
    private fun setPhase(phase: ExecutionPhase, attempt: Int = 0) = synchronized(terminalLock) {
        val actual = if (phase == ExecutionPhase.BOUNDARY || phase == ExecutionPhase.PAUSED) {
            if (pauseRequested || contextLimited) ExecutionPhase.PAUSED else ExecutionPhase.BOUNDARY
        } else phase
        execution = ExecutionState(phase = actual, pauseRequested = pauseRequested || contextLimited,
            queuedSupplements = supplements.size, reconnectAttempt = attempt, contextLimited = contextLimited,
            activeToolCalls = if (actual in setOf(ExecutionPhase.TOOL_EXECUTING, ExecutionPhase.WAITING_USER))
                execution.activeToolCalls else emptySet())
    }
    fun run(initial: Message, history: List<Message>): Message =
        when (val slice = startInternal(initial, history, allowBarrier = false)) {
            is RunSlice.Completed -> slice.message
            is RunSlice.Suspended -> error("同步Runner不能等待用户")
        }

    private suspend fun runBody(initial: Message, history: List<Message>, allowBarrier: Boolean): Message {
        var current = initial
        fun own(rows: List<Message>) = options.freezeHistory?.invoke(rows) ?: rows.toList()
        var sourceHistory = own(history)
        var modelHistory = sourceHistory
        // Only a host-frozen prefix can be shared with later durable snapshots.
        // Active reasoning clocks must still be sampled at each commit boundary.
        fun stablePrefix(rows: List<Message>) = options.freezeHistory != null && rows.none { row ->
            row.reportedReasoning.any { it.activeSinceNanos != null } ||
                row.historySegments.any { segment -> segment.reportedReasoning.any { it.activeSinceNanos != null } }
        }
        var sharePrefix = stablePrefix(modelHistory)
        var segmentHistory = RunnerHistorySegments(initial) { reasoningInterruptedAtNanos ?: System.nanoTime() }
        val contextRuntime = options.contextRuntime
        var contextState = contextRuntime?.let { RunContextCheckpoint(meter = it.initialMeter?.copy(overflowRetries = 0, pressureTokens = null) ?: ContextMeterCheckpoint()) }
        var acceptedContextSegments = 0
        var reopenAfterCompaction = false
        var pressureChecked = false
        // OPEN and the first NEXT are one logical send. Header refresh, transport
        // reconnect and a new session do not replenish the overflow allowance.
        var compactedSinceSuccess = false
        fun reserveAutomaticWait(): Boolean {
            if (synchronized(terminalLock) { !compactionAvailableLocked() }) return false
            // Read settings outside the control lock; manual admission can win during the read.
            val configured = contextRuntime?.compressionSnapshot() ?: return false
            if (!configured.automatic || !configured.canCompact) return false
            synchronized(terminalLock) {
                if (!compactionAvailableLocked()) return false
                compactionSlot = AutomaticWait
                return true
            }
        }
        fun finishAutomaticWaiting() {
            // A configuration or header change can invalidate a wait before it is claimed.
            if (synchronized(terminalLock) { compactionSlot !== AutomaticWait }) return
            try { contextRuntime?.clearCompactionWaiting() } catch (_: Exception) { }
            finally { synchronized(terminalLock) { compactionSlot = null } }
        }
        var sessionAwaitingFirstNext = false
        var requestDefinitions = emptyList<ToolDefinition>()
        fun contextTail(message: Message): List<Message> = if (contextRuntime == null) emptyList() else
            MessageHistory.expand(listOf(segmentHistory.project(message).copy(status = RunStatus.COMPLETED, error = null)))
                .drop(acceptedContextSegments)
        fun effectiveHistory(message: Message = current): List<Message> =
            if (contextRuntime == null) modelHistory else modelHistory + contextTail(message)
        fun checkpointHistory(message: Message, now: Long): List<Message> {
            if (!sharePrefix) return effectiveHistory(message).map { it.frozenReasoning(now) }
            val tail = contextTail(message)
            if (tail.isEmpty()) return modelHistory
            // Neither the runner nor a later compaction may redirect an old checkpoint.
            val prefix = modelHistory
            val suffix = tail.map { it.frozenReasoning(now) }
            return object : AbstractList<Message>(), java.util.RandomAccess {
                override val size = prefix.size + suffix.size
                override fun get(index: Int) = if (index < prefix.size) prefix[index] else suffix[index - prefix.size]
            }
        }
        fun meterHistory(message: Message = current): List<Message> = effectiveHistory(message).let { rows ->
            val last = rows.lastOrNull()
            if (last != null && last.id == message.id && last.role == Message.ASSISTANT_ROLE &&
                last.blocks.isEmpty() && last.protocolItems.isEmpty() && last.reportedReasoning.isEmpty()) rows.dropLast(1) else rows
        }
        var outputs = emptyList<ToolOutput>()
        var round = 0
        var requestUnconfirmed = false
        var request: RequestCheckpoint? = null
        var transportCheckpoint: TransportCheckpoint? = null
        var stagingTransportBatch = false
        var usageRequests = emptyList<RequestCheckpoint>()
        var usage: List<RequestUsageCheckpoint> =
            (options.runtimeStore as? PreparationRuntimeStore)?.preparationUsage(initial).orEmpty()
        val executionOwner = RunExecutionOwner.issue(initial, options.onToolPresentationChanged, toolStarts)
        targetOwner = executionOwner
        fun notifyBatchActivity() {
            try { options.onToolBatchActivity(executionOwner) } catch (_: Exception) { /* Display only. */ }
        }
        fun finishBatchPreparation() {
            synchronized(terminalLock) { execution = execution.copy(preparingBatch = false) }
            notifyBatchActivity()
        }
        val owner = executionOwner.ownerId
        var ownerBound = false
        var pendingCheckpoint: PendingToolCheckpoint? = null
        val records = linkedMapOf<ToolCallId, ToolRecord>()
        fun snapshot(message: Message = current, usageSnapshot: List<RequestUsageCheckpoint> = usage): RunCheckpoint {
            return synchronized(terminalLock) {
                val now = reasoningInterruptedAtNanos ?: System.nanoTime()
                RunCheckpoint(message.frozenReasoning(now), checkpointHistory(message, now),
                    if (message.status != RunStatus.RUNNING) ExecutionPhase.TERMINAL else execution.phase,
                    records.values.toList(), outputs, supplements.toList(), round, requestUnconfirmed,
                    owner = owner, revision = revision + 1,
                    pending = if (message.status == RunStatus.RUNNING) pendingCheckpoint else null, request = request, usage = usageSnapshot, usageRequests = usageRequests, transport = transportCheckpoint, context = contextState,
                    logicalTail = contextRuntime == null && options.logicalArchiveTail)
            }
        }
        fun checkpoint(next: RunCheckpoint = snapshot()) {
            if (stagingTransportBatch) return
            val runtime = options.runtimeStore ?: return
            try {
                if (runtime is AtomicRuntimeStore) {
                    runtime.commitCheckpoint(next)
                    if (runtime.durable) cacheToolReceipts(next)
                } else runtime.save(next)
                revision = next.revision
            } catch (failure: Exception) { throw PersistenceException(failure) }
            if (next.phase == ExecutionPhase.PAUSED) {
                try { publish(next.message) } catch (_: Exception) { /* Observers cannot undo a committed boundary. */ }
            }
        }
        suspend fun awaitBarrier(offer: BarrierOffer): ExecutionReceipt {
            val runtime = checkNotNull(options.runtimeStore as? AtomicRuntimeStore) {
                "用户等待需要原子检查点存储"
            }
            check(runtime.durable) { "用户等待需要持久检查点存储" }
            pendingCheckpoint = offer.pending
            setPhase(ExecutionPhase.WAITING_USER)
            val expected = snapshot()
            try {
                runtime.commitCheckpoint(expected)
            } catch (failure: Exception) {
                val committed = try { runtime.readCommittedCheckpoint(expected) } catch (_: Exception) { null }
                if (committed != expected) throw PersistenceException(failure)
            }
            revision = expected.revision
            return suspendCoroutine { continuation ->
                synchronized(terminalLock) {
                    if (stopped.get() || terminalReserved || terminal) throw InterruptedException()
                    check(waitingSlice == null)
                    offer.markWaitingCommitted()
                    waitingSlice = WaitingSlice(offer, generation, continuation) {
                        revision == expected.revision && pendingCheckpoint == expected.pending &&
                            owner == expected.owner && offer.context.owner === executionOwner &&
                            execution.phase == ExecutionPhase.WAITING_USER
                    }
                }
            }
        }
        fun apply(candidate: Message, committed: () -> Unit = {}) {
            if (candidate.status != RunStatus.RUNNING) segmentHistory.finishReasoning()
            val next = segmentHistory.project(candidate)
            if (stagingTransportBatch) { current = next; committed(); return }
            val runtime = options.runtimeStore
            try {
                if (runtime is AtomicRuntimeStore) {
                    val nextCheckpoint = snapshot(next)
                    runtime.commitCheckpoint(nextCheckpoint)
                    if (runtime.durable) cacheToolReceipts(nextCheckpoint)
                    revision = nextCheckpoint.revision
                } else store.save(next.frozenReasoning(reasoningInterruptedAtNanos ?: System.nanoTime()))
            } catch (failure: Exception) { throw PersistenceException(failure) }
            current = next
            if (next.status != RunStatus.RUNNING) {
                // The terminal transaction succeeded. UI/snapshot errors cannot downgrade it.
                terminal = true; setPhase(ExecutionPhase.TERMINAL)
                if (runtime !is AtomicRuntimeStore) try { checkpoint() } catch (_: Exception) { }
            } else if (runtime !is AtomicRuntimeStore) checkpoint()
            committed()
            try { publish(next) } catch (_: Exception) { /* UI notification is not a domain failure. */ }
        }
        val calls = linkedMapOf<ToolCallId, ToolInvocation>()
        val results = mutableMapOf<ToolCallId, String>()
        val unknownOperations = mutableSetOf<Pair<String, String>>()
        var outputsOffered = false
        fun clearOutputs(boundary: FileImageBatchBoundary) {
            val diagnostics = options.diagnostics
            if (diagnostics != null && !outputsOffered) {
                val count = outputs.count { calls[it.callId]?.name == "read_image" }
                if (count > 0) try { diagnostics.fileImageBatchLeftPending(boundary, count) } catch (_: Throwable) { }
            }
            outputs = emptyList()
            outputsOffered = false
        }
        fun compactAtBoundary(cloudPressure: CloudPressure? = null,
            boundaryRuntime: RunContextRuntime? = null, overflow: Boolean = false): Boolean {
            val base = boundaryRuntime ?: contextRuntime?.compressionSnapshot() ?: return false
            if (!base.canCompact) return false
            // Only already committed users need sealing first. The pending FIFO is not
            // part of history and remains withdrawable until the summary is durable.
            val selected = synchronized(terminalLock) {
                if (stopped.get() || terminalReserved || pauseRequested || breakStream || supplements.isNotEmpty()) return false
                if (pendingCompact == null && cloudPressure == null && !overflow) return false
                if (compactionSlot === Claimed) return false
                (compactionSlot to pauseEpoch).also { compactionSlot = Claimed; compacting = true }
            }
            val manual = selected.first as? CompactRequest
            val compactEpoch = selected.second
            val cancelled = { compactEpoch != pauseEpoch || stopped.get() || terminalReserved || pauseRequested || breakStream || supplements.isNotEmpty() }
            var applied = false
            var error: String? = null
            var runtime: RunContextRuntime? = null
            var persistenceFailure: PersistenceException? = null
            val compactionBoundary = segmentHistory.project(current)
            val admittedRequests = hashSetOf<String>()
            fun persistSummary(value: RunCheckpoint? = null) {
                try { if (value == null) checkpoint() else checkpoint(value) }
                catch (failure: PersistenceException) { persistenceFailure = failure; throw failure }
            }
            try {
                if (manual == null && cloudPressure != null) {
                    base.automaticCompactionDecision(cloudPressure.input, cloudPressure.threshold, attempted = true)
                }
                val selectedRuntime = manual?.create?.invoke(base) ?: base
                runtime = selectedRuntime
                compactingRuntime = selectedRuntime
                if (cancelled()) return false
                val state = checkNotNull(contextState)
                val meter = state.meter
                val acceptedCloudInput = meter?.let { it.pressureTokens ?: it.cloudInputTokens }
                val manualCoversPressure = manual != null && acceptedCloudInput != null &&
                    base.pressureThresholdTokens?.let { acceptedCloudInput >= it } == true
                // The manual attempt already covers this cloud usage update.
                if (meter != null && (cloudPressure != null || manualCoversPressure) &&
                    (!meter.cloudCompactionAttempted || meter.pressureTokens != null)) {
                    contextState = state.copy(meter = meter.copy(cloudCompactionAttempted = true, pressureTokens = null))
                    persistSummary()
                }
                selectedRuntime.beginCompaction(compactionBoundary)
                val before = meterHistory()
                val billed = meter?.cloudInputTokens
                if (cancelled()) return false
                val summaryRequests = object : RunSummaryRequests {
                    override fun create() = RequestCheckpoint(UUID.randomUUID().toString(), UUID.randomUUID().toString(), owner, RequestOperation.NEXT)
                    override fun admit(request: RequestCheckpoint) {
                        persistenceFailure?.let { throw it }
                        check(!cancelled() && admittedRequests.add(request.requestId))
                        contextState = checkNotNull(contextState).copy(pressure = null,
                            summaries = checkNotNull(contextState).summaries + request)
                        persistSummary()
                    }
                    override fun observe(request: RequestCheckpoint, event: ModelEvent.Usage) {
                        persistenceFailure?.let { throw it }
                        check(request.requestId in admittedRequests)
                        val accepted = RequestUsageCheckpoint(request, event, UsageRequestSource.SUMMARY)
                        val next = usage.filterNot { it.request.owner == owner && it.request.requestId == request.requestId } + accepted
                        persistSummary(snapshot(usageSnapshot = next)); usage = next
                    }
                }
                // Legacy localTokens argument is unused. Only the provider can price the request.
                val candidate = if (overflow && manual == null)
                    selectedRuntime.compactOverflowRequests(before, billed, 0L, summaryRequests, cancelled)
                else selectedRuntime.compactRequests(before, billed, 0L, summaryRequests, cancelled)
                persistenceFailure?.let { throw it }
                if (cancelled()) return false
                checkNotNull(candidate) { "暂无可压缩的内容" }
                require(candidate.all { it.conversationId == initial.conversationId })
                val sealed = segmentHistory.sealSession(current, emptyList())
                segmentHistory = RunnerHistorySegments(sealed) { reasoningInterruptedAtNanos ?: System.nanoTime() }
                current = sealed
                acceptedContextSegments = sealed.historySegments.size
                sourceHistory = own(candidate); modelHistory = sourceHistory
                sharePrefix = stablePrefix(modelHistory)
                clearOutputs(FileImageBatchBoundary.COMPACTION)
                transportCheckpoint = null
                contextState = checkNotNull(contextState).let { state -> state.copy(input = null, calibration = null, pressure = null,
                    meter = ContextMeterCheckpoint(anchorHeader = state.meter?.anchorHeader,
                        overflowRetries = if (overflow) 1 else state.meter?.overflowRetries ?: 0,
                        cloudCompactionAttempted = true),
                    compactions = state.compactions + 1) }
                val expected = snapshot()
                val store = options.runtimeStore
                try { checkpoint(expected) } catch (failure: PersistenceException) {
                    val committed = try { (store as? AtomicRuntimeStore)?.readCommittedCheckpoint(expected) } catch (_: Exception) { null }
                    if (committed != expected) { persistenceFailure = failure; throw failure }
                    revision = expected.revision
                }
                reopenAfterCompaction = true
                applied = true
                compactedSinceSuccess = true
                runtime?.compactionApplied()
                return true
            } catch (failure: Exception) {
                persistenceFailure?.let { throw it }
                if (failure is PersistenceException) throw failure
                synchronized(terminalLock) {
                    if (cancelled()) return false
                    // Close admission before failure observers run. A completion reservation
                    // would incorrectly tell the outer handler that COMPLETED was attempted.
                    terminal = true
                }
                error = (failure as? ModelRequestException)?.compressionMessage ?: failure.message ?: "压缩失败"
                val failedRuntime = runtime ?: base
                try {
                    if (runtime == null) failedRuntime.beginCompaction(compactionBoundary)
                    failedRuntime.failed(error)
                } catch (_: Exception) { }
                // The terminal checkpoint retains the original blocks, tool receipts and usage.
                clearOutputs(FileImageBatchBoundary.COMPACTION_FAILED)
                transportCheckpoint = null
                contextState = checkNotNull(contextState).copy(pressure = null)
                throw CompactionFailure(failure)
            } finally {
                try {
                    if (selected.first === AutomaticWait) {
                        try { contextRuntime?.clearCompactionWaiting() } catch (_: Exception) { }
                    }
                    synchronized(terminalLock) { compacting = false }
                    try { (runtime ?: base).finishedCompaction() } catch (_: Exception) { }
                    compactingRuntime = null
                    try { manual?.completed?.invoke(applied, error) } catch (_: Exception) { }
                } finally { synchronized(terminalLock) { compactionSlot = null } }
            }
        }
        var preparedContextHeader: String? = null
        var contextHeaderPrepared = false
        fun prepareContextRequest() {
            model.prepareRequest()
            requestDefinitions = (tool as? CatalogTool)?.definitions.orEmpty().toList()
            val runtime = contextRuntime ?: return
            val header = runtime.headerIdentity(requestDefinitions)
            if (contextHeaderPrepared && preparedContextHeader != header) {
                pressureChecked = false
                finishAutomaticWaiting()
                contextState = contextState?.copy(input = null, calibration = null, pressure = null,
                    meter = ContextMeterCheckpoint(overflowRetries = contextState?.meter?.overflowRetries ?: 0))
            }
            preparedContextHeader = header
            contextHeaderPrepared = true
        }
        fun checkContextCapacity() {
            val runtime = contextRuntime?.compressionSnapshot() ?: return
            if (synchronized(terminalLock) { pendingCompact != null }) compactAtBoundary(boundaryRuntime = runtime)
            if (!runtime.automatic || !runtime.canCompact) return finishAutomaticWaiting()
            if (pressureChecked) return
            pressureChecked = true
            val meter = contextState?.meter ?: return finishAutomaticWaiting()
            val input = meter.pressureTokens ?: meter.cloudInputTokens ?: return finishAutomaticWaiting()
            if (meter.anchorHeader != preparedContextHeader) return finishAutomaticWaiting()
            val threshold = runtime.pressureThresholdTokens ?: return finishAutomaticWaiting()
            if (input < threshold || meter.cloudCompactionAttempted) {
                runtime.automaticCompactionDecision(input, threshold, attempted = false)
                return finishAutomaticWaiting()
            }
            compactAtBoundary(cloudPressure = CloudPressure(input, threshold), boundaryRuntime = runtime)
        }
        fun awaitPause(admitSteering: Boolean = false) {
            var admittedHere = false
            while (true) {
                val hadPending = admitSteering && synchronized(terminalLock) { !pauseRequested && pendingSupplements.isNotEmpty() }
                if (hadPending) {
                    // The queue is still cancellable. Check once before the first durable
                    // admission, without holding the control lock across summary I/O.
                    val checkCapacity = ownerBound && contextRuntime != null && synchronized(terminalLock) {
                        !stopped.get() && !terminalReserved && !pauseRequested && !breakStream && supplements.isEmpty()
                    }
                    if (checkCapacity) checkContextCapacity()
                    if (options.replyAdmission?.requireWorkflowClosure(current) == true) options.onWorkflowClosureRequested()
                    options.replyAdmission?.awaitReady(initial.conversationId,
                        cancelled = { stopped.get() || terminalReserved },
                        needed = { synchronized(terminalLock) { pendingSupplements.isNotEmpty() } })
                }
                var retryAdmission = false
                var pending: PendingSupplement? = null
                val needsCheckpoint = synchronized(terminalLock) {
                    if (stopped.get() || terminalReserved) { boundaryWaiter = null; return }
                    if (admitSteering && !pauseRequested && pendingSupplements.isNotEmpty()) {
                        // Bind the owner or seal interrupted/already committed history first.
                        val mustSeal = supplements.isNotEmpty() && (!admittedHere || pendingCompact != null)
                        if (!ownerBound || breakStream || mustSeal) {
                            boundaryWaiter = null
                            return
                        }
                        // Recheck under the same lock as pollFirst: a manual request may
                        // have arrived during the display wait.
                        if (!hadPending || pendingCompact != null ||
                            options.replyAdmission?.pending(initial.conversationId) == true) {
                            retryAdmission = true
                            return@synchronized false
                        }
                        pending = pendingSupplements.pollFirst()
                    }
                    admittingSupplement = pending?.message
                    if (pending != null) { setPhase(ExecutionPhase.BOUNDARY); false }
                    else {
                        if (!pauseRequested) { boundaryWaiter = null; return }
                        boundaryWaiter = Thread.currentThread()
                        val changed = execution.phase != ExecutionPhase.PAUSED
                        setPhase(ExecutionPhase.PAUSED)
                        changed
                    }
                }
                val admission = pending
                if (admission != null) {
                    val expected = snapshot().copy(supplements = synchronized(terminalLock) { supplements.toList() } + admission.message)
                    try {
                        diagnostic(RunDiagnosticStage.SUPPLEMENT_DURABLE) {
                            (options.runtimeStore as AtomicSupplementRuntimeStore).commitSupplement(expected, admission.message)
                        }
                    } catch (failure: Exception) {
                        synchronized(terminalLock) { admittingSupplement = null }
                        completeAdmission(admission, SupplementAdmission.Unconfirmed(admission.message.id))
                        throw PersistenceException(failure)
                    }
                    revision = expected.revision
                    synchronized(terminalLock) {
                        admittingSupplement = null
                        supplements.add(admission.message)
                        execution = execution.copy(queuedSupplements = supplements.size)
                    }
                    admittedHere = true
                    completeAdmission(admission, SupplementAdmission.Accepted(admission.message.id))
                    continue
                }
                if (needsCheckpoint) checkpoint()
                if (retryAdmission) continue
                LockSupport.park()
            }
        }
        fun boundary(rebind: Boolean = false): Boolean {
            segmentHistory.finishReasoning()
            current = segmentHistory.project(current)
            setPhase(if (pauseRequested) ExecutionPhase.PAUSED else ExecutionPhase.BOUNDARY)
            checkpoint()
            awaitPause(admitSteering = true)
            if (stopped.get() || terminalReserved) throw InterruptedException()
            val acceptedUsers = synchronized(terminalLock) {
                if (stopped.get() || terminalReserved) throw InterruptedException()
                if (!rebind && !breakStream && supplements.isEmpty()) null
                else supplements.toList().also {
                    supplements.clear(); breakStream = false
                    execution = execution.copy(queuedSupplements = 0)
                }
            }
            if (acceptedUsers != null) {
                pressureChecked = false
                val sealed = segmentHistory.sealSession(current, acceptedUsers)
                segmentHistory = RunnerHistorySegments(sealed) { reasoningInterruptedAtNanos ?: System.nanoTime() }
                clearOutputs(FileImageBatchBoundary.SESSION_REOPEN)
                modelHistory = own(if (contextRuntime == null) sourceHistory + sealed.copy(status = RunStatus.COMPLETED, error = null)
                    else effectiveHistory())
                sharePrefix = stablePrefix(modelHistory)
                if (contextRuntime != null) acceptedContextSegments = sealed.historySegments.size
                apply(sealed)
            }
            setPhase(ExecutionPhase.BOUNDARY)
            checkpoint()
            return acceptedUsers != null
        }
        fun awaitContextCapacity(beforeCompletion: Boolean = false) {
            if (stopped.get() || terminalReserved) throw InterruptedException()
            val controls = synchronized(terminalLock) {
                pauseRequested || breakStream || supplements.isNotEmpty() || pendingSupplements.isNotEmpty()
            }
            if (controls && beforeCompletion) return
            if (controls && boundary()) { reopenAfterCompaction = true; pressureChecked = false }
            checkContextCapacity()
        }
        fun recoverOverflow(failure: Exception): Boolean {
            if (failure !is ModelRequestException || failure.failure != ModelFailure.CONTEXT_LIMIT ||
                failure.hasUnconfirmedTerminalTools || failure.transportInterrupted || compactedSinceSuccess) return false
            val runtime = contextRuntime?.compressionSnapshot() ?: return false
            if (!runtime.automatic || !runtime.canCompact || contextState?.meter?.overflowRetries != 0) return false
            val history = meterHistory()
            // A lone pending prompt (including an initial child task) must never be summarized.
            if (history.count { it.role != "system" } <= 1 && history.lastOrNull()?.role != Message.ASSISTANT_ROLE) return false
            requestUnconfirmed = false
            setPhase(ExecutionPhase.BOUNDARY)
            return compactAtBoundary(boundaryRuntime = runtime, overflow = true)
        }
        fun open(): ModelSession {
            while (true) {
                boundary()
                if (!ownerBound) {
                    options.receiptBatchExecutor?.bindOwner(executionOwner)
                    ownerBound = true
                }
                compactAtBoundary()
                prepareContextRequest()
                awaitContextCapacity()
                val token = synchronized(terminalLock) {
                    if (stopped.get() || terminalReserved || terminal) throw InterruptedException()
                    if (pauseRequested || supplements.isNotEmpty() || pendingSupplements.isNotEmpty() || breakStream) null
                    else { requestOpening = true; generation to pauseEpoch }
                } ?: continue
                // A supplement starts a new provider session, never a resume of the old cursor.
                options.replyAdmission?.supersede()
                transportCheckpoint = null
                request = RequestCheckpoint(UUID.randomUUID().toString(), UUID.randomUUID().toString(), owner, RequestOperation.OPEN)
                requestUnconfirmed = true
                try {
                    checkpoint() // open may itself send a request; persist uncertainty first.
                    val admitted = synchronized(terminalLock) {
                        if (stopped.get() || terminalReserved || terminal) throw InterruptedException()
                        token.first == generation && token.second == pauseEpoch && !pauseRequested && supplements.isEmpty() && pendingSupplements.isEmpty() && !breakStream
                    }
                    if (!admitted) continue
                    val opened = try {
                        diagnostic(RunDiagnosticStage.MODEL_OPEN) {
                            val resolved = ModelHistory.requireResolvedTools(modelHistory)
                            val projected = if (options.freezeHistory != null && resolved.size == modelHistory.size &&
                                resolved.indices.all { resolved[it] === modelHistory[it] }) modelHistory else resolved
                            if (tool is CatalogTool) model.open(projected, requestDefinitions) else model.open(projected)
                        }
                    } catch (failure: Exception) {
                        val invalidated = synchronized(terminalLock) {
                            if (stopped.get() || terminalReserved || terminal) throw InterruptedException()
                            token.first != generation || token.second != pauseEpoch || pauseRequested || supplements.isNotEmpty() || pendingSupplements.isNotEmpty() || breakStream
                        }
                        if (invalidated) continue
                        if (failure is ModelPreparationChangedException) { pressureChecked = false; continue }
                        if (pauseRequested || breakStream || supplements.isNotEmpty() || pendingSupplements.isNotEmpty()) {
                            boundary(); pressureChecked = false; continue
                        }
                        if (recoverOverflow(failure)) continue
                        throw failure
                    }
                    val accept = synchronized(terminalLock) {
                        if (stopped.get() || terminalReserved || terminal || token.first != generation || token.second != pauseEpoch ||
                            pauseRequested || supplements.isNotEmpty() || pendingSupplements.isNotEmpty() || breakStream) false
                        else { session = opened; true }
                    }
                    if (accept) { reopenAfterCompaction = false; sessionAwaitingFirstNext = true; return opened }
                    cancelSession(opened)
                } finally {
                    synchronized(terminalLock) { requestOpening = false }
                }
            }
        }
        try {
            var active = open()
            if (stopped.get()) { cancelSession(active); throw InterruptedException() }
            while (true) {
                val rebind = !sessionAwaitingFirstNext && round > 0 &&
                    (active as? RequestRebindingModelSession)?.needsRebind() == true
                if (boundary(rebind)) { cancelSession(active); active = open() }
                if (!sessionAwaitingFirstNext) prepareContextRequest()
                if (!sessionAwaitingFirstNext && round > 0 && compactAtBoundary()) {
                    cancelSession(active); active = open()
                }
                awaitContextCapacity()
                if (reopenAfterCompaction) { cancelSession(active); active = open() }
                if (stopped.get()) throw InterruptedException()
                val pending = mutableListOf<ToolInvocation>()
                val repetition = ReasoningRepetitionGuard()
                val reasoningRepetition = ReasoningRepetitionGuard()
                val responseText = linkedMapOf<String, String>()
                val reasoningText = linkedMapOf<String, String>()
                var reasoningBaseline: Map<String, String> = emptyMap()
                var repetitiveSurface: String? = null
                fun checkText(itemId: String, text: String, final: Boolean, reasoning: Boolean = false): Boolean {
                    val texts = if (reasoning) reasoningText else responseText
                    val previous = texts[itemId].orEmpty()
                    val next = when {
                        final || previous.isEmpty() -> text
                        text.isEmpty() -> previous
                        else -> previous + text
                    }
                    fun uncounted(id: String, value: String): String {
                        val baseline = if (reasoning) reasoningBaseline[id].orEmpty() else ""
                        if (baseline.isEmpty()) return value
                        if (value === baseline) return ""
                        return value.substring(value.commonPrefixWith(baseline).length)
                    }
                    val guard = if (reasoning) reasoningRepetition else repetition
                    // With no excluded baseline an append contributes exactly its delta,
                    // even when item ids interleave. A corrected snapshot, or reasoning
                    // regrowing across a body reset, still needs the exact prefix check.
                    val repetitive = if (!final && (!reasoning || reasoningBaseline[itemId].isNullOrEmpty())) {
                        guard.append(text)
                    } else {
                        val before = uncounted(itemId, previous)
                        val after = uncounted(itemId, next)
                        if (after.startsWith(before)) guard.append(after.substring(before.length))
                        else {
                            guard.reset()
                            val corrected = LinkedHashMap(texts)
                            corrected[itemId] = next
                            corrected.any { (id, value) -> guard.append(uncounted(id, value)) }
                        }
                    }
                    if (repetitive) {
                        val surface = if (reasoning) "思考摘要" else "正文"
                        repetitiveSurface = surface
                        cancelSession(active)
                        throw RepetitiveOutputException(surface)
                    }
                    texts[itemId] = next
                    return if (final) next.substring(next.commonPrefixWith(previous).length).isNotBlank()
                        else text.isNotBlank()
                }
                fun bodyProgress(changed: Boolean) {
                    if (changed) {
                        reasoningRepetition.reset()
                        reasoningBaseline = reasoningText.toMap()
                    }
                }
                var textFloor = current.blocks.size
                var continuationText = ContinuationText("")
                var reasoningScope = ""
                var effectiveOutput = false
                var requestDeliveredOutput = false
                var requestSideEffects = false
                fun recovered() {
                    if (!stagingTransportBatch && effectiveOutput) {
                        val recoveredBudget = reconnectBudget
                        recoveredBudget?.recovered()
                        if (reconnectBudget === recoveredBudget) reconnectBudget = null
                    }
                }
                fun flushContinuation(nextItem: String? = null) {
                    val (itemId, raw) = continuationText.pendingBefore(nextItem) ?: return
                    val text = continuationText.suffix(itemId, raw, final = true)
                    val blocks = current.blocks.toMutableList()
                    val at = (textFloor until blocks.size).firstOrNull { blocks[it] is MessageBlock.Text &&
                        (blocks[it] as MessageBlock.Text).itemId == itemId } ?: -1
                    val previous = if (at < 0) "" else (blocks[at] as MessageBlock.Text).text
                    if (text != previous) {
                        val changed = text.substring(text.commonPrefixWith(previous).length).isNotBlank()
                        bodyProgress(changed)
                        if (at < 0) { if (text.isNotEmpty()) blocks.add(MessageBlock.Text(itemId, text)) }
                        else blocks[at] = MessageBlock.Text(itemId, text)
                        apply(current.copy(blocks = blocks)) {
                            effectiveOutput = effectiveOutput || changed
                            requestDeliveredOutput = requestDeliveredOutput || changed
                            recovered()
                        }
                    }
                }
                var sinkFailure: Exception? = null
                var accepting = true
                var attemptFence = 0L
                if (reopenAfterCompaction) {
                    cancelSession(active); active = open(); reopenAfterCompaction = false
                }
                val token = synchronized(terminalLock) {
                    if (stopped.get() || terminalReserved || terminal) throw InterruptedException()
                    if (pauseRequested || supplements.isNotEmpty() || pendingSupplements.isNotEmpty() || breakStream) null
                    else { reasoningInterruptedAtNanos = null; attemptFence = pauseEpoch; setPhase(ExecutionPhase.STREAMING); ++generation }
                }
                if (token == null) {
                    if (boundary()) { cancelSession(active); active = open() }
                    continue
                }
                // A tool continuation is serialized by next(), not by text playback.
                options.replyAdmission?.supersede()
                transportCheckpoint = null
                request = RequestCheckpoint(UUID.randomUUID().toString(), UUID.randomUUID().toString(), owner, RequestOperation.NEXT)
                usageRequests = usageRequests + checkNotNull(request)
                contextState = contextState?.copy(input = null)
                requestUnconfirmed = true
                checkpoint()
                fun notifyOutput(event: ModelEvent) {
                    val observer = options.onStreamOutput ?: return
                    if (event is ModelEvent.TextDelta || event is ModelEvent.TextFinal ||
                        event is ModelEvent.ReasoningDelta || event is ModelEvent.ReasoningFinal ||
                        event is ModelEvent.OutputDelta || event is ModelEvent.Usage || event is ModelEvent.ToolReady || event is ModelEvent.NativeSearch) {
                        try {
                            val currentRequest = checkNotNull(request)
                            observer(currentRequest.requestId, event, currentRequest.operation == RequestOperation.RESUME ||
                                pauseRequested || attemptFence != pauseEpoch)
                        } catch (_: Exception) { /* display only */ }
                    }
                }
                val sink: (ModelEvent) -> Unit = { event ->
                    // Event callbacks are serialized independently of control calls. In particular,
                    // no persistence or observer callback below runs while terminalLock is held.
                    synchronized(eventLock) {
                    if (!accepting || token != generation || terminal || terminalReserved || stopped.get()) return@synchronized
                    if (retainsTransportOnPause() && (pauseRequested || attemptFence != pauseEpoch))
                        throw ModelDeliveryRejectedException()
                    try {
                    reconnectBudget?.check()
                    sinkFailure?.let { throw it }
                    repetitiveSurface?.let { throw RepetitiveOutputException(it) }
                    when (event) {
                        is ModelEvent.InputEstimate -> Unit // Legacy transports only; never persist a local price.
                        is ModelEvent.Usage -> {
                            val accepted = RequestUsageCheckpoint(checkNotNull(request), event)
                            val at = usage.indexOfFirst { it.request.owner == accepted.request.owner &&
                                it.request.requestId == accepted.request.requestId }
                            val nextUsage = usage.toMutableList().apply {
                                if (at < 0) add(accepted) else this[at] = accepted
                            }.toList()
                            val window = contextRuntime?.windowTokens
                            if (window != null) {
                                val acceptedInput = app.daiyu.android.domain.context.CodexContextPolicy.acceptedInput(event, window)
                                val state = checkNotNull(contextState)
                                val meter = state.meter ?: ContextMeterCheckpoint()
                                val header = preparedContextHeader
                                val pressure = acceptedInput?.takeIf { input ->
                                    checkNotNull(contextRuntime).pressureThresholdTokens?.let { input >= it } == true &&
                                        !(meter.anchorHeader == header && meter.cloudCompactionAttempted)
                                }
                                val latched = listOfNotNull(meter.pressureTokens, pressure).maxOrNull()
                                contextState = state.copy(
                                    pressure = null,
                                    meter = meter.copy(pressureTokens = latched,
                                        cloudInputTokens = acceptedInput ?: meter.cloudInputTokens))
                            }
                            checkpoint(snapshot(usageSnapshot = nextUsage))
                            usage = nextUsage
                            if (contextState?.meter?.pressureTokens != null && reserveAutomaticWait()) {
                                try { contextRuntime?.waitingForCompaction(segmentHistory.project(current)) } catch (_: Exception) { }
                            }
                            try { if (!stagingTransportBatch) options.onUsage(event) } catch (_: Exception) { /* Observer failure cannot invalidate committed usage. */ }
                        }
                        is ModelEvent.ReasoningDelta -> {
                            val id = reasoningScope + event.itemId
                            // History can span multiple requests using the same item id.
                            // Share the new immutable string only for the identical base.
                            val share = !event.cumulative && segmentHistory.sameReasoningBase(id, reasoningText[event.itemId])
                            val changed = checkText(event.itemId, event.text, final = event.cumulative, reasoning = true)
                            val accepted = if (share) reasoningText.getValue(event.itemId) else event.text
                            segmentHistory.acceptReasoning(id, accepted, final = false,
                                blockOffset = current.blocks.size, replace = event.cumulative || share)
                            apply(current) {
                                effectiveOutput = effectiveOutput || changed
                                recovered()
                            }
                            try { if (!stagingTransportBatch) options.onReasoning(event) } catch (_: Exception) { /* Observer failure cannot invalidate accepted reasoning. */ }
                        }
                        is ModelEvent.ReasoningFinal -> {
                            val changed = checkText(event.itemId, event.text, final = true, reasoning = true)
                            segmentHistory.acceptReasoning(reasoningScope + event.itemId, event.text, final = true, blockOffset = current.blocks.size)
                            apply(current) {
                                effectiveOutput = effectiveOutput || changed
                                recovered()
                            }
                            try { if (!stagingTransportBatch) options.onReasoning(event) } catch (_: Exception) { /* Observer failure cannot invalidate accepted reasoning. */ }
                        }
                        is ModelEvent.NativeSearch -> {
                            requestSideEffects = true
                            try { if (!stagingTransportBatch) options.onNativeSearch(event.copy(
                                itemId = checkNotNull(request).requestId + ":" + event.itemId)) } catch (_: Exception) {}
                        }
                        is ModelEvent.OutputDelta -> Unit // display-only model-output accounting
                        is ModelEvent.ProtocolOutput -> {
                            if (event.items.isNotEmpty()) requestSideEffects = true
                            segmentHistory.replaceSessionProtocol(current, event.items)
                            apply(current.copy(protocolItems = event.items))
                        }
                        is ModelEvent.TextDelta -> {
                            flushContinuation(event.itemId)
                            segmentHistory.finishReasoning()
                            val before = responseText[event.itemId].orEmpty()
                            val advanced = checkText(event.itemId, event.text, final = false)
                            val raw = responseText.getValue(event.itemId)
                            val text = continuationText.suffix(event.itemId, raw)
                            val blocks = current.blocks.toMutableList()
                            val at = (textFloor until blocks.size).firstOrNull { blocks[it] is MessageBlock.Text && (blocks[it] as MessageBlock.Text).itemId == event.itemId } ?: -1
                            val previous = if (at < 0) "" else (blocks[at] as MessageBlock.Text).text
                            // Both endpoints must be the exact raw strings. On overlap,
                            // withheld prefixes and tool boundaries only visible progress counts.
                            val changed = if (previous === before && text === raw) advanced
                                else text.substring(text.commonPrefixWith(previous).length).isNotBlank()
                            bodyProgress(changed)
                            if (at < 0) { if (text.isNotEmpty()) blocks.add(MessageBlock.Text(event.itemId, text)) }
                            else blocks[at] = MessageBlock.Text(event.itemId, text)
                            apply(current.copy(blocks = blocks)) {
                                effectiveOutput = effectiveOutput || changed
                                recovered()
                            }
                        }
                        is ModelEvent.TextFinal -> {
                            flushContinuation(event.itemId)
                            segmentHistory.finishReasoning()
                            checkText(event.itemId, event.text, final = true)
                            val suffix = continuationText.suffix(event.itemId, responseText.getValue(event.itemId))
                            val blocks = current.blocks.toMutableList()
                            val at = (textFloor until blocks.size).firstOrNull { blocks[it] is MessageBlock.Text && (blocks[it] as MessageBlock.Text).itemId == event.itemId } ?: -1
                            val previous = if (at < 0) "" else (blocks[at] as MessageBlock.Text).text
                            val changed = suffix.substring(suffix.commonPrefixWith(previous).length).isNotBlank()
                            bodyProgress(changed)
                            val text = MessageBlock.Text(event.itemId, suffix)
                            if (at < 0) { if (suffix.isNotEmpty()) blocks.add(text) } else blocks[at] = text
                            apply(current.copy(blocks = blocks)) {
                                effectiveOutput = effectiveOutput || changed
                                recovered()
                            }
                        }
                        is ModelEvent.ToolReady -> {
                            segmentHistory.finishReasoning()
                            val call = event.invocation
                            val prior = calls[call.id]
                            require(prior == null || prior == call) { "重复调用标识的内容不一致" }
                            check(prior == null || pending.any { it.id == call.id }) { "模型重复请求了同一个工具调用" }
                            if (prior == null) {
                                calls[call.id] = call
                                pending.add(call)
                                records[call.id] = ToolRecord(call, ToolDisposition.READY)
                                apply(current.copy(blocks = current.blocks + MessageBlock.Tool(call))) {
                                    effectiveOutput = true
                                    recovered()
                                }
                                textFloor = current.blocks.size
                            }
                        }
                    }
                    if (!stagingTransportBatch) notifyOutput(event)
                    if (effectiveOutput) requestDeliveredOutput = true
                    recovered()
                    } catch (failure: Exception) { if (failure !is TransportReconnectDeadlineException) sinkFailure = failure; throw failure }
                    }
                }
                val acknowledgedSink: (ModelEventBatch) -> ModelDeliveryAck = { batch ->
                    synchronized(eventLock) {
                        fun currentAttempt(): Boolean = accepting && token == generation && attemptFence == pauseEpoch && !terminal &&
                            !terminalReserved && !stopped.get() && !pauseRequested && !breakStream
                        if (!currentAttempt()) ModelDeliveryAck.REJECTED
                        else {
                            val beforeCurrent = current
                            val beforeHistory = segmentHistory
                            val beforeUsage = usage
                            val beforeContext = contextState
                            val beforeTransport = transportCheckpoint
                            val beforeCalls = calls.toMap()
                            val beforePending = pending.toList()
                            val beforeRecords = records.toMap()
                            val beforeResponseText = responseText.toMap()
                            val beforeReasoningText = reasoningText.toMap()
                            val beforeBaseline = reasoningBaseline
                            val beforeSurface = repetitiveSurface
                            val beforeFloor = textFloor
                            val beforeEffectiveOutput = effectiveOutput
                            val beforeDeliveredOutput = requestDeliveredOutput
                            val beforeContinuationText = continuationText.fork()
                            var committed = false
                            try {
                                check(options.runtimeStore is AtomicRuntimeStore && options.runtimeStore.durable) {
                                    "Background resume requires an atomic durable checkpoint store"
                                }
                                reconnectBudget?.check()
                                segmentHistory = segmentHistory.fork()
                                // Preserve the actual detection stride and resets, not a replay
                                // of all previous deltas or a reconstruction from final text.
                                repetition.beginBatch()
                                reasoningRepetition.beginBatch()
                                try {
                                    stagingTransportBatch = true
                                    try { batch.events.forEach(sink) } finally { stagingTransportBatch = false }
                                    if (!currentAttempt()) throw ModelDeliveryRejectedException()
                                    reconnectBudget?.check()
                                    transportCheckpoint = batch.checkpoint
                                    checkpoint()
                                    committed = true
                                } finally {
                                    repetition.finishBatch(committed)
                                    reasoningRepetition.finishBatch(committed)
                                }
                                recovered()
                                // The successful atomic write is the ACK linearization point.
                                // Pause/stop/deadline may fence later deliveries, not undo this ACK.
                                try { publish(current) } catch (_: Exception) {}
                                batch.events.forEach { event ->
                                    notifyOutput(event)
                                    try {
                                        if (event is ModelEvent.NativeSearch && currentAttempt()) options.onNativeSearch(event.copy(
                                            itemId = checkNotNull(request).requestId + ":" + event.itemId))
                                        if (event is ModelEvent.Usage) options.onUsage(event)
                                        if (event is ModelEvent.ReasoningDelta || event is ModelEvent.ReasoningFinal) options.onReasoning(event)
                                    } catch (_: Exception) {}
                                }
                                ModelDeliveryAck.ACCEPTED
                            } catch (failure: Exception) {
                                if (!committed) {
                                    current = beforeCurrent
                                    segmentHistory = beforeHistory
                                    usage = beforeUsage
                                    contextState = beforeContext
                                    transportCheckpoint = beforeTransport
                                    calls.clear(); calls.putAll(beforeCalls)
                                    pending.clear(); pending.addAll(beforePending)
                                    records.clear(); records.putAll(beforeRecords)
                                    responseText.clear(); responseText.putAll(beforeResponseText)
                                    reasoningText.clear(); reasoningText.putAll(beforeReasoningText)
                                    reasoningBaseline = beforeBaseline
                                    repetitiveSurface = beforeSurface
                                    textFloor = beforeFloor
                                    effectiveOutput = beforeEffectiveOutput
                                    requestDeliveredOutput = beforeDeliveredOutput
                                    continuationText = beforeContinuationText
                                }
                                // An uncertain write seals the run because the candidate may already
                                // have been persisted.
                                if (failure !is ModelDeliveryRejectedException) sinkFailure = failure
                                throw failure
                            }
                        }
                    }
                }
                // The public prefix is scoped to this frozen request, not earlier tool rounds.
                val requestBaseCurrent = current
                val requestBaseFloor = textFloor
                var replayRequest = false
                var transportFailure: Exception? = null
                try {
                    var attempt = 0
                    while (true) {
                        var invoked = false
                        try {
                            // The admission check is deliberately after the uncertainty
                            // checkpoint: a stop during that write must not open the request.
                            synchronized(terminalLock) {
                                if (stopped.get() || terminalReserved || terminal || token != generation) {
                                    throw InterruptedException()
                                }
                                if (pauseRequested || attemptFence != pauseEpoch) throw ModelDeliveryRejectedException()
                            }
                            val delivery = ProviderEventDeliveryGate()
                            val providerInFlight = AtomicBoolean(false)
                            val checkpointed = active as? CheckpointedResumableModelSession
                            val interrupt: () -> Unit = {
                                delivery.expire()
                                when (val original = active) {
                                    is CheckpointedResumableModelSession -> original.disconnectTransport()
                                    is RequestRetryModelSession -> original.disconnectTransport()
                                }
                            }
                            synchronized(terminalLock) {
                                if (stopped.get() || terminalReserved || terminal || token != generation) throw InterruptedException()
                                if (pauseRequested || attemptFence != pauseEpoch) throw ModelDeliveryRejectedException()
                                attemptDelivery = delivery
                                transportInterruption = interrupt
                            }
                            var binding: AutoCloseable? = null
                            try {
                                if (attempt > 0) (active as? app.daiyu.android.domain.delegation.ChildRecoverySession)?.boundary(reconnectBudget)
                                binding = reconnectBudget?.attach(interrupt)
                                reconnectBudget?.check()
                                val attemptSink: (ModelEvent) -> Unit = { event ->
                                    val ack = delivery.deliverAcknowledged {
                                        try { options.diagnostics?.let { trace -> when (event) {
                                            is ModelEvent.TextDelta -> trace.input(InputKind.TEXT_DELTA, event.text.length)
                                            is ModelEvent.TextFinal -> trace.input(InputKind.TEXT_FINAL, event.text.length)
                                            is ModelEvent.ReasoningDelta -> trace.input(InputKind.REASON_DELTA, event.text.length)
                                            is ModelEvent.ReasoningFinal -> trace.input(InputKind.REASON_FINAL, event.text.length)
                                            else -> trace.input(InputKind.OTHER, -1)
                                        } } } catch (_: Throwable) { }
                                        diagnostic(RunDiagnosticStage.MODEL_EVENT) { sink(event) }
                                        ModelDeliveryAck.ACCEPTED
                                    }
                                    if (ack == ModelDeliveryAck.REJECTED && providerInFlight.get() &&
                                        (active is RequestRetryModelSession || active is CheckpointedResumableModelSession))
                                        throw ModelDeliveryRejectedException()
                                }
                                // attach/check may call outside code. Re-admit only while the
                                // registered gate and the pre-checkpoint pause fence still match.
                                synchronized(terminalLock) {
                                    if (stopped.get() || terminalReserved || terminal || token != generation) throw InterruptedException()
                                    if (pauseRequested || attemptFence != pauseEpoch || delivery.isClosed) throw ModelDeliveryRejectedException()
                                }
                                if (replayRequest) {
                                    synchronized(eventLock) {
                                        flushContinuation()
                                        val prefix = current.blocks.drop(requestBaseFloor)
                                            .filterIsInstance<MessageBlock.Text>().joinToString("") { it.text }
                                        (active as RequestRetryModelSession).prepareContinuation(RequestContinuation(prefix, requestDeliveredOutput))
                                        val discarded = pending.map { it.id }.toSet()
                                        // Only this unconfirmed response's READY calls are revoked.
                                        discarded.forEach { id ->
                                            if (records[id]?.disposition == ToolDisposition.READY) {
                                                records.remove(id); calls.remove(id)
                                            }
                                        }
                                        current = segmentHistory.continueRequest(current, discarded,
                                            requestBaseCurrent.protocolItems, requestBaseCurrent.blocks.size)
                                        transportCheckpoint = null
                                        pending.clear()
                                        responseText.clear(); reasoningText.clear()
                                        reasoningBaseline = emptyMap()
                                        repetitiveSurface = null
                                        repetition.reset()
                                        reasoningRepetition.reset()
                                        textFloor = current.blocks.size
                                        continuationText = ContinuationText(prefix)
                                        reasoningScope = checkNotNull(request).attemptId + ":"
                                        contextState = contextState?.copy(input = null)
                                        apply(current)
                                    }
                                    replayRequest = false
                                }
                                reconnectBudget?.check()
                                synchronized(terminalLock) {
                                    if (stopped.get() || terminalReserved || terminal || token != generation) throw InterruptedException()
                                    if (pauseRequested || attemptFence != pauseEpoch || delivery.isClosed) throw ModelDeliveryRejectedException()
                                }
                                effectiveOutput = false
                                invoked = true
                                sessionAwaitingFirstNext = false
                                if (attempt == 0 && tool is CatalogTool) {
                                    active.updateToolDefinitions(requestDefinitions)
                                }
                                providerInFlight.set(true)
                                diagnostic(RunDiagnosticStage.MODEL_REQUEST) {
                                if (checkpointed != null) {
                                    check(options.runtimeStore is AtomicRuntimeStore && options.runtimeStore.durable) {
                                        "Background resume requires an atomic durable checkpoint store"
                                    }
                                    val batchSink: (ModelEventBatch) -> ModelDeliveryAck = { batch ->
                                        delivery.deliverAcknowledged { diagnostic(RunDiagnosticStage.MODEL_ACK) { acknowledgedSink(batch) } }
                                    }
                                    if (attempt == 0) {
                                        outputsOffered = true
                                        checkpointed.nextAcknowledged(outputs, attemptSink, batchSink)
                                    } else checkpointed.resumeAcknowledged(batchSink)
                                } else if (attempt == 0) {
                                    outputsOffered = true
                                    active.next(outputs, attemptSink)
                                } else (active as ResumableModelSession).resume(attemptSink)
                                }
                                reconnectBudget?.check()
                            } finally {
                                providerInFlight.set(false)
                                synchronized(terminalLock) {
                                    if (attemptDelivery === delivery) attemptDelivery = null
                                    if (transportInterruption === interrupt) transportInterruption = null
                                }
                                // Drain even when releasing an external budget binding fails.
                                try { binding?.close() } finally { delivery.close() }
                            }
                            synchronized(eventLock) { flushContinuation() }
                            reconnectBudget?.finish(if (effectiveOutput) "succeeded" else "failed")
                            reconnectBudget = null
                            break
                        } catch (failure: Exception) {
                            if (stopped.get() || breakStream || sinkFailure != null) throw failure
                            // No HTTP request has started: a control fence is not a network error.
                            if (!invoked && failure is ModelDeliveryRejectedException && retainsTransportOnPause()) {
                                awaitPause()
                                synchronized(terminalLock) {
                                    if (stopped.get() || terminalReserved || breakStream) throw InterruptedException()
                                    attemptFence = pauseEpoch
                                    setPhase(ExecutionPhase.STREAMING, attempt)
                                }
                                checkpoint()
                                continue
                            }
                            reconnectBudget?.check()
                            synchronized(eventLock) { flushContinuation() }
                            val resumable = active as? ResumableModelSession
                            val classified = (failure as? ModelRequestException)?.failure
                                ?: if (failure is ModelDeliveryRejectedException && (active is CheckpointedResumableModelSession || active is RequestRetryModelSession))
                                    ModelFailure.NETWORK else null
                            val reported = failure as? ModelRequestException
                            // Explicit context rejection has its own bounded recovery, never generic reconnect.
                            if (reported?.hasUnconfirmedTerminalTools == true || classified == ModelFailure.CONTEXT_LIMIT) throw failure
                            // A paused attempt's cancellation is not a new provider error, even after fast resume.
                            val providerDiagnostic = reported?.diagnostic?.let { detail ->
                                if (detail.transport == null) detail
                                else detail.copy(transport = null).takeUnless { it == ModelRequestDiagnostic() }
                            }
                            val controlInterruption = reported?.transportInterrupted == true ||
                                providerDiagnostic == null && attemptFence != pauseEpoch &&
                                classified in setOf(ModelFailure.NETWORK, ModelFailure.TIMEOUT)
                            if (reported != null && !controlInterruption)
                                reconnectBudget?.updateReason(reported.failure, reported.diagnostic)
                            val childRecovery = active as? app.daiyu.android.domain.delegation.ChildRecoverySession
                            val policy = childRecovery?.policy ?: options.reconnect
                            if (childRecovery != null && childRecovery.retriesCurrentRequest &&
                                records.values.any { it.disposition == ToolDisposition.UNKNOWN }) throw failure
                            val factory = policy.budgetFactory.takeIf { active is CheckpointedResumableModelSession || active is RequestRetryModelSession }
                            val canResume = try { resumable?.canResume == true } catch (_: Exception) { false }
                            val notRetryable = if (classified == ModelFailure.REQUEST && reported?.diagnostic?.let {
                                    it.httpStatus == 400 && it.rejection == RequestRejection.ENCRYPTED_REASONING_REJECTED
                                } == true) {
                                !policy.repairRejectedEncryptedReasoning ||
                                    (active as? RequestRetryModelSession)?.retriesCurrentRequest != true
                            } else if (reported?.isHttpForbidden == true && policy.retryHttpForbidden) {
                                false
                            } else classified !in policy.failures
                            if ((factory == null && attempt >= policy.maxAttempts) || notRetryable || !canResume) throw failure
                            val pauseContinuation = controlInterruption && factory != null
                            replayRequest = (active as? RequestRetryModelSession)?.retriesCurrentRequest == true
                            segmentHistory.finishReasoning()
                            apply(current)
                            // A user-cancelled transport still resumes through the original request boundary,
                            // but only a real failure may create a reconnect notice or start its budget.
                            if (factory != null && !pauseContinuation && reconnectBudget == null)
                                reconnectBudget = factory.create(round, checkNotNull(classified), reported?.diagnostic)
                            syncReconnectPause()
                            reconnectBudget?.check()
                            if (pauseRequested) awaitPause()
                            reconnectBudget?.check()
                            synchronized(terminalLock) {
                                if (stopped.get() || terminalReserved || breakStream) throw InterruptedException()
                                setPhase(if (pauseContinuation && reconnectBudget == null) ExecutionPhase.STREAMING
                                    else ExecutionPhase.RECONNECTING, ++attempt)
                            }
                            checkpoint()
                            val waitMillis = if (childRecovery == null) policy.delayMillis else maxOf(
                                (policy.delayMillis shl (attempt - 1).coerceIn(0, 4)).coerceAtMost(30_000L),
                                reported?.diagnostic?.retryAfterMillis?.coerceIn(0L, 3_600_000L) ?: 0L)
                            childRecovery?.waiting(attempt, waitMillis)
                            if (!pauseContinuation && waitMillis > 0) {
                                // A deadline park is outside the control lock and is interruptible
                                // by stop/resume's unpark; unlike sleep it does not add stop latency.
                                val deadline = System.nanoTime() + waitMillis * 1_000_000L
                                while (true) {
                                    reconnectBudget?.check()
                                    if (reconnectBudget != null && pauseRequested) awaitPause()
                                    childRecovery?.boundary(reconnectBudget)
                                    val remaining = deadline - System.nanoTime()
                                    if (remaining <= 0L) break
                                    synchronized(terminalLock) {
                                        if (stopped.get() || terminalReserved || breakStream) throw InterruptedException()
                                        boundaryWaiter = Thread.currentThread()
                                    }
                                    LockSupport.parkNanos(minOf(remaining, 100_000_000L))
                                    synchronized(terminalLock) {
                                        if (boundaryWaiter === Thread.currentThread()) boundaryWaiter = null
                                        if (stopped.get() || terminalReserved || breakStream) throw InterruptedException()
                                    }
                                }
                            }
                            reconnectBudget?.check()
                            if (reconnectBudget != null && pauseRequested) awaitPause()
                            synchronized(terminalLock) {
                                if (stopped.get() || terminalReserved || breakStream) throw InterruptedException()
                                reasoningInterruptedAtNanos = null
                                setPhase(ExecutionPhase.STREAMING, attempt)
                                attemptFence = pauseEpoch
                            }
                            request = if (replayRequest) RequestCheckpoint(UUID.randomUUID().toString(),
                                UUID.randomUUID().toString(), owner, RequestOperation.NEXT)
                            else checkNotNull(request).copy(attemptId = UUID.randomUUID().toString(), operation = RequestOperation.RESUME)
                            usageRequests = if (replayRequest) usageRequests + checkNotNull(request)
                                else usageRequests.map { if (it.requestId == request?.requestId) checkNotNull(request) else it }
                            // Persist the resumed request boundary before invoking transport again.
                            checkpoint()
                        }
                    }
                } catch (failure: Exception) { transportFailure = failure }
                finally {
                    try { reconnectBudget?.finish(if (stopped.get()) "stopped" else if (transportFailure != null) "failed" else "succeeded") }
                    catch (failure: Exception) { if (transportFailure == null) transportFailure = failure }
                    finally { reconnectBudget = null; transportInterruption = null }
                    // Fence after all currently executing callbacks, not merely after the
                    // transport returns. Late callbacks then observe accepting=false/token mismatch.
                    synchronized(eventLock) {
                        accepting = false
                        segmentHistory.finishReasoning()
                        current = segmentHistory.project(current)
                        synchronized(terminalLock) { generation++ }
                    }
                }
                sinkFailure?.let { throw it }
                if (stopped.get()) throw InterruptedException()
                repetitiveSurface?.let { throw RepetitiveOutputException(it) }
                val requestFailure = transportFailure
                // A provider-confirmation error is final even if a pause raced the last frame.
                if (requestFailure is ModelRequestException && requestFailure.hasUnconfirmedTerminalTools) throw requestFailure
                if (breakStream) {
                    // A cancelled stream never confirms pending tools. Only accepted text is retained.
                    cancelSession(active)
                    boundary()
                    active = open()
                    continue
                }
                if (requestFailure is ModelPreparationChangedException) {
                    cancelSession(active)
                    boundary(rebind = true)
                    pressureChecked = false
                    active = open()
                    continue
                }
                if (requestFailure != null && (pauseRequested || breakStream)) {
                    cancelSession(active); boundary(); pressureChecked = false; active = open(); continue
                }
                if (requestFailure != null) {
                    if (!requestDeliveredOutput && pending.isEmpty() && !requestSideEffects && recoverOverflow(requestFailure)) {
                        cancelSession(active)
                        active = open()
                        continue
                    }
                    throw requestFailure
                }
                compactedSinceSuccess = false
                requestUnconfirmed = false
                contextRuntime?.let { runtime ->
                    val state = checkNotNull(contextState)
                    val receipt = usage.lastOrNull { it.source == UsageRequestSource.MAIN && it.request == request }?.snapshot
                    val reportedTotal = receipt?.inputTokens?.let { prompt ->
                        receipt.outputTokens?.takeIf { it >= 0 && prompt in 0..Long.MAX_VALUE - it }?.let { prompt + it }
                    }
                    val meter = state.meter ?: ContextMeterCheckpoint()
                    val cloudInput = meter.cloudInputTokens
                    val header = runtime.headerIdentity(requestDefinitions)
                    val threshold = runtime.pressureThresholdTokens
                    val rearm = cloudInput != null && threshold != null && cloudInput < threshold
                    contextState = state.copy(meter = meter.copy(anchorHeader = header, anchorEstimate = null,
                        anchorSurface = null, anchorUsageTotal = reportedTotal, overflowRetries = 0,
                        cloudInputTokens = cloudInput,
                        cloudCompactionAttempted = meter.anchorHeader == header && meter.cloudCompactionAttempted && !rearm))
                }
                pressureChecked = false
                round++
                synchronized(terminalLock) { setPhase(ExecutionPhase.BOUNDARY) }
                checkpoint()
                val frameRevision = options.replyAdmission?.publish(current)
                options.onRequestCompletedBoundary()
                require(pending.none { it.name == "ask_user" } || pending.size == 1) { "ask_user必须独占工具批次" }
                options.validateBatch(pending.toList())
                if (pending.any { it.name == "ask_user" }) {
                    check(allowBarrier) { "ask_user需要startSlice" }
                    check(options.receiptBatchExecutor != null && options.runtimeStore is AtomicRuntimeStore &&
                        options.runtimeStore.durable) { "ask_user需要持久原子检查点和receipt执行器" }
                }
                if (pending.isEmpty()) {
                    if (boundary()) { cancelSession(active); active = open(); continue }
                    var completed = false
                    while (true) {
                        compactAtBoundary()
                        // The last provider receipt can cross the threshold even when there
                        // is no tool continuation. Honor it before reserving the terminal row,
                        // without opening another main-model request.
                        if (options.compactBeforeCompletion && contextState?.meter?.pressureTokens != null)
                            awaitContextCapacity(beforeCompletion = true)
                        val decision = synchronized(terminalLock) {
                            if (stopped.get() || terminalReserved) throw InterruptedException()
                            when {
                                pauseRequested || supplements.isNotEmpty() || pendingSupplements.isNotEmpty() || breakStream -> 0
                                pendingCompact != null -> 1
                                else -> { terminalReserved = true; 2 }
                            }
                        }
                        if (decision == 1) continue
                        completed = decision == 2
                        break
                    }
                    if (completed) {
                        apply(current.copy(status = RunStatus.COMPLETED))
                        return current
                    }
                    continue
                }
                // The ready event is data, not permission to dispatch. No event/control lock
                // is held here. The exact draw includes the reasoning disclosure's idle frame.
                if (frameRevision != null && (reasoningText.values.any { it.isNotBlank() } ||
                        responseText.values.any { it.isNotBlank() })) {
                    options.replyAdmission?.awaitToolFrame(frameRevision) { stopped.get() || pauseRequested }
                }
                // New tool calls wait for resume; started calls still finish and persist their receipts.
                awaitPause()
                if (stopped.get() || terminalReserved) throw InterruptedException()
                val batch = options.batchExecutor
                val receiptBatch = options.receiptBatchExecutor
                // Admission has not moved: never show a ToolReady event or a paused batch as dispatched.
                // The active batch still has two real writes before it can enter its executor.
                val batched = batch != null || receiptBatch != null
                synchronized(terminalLock) {
                    setPhase(ExecutionPhase.TOOL_EXECUTING)
                    execution = execution.copy(activeToolCalls = if (batched) pending.map { it.id }.toSet() else emptySet(),
                        preparingBatch = batched,
                        batchPreparationNs = if (batched && !execution.pauseRequested) System.nanoTime() else null)
                }
                try {
                if (batched) notifyBatchActivity()
                checkpoint()
                if (receiptBatch != null) {
                    pending.forEach { records[it.id] = ToolRecord(it, ToolDisposition.IN_FLIGHT) }
                    checkpoint()
                    if (stopped.get() || terminalReserved) throw InterruptedException()
                    val repeatsUnknown = pending.any { (it.name to it.arguments) in unknownOperations }
                    val receipts = if (repeatsUnknown) pending.map { call ->
                        ToolDispatchResult(call.id, DispatchOutcome.NotExecuted(
                            if ((call.name to call.arguments) in unknownOperations) "unknown_effect_no_replay"
                            else "batch_contains_unknown_replay"))
                    } else try {
                        finishBatchPreparation()
                        if (stopped.get() || terminalReserved) throw InterruptedException()
                        val start = if (allowBarrier) {
                            diagnostic(RunDiagnosticStage.TOOL_EXECUTION) { receiptBatch.start(current, pending.toList(), stopped::get) }
                        } else {
                            ReceiptBatchStart.Completed(diagnostic(RunDiagnosticStage.TOOL_EXECUTION) { receiptBatch.execute(current, pending.toList(), stopped::get) })
                        }
                        val completed = when (start) {
                            is ReceiptBatchStart.Completed -> start.receipts
                            is ReceiptBatchStart.Suspended -> {
                                check(allowBarrier)
                                val offer = start.offer
                                val call = pending.single()
                                check(call.name == "ask_user" && offer.context.owner === executionOwner &&
                                    executionOwner.owns(current) && offer.context.invocation === call &&
                                    offer.pending.callId == call.id && !offer.waitingCommitted &&
                                    records[call.id]?.disposition == ToolDisposition.IN_FLIGHT) { "barrier身份不匹配" }
                                val receipt = awaitBarrier(offer)
                                if (stopped.get() || terminalReserved) throw InterruptedException()
                                val finished = offer.finish(receipt)
                                pendingCheckpoint = null
                                setPhase(ExecutionPhase.TOOL_EXECUTING)
                                listOf(finished)
                            }
                        }
                        completed.also {
                            check(it.map { receipt -> receipt.callId } == pending.map { call -> call.id }) {
                                "批次结果身份或顺序错误"
                            }
                        }
                    } catch (failure: Exception) {
                        if (failure is PersistenceException || failure is InterruptedException) throw failure
                        pendingCheckpoint = null
                        execution = execution.copy(activeToolCalls = emptySet(), batchPreparationNs = null)
                        val code = toolFailureCode(ToolFailureStage.BATCH, failure)
                        pending.map { ToolDispatchResult(it.id, DispatchOutcome.Unknown(code)) }
                    }
                    // An unresolved user-input barrier is not an ordinary tool result.
                    val unknownAnswer = receipts.singleOrNull()?.outcome as? DispatchOutcome.Unknown
                    if (pending.singleOrNull()?.name == "ask_user" && unknownAnswer != null) {
                        val call = pending.single()
                        records[call.id] = ToolRecord(call, ToolDisposition.UNKNOWN)
                        throw UnknownToolOutcomeException(listOf(unknownAnswer.code))
                    }
                    val reported = linkedMapOf<ToolCallId, String>()
                    pending.zip(receipts).forEach { (call, receipt) ->
                        when (val outcome = receipt.outcome) {
                            is DispatchOutcome.Confirmed -> {
                                records[call.id] = ToolRecord(call,
                                    if (outcome.isError) ToolDisposition.FAILED else ToolDisposition.SUCCEEDED,
                                    outcome.payload)
                                reported[call.id] = outcome.payload
                            }
                            is DispatchOutcome.NotExecuted -> {
                                val result = notExecutedToolResult(call.name, outcome.code, outcome.pathChange)
                                records[call.id] = ToolRecord(call, ToolDisposition.NOT_EXECUTED, result)
                                reported[call.id] = result
                            }
                            is DispatchOutcome.Unknown -> {
                                records[call.id] = ToolRecord(call, ToolDisposition.UNKNOWN)
                                unknownOperations.add(call.name to call.arguments)
                                reported[call.id] = ModelHistory.unknownToolResult(outcome.code)
                            }
                        }
                    }
                    execution = execution.copy(activeToolCalls = emptySet(), preparingBatch = false, batchPreparationNs = null)
                    outputs = reported.map { (id, result) -> ToolOutput(id, result) }
                    // UNKNOWN closes the model protocol only; it never confirms the ledger or tool record.
                    apply(current.copy(blocks = current.blocks.map {
                        if (it is MessageBlock.Tool && it.invocation.id in reported)
                            it.copy(result = reported.getValue(it.invocation.id)) else it
                    }))
                } else if (batch != null) {
                    pending.forEach { records[it.id] = ToolRecord(it, ToolDisposition.IN_FLIGHT) }
                    checkpoint()
                    if (stopped.get() || terminalReserved) throw InterruptedException()
                    finishBatchPreparation()
                    if (stopped.get() || terminalReserved) throw InterruptedException()
                    val batchOutputs = try { diagnostic(RunDiagnosticStage.TOOL_EXECUTION) { batch.execute(current, pending.toList(), toolStarts) } } catch (_: Exception) {
                        execution = execution.copy(activeToolCalls = emptySet(), batchPreparationNs = null)
                        pending.forEach {
                            records[it.id] = ToolRecord(it, ToolDisposition.UNKNOWN)
                            unknownOperations.add(it.name to it.arguments)
                        }
                        checkpoint()
                        throw UnknownToolOutcomeException()
                    }
                    check(batchOutputs.map { it.callId } == pending.map { it.id }) { "批次结果身份或顺序错误" }
                    outputs = batchOutputs
                    val byId = batchOutputs.associate { it.callId to it.output }
                    pending.forEach {
                        val result = byId.getValue(it.id)
                        records[it.id] = ToolRecord(it, ToolDisposition.SUCCEEDED, result)
                        results[it.id] = result
                    }
                    apply(current.copy(blocks = current.blocks.map {
                        if (it is MessageBlock.Tool && it.invocation.id in byId) it.copy(result = byId[it.invocation.id]) else it
                    }))
                } else outputs = pending.map { call ->
                    execution = execution.copy(activeToolCalls = setOf(call.id))
                    try {
                    if (stopped.get()) throw InterruptedException()
                    val key = call.name to call.arguments
                    check(key !in unknownOperations) { "未知操作禁止等价重放" }
                    val sideEffect = requestDefinitions.firstOrNull { it.name == call.name }?.sideEffect == true
                    if (sideEffect) check(options.toolJournal?.durable == true) { "副作用工具需要持久执行日志" }
                    val result = results.getOrPut(call.id) {
                        val claim = options.toolJournal?.claim(current, call) ?: ToolClaim.Execute
                        when (claim) {
                            is ToolClaim.Cached -> claim.result
                            ToolClaim.Unknown -> {
                                execution = execution.copy(activeToolCalls = emptySet())
                                unknownOperations.add(key)
                                records[call.id] = ToolRecord(call, ToolDisposition.UNKNOWN)
                                checkpoint()
                                throw UnknownToolOutcomeException()
                            }
                            ToolClaim.Execute -> {
                                records[call.id] = ToolRecord(call, ToolDisposition.IN_FLIGHT)
                                checkpoint() // Must commit before crossing the tool boundary.
                                try {
                                    val value = diagnostic(RunDiagnosticStage.TOOL_EXECUTION) {
                                        if (!toolStarts.awaitStart()) throw InterruptedException()
                                        tool.execute(call)
                                    }
                                    options.toolJournal?.complete(current, call, value)
                                    value
                                } catch (failure: Exception) {
                                    execution = execution.copy(activeToolCalls = emptySet())
                                    unknownOperations.add(key)
                                    records[call.id] = ToolRecord(call, ToolDisposition.UNKNOWN)
                                    checkpoint()
                                    throw if (failure is InterruptedException) failure else UnknownToolOutcomeException()
                                }
                            }
                        }
                    }
                    records[call.id] = ToolRecord(call, ToolDisposition.SUCCEEDED, result)
                    // Persist the result before handing it back to a model.
                    apply(current.copy(blocks = current.blocks.map {
                        if (it is MessageBlock.Tool && it.invocation.id == call.id) it.copy(result = result) else it
                    }))
                    ToolOutput(call.id, result)
                    } finally { execution = execution.copy(activeToolCalls = emptySet()) }
                }
                } finally {
                    synchronized(terminalLock) { execution = execution.copy(activeToolCalls = emptySet(), preparingBatch = false, batchPreparationNs = null) }
                }
                outputsOffered = false // A new tool-result batch has not reached ModelSession.next.
                if (contextRuntime != null && compactAtBoundary()) {
                    cancelSession(active); active = open(); reopenAfterCompaction = false
                } else checkpoint()
            }
        } catch (failure: Exception) {
            if (allowBarrier && failure is PersistenceException) {
                synchronized(terminalLock) {
                    terminalReserved = true
                    terminal = true
                    setPhase(ExecutionPhase.TERMINAL)
                }
                throw failure
            }
            pendingCheckpoint = null
            records.entries.forEach { entry ->
                if (entry.value.disposition == ToolDisposition.IN_FLIGHT) {
                    entry.setValue(entry.value.copy(disposition = ToolDisposition.UNKNOWN))
                }
            }
            val terminalInfo = synchronized(terminalLock) {
                // A reservation is only an in-memory ordering decision. Its durable outcome must
                // be read back after a failed terminal commit; it is never proof of COMPLETED.
                val reserved = terminalReserved
                terminalReserved = true
                terminal = true
                setPhase(ExecutionPhase.TERMINAL)
                val outcome = if (stopped.get()) RunStatus.STOPPED
                else if (reserved) RunStatus.COMPLETED
                else RunStatus.FAILED
                Pair(reserved, outcome)
            }
            val wasReserved = terminalInfo.first
            val status = terminalInfo.second
            val baseError = if (failure is PersistenceException) "保存失败，已显示内容可能未落盘" else
                if (failure is CompactionFailure) "上下文压缩失败，本轮已停止" else
                if (failure is ModelRequestException && failure.failure == ModelFailure.CONTEXT_LIMIT && compactedSinceSuccess)
                    "压缩后请求仍超过模型上下文限制，已停止重试。请减少工具或附件，或改用更大上下文窗口。\n" + failure.detailedMessage else
                if (failure is UnknownToolOutcomeException) "工具结果未知，任务已停止。请先查看执行记录" +
                    failure.codes.mapNotNull(::toolFailureDiagnostic).distinct().take(4).joinToString("、").let { if (it.isEmpty()) "" else "（原因：$it）" } else
                if (failure is VideoUploadException) failure.detailedMessage else
                if (failure is TransportReconnectDeadlineException) failure.detailedMessage else
                if (failure is RepetitiveOutputException) "模型${failure.surface}高度重复，本次请求已中止" else if (failure is ModelRequestException) failure.detailedMessage else "请求失败，请检查模型设置或网络"
            // Close only ended, uncertain executions. This is a reported UNKNOWN, not a
            // result cache or a ledger confirmation; terminal cleanup is not a replay.
            val unknownIds = records.values.filter { it.disposition == ToolDisposition.UNKNOWN }
                .map { it.invocation.id }.toSet()
            val next = current.copy(status = status,
                blocks = current.blocks.map { block ->
                    if (block is MessageBlock.Tool && block.result == null && block.invocation.id in unknownIds)
                        block.copy(result = ModelHistory.UNKNOWN_TOOL_RESULT) else block
                },
                error = if (status == RunStatus.STOPPED || status == RunStatus.COMPLETED) null else baseError)
            val runtime = options.runtimeStore
            val terminalCommitWasAttempted = wasReserved && status == RunStatus.COMPLETED
            // A terminal write may have succeeded before throwing. Never replace it with
            // a second unconditional terminal write, including on legacy stores.
            if (!terminalCommitWasAttempted && !(runtime is AtomicRuntimeStore && failure is PersistenceException)) {
                try {
                    apply(next)
                    return current
                } catch (saveFailure: Exception) {
                    if (allowBarrier && saveFailure is PersistenceException) throw saveFailure
                    /* A failed terminal receipt is confirmed only by reading. */
                }
            }
            if (runtime is AtomicRuntimeStore) {
                // Read only: a live owner's uncertain receipt never authorizes process recovery.
                // Do not issue a second unconditional terminal commit.
                try {
                    val committed = runtime.readCommittedCheckpoint(snapshot(next))
                    if (committed != null) {
                        val actual = committed.message
                        check(actual.id == current.id && actual.conversationId == current.conversationId &&
                            actual.runId == current.runId && committed.owner == owner &&
                            committed.revision in 1..(revision + 1))
                        check((committed.phase == ExecutionPhase.TERMINAL) == (actual.status != RunStatus.RUNNING))
                        current = actual
                        if (committed.phase == ExecutionPhase.TERMINAL) {
                            try { publish(current) } catch (_: Exception) { }
                            return current
                        }
                    }
                } catch (_: Exception) { /* No write or recovery follows an uncertain receipt. */ }
            }
            val persistenceError = if (runtime !is AtomicRuntimeStore) "保存失败，已显示内容可能未落盘"
            else "无法确认最终状态是否已保存"
            // In particular, a reserved COMPLETED state is not returned as success unless the
            // atomic reconciliation read actually confirms it.
            current = current.copy(status = if (status == RunStatus.COMPLETED) RunStatus.FAILED else status,
                error = persistenceError)
            try { publish(current) } catch (_: Exception) { }
            return current
        } finally {
            finishAutomaticWaiting()
            wakeToolWaiters()
            val toCancel = synchronized(terminalLock) {
                val captured = session
                session = null
                captured
            }
            cancelSession(toCancel)
            val rejected = synchronized(terminalLock) {
                pendingSupplements.toList().also { pendingSupplements.clear() }
            }
            rejected.forEach { completeAdmission(it, SupplementAdmission.Rejected(it.message.id)) }
            val abandoned = synchronized(terminalLock) { pendingCompact.also { compactionSlot = null } }
            try { abandoned?.completed?.invoke(false, "任务已结束，无法压缩") } catch (_: Exception) { }
        }
    }
}
private class CompactionFailure(cause: Exception) : RuntimeException(cause)
class PersistenceException(cause: Throwable) : RuntimeException("Conversation persistence failed", cause)

internal fun notExecutedToolResult(toolName: String, code: String,
    pathChange: app.daiyu.android.domain.tools.TerminalPathChange? = null): String {
    ModelHistory.browserScopeNotExecutedResult(toolName, code)?.let { return it }
    val original = "{\"ok\":false,\"executed\":false,\"error\":" + jsonQuote(code) + "}"
    if (code == "batch_contains_unknown_replay" || code == "unknown_effect_no_replay" || code == "unknown_effect_protected")
        return original.dropLast(1) + ",\"message\":\"未执行本次调用。不要重放结果未知的操作；可将独立操作或只读核实另行提交。\"}"
    if (toolName == "assistant_memory_write" || toolName == "assistant_memory_delete") {
        val message = when (code) {
            "assistant_memory_invalid_entry" -> "编号无效，未执行本次修改。请重新调用 assistant_memory_read 核对最新目标原文，原样复制对应的 entries[].entry_id（含 m 前缀）后可重新提交。不要猜编号或用行号、偏移或原文代替。"
            "assistant_memory_revision_conflict" -> "记忆已变更，未执行本次操作；本轮不要重试。"
            "invalid_content" -> "此条记忆未写入：请使用长度符合限制的单行纯文本。"
            "content_policy_rejected" -> "此条记忆未写入：只允许明确表达的长期偏好或可复用事实；不要保存秘密、敏感内容或临时请求。"
            else -> null
        }
        if (message != null) return original.dropLast(1) + ",\"message\":" + jsonQuote(message) + "}"
    }
    if (toolName == "terminal_exec") {
        if (code == "backend_path_changed_not_executed" && pathChange != null) {
            val reason = pathChange.renewal
            val hint = when {
                reason == "unconfirmed_exit" -> "尚未确认旧命令退出或收尾完成。先检查原任务，不要重发。"
                reason == "different_content" -> "su 内容已变化，未执行。请先核对 Root 组件来源，不自动重发。"
                reason?.startsWith("proof_") == true -> "su 文件身份变化，无法比对前后内容，并不代表内容不同。确认来源后可在设置 → 运行模式重新点 Root，再发起新任务。勿重发旧命令。"
                reason != null -> "启动链或其他路径也有变化，未执行。请先核对环境，不自动重发。"
                ":su:transport" in pathChange.label -> "su 启动链身份变化，未执行。确认来源后可在设置 → 运行模式重新点 Root 验证后发起新任务。不自动重发、切换或重装。"
                else -> "后端路径身份变化，未执行。保留原环境，不自动重发或切换。"
            }
            val detail = reason?.let { ",\"su_renewal\":" + jsonQuote(it) }.orEmpty()
            return original.dropLast(1) + ",\"path_change\":" + jsonQuote(pathChange.label) + detail + ",\"message\":" + jsonQuote(hint) + "}"
        }
        if (code == "linux_workspace_transport_changed")
            return original.dropLast(1) + ",\"message\":\"启动组件身份变化，Linux 未启动。若用户确认刚更新 Root，可在设置 → 运行模式重新点 Root 验证后发起新任务。可用 terminal_workspace_read 读源码，勿重放命令。\"}"
        if (code == "linux_environment_not_bound_to_run" || code in setOf(
                "linux_workspace_installation_changed", "linux_workspace_not_admitted", "linux_workspace_inspection_failed"))
            return original.dropLast(1) + ",\"message\":\"本轮未绑定 Linux，不代表未安装。可独立用 terminal_workspace_read 读取已授权源码；不要自动重装或重放命令。\"}"
        val prefix = "terminal_previous_job_in_progress:job_id="
        val job = code.removePrefix(prefix)
        if (job != code && job.matches(Regex("[a-f0-9-]{36}"))) return original.dropLast(1) +
            ",\"job_id\":" + jsonQuote(job) + ",\"message\":\"本次新命令未执行。原任务仍在运行或收尾，请用 terminal_read 查询原 job_id，不要重发。\"}"
    }
    if (toolName !in setOf("screen", "screen_action", "launch_app")) return original
    val hint = when (code) {
        "VIRTUAL_SCREEN_APP_RESTART_UNSUPPORTED" ->
            "应用仍在其他屏幕运行，虚拟屏不支持强制重启此应用，未执行启动。" to
                "请用户先保存进度，手动关闭原应用任务后再发起操作；不要自动重试或切换主屏。"
        "VIRTUAL_SCREEN_APP_RESTART_DENIED", "VIRTUAL_SCREEN_APP_RESTART_CANCELLED" ->
            "重启申请已拒绝或取消，未执行启动。" to "尊重用户选择，停止本次启动，不重复申请。"
        "VIRTUAL_SCREEN_APP_RESTART_TIMEOUT" ->
            "两分钟内未收到重启确认，未执行启动。" to "告知用户申请已过期，不重复申请。"
        "VIRTUAL_SCREEN_NOTIFICATION_PERMISSION_REQUIRED" ->
            "虚拟屏无法显示重启审批通知，未执行启动。" to "请用户检查虚拟屏通知权限，不替用户修改设置。"
        "VIRTUAL_SCREEN_APP_LAUNCH_BUSY" ->
            "虚拟屏已有启动请求在处理，本次启动未执行。" to "不要重复发起启动。"
        "APPLICATION_WINDOW_NOT_ACTIVE_NOT_EXECUTED", "NO_ACTIVE_EXTERNAL_WINDOW" ->
            "无障碍尚未确认活动窗口；窗口读取失败不等于屏幕关闭或锁屏。" to
                "停止本次屏幕操作并报告窗口读取异常；不要因此要求用户点亮或解锁屏幕，不要用Shell绕过。"
        "APPLICATION_WINDOW_METADATA_UNAVAILABLE_NOT_EXECUTED" ->
            "无障碍窗口元数据读取失败，未执行屏幕操作；这不是锁屏结论。" to
                "报告窗口读取异常，不要推测锁屏或Root权限不足，不要反复重试。"
        "SERVICE_DISCONNECTED_NOT_EXECUTED" ->
            "无障碍服务尚未连接，未执行屏幕操作。" to "报告服务连接异常，不要把服务未连接解释为锁屏。"
        "SERVICE_PERMISSION_REVOKED_NOT_EXECUTED" ->
            "系统已撤销本应用的无障碍服务授权。" to "说明缺少无障碍服务授权；不要改用Shell绕过。"
        "SCREEN_LOCKED_NOT_EXECUTED" ->
            "检测到屏幕已锁定或不可交互，未执行屏幕操作。" to "请用户点亮并解锁屏幕后重新发起操作。"
        "SELF_APP_TARGET_LOST" ->
            "未确认代鱼自身仍是获准的前台窗口；未执行屏幕操作。" to "报告自身目标窗口未确认，不要推测锁屏，也不要将旧节点用于其他应用。"
        "TARGET_PACKAGE_MISMATCH_NOT_EXECUTED" ->
            "当前活动窗口与指定应用不一致，未执行屏幕操作。" to "如实说明目标应用未确认；不要穿透弹窗、操作后台窗口或推测锁屏。"
        else -> return original
    }
    return original.dropLast(1) + ",\"reason\":" + jsonQuote(hint.first) +
        ",\"next_action\":" + jsonQuote(hint.second) + "}"
}

private fun cancelSession(session: ModelSession?) {
    if (session == null) return
    // Cancellation is transport cleanup, not control flow. A broken provider is allowed to
    // block here without delaying stop/pause/supplement or the runner's terminal projection.
    try {
        Thread {
            try { session.cancel() } catch (_: Exception) { }
        }.apply {
            isDaemon = true
            name = "chat-runner-cancel"
        }.start()
    } catch (_: Exception) { }
}

private class RepetitiveOutputException(val surface: String) : RuntimeException("Repetitive model output")
private class UnknownToolOutcomeException(val codes: List<String> = emptyList()) : RuntimeException("Unknown tool outcome")
