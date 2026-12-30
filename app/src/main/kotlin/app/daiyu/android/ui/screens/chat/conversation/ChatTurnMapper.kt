package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.diagnostics.HeapSite
import app.daiyu.android.diagnostics.heapSite
import app.daiyu.android.domain.Message
import app.daiyu.android.domain.delegation.ChildRunOwner
import app.daiyu.android.domain.MessageBlock
import app.daiyu.android.domain.MessageHistory
import app.daiyu.android.domain.MessageImageOwner
import app.daiyu.android.domain.RunStatus
import app.daiyu.android.domain.runtime.ExecutionPhase
import app.daiyu.android.timeline.ChatTimelineRows
import app.daiyu.android.timeline.DisplayTimelineRows
import java.util.IdentityHashMap

/** No clock or Android APIs. Timestamp formatting and optional presentation reuse belong to the caller. */
object ChatTurnMapper {
    // Scoped to a single synchronous publication. Physical owners still supply
    // database identities; cards and turns share one validated logical order.
    internal class Publication private constructor(val messages: List<Message>, validateFlat: Boolean,
        timeline: ChatTimelineRows?) {
        constructor(messages: List<Message>, validateFlat: Boolean = true) : this(messages, validateFlat, null)
        constructor(rows: ChatTimelineRows, validateFlat: Boolean = true) : this(rows.messages, validateFlat, rows)

        val hasSegments = timeline?.hasSegments ?: messages.any { it.historySegments.isNotEmpty() }
        val history = if (hasSegments || validateFlat) timeline?.history ?: MessageHistory.expand(messages) else messages
        val rowKeys = timeline?.preparedKeys
    }

    fun map(
        messages: List<Message>,
        confirmedToolError: (Message, MessageBlock.Tool) -> Boolean? = { _, _ -> null },
        toolState: (Message, MessageBlock.Tool) -> WorkStepState? = { _, _ -> null },
        dedicatedTool: (Message, MessageBlock.Tool) -> String? = { _, _ -> null },
        toolReceipt: (Message, MessageBlock.Tool) -> ToolReceiptUi? = { _, _ -> null },
        timestamp: (Message) -> String = { "" },
        boundariesAfter: Set<String> = emptySet(),
        assistantIdentity: (Message, String) -> app.daiyu.android.assistants.AssistantReplyIdentity? = { _, _ -> null },
        presentations: ToolPresentationCache? = null,
        messageVideos: (Message) -> List<MessageVideoUi> = { emptyList() },
        reconnects: List<app.daiyu.android.timeline.ChatTimelineEntry.Reconnect> = emptyList(),
        childTaskNames: Map<ChildRunOwner, String> = emptyMap(),
    ): List<ChatTurnUi> =
        map(Publication(messages, validateFlat = false), confirmedToolError, toolState, dedicatedTool,
            toolReceipt, timestamp, boundariesAfter, assistantIdentity, presentations, messageVideos, reconnects, childTaskNames)

    internal fun map(
        publication: Publication,
        confirmedToolError: (Message, MessageBlock.Tool) -> Boolean? = { _, _ -> null },
        toolState: (Message, MessageBlock.Tool) -> WorkStepState? = { _, _ -> null },
        dedicatedTool: (Message, MessageBlock.Tool) -> String? = { _, _ -> null },
        toolReceipt: (Message, MessageBlock.Tool) -> ToolReceiptUi? = { _, _ -> null },
        timestamp: (Message) -> String = { "" },
        boundariesAfter: Set<String> = emptySet(),
        assistantIdentity: (Message, String) -> app.daiyu.android.assistants.AssistantReplyIdentity? = { _, _ -> null },
        presentations: ToolPresentationCache? = null,
        messageVideos: (Message) -> List<MessageVideoUi> = { emptyList() },
        reconnects: List<app.daiyu.android.timeline.ChatTimelineEntry.Reconnect> = emptyList(),
        childTaskNames: Map<ChildRunOwner, String> = emptyMap(),
        prefix: StreamingTurnPartition.Prefix? = null,
    ): List<ChatTurnUi> {
        val history = publication.history
        // Always retain the full mounted window. Only the work below this point is local
        // to the live run; validation, evidence and timeline anchors remain window-wide.
        presentations?.retain(history)
        val messages = publication.messages.let { if (prefix == null) it else it.subList(prefix.physicalStart, it.size) }
        val hasSegments = publication.hasSegments
        val localHistory = if (prefix == null) history else history.subList(prefix.logicalStart, history.size)
        val rowKeys = publication.rowKeys?.let { if (prefix == null) it else it.subList(prefix.logicalStart, it.size) }
        // Invocation ids are only unique within one provider response in practice. A restored
        // reply can contain several history segments with the same id, so an id-only map lets
        // the last segment steal every receipt. Keep a complete, owner-scoped occurrence index.
        val sourcePositions = IdentityHashMap<MessageBlock, Int>()
        val sourceMessages = IdentityHashMap<MessageBlock, Message>()
        val occurrenceByCall = mutableMapOf<ToolSourceKey, Int>()
        val toolSources = mutableMapOf<ToolSourceKey, Message>()
        localHistory.forEach { source ->
            val owner = TurnOwner(source.conversationId.value, source.runId.value, source.id.value)
            for (block in source.blocks) {
                if (block !is MessageBlock.Tool) continue
                val prefix = ToolSourceKey(owner, block.invocation.id.value, 0)
                val occurrence = occurrenceByCall[prefix] ?: 0
                occurrenceByCall[prefix] = occurrence + 1
                val key = prefix.copy(occurrence = occurrence)
                sourcePositions[block] = occurrence
                sourceMessages[block] = source
                toolSources[key] = source
            }
        }
        fun source(message: RenderMessage, block: MessageBlock.Tool): Message {
            sourceMessages[block]?.let { return it }
            val owner = TurnOwner(message.conversationId.value, message.runId.value, message.id.value)
            return toolSources[ToolSourceKey(owner, block.invocation.id.value, message.toolOccurrence(block))]
                ?: checkNotNull(message.authoritative)
        }
        val errors: (RenderMessage, MessageBlock.Tool) -> Boolean? = { message, block -> confirmedToolError(source(message, block), block) }
        val dedicated: (RenderMessage, MessageBlock.Tool) -> String? = { message, block -> dedicatedTool(source(message, block), block) }
        val states: (RenderMessage, MessageBlock.Tool) -> WorkStepState? = { message, block ->
            toolState(source(message, block), block)
        }
        val activity: (RenderMessage, MessageBlock.Tool) -> ToolReceiptUi? = { message, block ->
            val original = source(message, block)
            toolReceipt(original, block)
        }
        val databaseOwners = if (!hasSegments) emptyMap() else buildMap<TurnOwner, String> {
            for (owner in messages) for (segment in owner.historySegments) {
                put(TurnOwner(owner.conversationId.value, owner.runId.value, segment.messageId.value), owner.id.value)
            }
        }
        val mapped = mapRows(localHistory.map { renderMessage(it, sourcePositions) }, databaseOwners,
            errors,
            states,
            dedicated,
            activity,
            { timestamp(requireNotNull(it.authoritative)) }, boundariesAfter,
            { message, owner -> assistantIdentity(requireNotNull(message.authoritative), owner) }, presentations,
            { messageVideos(requireNotNull(it.authoritative)) }, reconnects, childTaskNames, rowKeys)
        return prefix?.join(mapped) ?: mapped
    }

    internal fun mapDisplay(window: app.daiyu.android.storage.MessageDisplayWindow,
        toolReceipt: (WorkStepOwnerUi, MessageBlock.Tool) -> ToolReceiptUi? = { _, _ -> null },
        presentations: ToolPresentationCache? = null,
        timestamp: (Long?) -> String = { "" },
        boundariesAfter: Set<String> = emptySet(),
        reconnects: List<app.daiyu.android.timeline.ChatTimelineEntry.Reconnect> = emptyList(),
        childTaskNames: Map<ChildRunOwner, String> = emptyMap(),
        displayRows: DisplayTimelineRows = DisplayTimelineRows(window),
        dedicatedTool: (WorkStepOwnerUi, MessageBlock.Tool) -> String? = { _, _ -> null },
    ): List<ChatTurnUi> {
        require(displayRows.window === window)
        val originals = window.rows.associate { (_, row) -> Triple(row.conversationId, row.runId, row.id) to row }
        val owners = mutableMapOf<TurnOwner, String>()
        val ordered = displayRows.ordered
        val history = ordered.map { entry ->
            val row = window.rows[entry.sourcePhysicalIndex].second
            val segment = entry.part
            if (segment != null) {
                owners[TurnOwner(row.conversationId.value, row.runId.value, segment.messageId.value)] = row.id.value
                RenderMessage(segment.messageId, row.conversationId, row.runId, segment.role, segment.blocks,
                    if (segment.role == Message.USER_ROLE) RunStatus.COMPLETED else row.status,
                    if (segment.role == Message.USER_ROLE) null else row.error,
                    segment.createdAt ?: originals[Triple(row.conversationId, row.runId, segment.messageId)]?.createdAt,
                    segment.reportedReasoning, coordinateBlocks = segment.coordinateBlocks)
            } else RenderMessage(row.id, row.conversationId, row.runId, row.role, row.blocks, row.status,
                row.error, row.createdAt, emptyList(), coordinateBlocks = row.coordinateBlocks)
        }
        presentations?.retainBlocks(history.asSequence().flatMap { it.blocks.asSequence() })
        fun receipt(message: RenderMessage, block: MessageBlock.Tool) = toolReceipt(
            WorkStepOwnerUi(message.conversationId.value, message.runId.value, message.id.value), block)
        return mapRows(history, owners, { _, _ -> null }, { _, _ -> null },
            { message, block -> dedicatedTool(WorkStepOwnerUi(message.conversationId.value, message.runId.value, message.id.value), block) },
            ::receipt, { timestamp(it.createdAt) }, boundariesAfter, { message, owner ->
                originals[Triple(message.conversationId, message.runId, app.daiyu.android.domain.MessageId(owner))]?.assistantIdentity
            }, presentations,
            { message ->
                val owner = app.daiyu.android.media.video.MessageVideoOwner(message.conversationId.value, message.id.value)
                window.videosByOwner[message.runId to message.id].orEmpty().filter { it.owner == owner }.map { MessageVideoUi(owner, it) }
            }, reconnects, childTaskNames, ordered)
    }

    private data class RenderMessage(val id: app.daiyu.android.domain.MessageId,
        val conversationId: app.daiyu.android.domain.ConversationId, val runId: app.daiyu.android.domain.RunId,
        val role: String, val blocks: List<MessageBlock>, val status: RunStatus, val error: String?,
        val createdAt: Long?, val reportedReasoning: List<app.daiyu.android.domain.ReportedReasoning>,
        val authoritative: Message? = null,
        /** Built once per map call. Display projection and adjacent joins retain tool block identities. */
        val sourcePositions: Map<MessageBlock, Int> = emptyMap(),
        val coordinateBlocks: List<MessageBlock> = blocks) {
        // Display-only rows have no authoritative index. Build one after adjacent joins,
        // scoped to this block order; copy() for reconnect coordinates starts fresh.
        private var displayPositions: Map<MessageBlock.Tool, Int>? = null

        fun atCoordinates(): RenderMessage = if (blocks === coordinateBlocks) this else copy(blocks = coordinateBlocks)

        fun toolOccurrence(block: MessageBlock.Tool): Int {
            sourcePositions[block]?.let { return it }
            displayPositions?.let { return checkNotNull(it[block]) }
            if (blocks.firstOrNull() === block) return 0
            val positions = IdentityHashMap<MessageBlock.Tool, Int>()
            val counts = mutableMapOf<String, Int>()
            for (item in blocks) if (item is MessageBlock.Tool) {
                val id = item.invocation.id.value
                val occurrence = counts[id] ?: 0
                // Like the original identity scan, the first occurrence owns an aliased object.
                if (!positions.containsKey(item)) positions[item] = occurrence
                counts[id] = occurrence + 1
            }
            displayPositions = positions
            return checkNotNull(positions[block])
        }
    }

    private fun renderMessage(message: Message, positions: Map<MessageBlock, Int>): RenderMessage =
        RenderMessage(message.id, message.conversationId, message.runId, message.role,
            message.blocks.map(app.daiyu.android.model.LegacySearchDisplay::display),
            message.status, message.error, message.createdAt, message.reportedReasoning, message, positions, message.blocks)

    private fun mapRows(history: List<RenderMessage>, databaseOwners: Map<TurnOwner, String>,
        errors: (RenderMessage, MessageBlock.Tool) -> Boolean?,
        states: (RenderMessage, MessageBlock.Tool) -> WorkStepState?,
        dedicated: (RenderMessage, MessageBlock.Tool) -> String?,
        receiptActivity: (RenderMessage, MessageBlock.Tool) -> ToolReceiptUi?,
        timestamp: (RenderMessage) -> String, boundariesAfter: Set<String>,
        assistantIdentity: (RenderMessage, String) -> app.daiyu.android.assistants.AssistantReplyIdentity?,
        presentations: ToolPresentationCache?, messageVideos: (RenderMessage) -> List<MessageVideoUi>,
        reconnects: List<app.daiyu.android.timeline.ChatTimelineEntry.Reconnect>,
        childTaskNames: Map<ChildRunOwner, String> = emptyMap(),
        rowKeys: List<ChatTimelineRows.RowKey>? = null,
    ): List<ChatTurnUi> = heapSite(HeapSite.WORK_CHAT_ROWS, -1) {
        // A later read receipt may settle a stored waiting snapshot for presentation only.
        val pendingJobs = mutableMapOf<app.daiyu.android.terminal.TerminalJobHistoryReader.Record, MessageBlock.Tool>()
        val commandExits = IdentityHashMap<MessageBlock.Tool, Int>()
        for (source in history) for (block in source.blocks) {
            if (block !is MessageBlock.Tool || block.result == null ||
                block.invocation.name != "terminal_exec" && block.invocation.name != "terminal_read") continue
            val card = presentations?.present(block) ?: ToolCardPresentations.presentForChat(block.invocation.name,
                block.invocation.arguments, block.result)
            val job = card.terminalJob?.takeIf { it.owner == source.conversationId.value } ?: continue
            val key = job.copy(exitCode = null)
            if (card.terminalWaiting) pendingJobs[key] = block
            else if (card.terminalReadSucceeded) job.exitCode?.let { code ->
                pendingJobs.remove(key)?.let { commandExits[it] = code }
            }
        }
        fun activity(message: RenderMessage, block: MessageBlock.Tool): ToolReceiptUi? {
            val code = commandExits[block] ?: return receiptActivity(message, block)
            return ToolReceiptUi(if (code == 0) WorkStepState.OK else WorkStepState.FAILED, terminalExitCode = code)
        }
        // Both flags are owner-wide, not segment-wide. A positioned stop still needs
        // its original coordinates even when its reconnect notice has been hidden.
        val nextOffset = mutableMapOf<TurnOwner, Long>()
        val failedReconnects = mutableSetOf<TurnOwner>()
        for (entry in reconnects) {
            if (entry.position == null && entry.status != "failed") continue
            val anchor = entry.anchor
            val owner = TurnOwner(anchor.conversationId, anchor.runId, anchor.messageId)
            if (entry.position != null) nextOffset[owner] = 0L
            if (entry.status == "failed") failedReconnects.add(owner)
        }
        val nextSegment = if (rowKeys == null) mutableMapOf<TurnOwner, Int>() else null
        val display = mutableListOf<DisplayMessage>()
        history.forEachIndexed { index, original ->
            val owner = TurnOwner(original.conversationId.value, original.runId.value, original.id.value)
            val start = nextOffset[owner]
            if (start != null) {
                nextOffset[owner] = start + original.coordinateBlocks.sumOf { block -> when (block) {
                    is MessageBlock.Text -> block.text.length.toLong()
                    is MessageBlock.Tool -> 1L
                    is MessageBlock.Video, is MessageBlock.Image -> 1L
                } } + original.reportedReasoning.sumOf { it.text.length.toLong() }
            }
            val authoritative = original.authoritative
            val normalized = if (start != null || authoritative == null) null else normalizeCompletedReasoning(authoritative)
            // Compatibility changes only reasoning, not block identities, positions or receipts.
            val message = if (normalized == null || normalized === authoritative) original else
                original.copy(reportedReasoning = normalized.reportedReasoning, authoritative = normalized)
            val prepared = rowKeys?.get(index)
            val segment = prepared?.segment ?: nextSegment?.get(owner) ?: 0
            if (nextSegment != null) nextSegment[owner] = segment + 1
            val key = prepared?.listKey ?: owner.listKey(segment)
            val previous = display.lastOrNull()
            // Protocol snapshots and their raw-free live tail are one visual workflow, not
            // separate model replies. Keep durable history/action targets unchanged.
            val joins = previous != null && message.role == Message.ASSISTANT_ROLE &&
                previous.message.status == message.status &&
                previous.message.role == message.role && previous.owner == owner &&
                previous.lastKey !in boundariesAfter && key !in boundariesAfter
            if (joins) checkNotNull(previous).append(message, segment, key)
            else display += DisplayMessage(message, owner, segment, key, start)
        }
        // Legacy replies copied the physical owner's timestamp across a user
        // interruption. Do not invent an instant or reorder turns to compensate.
        val supplementTimes = mutableMapOf<TurnOwner, Long>()
        display.mapIndexedNotNull { index, source ->
            val message = source.combined()
            val successor = display.getOrNull(index + 1)
            val closedWorkflow = source.lastKey in boundariesAfter ||
                (message.status == RunStatus.RUNNING && successor != null && ((successor.message.role == Message.USER_ROLE && successor.owner.runId == source.owner.runId &&
                    successor.owner.conversationId == source.owner.conversationId) || successor.owner == source.owner))
            if (message.role != Message.USER_ROLE && message.role != Message.ASSISTANT_ROLE) return@mapIndexedNotNull null
            val owner = source.owner
            val segment = source.segment
            val listKey = source.key
            when (message.role) {
                Message.USER_ROLE -> {
                    val parent = databaseOwners[owner]
                    if (parent != null && message.createdAt != null) {
                        val target = TurnOwner(owner.conversationId, owner.runId, parent)
                        supplementTimes[target] = maxOf(supplementTimes[target] ?: 0L, message.createdAt)
                    }
                    val queuedVideo = message.blocks.any { it is MessageBlock.Text && it.itemId == "queued-video-attachments" }
                    // Keep the marker in the stored/provider message; neither the bubble nor copy text may show it.
                    val visible = if (!queuedVideo) message else message.copy(blocks = message.blocks.filterNot {
                        it is MessageBlock.Text && (it.itemId == "queued-video-attachments" ||
                            it.itemId == "user" && it.text == "[用户视频附件]")
                    })
                    val videos = messageVideos(message).filter { video ->
                        video.expectedOwner.conversationId == message.conversationId.value &&
                            video.expectedOwner.messageId == message.id.value &&
                            video.reference.owner == video.expectedOwner
                    }
                    ChatTurnUi.User(
                        id = message.id.value,
                        status = message.status,
                        text = (visible.blocks.singleOrNull() as? MessageBlock.Text)?.text
                            ?: visible.blocks.filterIsInstance<MessageBlock.Text>().joinToString("\n\n") { it.text },
                        timestamp = timestamp(message),
                        content = mixedContent(visible, errors, states, dedicated, ::activity, presentations = presentations,
                            childTaskNames = childTaskNames, videos = videos),
                        listKey = listKey,
                        ownerMessageId = databaseOwners[owner] ?: message.id.value,
                        segmentIndex = segment,
                        attachmentLabel = "视频附件".takeIf { queuedVideo && videos.isEmpty() &&
                            visible.blocks.none { it is MessageBlock.Video } },
                    )
                }
                Message.ASSISTANT_ROLE -> mapAssistant(message,
                    if (supplementTimes[owner]?.let { (message.createdAt ?: -1L) < it } == true) "" else timestamp(message),
                    errors, states, dedicated, ::activity, presentations, childTaskNames)
                    .let { mapped ->
                        mapped.copy(
                            workflowPrefixSealed = closedWorkflow,
                            workProcess = if (!closedWorkflow) mapped.workProcess else mapped.workProcess?.let { if (it.running) it.copy(running = false, summary = "已完成") else it },
                            listKey = listKey,
                            ownerMessageId = databaseOwners[owner] ?: message.id.value,
                            segmentIndex = segment,
                            error = message.error?.takeUnless { owner in failedReconnects },
                            assistantIdentity = assistantIdentity(message, databaseOwners[owner] ?: message.id.value),
                            sourceListKeys = source.keys, sourceSegmentIndices = source.segments,
                            reconnectSource = source.start?.let { start ->
                                ReconnectSourceUi(
                                    app.daiyu.android.timeline.TimelineAnchor(owner.conversationId, owner.runId, owner.messageId, segment),
                                    start, mixedContent(message.atCoordinates(), errors, states, dedicated, ::activity,
                                        integrateReasoning = true, presentations = presentations, childTaskNames = childTaskNames, forceOrdered = true))
                            },
                        )
                    }
                else -> null
            }
        }
    }

    /** One per covered visit, consumed only by BackgroundReplyBody. The ordinary mapper
     * still orders every segment, resolves pending jobs and derives live visibility.
     * Only the unrendered disclosure documents and detail sections are omitted.
     * Mount by block identity for the current reply; no off-window source LRU, no
     * adoption by the foreground cache and no sharing of execution state. */
    internal class BackgroundTail {
        private val headers = ToolPresentationCache(ToolCardPresentations::presentArchiveHeader, maxEntries = 0)

        fun project(active: Message): ChatTurnUi.Assistant? {
            headers.scope(active.conversationId.value)
            val probe = app.daiyu.android.diagnostics.RuntimeDiagnostics.checkpointPressure?.visitProbe
            return if (probe == null) tail(active) else probe.during(
                app.daiyu.android.diagnostics.CheckpointPressure.VisitProbe.Work.BACKGROUND_TAIL) { tail(active) }
        }

        // Borrow only this cursor's last mapping. The reader already holds it; a disposed
        // reader must not pin the old physical message via its cached header mapper.
        private var input: java.lang.ref.WeakReference<Message>? = null
        private var output: java.lang.ref.WeakReference<ChatTurnUi.Assistant>? = null

        private fun tail(active: Message): ChatTurnUi.Assistant? {
            val before = input?.get()
            val shown = output?.get()
            if (before === active && shown != null) return shown
            val continued = if (before != null && shown != null) continuedThought(before, active, shown) else null
            val result = continued ?: (withStreamingOwner(map(listOf(active), presentations = headers), active)
                .lastOrNull() as? ChatTurnUi.Assistant)
            input = java.lang.ref.WeakReference(active)
            output = result?.let { java.lang.ref.WeakReference(it) }
            return result
        }
    }

    /** Resolve all exact source occurrences for non-destructive whole-reply copy. */
    fun sourceMessages(turn: ChatTurnUi, messages: List<Message>): List<Message> {
        val keys = (turn as? ChatTurnUi.Assistant)?.sourceListKeys?.takeIf { it.isNotEmpty() }
            ?: listOf(turn.listKey)
        val wanted = keys.toSet()
        val nextSegment = mutableMapOf<TurnOwner, Int>()
        val sources = MessageHistory.expand(messages).filter { message ->
            val owner = TurnOwner(message.conversationId.value, message.runId.value, message.id.value)
            val segment = nextSegment[owner] ?: 0
            nextSegment[owner] = segment + 1
            owner.listKey(segment) in wanted
        }
        return sources.takeIf { it.size == keys.size }.orEmpty()
    }

    fun withStreamingOwner(turns: List<ChatTurnUi>, owner: Message?, phase: ExecutionPhase? = null,
        pauseRequested: Boolean = false, stopRequested: Boolean = false,
        terminalTargets: Map<app.daiyu.android.domain.ToolInvocation, app.daiyu.android.domain.runtime.TerminalExecutionTarget> = emptyMap(),
        waitTimings: Map<app.daiyu.android.domain.ToolInvocation, app.daiyu.android.domain.runtime.WaitTiming> = emptyMap(),
        previousTurns: List<ChatTurnUi> = emptyList(), cleanupWarning: Message? = null): List<ChatTurnUi> {
        val displayed = RunningTerminalTargets.project(turns, owner, terminalTargets, waitTimings, previousTurns)
        val warning = cleanupWarning?.takeIf { it.role == Message.ASSISTANT_ROLE && it.status == RunStatus.COMPLETED }
        val warningIndex = if (warning == null) -1 else displayed.indexOfLast { turn ->
            turn is ChatTurnUi.Assistant && turn.status == RunStatus.COMPLETED && turn.ownerMessageId == warning.id.value &&
                turn.listKey == TurnOwner(warning.conversationId.value, warning.runId.value, turn.id).listKey(turn.segmentIndex)
        }
        val live = owner?.takeIf { it.role == Message.ASSISTANT_ROLE && it.status == RunStatus.RUNNING }
        val last = if (live == null) -1 else displayed.indexOfLast { turn ->
            turn is ChatTurnUi.Assistant && !turn.workflowPrefixSealed && turn.ownerMessageId == live.id.value &&
                turn.listKey == TurnOwner(live.conversationId.value, live.runId.value, turn.id).listKey(turn.segmentIndex)
        }
        val controlActivity = when {
            stopRequested -> ToolActivityUi.STOPPING
            phase == ExecutionPhase.PAUSED -> ToolActivityUi.PAUSED
            pauseRequested -> ToolActivityUi.PAUSING
            phase == ExecutionPhase.WAITING_USER -> ToolActivityUi.WAITING
            else -> null
        }
        val streaming = if (!stopRequested && (phase == null || phase == ExecutionPhase.STREAMING)) last else -1
        // After control teardown a full remap can still read the old RUNNING window.
        // Only index previous stops if we actually encounter such a row. listKey includes
        // conversation, run, source message and segment; also check the physical owner.
        val pendingStops = if (live == null && previousTurns !== turns && previousTurns.isNotEmpty()) {
            lazy(LazyThreadSafetyMode.NONE) {
                buildMap<String, String> {
                    for (row in previousTurns) if (row is ChatTurnUi.Assistant && row.stopRequested &&
                        row.status == RunStatus.RUNNING) put(row.listKey, row.ownerMessageId)
                }
            }
        } else null
        fun stopping(turn: ChatTurnUi.Assistant): Boolean =
            stopRequested && live != null && turn.ownerMessageId == live.id.value &&
                turn.listKey == TurnOwner(live.conversationId.value, live.runId.value, turn.id).listKey(turn.segmentIndex) ||
                live == null && turn.status == RunStatus.RUNNING &&
                    (turn.stopRequested || pendingStops?.value?.get(turn.listKey) == turn.ownerMessageId)
        val controls = TurnChange { index, turn ->
            if (turn is ChatTurnUi.Assistant) {
                val stopped = stopping(turn)
                // The stale live tail keeps its stopping label too, never the sealed history.
                val activity = if (live == null && stopped && !turn.workflowPrefixSealed && turn.workProcess?.running == true)
                    ToolActivityUi.STOPPING else controlActivity.takeIf { index == last }
                val work = turn.workProcess?.let { if (it.controlActivity == activity) it else it.copy(controlActivity = activity) }
                val warn = index == warningIndex
                if (turn.isStreaming == (index == streaming) && work === turn.workProcess && turn.stopRequested == stopped &&
                    turn.cleanupUnconfirmed == warn) turn
                else turn.copy(isStreaming = index == streaming, workProcess = work, stopRequested = stopped,
                    cleanupUnconfirmed = warn)
            } else turn
        }
        // A stop can target multiple segments. A cleanup warning can target any
        // completed owner. Neither may be inferred from the latest live index.
        return if (displayed is StreamingTurns && live != null && !stopRequested && warning == null)
            displayed.projectLiveControls(last, controls) else displayed.projectTurns(change = controls)
    }

    /** Mutated only during grouping. Single rows never allocate a join buffer; a long
     * assistant run appends each segment once instead of copying its growing prefix. */
    private class DisplayMessage(val message: RenderMessage, val owner: TurnOwner,
        val segment: Int, val key: String, val start: Long?) {
        private class Join(first: DisplayMessage) {
            val segments = arrayListOf(first.segment)
            val keys = arrayListOf(first.key)
            val blocks = first.message.blocks.toMutableList()
            val coordinates = first.message.coordinateBlocks.toMutableList()
            val reasoning = first.message.reportedReasoning.toMutableList()
        }
        private var join: Join? = null
        val lastKey: String get() = join?.keys?.last() ?: key
        val segments: List<Int> get() = join?.segments ?: listOf(segment)
        val keys: List<String> get() = join?.keys ?: listOf(key)

        fun append(next: RenderMessage, segment: Int, key: String) {
            val target = join ?: Join(this).also { join = it }
            val offset = target.blocks.size
            next.reportedReasoning.mapTo(target.reasoning) { it.copy(blockOffset = (it.blockOffset ?: 0) + offset) }
            target.blocks.addAll(next.blocks)
            target.coordinates.addAll(next.coordinateBlocks)
            target.segments.add(segment)
            target.keys.add(key)
        }

        fun combined(): RenderMessage {
            val target = join ?: return message
            // renderMessage maps each raw block to one display block. Raw coordinates
            // retain the authoritative blocks; never write legacy display text back.
            return message.copy(blocks = target.blocks, coordinateBlocks = target.coordinates,
                reportedReasoning = target.reasoning, authoritative = message.authoritative?.copy(
                    blocks = target.coordinates, reportedReasoning = target.reasoning))
        }
    }

    /**
     * Count segments within their conversation/run/message identity, never within the loaded
     * window. Prepending other owners therefore leaves existing keys unchanged. All turns,
     * including single-segment owners, use the same length-prefixed encoding: raw ids and
     * delimiter-containing ids cannot collide with synthetic segment keys.
     */
    private data class ToolSourceKey(val owner: TurnOwner, val invocationId: String, val occurrence: Int)

    private data class TurnOwner(val conversationId: String, val runId: String, val messageId: String) {
        fun listKey(segment: Int): String =
            MessageQuote.turnKey(conversationId, runId, messageId, segment)
    }

    /** Legacy text-only layout remains unchanged; mixed content is authoritative when set. */
    private fun mixedContent(message: RenderMessage,
        confirmedToolError: (RenderMessage, MessageBlock.Tool) -> Boolean?,
        toolState: (RenderMessage, MessageBlock.Tool) -> WorkStepState?,
        dedicatedTool: (RenderMessage, MessageBlock.Tool) -> String?,
        activity: (RenderMessage, MessageBlock.Tool) -> ToolReceiptUi?,
        integrateReasoning: Boolean = message.blocks.any { it is MessageBlock.Tool },
        presentations: ToolPresentationCache? = null,
        videos: List<MessageVideoUi> = emptyList(),
        forceOrdered: Boolean = false,
        childTaskNames: Map<ChildRunOwner, String> = emptyMap(),
        interleavedProse: Boolean = false,
        mappedSteps: List<WorkStepUi>? = null): List<MessageContentUi> {
        if (!forceOrdered && !interleavedProse && videos.isEmpty() && message.blocks.none { it is MessageBlock.Image || it is MessageBlock.Video ||
                it is MessageBlock.Tool && dedicatedTool(message, it) != null }) return emptyList()
        val owner = MessageImageOwner(message.conversationId.value, message.id.value)
        val reasoning = if (forceOrdered) message.reportedReasoning.groupBy { it.blockOffset ?: 0 }
            else if (integrateReasoning) reasoningAtBoundaries(message) else emptyMap()
        val steps = mappedSteps?.iterator()
        return buildList {
            for (index in 0..message.blocks.size) {
                reasoning[index].orEmpty().forEach { add(MessageContentUi.Reasoning(it)) }
                val block = message.blocks.getOrNull(index) ?: continue
                add(when (block) {
                    is MessageBlock.Text -> {
                        val item = displayText(message, block)
                        if (message.role == Message.ASSISTANT_ROLE) item.withoutCitationMarkers(
                            streaming = message.status == RunStatus.RUNNING, reconnect = forceOrdered) else item
                    }
                    is MessageBlock.Video -> app.daiyu.android.storage.MessageVideoBlockCodec.toAsset(block).let {
                        MessageContentUi.Video(MessageVideoUi(it.owner, it))
                    }
                    is MessageBlock.Image -> MessageContentUi.Image(MessageImageUi(owner, block.reference))
                    is MessageBlock.Tool -> MessageContentUi.Tool(
                        steps?.next() ?: workStep(message, block, confirmedToolError(message, block), toolState, dedicatedTool(message, block), activity(message, block), presentations,
                            message.toolOccurrence(block), childTaskNames),
                    )
                })
            }
            // Sidecar order is defined after the source row's text/image blocks.
            if (message.blocks.none { it is MessageBlock.Video }) videos.forEach { add(MessageContentUi.Video(it)) }
        }
    }

    private fun reasoningAtBoundaries(message: RenderMessage) = message.reportedReasoning
        .filter { hasReportedReasoningText(it.text) || it.activeSinceNanos != null }
        .groupBy { it.blockOffset ?: 0 }

    private fun toolRenderKey(message: RenderMessage, block: MessageBlock.Tool, occurrence: Int): String =
        listOf(message.conversationId.value, message.runId.value, message.id.value,
            block.invocation.id.value, occurrence.toString()).joinToString("", prefix = "tool:") { "${it.length}:$it" }

    private fun workStep(message: RenderMessage, block: MessageBlock.Tool, confirmedError: Boolean?,
        toolState: (RenderMessage, MessageBlock.Tool) -> WorkStepState?, dedicatedKey: String?, projection: ToolReceiptUi?,
        presentations: ToolPresentationCache?, occurrence: Int = message.toolOccurrence(block),
        childTaskNames: Map<ChildRunOwner, String> = emptyMap()): WorkStepUi {
        // The live reader can cross an execution boundary. Use one receipt for this
        // occurrence's state, activity and dispatch, never a second read or a call-id cache.
        val receipt = projection?.state ?: toolState(message, block)
        val cached = presentations?.present(block) ?: ToolCardPresentations.presentForChat(block.invocation.name, block.invocation.arguments, block.result)
        val display = childTaskNamedPresentation(cached, message.conversationId.value, block.invocation.name,
            block.invocation.arguments, block.result, childTaskNames)
        val finalExit = projection?.terminalExitCode?.takeIf { display.terminalWaiting }
        val finalDetail = finalExit?.let { "已确认最终退出 · 退出码：$it" }
        return WorkStepUi(
            id = block.invocation.id.value, name = display.title, detail = finalDetail ?: display.summary,
            state = if (finalExit != null) checkNotNull(projection).state
            else if (display.terminalReadSucceeded) WorkStepState.OK
            else if (display.terminalWaiting) WorkStepState.AWAITING_EXIT else receipt ?: when (confirmedError) {
                true -> WorkStepState.FAILED
                false -> WorkStepState.OK
                null -> if (message.status == RunStatus.RUNNING && block.result == null) WorkStepState.PENDING else WorkStepState.UNKNOWN
            },
            owner = WorkStepOwnerUi(message.conversationId.value, message.runId.value, message.id.value),
            toolName = block.invocation.name, category = display.category, sections = display.sections +
                listOfNotNull(finalDetail?.let { ToolDetailSectionUi("最终退出回执", it) }),
            executionTargetLabel = display.targetLabel,
            renderKey = toolRenderKey(message, block, occurrence),
            dedicatedKey = dedicatedKey, categoryDetails = display.details,
            hasBrowserScreenshot = display.hasBrowserScreenshot,
            hasScreenScreenshot = display.hasScreenScreenshot,
            operationGlyph = display.operationGlyph,
            // Never transfer a batch marker to an ambiguous repeated call or a result.
            batchPreparationNs = if (occurrence == 0 && block.result == null && message.status == RunStatus.RUNNING)
                projection?.batchPreparationNs else null,
            waitElapsedMillis = display.waitElapsedMillis,
            waitTargetMillis = display.waitTargetMillis,
            deliveryReceipt = projection?.restoredDelivery ?: if (block.invocation.name == app.daiyu.android.delivery.DELIVERY_TOOL &&
                (receipt == WorkStepState.OK || (receipt == null && confirmedError == false)))
                block.result?.takeIf { it.length <= 32768 } else null,
            awaitingDispatch = !(projection?.dispatched ?: (receipt != WorkStepState.NOT_EXECUTED &&
                (block.result != null || confirmedError != null || receipt == WorkStepState.OK || receipt == WorkStepState.FAILED))),
            // The read succeeded, not necessarily the sampled command. Keep its historical state in the details.
            activity = if (finalExit != null) checkNotNull(projection).activity
            else if (display.terminalReadSucceeded) ToolActivityUi.OUTPUT_READ
            else if (display.terminalWaiting) ToolActivityUi.AWAITING_EXIT else projection?.activity ?: ToolActivityUi.from(receipt ?: when (confirmedError) {
                true -> WorkStepState.FAILED
                false -> WorkStepState.OK
                null -> if (message.status == RunStatus.RUNNING && block.result == null) WorkStepState.PENDING else WorkStepState.UNKNOWN
            }),
        )
    }

    private fun displayText(message: RenderMessage, block: MessageBlock.Text): MessageContentUi.Text {
        val owner = if (message.role == Message.ASSISTANT_ROLE &&
            app.daiyu.android.media.ReplyImageCache.matches(block.itemId, block.text))
            MessageImageOwner(message.conversationId.value, message.id.value) else null
        return MessageContentUi.Text(block.itemId, block.text, app.daiyu.android.model.LegacySearchDisplay.window(block), owner)
    }

    private fun mapAssistant(message: RenderMessage, timestamp: String,
        confirmedToolError: (RenderMessage, MessageBlock.Tool) -> Boolean?,
        toolState: (RenderMessage, MessageBlock.Tool) -> WorkStepState?,
        dedicatedTool: (RenderMessage, MessageBlock.Tool) -> String?,
        activity: (RenderMessage, MessageBlock.Tool) -> ToolReceiptUi?,
        presentations: ToolPresentationCache?,
        childTaskNames: Map<ChildRunOwner, String>): ChatTurnUi.Assistant {
        // A single text block without reasoning cannot produce a workflow or mixed content.
        val onlyText = message.blocks.singleOrNull() as? MessageBlock.Text
        if (onlyText != null && message.reportedReasoning.isEmpty()) {
            val item = displayText(message, onlyText).withoutCitationMarkers(message.status == RunStatus.RUNNING)
            return ChatTurnUi.Assistant(id = message.id.value, timestamp = timestamp,
                finalText = item.text, finalContent = listOf(item), status = message.status, error = message.error)
        }
        val hasTools = message.blocks.any { it is MessageBlock.Tool }
        val hasWorkflow = hasTools || message.reportedReasoning.any { hasReportedReasoningText(it.text) || it.activeSinceNanos != null }
        val reasoning = reasoningAtBoundaries(message)
        val firstTool = message.blocks.indexOfFirst { it is MessageBlock.Tool }.takeIf { it >= 0 } ?: message.blocks.size
        val firstStep = minOf(firstTool, reasoning.keys.minOrNull() ?: message.blocks.size)
        // A text block between steps must retain its position even for ordinary (non-dedicated) tools.
        val lastStep = maxOf(message.blocks.indexOfLast { it is MessageBlock.Tool }, reasoning.keys.maxOrNull() ?: -1)
        val interleavedProse = (firstStep until lastStep.coerceAtMost(message.blocks.size)).any { index ->
            (message.blocks.getOrNull(index) as? MessageBlock.Text)?.text?.isNotBlank() == true
        }
        val leadingContent = if (hasWorkflow) message.blocks.take(firstStep).filterIsInstance<MessageBlock.Text>()
            .map { displayText(message, it)
                .withoutCitationMarkers(message.status == RunStatus.RUNNING) } else emptyList()
        // In the compact path, text between steps is only a separator. Publishing it as
        // pending answer text closes a live card at the next tool's display boundary.
        // A reasoning offset precedes the block at that index, so keep that block.
        val answerStart = when {
            !hasWorkflow -> 0
            interleavedProse -> firstStep
            else -> lastStep
        }
        val finalContent = message.blocks.drop(answerStart)
            .filterIsInstance<MessageBlock.Text>()
            .map { displayText(message, it)
                .withoutCitationMarkers(message.status == RunStatus.RUNNING) }
        val finalText = finalContent.singleOrNull()?.text ?: finalContent.joinToString("\n\n") { it.text }
        val segments = mutableListOf<WorkSegmentUi>()
        if (hasWorkflow) {
            // One list per group, owned only by this mapping until the turn is published.
            var currentSteps: MutableList<WorkStepUi>? = null
            for (index in 0..message.blocks.size) {
                if (index in reasoning) currentSteps = null
                reasoning[index].orEmpty().forEach { segments += WorkSegmentUi(reasoning = it) }
                val block = message.blocks.getOrNull(index) ?: continue
                when (block) {
                    is MessageBlock.Video, is MessageBlock.Image, is MessageBlock.Text -> Unit
                    is MessageBlock.Tool -> {
                        val step = workStep(message, block, confirmedToolError(message, block), toolState, dedicatedTool(message, block), activity(message, block), presentations,
                            message.toolOccurrence(block), childTaskNames)
                        val group = currentSteps ?: ArrayList<WorkStepUi>(1).also {
                            if (segments.isEmpty()) segments += WorkSegmentUi(steps = it)
                            else segments[segments.lastIndex] = segments.last().copy(steps = it)
                            currentSteps = it
                        }
                        group.add(step)
                    }
                }
            }
        }
        val running = message.status == RunStatus.RUNNING
        val steps = segments.flatMap { it.steps }
        val summary = when {
            running -> runningWorkSummary(segments)
            message.status == RunStatus.FAILED -> "流程失败"
            message.status == RunStatus.STOPPED -> "已停止"
            message.status == RunStatus.INTERRUPTED -> "已中断"
            else -> "已完成"
        }
        return ChatTurnUi.Assistant(
            id = message.id.value,
            timestamp = timestamp,
            workProcess = if (hasWorkflow) WorkProcessUi(segments, summary, running) else null,
            finalText = finalText,
            finalContent = finalContent,
            leadingContent = leadingContent,
            status = message.status,
            error = message.error,
            reportedReasoning = message.reportedReasoning,
            content = mixedContent(message, confirmedToolError, toolState, dedicatedTool, activity, integrateReasoning = hasWorkflow, presentations = presentations, childTaskNames = childTaskNames,
                interleavedProse = interleavedProse, mappedSteps = steps),
        )
    }

}

/** Both initial mapping and receipt handoff use the same activity priorities. */
internal fun runningWorkSummary(segments: List<WorkSegmentUi>): String {
    val activities = java.util.EnumSet.noneOf(ToolActivityUi::class.java)
    var lastPending: String? = null
    for (segment in segments) for (step in segment.steps) {
        if (step.state != WorkStepState.PENDING && !step.activity.inFlight) continue
        activities.add(step.displayActivity)
        lastPending = step.pendingProgressLabel ?: lastPending
    }
    return when {
        ToolActivityUi.STOPPING in activities -> ToolActivityUi.STOPPING.label
        ToolActivityUi.PAUSING in activities -> ToolActivityUi.PAUSING.label
        ToolActivityUi.PAUSED in activities -> ToolActivityUi.PAUSED.label
        ToolActivityUi.RUNNING in activities -> ToolActivityUi.RUNNING.label
        ToolActivityUi.WAITING in activities -> ToolActivityUi.WAITING.label
        ToolActivityUi.PREPARING in activities -> ToolActivityUi.PREPARING.label
        ToolActivityUi.QUEUED in activities -> ToolActivityUi.QUEUED.label
        else -> lastPending ?: if (segments.any { it.reasoning?.activeSinceNanos != null }) "思考中" else "进行中"
    }
}
