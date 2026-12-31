package app.daiyu.android.domain.delegation

import app.daiyu.android.domain.*
import app.daiyu.android.domain.runtime.*
import app.daiyu.android.domain.tools.ReceiptBatchStart
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** 宿主提供的子任务资源接口，先由资源所有者持有，再调用 prepareOnWorker 分配资源。
 * 子 Runner 在读取 tools.definitions 前调用 receipts.bindOwner。
 */
interface ChildToolAssembly : AutoCloseable {
    val scope: ChildRunScope
    val tools: CatalogTool
    val receipts: ReceiptBatchToolExecutor
    fun prepareOnWorker(): Boolean
    fun observeClose(observer: (ChildToolDrain) -> Unit)
}

sealed interface ChildToolDrain {
    data object Drained : ChildToolDrain
    data class Unknown(val code: String) : ChildToolDrain
}

/** Explicit trusted-UI admission, separate from (and never enabling) text-only ChildModelBatch.
 * One admission; context compaction may reopen the transport without creating another child.
 * Capacity is returned only after worker exit, transport cancel return AND physical tool drain.
 */
class ToolEnabledChildRun(
    val scope: ChildRunScope,
    private val record: ChildTaskRecord,
    private val parent: RunExecutionOwner,
    private val assembly: ChildToolAssembly,
    private val model: () -> ModelPort,
    private val store: ChildTaskStore,
    private val capacity: Semaphore,
    private val onChanged: () -> Unit = {},
    private val runtimeStore: RuntimeStore? = null,
    private val contextRuntime: RunContextRuntime? = null,
) : AutoCloseable {
    private val gate = Any()
    private var attempted = false
    private var cancelled = false
    private var workerExited = false
    private var acquired = false
    private var openTransports = 0
    private var observing = false
    private var toolDrain: ChildToolDrain? = null
    private var unknown = false
    private var released = false
    private var runner: ChatRunner? = null
    @Volatile private var observed = record
    @Volatile var progress: String = ""
        private set
    val snapshot: RetainedChildTask get() = synchronized(gate) {
        RetainedChildTask(observed, cancelled && observed.status != ChildTaskStatus.COMPLETED,
            released, unknown, if (released) ChildTaskPauseState.FINISHED else pauseState,
            if (released) ChildTaskQueueState.FINISHED else ChildTaskQueueState.ACTIVE, contextLimited = contextLimited)
    }
    private val pauseControl = ChildTaskPauseControl(::changed)
    val contextLimited: Boolean get() = synchronized(gate) { runner?.state()?.contextLimited == true }
    val pauseState: ChildTaskPauseState get() = if (contextLimited) ChildTaskPauseState.PAUSED else pauseControl.snapshot()
    fun pause(): ChildTaskControlReceipt = synchronized(gate) {
        if (cancelled || workerExited) ChildTaskControlReceipt.STALE else pauseControl.pause()
    }
    fun resume(): ChildTaskControlReceipt = synchronized(gate) {
        if (cancelled || workerExited) ChildTaskControlReceipt.STALE
        else if (runner?.state()?.contextLimited == true) {
            if (runner?.requestCompaction { _, _ -> changed() } == true) {
                pauseControl.resume()
                ChildTaskControlReceipt.PENDING
            }
            else ChildTaskControlReceipt.STALE
        } else pauseControl.resume()
    }
    val drained: Boolean get() = synchronized(gate) { released }
    val cleanupUnknown: Boolean get() = synchronized(gate) { unknown }

    init {
        require(assembly.scope === scope) { "child_assembly_scope_replaced" }
        require(record.owner == scope.owner && record.owner.parentRunId == parent.runId.value &&
            record.owner.conversationId == parent.conversationId.value &&
            record.parentOwnerId == parent.ownerId && record.parentMessageId == parent.assistantMessageId.value)
    }

    fun start(): Boolean {
        synchronized(gate) {
            if (attempted || cancelled) return false
            attempted = true
        }
        // The journal is before host construction, model creation or provider open.
        try { store.enqueue(parent, listOf(record)) }
        catch (_: Exception) {
            synchronized(gate) { workerExited = true; unknown = true }
            close()
            return false
        }
        Thread({ runOnWorker() }, "approved-tool-child").apply { isDaemon = true; start() }
        return true
    }

    private fun stopped() = synchronized(gate) { cancelled }
    private fun runOnWorker() {
        var sent = false
        var completed: Message? = null
        var toolDispatched = false
        var failureStage = ChildFailureStage.PREPARE
        var executionFailure: Exception? = null
        val diagnostics = ChildFailureDiagnostics()
        try {
            while (!stopped()) {
                if (capacity.tryAcquire(25, TimeUnit.MILLISECONDS)) {
                    synchronized(gate) { acquired = true }
                    break
                }
            }
            check(!stopped() && pauseControl.awaitBoundary())
            check(assembly.prepareOnWorker() && !stopped())
            val initial = Message(MessageId(scope.owner.assistantMessageId), ConversationId(scope.owner.conversationId),
                RunId(scope.owner.childRunId), Message.ASSISTANT_ROLE, emptyList(), RunStatus.RUNNING)
            val user = Message(MessageId(java.util.UUID.randomUUID().toString()), initial.conversationId, initial.runId,
                Message.USER_ROLE, listOf(MessageBlock.Text("task", record.prompt)), RunStatus.COMPLETED)
            val memory = object : ConversationStore {
                override fun save(message: Message) = scope.requireOwner(message)
            }
            val selected = object : ModelPort {
                override fun open(history: List<Message>): ModelSession = error("child_schema_required")
                override fun open(history: List<Message>, definitions: List<ToolDefinition>): ModelSession {
                    check(!stopped() && definitions.isNotEmpty())
                    check(!stopped())
                    check(pauseControl.awaitBoundary() && !stopped())
                    val port = model()
                    check(!stopped() && pauseControl.awaitBoundary())
                    if (!sent) store.opening(record)
                    sent = true
                    failureStage = ChildFailureStage.OPEN
                    val transport = try { port.open(history, definitions) }
                    catch (failure: Exception) { executionFailure = failure; throw failure }
                    synchronized(gate) { openTransports++ }
                    val once = AtomicBoolean(false)
                    return object : ChildRecoverySession(port, transport, pauseControl) {
                        override fun updateToolDefinitions(definitions: List<app.daiyu.android.domain.ToolDefinition>) {
                            check(pauseControl.awaitBoundary() && !stopped())
                            transport.updateToolDefinitions(definitions)
                        }
                        override fun read(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit, recovering: Boolean) {
                            executionFailure = null
                            check(pauseControl.awaitBoundary() && !stopped())
                            failureStage = ChildFailureStage.RESPONSE
                            try {
                                if (recovering) (transport as ResumableModelSession).resume(sink) else transport.next(outputs, sink)
                            } catch (failure: Exception) { executionFailure = failure; throw failure }
                        }
                        override fun cancel() {
                            if (!once.compareAndSet(false, true)) return
                            try { transport.cancel() }
                            catch (_: Exception) { synchronized(gate) { unknown = true } }
                            finally {
                                synchronized(gate) { openTransports-- }
                                releaseIfReady()
                            }
                        }
                    }
                }
            }
            val receipts = object : ReceiptBatchToolExecutor by assembly.receipts {
                override fun execute(message: Message, invocations: List<ToolInvocation>, cancelled: () -> Boolean): List<app.daiyu.android.domain.tools.ToolDispatchResult> {
                    check(pauseControl.awaitBoundary() && !stopped() && !cancelled())
                    toolDispatched = true
                    return assembly.receipts.execute(message, invocations, cancelled)
                }
                override fun start(message: Message, invocations: List<ToolInvocation>, cancelled: () -> Boolean): ReceiptBatchStart {
                    check(pauseControl.awaitBoundary() && !stopped() && !cancelled())
                    toolDispatched = true
                    return assembly.receipts.start(message, invocations, cancelled)
                }
            }
            val childRunner = ChatRunner(selected, memory, assembly.tools,
                RunnerOptions(receiptBatchExecutor = receipts, runtimeStore = runtimeStore, contextRuntime = contextRuntime, diagnostics = diagnostics, compactBeforeCompletion = false)) { message ->
                    scope.requireOwner(message)
                    progress = message.blocks.filterIsInstance<MessageBlock.Text>().joinToString("\n") { it.text }.take(16 * 1024)
                    changed()
                }
            synchronized(gate) { runner = childRunner }
            if (stopped()) childRunner.stop() else {
                store.started(record)
                store.preparing(record)
                observed = record.copy(status = ChildTaskStatus.RUNNING)
                val result = childRunner.run(initial, listOf(user))
                if (executionFailure == null && result.status == RunStatus.COMPLETED) failureStage = ChildFailureStage.VALIDATE
                scope.requireOwner(result)
                val text = result.blocks.filterIsInstance<MessageBlock.Text>().joinToString("\n") { it.text }
                if (result.status == RunStatus.COMPLETED && !stopped() && text.isNotBlank() &&
                    text.toByteArray(Charsets.UTF_8).size <= 64 * 1024) completed = result
            }
        } catch (failure: Exception) {
            if (executionFailure == null) executionFailure = failure
        }
        finally {
            try {
                val result = completed
                val rejection = (executionFailure as? ModelRequestException)?.takeIf { !toolDispatched && !stopped() && it.confirmedChildFailure() }
                val terminal = when {
                    result != null -> ChildTaskStatus.COMPLETED
                    rejection != null || failureStage == ChildFailureStage.VALIDATE && !stopped() -> ChildTaskStatus.FAILED
                    sent -> ChildTaskStatus.UNKNOWN
                    else -> ChildTaskStatus.NOT_EXECUTED
                }
                store.finished(record, terminal,
                    text = result?.blocks?.filterIsInstance<MessageBlock.Text>()?.joinToString("\n") { it.text }.orEmpty(),
                    detail = if (result != null) null else diagnostics.detail(if (sent) "child_result_unconfirmed" else "child_not_sent",
                        failureStage, executionFailure))
                observed = record.copy(status = terminal,
                    text = result?.blocks?.filterIsInstance<MessageBlock.Text>()?.joinToString("\n") { it.text }.orEmpty(),
                    detail = if (result != null) null else diagnostics.detail(if (sent) "child_result_unconfirmed" else "child_not_sent",
                        failureStage, executionFailure))
            } catch (_: Exception) { synchronized(gate) { unknown = true } }
            close()
            synchronized(gate) { workerExited = true }
            releaseIfReady()
        }
    }

    override fun close() {
        val active = synchronized(gate) {
            cancelled = true
            pauseControl.terminate()
            if (!attempted) { attempted = true; workerExited = true }
            runner
        }
        active?.stop()
        try { assembly.close() }
        catch (_: Exception) { synchronized(gate) { unknown = true } }
        val observe = synchronized(gate) { if (observing) false else { observing = true; true } }
        if (observe) try {
            assembly.observeClose { result ->
                synchronized(gate) {
                    if (result is ChildToolDrain.Unknown) unknown = true
                    toolDrain = result
                }
                releaseIfReady()
                changed()
            }
        } catch (_: Exception) { synchronized(gate) { unknown = true }; changed() }
        releaseIfReady()
    }

    private fun releaseIfReady() {
        synchronized(gate) {
            if (!released && !unknown && workerExited && openTransports == 0 && toolDrain == ChildToolDrain.Drained) {
                // Semaphore.release is nonblocking and invokes no host code. Publish drained
                // only AFTER the real release, so observers cannot retire a half-released owner.
                if (acquired) capacity.release()
                released = true
            }
        }
        changed()
    }
    private fun changed() { try { onChanged() } catch (_: Exception) { } }
}
