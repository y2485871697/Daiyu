package app.daiyu.android.storage

import app.daiyu.android.diagnostics.HeapSite
import app.daiyu.android.diagnostics.heapSite
import app.daiyu.android.diagnostics.CheckpointPressure
import app.daiyu.android.diagnostics.RuntimeDiagnostics
import app.daiyu.android.diagnostics.withCheckpointMonitor
import app.daiyu.android.diagnostics.CheckpointPressure.SendWindow.Startup
import android.database.sqlite.SQLiteCursor
import android.database.sqlite.SQLiteDatabase
import app.daiyu.android.diagnostics.CheckpointPressure.VisitProbe.Work as ReadWork
import app.daiyu.android.context.CheckpointPreservation
import app.daiyu.android.context.DatabaseTransactions
import app.daiyu.android.domain.*
import app.daiyu.android.domain.delegation.*
import app.daiyu.android.domain.runtime.*
import app.daiyu.android.domain.usage.ChildUsageRecorder
import app.daiyu.android.model.usage.SQLiteChildUsageStore
import app.daiyu.android.domain.question.ASK_USER_TOOL_NAME
import app.daiyu.android.domain.question.QuestionIdentity
import app.daiyu.android.memory.Dmr
import app.daiyu.android.memory.DmrArea
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileLock
import java.util.UUID

/** The OS lease is held for the controller worker's entire lifetime, not just for a DB transaction. */
internal class SQLiteRuntimeStore private constructor(
    private val database: ConversationDatabase, private val path: String,
    private val file: RandomAccessFile, private val lock: FileLock,
    private val contextService: app.daiyu.android.context.ContextService?
) : AtomicSupplementRuntimeStore, PreparationRuntimeStore, AutoCloseable {
    private val processOwner = UUID.randomUUID().toString()
    private val turns = CheckpointTurns()
    private val preparationGate = CheckpointPreparation()
    private val displayHashes = CheckpointDisplayEvidence.DisplayHashes()

    // Never wait for a ticket while already holding the writer monitor.
    private fun ordered(value: RunCheckpoint, replyTurn: Boolean = true, work: () -> Unit) {
        if (Thread.holdsLock(this)) return work()
        val id = value.message.conversationId
        val replyGate = visibleReplies
        val visible = replyTurn && replyGate != null && value.replyTurnEligible() && replyGate.isVisible(id)
        val clock = RuntimeDiagnostics.checkpointPressure?.replayEvent?.get()
        val toolProbe = if (visible && value.phase != ExecutionPhase.STREAMING)
            RuntimeDiagnostics.checkpointPressure?.visitProbe else null
        val start = if (toolProbe != null) System.nanoTime() else 0L
        var admittedAt = 0L
        clock?.submitting()
        try {
            if (toolProbe == null) preparationGate.run(id.value, value.revision == 1L, clock?.ticket, visible, work)
            else preparationGate.run(id.value, value.revision == 1L, clock?.ticket, visible) {
                admittedAt = System.nanoTime()
                work()
            }
        } finally {
            clock?.endSubmission()
            if (toolProbe != null && admittedAt != 0L)
                toolProbe.visibleToolTurn(admittedAt - start, System.nanoTime() - start)
        }
    }

    @Volatile internal var visibleReplies: ReplyAdmissionGate? = null
    // Only weak identity witnesses; never a second history graph or byte array.
    private val runningFrames = LinkedHashMap<String, RunningHistoryFrame>()
    // Leave the primary connection page cache at its configured size. With
    // rotating long answers, retaining more pages slowed full write waves in
    // the paired probe even when a repeated single-row read looked faster.
    private val checkpointMemory = DmrCheckpoint()
    private val checkpointReuse = RuntimeCheckpointReuse { RuntimeDiagnostics.checkpointPressure }.apply {
        enablePacking(checkpointMemory)
    }
    private val checkpointJsonWriter = CheckpointJsonWriter(checkpointBuffers = checkpointReuse)
    private val messageDecodeReuse = CommitMessageDecodeReuse().apply {
        enablePacking(rotatingRows = true, memory = checkpointMemory)
    }
    // Terminal cleanup can run on the UI thread. It must not queue behind unrelated
    // checkpoint I/O. Only touch the in-memory maps under this lock, never call back
    // into the runtime, the controller, or SQLite while holding it.
    private val bindingsLock = Any()
    private val contextUsageBindings = java.util.concurrent.ConcurrentHashMap<ConversationId, Pair<Message, app.daiyu.android.ui.model.ContextUsageModel>>()
    @Volatile internal var contextUsageRevision = 0L; private set
    @Synchronized internal fun bindContextUsage(initial: Message, model: app.daiyu.android.ui.model.ContextUsageModel) {
        available(); check(recovered)
        synchronized(bindingsLock) { contextUsageBindings[initial.conversationId] = initial to model }
    }
    internal fun contextUsageModel(conversation: ConversationId): app.daiyu.android.ui.model.ContextUsageModel? {
        available()
        val binding = contextUsageBindings[conversation]
        return binding?.takeIf { it.first.conversationId == conversation }?.second
    }
    private val transactions = DatabaseTransactions { database.writableDatabase }
    private val preparations = app.daiyu.android.context.SQLitePreparationRuntime(transactions, processOwner)

    /** No DB write until the bound summary port claims its one actual request. */
    @Synchronized internal fun summaryPreparation(conversation: ConversationId, run: RunId, message: MessageId,
        cancellation: app.daiyu.android.context.ContextPreparationCancellation): app.daiyu.android.context.RuntimeSummaryPreparation {
        available(); check(recovered)
        return preparations.create(conversation, run, message, cancellation) { work ->
            synchronized(this) { available(); check(recovered); work() }
        }
    }
    /** Admission happens on each real auxiliary call, not cache hits or model construction. */
    @Synchronized internal fun auxiliaryUsage(initial: Message): app.daiyu.android.model.usage.AuxiliaryUsageAttempt {
        available(); check(recovered)
        val request = RequestCheckpoint(UUID.randomUUID().toString(), UUID.randomUUID().toString(), processOwner, RequestOperation.NEXT)
        return additionalUsage(initial, request, UsageRequestSource.AUXILIARY_VISION)
    }
    private fun additionalUsage(initial: Message, request: RequestCheckpoint, source: UsageRequestSource):
        app.daiyu.android.model.usage.AuxiliaryUsageAttempt {
        transactions.run { db -> app.daiyu.android.model.usage.SQLiteAdditionalUsageStore.admit(db,
            initial.conversationId.value, initial.runId.value, initial.id.value, request, source, processOwner) }
        return object : app.daiyu.android.model.usage.AuxiliaryUsageAttempt {
            private var ended = false
            private var latest: ModelEvent.Usage? = null
            override fun observe(usage: ModelEvent.Usage) = synchronized(this@SQLiteRuntimeStore) {
                available(); check(recovered && !ended)
                transactions.run { db -> app.daiyu.android.model.usage.SQLiteAdditionalUsageStore.observe(db,
                    initial.conversationId.value, initial.runId.value, initial.id.value, request,
                    source, processOwner, usage, false) }
                latest = usage
            }
            override fun close() = synchronized(this@SQLiteRuntimeStore) {
                if (!ended) {
                    available(); check(recovered)
                    transactions.run { db -> app.daiyu.android.model.usage.SQLiteAdditionalUsageStore.observe(db,
                        initial.conversationId.value, initial.runId.value, initial.id.value, request,
                        source, processOwner, latest, true) }
                    ended = true
                }
            }
        }
    }
    @Synchronized override fun preparationUsage(initial: Message): List<RequestUsageCheckpoint> {
        available(); check(recovered)
        return transactions.run { db -> preparations.seed(db, initial) }
    }
    private data class CompressionBinding(val owner: Message, val model: app.daiyu.android.timeline.SummaryModelIdentity?,
        val activity: app.daiyu.android.timeline.CompressionActivity?)
    private val compressionModels = mutableMapOf<ConversationId, CompressionBinding>()
    @Synchronized internal fun bindCompressionModel(initial: Message, model: app.daiyu.android.timeline.SummaryModelIdentity?,
        activity: app.daiyu.android.timeline.CompressionActivity? = null) {
        available(); check(recovered)
        synchronized(bindingsLock) { compressionModels[initial.conversationId] = CompressionBinding(initial, model, activity) }
    }
    internal fun releaseRunBindings(initial: Message): Unit = synchronized(bindingsLock) {
        fun matches(owner: Message) = owner.id == initial.id && owner.runId == initial.runId
        val id = initial.conversationId
        contextUsageBindings[id]?.let { if (matches(it.first)) contextUsageBindings.remove(id, it) }
        if (compressionModels[id]?.owner?.let(::matches) == true) compressionModels.remove(id)
    }
    private var recovered = false
    @Volatile private var closed = false
    private fun available() { check(!closed && lock.isValid) { "运行存储所有权已释放" } }

    private val childUsageStore = SQLiteChildUsageStore(database)
    internal val childUsage = object : ChildUsageRecorder {
        override fun record(task: ChildTaskRecord, checkpoint: RunCheckpoint) = childAccess { childUsageStore.record(task, checkpoint) }
        override fun record(task: ChildTaskRecord, checkpoint: RunCheckpoint, model: app.daiyu.android.domain.delegation.ChildRequestModel?) =
            childAccess { childUsageStore.record(task, checkpoint, model) }
        override fun sent(owner: ChildRunOwner, request: RequestCheckpoint) =
            childAccess { childUsageStore.sent(owner, request) }
    }
    private val childStore = SQLiteChildTaskStore(database)
    internal val childTasks: ChildTaskStore = object : ChildTaskStore {
        override fun enqueue(parent: RunExecutionOwner, tasks: List<ChildTaskRecord>) = childAccess { childStore.enqueue(parent, tasks) }
        override fun get(owner: ChildRunOwner) = childAccess { childStore.get(owner) }
        override fun commandReceipt(command: ChildTaskCommand) = childAccess { childStore.commandReceipt(command) }
        override fun enqueueCommand(parent: RunExecutionOwner, command: ChildTaskCommand, successor: ChildTaskRecord) =
            childAccess { childStore.enqueueCommand(parent, command, successor) }
        override fun started(task: ChildTaskRecord) = childAccess { childStore.started(task) }
        override fun diagnosed(task: ChildTaskRecord, detail: String) = childAccess { childStore.diagnosed(task, detail) }
        override fun selected(task: ChildTaskRecord, display: ChildTaskDisplay?) = childAccess { childStore.selected(task, display) }
        override fun reassigned(task: ChildTaskRecord, profileId: String, display: ChildTaskDisplay?) =
            childAccess { childStore.reassigned(task, profileId, display) }
        override fun finished(task: ChildTaskRecord, status: ChildTaskStatus, text: String, detail: String?) =
            childAccess { childStore.finished(task, status, text, detail) }
        override fun statuses(conversationId: String) = childAccess { childStore.statuses(conversationId) }
        override fun list(conversationId: String, limit: Int) = childAccess { childStore.list(conversationId, limit) }
    }
    @Synchronized private fun <T> childAccess(work: () -> T): T {
        available(); check(recovered); return work()
    }

    @Synchronized fun recoverPending(beforeQuestionRecovery: ((QuestionIdentity) -> Unit)? = null) {
        available(); check(!recovered) { "运行恢复只能在取得所有权后执行一次" }
        val priors = recoverable(database.readableDatabase)
        priors.forEach { prepareQuestionRecovery(it, beforeQuestionRecovery) }
        transactions.run { db ->
            // Recheck the exact ordered set and every complete row before any reconciliation.
            // Only one new graph is needed at a time; never hold a second list of payloads.
            val ids = recoverableIds(db)
            check(ids.size == priors.size) { "恢复准备后检查点已变化" }
            priors.forEachIndexed { index, prior ->
                val id = ids[index]
                check(id == prior.value.message.id.value && read(db, id, borrowFrom = prior.value.message) == prior) {
                    "恢复准备后检查点已变化"
                }
            }
            priors.forEach { reconcile(db, it) }
            preparations.recover(db)
            app.daiyu.android.model.usage.SQLiteAdditionalUsageStore.recover(db, processOwner)
            database.recoverUncheckpointed(db)
            SQLiteChildTaskStore.recoverPending(db)
        }
        recovered = true
    }
    override fun commitCheckpoint(checkpoint: RunCheckpoint) = commitCheckpoint(checkpoint, overlapPrefix = true)

    // Paired cloud controls isolate speculation and oversized binding. Both retain
    // the same full check, monitor, transaction, CAS and publication path.
    internal fun commitCheckpoint(checkpoint: RunCheckpoint, overlapPrefix: Boolean,
        streamLarge: Boolean = true) = ordered(checkpoint) {
        val pressure = RuntimeDiagnostics.checkpointPressure
        if (checkpoint.revision == 1L) pressure?.sendWindow?.start(Startup.FIRST_WAIT)
        lateinit var plan: PreparedCommit
        var checked: CheckpointJsonWriter.PrefixCheck? = null
        val gate = visibleReplies
        val queue = gate != null && !Thread.holdsLock(this) && checkpoint.replyTurnEligible()
        var admitted = false
        // A prepared frame can wait for the monitor; never charge a queued
        // plan to another commit's live bindings or touch the shared writer here.
        val frameMemory = if (checkpoint.revision == 1L) DmrCheckpoint() else null
        try {
            withCheckpointMonitor(this, pressure, beforeLock = {
                // Only read a published immutable spelling from the synchronized map.
                // No access to working buffers, DB, transaction or lease state here.
                // Re-read the candidate and message under the original store monitor.
                plan = prepareCommit(checkpoint, frameMemory = frameMemory)
                val m = plan.value.message
                if (overlapPrefix && checkpoint.revision > 1L && m.status == RunStatus.RUNNING) {
                    val block = m.blocks.singleOrNull() as? app.daiyu.android.domain.MessageBlock.Text
                    if (block != null) checked = messageDecodeReuse.withPublishedRow(m.id.value) { row ->
                        row.spelling?.let { CheckpointJsonWriter.PrefixCheck.inspect(it, block.text) }
                    }
                }
                // Charge queue time to the same event, before acquiring the store monitor.
                if (queue) {
                    turns.enter(m.conversationId.value, checkNotNull(gate).isVisible(m.conversationId))
                    admitted = true
                }
            }) { CheckpointInterrupt.protect {
                val probe = pressure?.visitProbe
                if (probe == null) commit(plan, null, pressure, checked, streamLarge)
                else probe.during(CheckpointPressure.VisitProbe.Work.CHECKPOINT) { commit(plan, null, pressure, checked, streamLarge) }
            } }
        } finally {
            try { frameMemory?.close() } finally { if (admitted) turns.leave() }
        }
    }
    override fun commitSupplement(checkpoint: RunCheckpoint, supplement: Message) = ordered(checkpoint, replyTurn = false) {
        val pressure = RuntimeDiagnostics.checkpointPressure
        lateinit var plan: PreparedCommit
        withCheckpointMonitor(this, pressure, beforeLock = {
            require(checkpoint.phase == ExecutionPhase.PAUSED || checkpoint.phase == ExecutionPhase.BOUNDARY)
            plan = prepareCommit(checkpoint, allowFrame = false)
            require(plan.value.supplements.single { it.id == supplement.id } == supplement)
        }) { CheckpointInterrupt.protect {
            commit(plan, plan.value.supplements.single { it.id == supplement.id }, pressure)
        } }
    }

    private class PreparedCommit(val value: RunCheckpoint, val evidence: List<CheckpointDisplayEvidence.Entry>,
        val initialFrame: RunningHistoryFrame.Write?)

    // Pure work only. Freeze every container supplying the evidence, so a queued
    // writer cannot publish hashes for different tools. Initial history encoding
    // uses a private writer, never a loan from the shared CAS/reuse buffers.
    private fun prepareCommit(input: RunCheckpoint, allowFrame: Boolean = true,
        frameMemory: DmrCheckpoint? = null): PreparedCommit {
        val checkpoint = RuntimeDiagnostics.measure(RuntimeDiagnostics.Stage.CHECKPOINT_FREEZE, input.revision) {
            val frozen = CheckpointPreservation.freeze(input)
            val messages = app.daiyu.android.context.freezeContextMessages(listOf(input.message))
            frozen.copy(message = messages.single(), tools = input.tools.toList(), outputs = input.outputs.toList(),
                supplements = app.daiyu.android.context.freezeContextMessages(input.supplements))
        }
        require(checkpoint.usage.all { it.source == UsageRequestSource.MAIN || it.source == UsageRequestSource.SUMMARY }) {
            "additional_usage_must_not_modify_parent_checkpoint"
        }
        val frame = if (allowFrame && checkpoint.revision == 1L && checkpoint.history.isNotEmpty() &&
            checkpoint.context == null) CheckpointInterrupt.protect {
            RuntimeDiagnostics.measure(RuntimeDiagnostics.Stage.CHECKPOINT_ENCODE, checkpoint.revision) {
                RunningHistoryFrame.prepare(checkpoint, processOwner, null,
                    CheckpointJsonWriter(maxEntries = 0, retainUtf8Fragments = false, bindings = frameMemory))
            }
        } else null
        if (frame == null) frameMemory?.close()
        return PreparedCommit(checkpoint, CheckpointDisplayEvidence.prepare(checkpoint, displayHashes), frame)
    }

    private fun commit(plan: PreparedCommit, supplement: Message?, pressure: CheckpointPressure?,
        checked: CheckpointJsonWriter.PrefixCheck? = null, streamLarge: Boolean = false) {
        available(); check(recovered)
        val checkpoint = plan.value
        val first = if (checkpoint.revision == 1L) pressure?.sendWindow else null
        first?.start(Startup.FIRST_ENCODE)
        checkpointJsonWriter.trimBeforeCheckpoint()
        val level = checkpointMemory.pressure()
        checkpointReuse.trimForPressure(level, checkpoint.message.id.value)
        messageDecodeReuse.trimForPressure(level, checkpoint.message.id.value)
        var contextChanged = false
        try {
            val encodeStart = pressure?.mark() ?: 0L
            messageDecodeReuse.begin(checkpoint.message)
            messageDecodeReuse.prepare(checkpoint.message.id.value, checkpointJsonWriter, checkpoint.message, checked)
            pressure?.preparedRow(encodeStart)
            var projection: ProjectedHistoryPrefix.Plan? = null
            val messageKey = checkpoint.message.id.value
            val frameWrite = when {
                supplement != null -> null
                checkpoint.revision == 1L -> plan.initialFrame?.takeIf {
                    runningFrames.size < 32 && messageKey !in runningFrames && it.frame.stillCovers(checkpoint.history)
                }
                else -> runningFrames[messageKey]?.let { previous ->
                    RunningHistoryFrame.prepare(checkpoint, processOwner, previous, checkpointJsonWriter)
                }
            }
            val terminalFrame = if (supplement == null && checkpoint.phase == ExecutionPhase.TERMINAL)
                runningFrames[messageKey] else null
            var seal: TerminalHistorySeal? = null
            val output = RuntimeDiagnostics.measure(RuntimeDiagnostics.Stage.CHECKPOINT_ENCODE, checkpoint.revision) {
                terminalFrame?.terminal(checkpoint, processOwner, checkpointJsonWriter, messageDecodeReuse.historyReceipts)?.let {
                    seal = it
                    checkpointMemory.hold(it.payload.size)
                    return@measure it.payload
                }
                if (frameWrite != null) return@measure CheckpointPayload(frameWrite.hot)
                val previous = if (supplement == null) checkpointReuse.appendCandidate(checkpoint, processOwner) else null
                if (previous != null) RunCheckpointCodec.stageAppend(checkpoint, checkpointJsonWriter,
                    previous, messageDecodeReuse.historyReceipts)
                else {
                    projection = checkpointReuse.projectedHistory(checkpoint, processOwner)
                    if (streamLarge && android.os.Build.VERSION.SDK_INT >= 35 && supplement == null &&
                        checkpoint.revision > 1 && checkpoint.message.status == RunStatus.RUNNING &&
                        checkpoint.phase != ExecutionPhase.TERMINAL)
                        return@measure RunCheckpointCodec.stageRunning(checkpoint, checkpointJsonWriter,
                            messageDecodeReuse.historyReceipts, projection)
                    CheckpointPayload(RunCheckpointCodec.encodeUtf8(checkpoint, checkpointJsonWriter,
                        historyReceipts = messageDecodeReuse.historyReceipts, projection = projection))
                }
            }
            val copied = checkpointJsonWriter.copiedSpan()
            val columnPrefix = checkpointJsonWriter.columnPrefix()
            pressure?.replayEvent?.get()?.ticket?.checkpointPrefixBytes = copied?.bytes ?: 0
            checkpointJsonWriter.endAppend()
            messageDecodeReuse.historyReceipts.forgetPrefix()
            // Never publish a scratch loan, not even as optional compression input.
            val oversized = checkpointReuse.exceedsBudget(output.size)
            val stream = output.stream
            if (output.deferred) {
                check(!oversized && stream == null && frameWrite == null && seal == null && columnPrefix == null && copied == null)
            }
            if (stream != null) {
                check(oversized && frameWrite == null && seal == null && columnPrefix == null && copied == null)
            }
            var publication: ByteArray? = null
            lateinit var committedPool: SQLiteDatabase
            pressure?.encoded(encodeStart)
            first?.start(Startup.FIRST_SQL)
            // Message columns use this writer too; snapshot the padding before their writes.
            if (checkpointJsonWriter.recycledFragmentBytes > 0 && RuntimeDiagnostics.enabled) {
                RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.CHECKPOINT_ENCODE,
                    RuntimeDiagnostics.Code.FRAGMENTS_RECYCLED, size = checkpointJsonWriter.recycledFragmentBytes)
            }
            val padding = checkpointJsonWriter.paddingBytes
            var verifiedBytes = -1
            if (checkpointJsonWriter.reusedPayload) {
                RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.CHECKPOINT_ENCODE,
                    RuntimeDiagnostics.Code.PAYLOAD_RECYCLED, size = output.size.toLong())
            }
            val enterStart = pressure?.mark() ?: 0L
            var finishStart = 0L
            database.checkpointWrites.writing {
            RuntimeDiagnostics.measure(RuntimeDiagnostics.Stage.CHECKPOINT_TRANSACTION, checkpoint.revision, output.size.toLong()) {
            transactions.run { db ->
                committedPool = db
                app.daiyu.android.storage.RecentReadTiming.tag(app.daiyu.android.storage.RecentReadTiming.Source.CHECKPOINT)
                val decodeReuse = messageDecodeReuse
                val m = checkpoint.message
                pressure?.beforeRows(enterStart)
                val priorStart = pressure?.mark() ?: 0L
                val wide = if (stream != null) checkpointReuse.wideCandidate(m.id.value) else null
                // Do not fetch a multi-megabyte BLOB just to compare it to EMPTY.
                // Close this metadata cursor before opening the full byte comparison.
                val cursor = if (wide != null) db.rawQuery(
                    "SELECT owner,revision,phase,process_owner,conversation_id,run_id,0 FROM runtime_checkpoints WHERE message_id=?",
                    arrayOf(m.id.value)) else db.rawQueryWithFactory({ _, driver, table, query ->
                    query.bindBlob(1, checkpointReuse.expectedPayload(m.id.value))
                    query.bindString(2, m.id.value)
                    SQLiteCursor(driver, table, query)
                }, "SELECT owner,revision,phase,process_owner,conversation_id,run_id,CAST(payload AS BLOB)=CAST(? AS BLOB) FROM runtime_checkpoints WHERE message_id=?",
                    null, "runtime_checkpoints")
                val found = cursor.use { c -> if (!c.moveToFirst()) null else {
                    require(c.getType(1) == android.database.Cursor.FIELD_TYPE_INTEGER)
                    check(c.getString(0) == checkpoint.owner && c.getLong(1) == checkpoint.revision - 1 &&
                        c.getString(2) != ExecutionPhase.TERMINAL.name && c.getString(3) == processOwner &&
                        c.getString(4) == m.conversationId.value && c.getString(5) == m.runId.value) { "拒绝过期或异主检查点" }
                    val stamp = RuntimeCheckpointStamp(m.id.value, c.getString(4), c.getString(5), c.getString(0),
                        c.getString(3), c.getLong(1), c.getString(2))
                    stamp to checkpointReuse.preservation(stamp, c.getInt(6) == 1)
                } }
                var decodedPrior: Message? = null
                var checkedWide = 0
                val prior = if (android.os.Build.VERSION.SDK_INT >= 35 && wide != null && found != null &&
                    wide.stamp == found.first && stream != null) {
                    val expected = wide.recipe.resolve()
                    if (expected != null) checkedWide = expected.size
                    if (expected != null && heapSite(HeapSite.WORK_PRIOR_COMPARE, expected.size, 5) {
                            val chunk = Dmr.chunkBytes(LargeSqlJson.SLAB)
                            Dmr.track(DmrArea.CHECKPOINT, 2L * chunk).use {
                                if (chunk == LargeSqlJson.SLAB) expected.matches(db, m.id.value, ByteArray(LargeSqlJson.SLAB))
                                else expected.matches(db, m.id.value, ByteArray(chunk))
                            }
                        }) {
                        // This hint is never returned; runtimeMessage must still prove the current row.
                        decodedPrior = wide.hint.get() ?: expected.rowHint()?.also {
                            pressure?.wideRebuiltRows?.incrementAndGet()
                        }
                        // If even the bounded reconstruction is too large, prefer the
                        // normal prior decoder to a second independent history parse.
                        if (decodedPrior == null) {
                            checkedWide = 0
                            found
                        } else {
                            pressure?.widePriorBytes?.addAndGet(expected.size.toLong())
                            found.first to wide.facts
                        }
                    } else found
                } else found
                if (prior == null) {
                    check(checkpoint.revision == 1L) { "首个检查点版本必须为1" }
                    preparations.transfer(db, checkpoint)
                } else {
                    val preserved = prior.second
                    pressure?.prior(preserved != null, checkedWide > 0 || checkpointReuse.expectedPayload(m.id.value).isNotEmpty())
                    if (preserved != null && RuntimeDiagnostics.enabled && output.size >= 2 * 1024 * 1024) {
                        verifiedBytes = if (checkedWide > 0) checkedWide else checkpointReuse.expectedPayload(m.id.value).size
                    }
                    if (preserved != null) preparations.preserve(preserved, checkpoint)
                    else {
                        if (frameWrite != null) pressure?.linkedCold?.incrementAndGet()
                        val previous = requireNotNull(read(db, m.id.value, borrowFrom = m)).value
                        preparations.preserve(previous, checkpoint)
                        if (supplement == null && m.status == RunStatus.RUNNING) decodedPrior = previous.message
                    }
                }
                pressure?.priorChecked(priorStart)
                val rowStart = pressure?.mark() ?: 0L
                // A verified prior payload may have no live row witness. For
                // unchanged messages propose the incoming tree, never the result:
                // SQL must prove every byte again, even after checkpoint triggers.
                val persisted = if (decodedPrior == null) database.runtimeMessage(db, m, decodeReuse,
                    compareExpected = prior?.second != null && supplement == null && m.status == RunStatus.RUNNING)
                    else database.runtimeMessage(db, m, decodeReuse, decodedPrior, checkpointJsonWriter)
                check(persisted.status == RunStatus.RUNNING) { "消息已终结，不允许接管运行" }
                pressure?.rowChecked(rowStart)
                val writeStart = pressure?.mark() ?: 0L
                // Cursor closed; payload equality, preservation and the live row were checked above.
                val encoded = output.finish(checkpointReuse, prior)
                if (!oversized) publication = encoded
                // No frame byte enters the CAS before the complete immutable row
                // has been checked. Terminal UPDATE retires it in this transaction.
                seal?.let { checkNotNull(terminalFrame).fillTerminal(db, checkpoint, processOwner, it, encoded) }
                if (supplement != null) database.insertRuntimeSupplement(db, m, supplement)
                heapSite(HeapSite.WORK_CHECKPOINT_WRITE, encoded.size, 5) {
                    writeCheckpoint(db, checkpoint, encoded, prior?.first, evidence = plan.evidence)
                }
                frameWrite?.verify(db)
                pressure?.payloadWritten(writeStart)
                // Initial admission, supplemental admission and terminal writes retain their
                // full message UPDATE and trigger semantics. A revision is always committed.
                if (prior != null && supplement == null && m.status == RunStatus.RUNNING) {
                    checkpointJsonWriter.withColumnPrefix(columnPrefix, encoded) {
                        database.writeRuntimeMessage(db, m, decodeReuse, checkpointJsonWriter, allowUnchanged = true,
                            beforeCheckpoint = persisted, directColumns = stream != null, releasedPayload = encoded.takeIf {
                                oversized && frameWrite == null && columnPrefix == null && copied == null &&
                                    !output.staged && !output.reusedWitness
                            })
                    }
                } else {
                    database.writeRuntimeMessage(db, m, decodeReuse, checkpointJsonWriter)
                }
                pressure?.written(writeStart)
                first?.start(Startup.FIRST_TAIL)
                if (pressure != null) RecentReadTiming.overlap(db, 1, priorStart)
                finishStart = pressure?.mark() ?: 0L
                app.daiyu.android.timeline.ChatTimelineStore.contextLimit(checkpoint)?.let {
                    app.daiyu.android.timeline.ChatTimelineStore.write(db, it)
                }
                // Take both references together. A later release must not split one checkpoint
                // between two binding states, and SQL must run after dropping bindingsLock.
                val (boundContext, compression) = synchronized(bindingsLock) {
                    val context = contextUsageBindings[m.conversationId]?.takeIf { it.first.id == m.id &&
                        it.first.runId == m.runId && it.first.conversationId == m.conversationId }
                    val summary = compressionModels[m.conversationId]?.takeIf { it.owner.id == m.id && it.owner.runId == m.runId }
                    context to summary
                }
                ConversationUsageStore.record(db, checkpoint, boundContext?.second?.windowTokens)
                boundContext?.let { (_, model) ->
                    contextChanged = CloudContextUsageStore.record(db, checkpoint, model)
                }
                contextService?.publishRunCompression(db, checkpoint, compression?.model, compression?.activity)
                pressure?.tailWork(finishStart)
                pressure?.replayEvent?.get()?.tail(finishStart)
                if (checkpoint.phase == ExecutionPhase.TERMINAL) contextService?.publishRunArchive(db, checkpoint)
            }
            }
            pressure?.replayEvent?.get()?.returned()
            pressure?.transactionFinished(finishStart)
            val publishStart = pressure?.mark() ?: 0L
            // All SQLite bindings and cursors are closed. Retention now needs
            // independent, revocable grants, never a required-work ticket.
            checkpointMemory.finishBindings()
            if (frameWrite != null) pressure?.linkedWrites?.incrementAndGet()
            if (frameWrite != null) runningFrames[messageKey] = frameWrite.frame else runningFrames.remove(messageKey)
            if (oversized) {
                checkpointReuse.committedOversized(checkpoint, output.size)
                stream?.receipt?.let { checkpointReuse.admitWide(checkpoint, processOwner, it) }
            } else {
                val encoded = checkNotNull(publication)
                val frame = messageDecodeReuse.packPayload(checkpoint.message.id.value, encoded, copied)
                checkpointReuse.committed(checkpoint, processOwner, encoded, frame, projection?.result, linked = frameWrite != null)
            }
            if (projection?.reused == true) pressure?.projectedHits?.incrementAndGet()
            messageDecodeReuse.limitPacking(checkpointReuse.availableForRows())
            checkpointJsonWriter.releaseColumns()
            val gate = checkpointMemory.gate
            val indexCharge = messageDecodeReuse.trimSecondaryIndexes(checkpointJsonWriter, gate.sampledUsage(), gate.heap)
            pressure?.let { if (indexCharge > it.indexChargeHigh.get()) it.indexChargeHigh.set(indexCharge) }
            if (checkpoint.phase != ExecutionPhase.TERMINAL) {
                messageDecodeReuse.committed(checkpoint.message.id.value)
                app.daiyu.android.context.HistoryReceiptEvidence.attach(committedPool, messageDecodeReuse)
            }
            pressure?.published(publishStart)
            first?.start(Startup.FIRST_DONE)
            }
            if (output.reusedWitness) {
                RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.CHECKPOINT_ENCODE,
                    RuntimeDiagnostics.Code.PAYLOAD_RECYCLED, size = output.size.toLong())
            }
            // Length stability is not a count of dirty pages or physical writes.
            if (verifiedBytes >= 0 && checkpoint.message.status == RunStatus.RUNNING) {
                RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.CHECKPOINT_TRANSACTION,
                    if (verifiedBytes == output.size) RuntimeDiagnostics.Code.PAYLOAD_SAME_LENGTH
                    else RuntimeDiagnostics.Code.PAYLOAD_RESIZED, size = output.size.toLong(), count = padding.toLong())
            }
            if (checkpoint.phase == ExecutionPhase.TERMINAL) {
                checkpointJsonWriter.clear()
                messageDecodeReuse.retire(checkpoint.message)
            }
            val after = checkpointMemory.pressure()
            if (after > 0) {
                checkpointJsonWriter.trimOptionalText(0)
                checkpointReuse.trimForPressure(after, messageKey)
                messageDecodeReuse.trimForPressure(after, messageKey)
            }
        } catch (failure: Throwable) {
            discardRun(checkpoint.message, checkpoint.owner)
            throw failure
        } finally {
            checkpointMemory.close()
        }
        if (contextChanged) contextUsageRevision++
    }
    // Only after the writer exits its transaction. Frame rows themselves remain
    // governed by the SQLite triggers, including rollback of a terminal UPDATE.
    private fun discardRun(message: Message, owner: String?) {
        val id = message.id.value
        if (runningFrames[id]?.belongsTo(message, owner, processOwner) == true) runningFrames.remove(id)
        checkpointReuse.discard(message, owner, processOwner)
        checkpointJsonWriter.clear()
        messageDecodeReuse.retire(message)
        messageDecodeReuse.limitPacking(checkpointReuse.availableForRows())
    }
    @Synchronized override fun readCommittedCheckpoint(checkpoint: RunCheckpoint): RunCheckpoint? {
        available(); check(recovered)
        return transactions.run { db ->
            val prior = read(db, checkpoint.message.id.value, borrowFrom = checkpoint.message) ?: return@run null
            sameIdentity(prior.value.message, checkpoint.message)
            check(prior.processOwner == processOwner && prior.value.owner == checkpoint.owner &&
                prior.value.revision <= checkpoint.revision) { "拒绝异主回执读取" }
            check(database.runtimeMessage(db, prior.value.message) == prior.value.message) { "消息与检查点不一致" }
            prior.value
        }
    }
    /** Only a new OS lease may recover a previous lease's rows. Caller state is never trusted as a write. */
    @Synchronized override fun reconcileCheckpoint(checkpoint: RunCheckpoint): RunCheckpoint =
        reconcileCheckpoint(checkpoint, null)

    @Synchronized fun reconcileCheckpoint(checkpoint: RunCheckpoint,
        beforeQuestionRecovery: ((QuestionIdentity) -> Unit)?): RunCheckpoint {
        available()
        val prior = requireNotNull(read(database.readableDatabase, checkpoint.message.id.value, borrowFrom = checkpoint.message)) { "检查点不存在" }
        sameIdentity(prior.value.message, checkpoint.message)
        prepareQuestionRecovery(prior, beforeQuestionRecovery)
        return transactions.run { db ->
            check(read(db, checkpoint.message.id.value, borrowFrom = prior.value.message) == prior) { "恢复准备后检查点已变化" }
            reconcile(db, prior)
        }
    }
    private data class Stored(val value: RunCheckpoint, val processOwner: String, val recoverySourceOwner: String? = null)
    private fun recoverableIds(db: SQLiteDatabase): List<String> =
        db.rawQuery(
            "SELECT message_id FROM runtime_checkpoints WHERE phase!='TERMINAL' ORDER BY message_id", null
        ).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
    private fun recoverable(db: SQLiteDatabase): List<Stored> =
        recoverableIds(db).map { requireNotNull(read(db, it)) }
    private fun prepareQuestionRecovery(prior: Stored, beforeQuestionRecovery: ((QuestionIdentity) -> Unit)?) {
        val saved = prior.value
        if (saved.phase == ExecutionPhase.TERMINAL) return
        check(prior.processOwner != processOwner) { "活跃所有者不能执行死亡恢复" }
        val question = saved.tools.firstOrNull {
            it.invocation.name == ASK_USER_TOOL_NAME && it.disposition == ToolDisposition.IN_FLIGHT
        } ?: return
        val identity = QuestionIdentity(saved.message.conversationId.value, saved.message.runId.value,
            saved.owner, question.invocation.id.value)
        checkNotNull(beforeQuestionRecovery) { "恢复提问前必须确认旧作用域已持久中断" }.invoke(identity)
    }
    private fun reconcile(db: SQLiteDatabase, prior: Stored): RunCheckpoint {
        val saved = prior.value
        val actual = database.runtimeMessage(db, saved.message)
        if (saved.phase == ExecutionPhase.TERMINAL) {
            check(actual == saved.message) { "终态消息与检查点不一致" }; return saved
        }
        check(prior.processOwner != processOwner) { "活跃所有者不能执行死亡恢复" }
        return sealInterrupted(db, prior, actual)
    }

    /** A stopped runner may seal only its own last *durable* row, never a UI projection.
     * This is not process-death recovery: the lease stays live, including for parallel runs. */
    @Synchronized internal fun finishMemoryStop(stop: ChatRunner.MemoryStop) {
        available(); check(recovered && stop.runtime === this)
        val initial = stop.initial
        val reason = "内存不足，回复已中断。已保留上次保存的内容，可以重新发送。"
        // OOM need not originate inside commit(). Drop disposable buffers before decoding.
        discardRun(initial, stop.ownerId)
        try {
            transactions.run { db ->
                val prior = read(db, initial.id.value)
                val actual = database.runtimeMessage(db, initial)
                val expected = if (prior == null) {
                    // First checkpoint never committed. Do not infer that from a missing later row.
                    check(stop.revision == 0L)
                    val interrupted = initial.copy(status = RunStatus.INTERRUPTED, error = reason)
                    if (actual == initial) database.writeRuntimeMessage(db, interrupted, writer = checkpointJsonWriter)
                    else check(actual == interrupted)
                    interrupted
                } else {
                    val saved = prior.value
                    sameIdentity(initial, saved.message)
                    check(prior.processOwner == processOwner && actual == saved.message)
                    val owner = checkNotNull(stop.ownerId)
                    val sealed = prior.recoverySourceOwner != null
                    check((prior.recoverySourceOwner ?: saved.owner) == owner)
                    // A commit can succeed just before its receipt is lost. A previous seal can
                    // likewise have succeeded: verify that terminal row instead of writing twice.
                    val revision = if (sealed) saved.revision - 1 else saved.revision
                    check(revision in stop.revision..(stop.revision + 1))
                    if (saved.phase == ExecutionPhase.TERMINAL) return@run // Never downgrade success.
                    check(!sealed && saved.tools.none {
                        it.invocation.name == ASK_USER_TOOL_NAME && it.disposition == ToolDisposition.IN_FLIGHT
                    }) // Unresolved question scopes still require cold recovery.
                    sealInterrupted(db, prior, actual, reason).message
                }
                check(database.runtimeMessage(db, initial) == expected) { "中断消息写入回执不一致" }
            }
        } finally {
            checkpointJsonWriter.clear()
            checkpointMemory.close()
        }
    }

    private fun sealInterrupted(db: SQLiteDatabase, prior: Stored, actual: Message, reason: String? = null): RunCheckpoint {
        val saved = prior.value
        val interrupted = ProcessRecovery.interrupt(saved)
        val message = when {
            actual.status != RunStatus.RUNNING -> actual
            reason != null -> interrupted.message.copy(error = reason)
            else -> interrupted.message
        }
        val result = interrupted.copy(message = message,
            phase = ExecutionPhase.TERMINAL, messageReconciled = true, owner = "recovery-${UUID.randomUUID()}",
            revision = saved.revision + 1, pending = null,
            tools = saved.tools.map {
                if (it.disposition == ToolDisposition.IN_FLIGHT) it.copy(disposition = ToolDisposition.UNKNOWN) else it
            })
        try {
            val encoded = RunCheckpointCodec.encodeUtf8(result, checkpointJsonWriter, saved.owner)
            if (actual.status == RunStatus.RUNNING) database.writeRuntimeMessage(db, result.message, writer = checkpointJsonWriter)
            contextService?.publishRunArchive(db, result)
            writeCheckpoint(db, result, encoded, RuntimeCheckpointStamp.of(saved, prior.processOwner), saved.owner)
            return result
        } finally {
            checkpointJsonWriter.clear()
            checkpointMemory.close()
        }
    }
    private fun sameIdentity(a: Message, b: Message) {
        require(a.id == b.id && a.conversationId == b.conversationId && a.runId == b.runId)
    }
    private fun writeCheckpoint(db: SQLiteDatabase, checkpoint: RunCheckpoint, encoded: ByteArray,
        prior: RuntimeCheckpointStamp?, recoveryOwner: String? = null,
        evidence: List<CheckpointDisplayEvidence.Entry> = CheckpointDisplayEvidence.prepare(checkpoint)) {
        val columns = "message_id,conversation_id,run_id,owner,revision,phase,process_owner,payload"
        val sql = if (prior == null) "INSERT INTO runtime_checkpoints($columns) VALUES(?,?,?,?,?,?,?,CAST(? AS TEXT))"
            else "UPDATE runtime_checkpoints SET message_id=?,conversation_id=?,run_id=?,owner=?,revision=?,phase=?,process_owner=?,payload=CAST(? AS TEXT) " +
                "WHERE message_id=? AND owner=? AND revision=? AND phase!='TERMINAL' AND process_owner=?"
        db.compileStatement(sql).use { statement ->
            statement.bindString(1, checkpoint.message.id.value)
            statement.bindString(2, checkpoint.message.conversationId.value)
            statement.bindString(3, checkpoint.message.runId.value)
            statement.bindString(4, checkpoint.owner)
            statement.bindLong(5, checkpoint.revision)
            statement.bindString(6, checkpoint.phase.name)
            statement.bindString(7, processOwner)
            statement.bindBlob(8, encoded)
            if (prior == null) check(statement.executeInsert() != -1L)
            else {
                statement.bindString(9, prior.message)
                statement.bindString(10, prior.owner)
                statement.bindLong(11, prior.revision)
                statement.bindString(12, prior.process)
                check(statement.executeUpdateDelete() == 1)
            }
        }
        // The projection must never confirm a checkpoint modified by a SQL trigger.
        check(db.compileStatement("SELECT CAST(payload AS BLOB)=? FROM runtime_checkpoints WHERE message_id=?").use {
            it.bindBlob(1, encoded); it.bindString(2, checkpoint.message.id.value); it.simpleQueryForLong() == 1L
        }) { "检查点写入回执不一致" }
        CheckpointDisplayEvidence.write(db, checkpoint, recoveryOwner, evidence)
    }
    @Synchronized override fun close() {
        if (!closed) {
            closed = true
            runningFrames.clear()
            checkpointReuse.clear()
            checkpointJsonWriter.clear()
            displayHashes.clear()
            messageDecodeReuse.close()
            checkpointMemory.close()
            synchronized(bindingsLock) {
                contextUsageBindings.clear()
                compressionModels.clear()
            }
            try { lock.release() } finally { try { file.close() } finally { synchronized(leases) { leases.remove(path) } } }
        }
    }
    companion object {
        /** Read-only access to the same validated snapshot; never acquires a lease or recovers. */
        internal fun readCheckpointSnapshot(db: SQLiteDatabase, messageId: String): RunCheckpoint? =
            read(db, messageId, ReadWork.FRAME_SNAPSHOT)?.value

        internal fun readQuestionCheckpoint(db: SQLiteDatabase, messageId: String): Pair<RunCheckpoint, String?>? =
            read(db, messageId, ReadWork.FRAME_QUESTION)?.let { it.value to it.recoverySourceOwner }

        private fun read(db: SQLiteDatabase, messageId: String, purpose: ReadWork = ReadWork.FRAME_GENERAL,
            borrowFrom: Message? = null,
        ): Stored? {
            val ownTransaction = !db.inTransaction()
            if (ownTransaction) {
                // Keep every payload chunk in one snapshot without taking a writer lock on API35+.
                if (android.os.Build.VERSION.SDK_INT >= 35) db.beginTransactionReadOnly()
                else db.beginTransactionNonExclusive()
            }
            val raw = try {
                val metadata = db.rawQuery("SELECT conversation_id,run_id,owner,revision,phase,process_owner,length(CAST(payload AS BLOB)) FROM runtime_checkpoints WHERE message_id=?",
                    arrayOf(messageId)).use { c -> if (!c.moveToFirst()) null else {
                    require(c.getType(3) == android.database.Cursor.FIELD_TYPE_INTEGER)
                    val size = c.getLong(6); require(size in 1..(64L * 1024 * 1024))
                    listOf(c.getString(0), c.getString(1), c.getString(2), c.getLong(3).toString(), c.getString(4), c.getString(5), size.toString())
                } } ?: return null
                val bytes = metadata[6].toInt()
                val payload = if (bytes >= SQLiteText.CHECKPOINT_STREAM_BYTES) {
                    SQLiteText.withCheckpointReader(db, messageId, bytes) { reader ->
                        RunCheckpointCodec.parseStorage(reader, borrowFrom)
                    }
                } else {
                    val text = requireNotNull(SQLiteText.read(db, "runtime_checkpoints", "payload", "message_id", messageId,
                        maxBytes = bytes.toLong()))
                    RunCheckpointCodec.parseText(text)
                }
                val probe = RuntimeDiagnostics.checkpointPressure?.visitProbe
                var resolving = false
                val decoded = try {
                    RunCheckpointCodec.decodeWithRecovery(payload, bytes) { key, logical, limit ->
                        if (probe == null) RunningHistoryFrame.read(db, messageId, key, logical, limit)
                        else {
                            check(!resolving)
                            probe.work(purpose, 1)
                            resolving = true
                            try {
                                probe.during(ReadWork.FRAME_PARSE) {
                                    RunningHistoryFrame.read(db, messageId, key, logical, limit)
                                }
                            } finally { probe.work(ReadWork.FRAME_DECODE, 1) }
                        }
                    }
                } finally {
                    if (resolving) {
                        probe?.work(ReadWork.FRAME_DECODE, -1)
                        probe?.work(purpose, -1)
                    }
                }
                metadata to decoded
            } finally {
                if (ownTransaction) db.endTransaction()
            }
            val (metadata, decoded) = raw
            val value = decoded.checkpoint
            val recoveryOwner = decoded.recoverySourceOwner
            check(value.message.id.value == messageId && value.message.conversationId.value == metadata[0] &&
                value.message.runId.value == metadata[1] && value.owner == metadata[2] &&
                value.revision.toString() == metadata[3] && value.phase.name == metadata[4]) { "检查点元数据不匹配" }
            return Stored(value, metadata[5], recoveryOwner)
        }
        private val leases = mutableSetOf<String>()
        fun acquire(database: ConversationDatabase, contextService: app.daiyu.android.context.ContextService? = null): SQLiteRuntimeStore {
            val sidecar = database.runtimeLockFile
            val path = sidecar.path
            synchronized(leases) { check(leases.add(path)) { "另一个会话控制器仍拥有运行存储" } }
            var file: RandomAccessFile? = null
            try {
                check(sidecar.parentFile!!.let { it.isDirectory || it.mkdirs() })
                file = RandomAccessFile(sidecar, "rw")
                val lock = file.channel.tryLock() ?: error("另一个进程仍拥有运行存储")
                return SQLiteRuntimeStore(database, path, file, lock, contextService)
            } catch (failure: Exception) {
                try { file?.close() } finally { synchronized(leases) { leases.remove(path) } }
                throw failure
            }
        }
        fun installSchema(db: SQLiteDatabase) {
            CloudContextUsageStore.installSchema(db)
            ConversationUsageStore.installSchema(db)
            db.execSQL("CREATE TABLE IF NOT EXISTS runtime_checkpoints(message_id TEXT PRIMARY KEY REFERENCES messages(id) ON DELETE CASCADE,conversation_id TEXT NOT NULL,run_id TEXT NOT NULL,process_owner TEXT NOT NULL,owner TEXT NOT NULL,revision INTEGER NOT NULL CHECK(revision>0),phase TEXT NOT NULL,payload TEXT NOT NULL)")
        }
    }
}
