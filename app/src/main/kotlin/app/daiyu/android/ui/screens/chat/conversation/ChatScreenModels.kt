package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.diagnostics.ReplayFrameProbe
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.referentialEqualityPolicy
import app.daiyu.android.config.ConversationSwitchMode
import app.daiyu.android.domain.RunStatus

data class LocalSendFailure(val id: String, val details: String)

/** A publication is an immutable snapshot. Never walk tool payloads to compare cache keys.
 * A new list must expose its own rows, even if their content compares equal to the old rows. */
@androidx.compose.runtime.Stable
internal class TurnSnapshotKey(val turns: List<ChatTurnUi>) {
    override fun equals(other: Any?) = other is TurnSnapshotKey && turns === other.turns
    override fun hashCode() = System.identityHashCode(turns)
}

/** The order and assistant membership belong to the final displayed window, not to a
 * database slice. Only this small index is reusable across immutable publications. */
internal class ChatWindowRows(private val turns: List<ChatTurnUi>, previous: Basis? = null) {
    // This is the only part retained by the visit. It contains no row references.
    class Basis(val structure: Structure, val prefix: StreamingTurns.Stamp?)

    class Structure(turns: List<ChatTurnUi>) {
        private val assistant = BooleanArray(turns.size)
        val keys: List<String>
        val positions: Map<String, Int>

        init {
            val order = ArrayList<String>(turns.size)
            val replies = linkedMapOf<String, Int>()
            turns.forEachIndexed { index, turn ->
                order.add(turn.listKey)
                if (turn is ChatTurnUi.Assistant) {
                    assistant[index] = true
                    replies[turn.listKey] = index
                }
            }
            keys = order
            positions = replies
        }

        fun isAssistant(index: Int) = assistant[index]

        fun matches(turns: List<ChatTurnUi>, start: Int): Boolean {
            if (turns.size != keys.size) return false
            for (index in start until turns.size) {
                val turn = turns[index]
                if (keys[index] != turn.listKey || assistant[index] != (turn is ChatTurnUi.Assistant)) return false
            }
            return true
        }
    }

    private class Replies(private val positions: Map<String, Int>, private val read: (Int) -> ChatTurnUi.Assistant) :
        AbstractMap<String, ChatTurnUi.Assistant>() {
        override val keys get() = positions.keys
        override val size get() = positions.size
        override fun containsKey(key: String) = positions.containsKey(key)
        override fun get(key: String) = positions[key]?.let(read)
        // Bulk callers get a snapshot in source order. Key lookups never materialize it.
        override val entries get() = positions.mapValues { read(it.value) }.entries
    }

    // A shared stamp proves the *same immutable row objects*, including aliases.
    // Equal sizes/keys or two ordinary (unstamped) lists do not prove that.
    private val prefix = (turns as? StreamingTurns)?.stamp
    private val unchanged = if (prefix != null && previous?.prefix === prefix) prefix.size else 0
    val structure = previous?.structure?.takeIf { it.matches(turns, unchanged) } ?: Structure(turns)
    val basis = previous?.takeIf { it.structure === structure && it.prefix === prefix } ?: Basis(structure, prefix)
    val keys get() = structure.keys
    val assistants: Map<String, ChatTurnUi.Assistant> = Replies(structure.positions, ::reply)
    private fun reply(index: Int) = turns[index] as ChatTurnUi.Assistant
    fun forEachAssistant(from: Int = 0, visit: (ChatTurnUi.Assistant) -> Unit) {
        if (from == 0) {
            for (index in structure.positions.values) visit(reply(index))
            return
        }
        // Iterate the actual suffix, not positions.values.dropWhile(...). Keep
        // the same last-wins membership as the full assistant lookup.
        for (index in from until turns.size) {
            val turn = turns[index]
            if (turn is ChatTurnUi.Assistant && structure.positions[turn.listKey] == index) visit(turn)
        }
    }

    /** Lazy items, media and measured-key observers read only the cells they need.
     * A new structure always gets all its cells, even when it shares a prefix. Only
     * snapshot writes touch a reused cell, so abandoned compositions cannot advance it. */
    class Observed(private val structure: Structure) {
        private val slots = arrayOfNulls<MutableState<ChatTurnUi>>(structure.keys.size)
        val assistants: Map<String, ChatTurnUi.Assistant> = Replies(structure.positions) { get(it) as ChatTurnUi.Assistant }
        operator fun get(index: Int): ChatTurnUi = checkNotNull(slots[index]).value
        fun getOrNull(index: Int) = slots.getOrNull(index)?.value
        fun keyAt(index: Int) = structure.keys.getOrNull(index)

        fun publish(rows: ChatWindowRows): Observed {
            require(structure === rows.structure)
            val start = if (slots.firstOrNull() == null) 0 else rows.unchanged
            val tap = ReplayFrameProbe.sink
            if (start > 0) tap?.event(ReplayFrameProbe.Event.ROW_PREFIX)
            for (index in start until slots.size) {
                val row = rows.turns[index]
                val slot = slots[index]
                if (slot == null) {
                    tap?.event(ReplayFrameProbe.Event.ROW_NEW)
                    slots[index] = mutableStateOf(row, referentialEqualityPolicy()).also {
                        tap?.source(ReplayFrameProbe.Source.ROW, it)
                    }
                } else {
                    if (tap != null) {
                        tap.source(ReplayFrameProbe.Source.ROW, slot)
                        val same = androidx.compose.runtime.snapshots.Snapshot.withoutReadObservation { slot.value === row }
                        tap.event(if (same) ReplayFrameProbe.Event.ROW_SAME else ReplayFrameProbe.Event.ROW_REPLACED)
                    }
                    slot.value = row
                }
            }
            return this
        }
    }
}

/** Identity is only a cache key. Receipt gates still require exact content equality. */
@androidx.compose.runtime.Stable
internal class ReplySnapshotKey(val reply: ChatTurnUi.Assistant) {
    val id get() = reply.id
    val listKey get() = reply.listKey
    val segmentIndex get() = reply.segmentIndex
    val finalText get() = reply.finalText
    override fun equals(other: Any?) = other is ReplySnapshotKey && reply === other.reply
    override fun hashCode() = System.identityHashCode(reply)
}

/** Presentation-only state: timestamps are already formatted by the caller. */
data class ChatScreenState(
    val title: String,
    val balanceState: app.daiyu.android.balance.BalanceState? = null,
    val progressText: String? = null,
    val turns: List<ChatTurnUi> = emptyList(),
    val composer: ComposerUi = ComposerUi(),
    val conversationKey: String? = null,
    val scrollRequest: ChatScrollRequest? = null,
    val contentRevision: Long = 0L,
    val replyAdmissionRevision: Long? = null,
    val questionCardMode: ConversationSwitchMode = ConversationSwitchMode.ALL_OFF,
    val interactiveModeChangeEnabled: Boolean = true,
    val automaticCompression: Boolean? = null,
    val automaticCompressionPending: Boolean = false,
    val timeline: List<app.daiyu.android.timeline.ChatTimelineEntry> = emptyList(),
    val compressionActivity: app.daiyu.android.timeline.CompressionActivity? = null,
    val compressionActivities: List<app.daiyu.android.timeline.CompressionActivity> = emptyList(),
    val submissionPreview: ChatSubmissionPreview? = null,
    val acceptedMediaPreviews: List<ChatSubmissionPreview> = emptyList(),
    val userMessageEntrance: UserMessageEntrance? = null,
    val historyReady: Boolean = true,
    val indexedHistory: IndexedChatHistory? = null,
    val indexedPrefixSize: Int = 0,
    val localSendFailure: LocalSendFailure? = null,
    val screenControlMode: ConversationSwitchMode = ConversationSwitchMode.ON,
) {
    // This only permits the host to consume an existing ready signal. It cannot
    // grant readiness, shorten the history wait or move a bookmarked visit.
    internal fun canHandOffIndexedSidebar(): Boolean {
        if (!historyReady || indexedPrefixSize <= 0) return false
        val history = indexedHistory ?: return false
        val request = scrollRequest ?: return false
        if (history.preview || history.index.conversation.value != conversationKey ||
            !request.allowPendingProjection || !request.followBottom || !request.bottomAlignRecentWindow ||
            request.messageId != null || request.snapToTarget || request.viewportOffsetPx != null ||
            request.listKey != null || request.ownerMessageId != null || request.segmentIndex != null) return false
        val tail = turns.lastOrNull() as? ChatTurnUi.Assistant ?: return false
        return tail.status == RunStatus.COMPLETED && !tail.isStreaming && !tail.stopRequested &&
            !tail.cleanupUnconfirmed && tail.workProcess?.running != true && tail.reconnectSource == null && tail.error == null
    }
}

/** The host copies chrome state on each binding. Compare that state only within one
 * immutable rows publication: a fresh list must invalidate even if its contents are equal. */
internal class ChatPageSnapshotKey(val state: ChatScreenState) {
    override fun equals(other: Any?): Boolean {
        if (other !is ChatPageSnapshotKey) return false
        val start = ReplayFrameProbe.beginSample()
        val sameTurns = state.turns === other.state.turns
        val equal = sameTurns && state == other.state
        if (start != 0L) ReplayFrameProbe.finishSample(when {
            !sameTurns -> ReplayFrameProbe.Work.KEY_TURNS
            equal -> ReplayFrameProbe.Work.KEY_SAME
            else -> ReplayFrameProbe.Work.KEY_OTHER
        }, start)
        return equal
    }
    override fun hashCode() = System.identityHashCode(state.turns)
}

/** A sidebar request stays on the state after its one-shot landing. Evidence belongs to
 * one exact visit. The UI-thread draw only records a fact; it must not request a frame,
 * change readiness, or mutate the immutable publication held by a previous reader. */
internal class ChatPageLanding(private val owner: String, private val generation: Long, private val serial: Long) {
    var drawn = false
        private set
    fun confirm(request: Long?, consumed: Long?) {
        if (!drawn && request == serial && consumed == serial) {
            drawn = true
            ReplayFrameProbe.point(ReplayFrameProbe.Work.LANDING_DRAWN)
        }
    }
    fun matches(state: ChatScreenState, editor: Long) = drawn && owner == state.conversationKey &&
        generation == editor && state.scrollRequest?.serial == serial
}

@androidx.compose.runtime.Composable
internal fun rememberChatPageLanding(state: ChatScreenState, generation: Long, live: Boolean): ChatPageLanding? {
    val request = state.scrollRequest
    val owner = state.conversationKey
    if (!live || !state.historyReady || owner == null || request?.allowPendingProjection != true) return null
    return androidx.compose.runtime.remember(owner, generation, request.serial) {
        ReplayFrameProbe.point(ReplayFrameProbe.Work.LANDING_NEW)
        ChatPageLanding(owner, generation, request.serial)
    }
}

/** Only the live screen subscribes to this cell. An inactive, unconfirmed or
 * switchable page must still capture a frozen publication: the host also uses
 * content identity as proof that a ready sidebar candidate has not changed.
 * A stamp identifies the publisher, NOT equality of the published tail. */
@androidx.compose.runtime.Composable
internal fun rememberChatPagePublication(snapshot: ChatPageSnapshotKey, generation: Long,
    live: Boolean, landing: ChatPageLanding? = null,
): androidx.compose.runtime.State<ChatScreenState> {
    val current = androidx.compose.runtime.remember(snapshot) { snapshot.state }
    val stream = current.turns as? StreamingTurns
    val sidebar = current.scrollRequest?.allowPendingProjection == true
    val pending = sidebar && landing?.matches(current, generation) != true
    val stamp = if (live && stream != null && current.historyReady &&
        current.conversationKey == stream.runOwner.conversationId && !pending &&
        current.submissionPreview == null && current.acceptedMediaPreviews.isEmpty()) stream.stamp else null
    if (ReplayFrameProbe.sink != null) ReplayFrameProbe.point(when {
        pending -> ReplayFrameProbe.Work.PAGE_PENDING
        stamp == null -> ReplayFrameProbe.Work.PAGE_FROZEN
        sidebar -> ReplayFrameProbe.Work.PAGE_LANDED
        else -> ReplayFrameProbe.Work.PAGE_STREAM
    })
    // Disjoint slots: returning after a cover, an editor change or a different
    // publisher cannot write through a cell held by the outgoing visit.
    val cell = androidx.compose.runtime.remember(current.conversationKey, generation, landing, stamp ?: snapshot) {
        ReplayFrameProbe.point(ReplayFrameProbe.Work.PAGE_CELL_CREATED)
        ReplayFrameProbe.point(if (stamp == null) ReplayFrameProbe.Work.CELL_SNAPSHOT
            else ReplayFrameProbe.Work.CELL_STREAM)
        mutableStateOf(current, referentialEqualityPolicy())
    }
    // Same mutable snapshot as the readers; no post-apply delivery or equality
    // comparison of tool payloads. Even an equal fresh list reaches the screen.
    ReplayFrameProbe.sink?.source(ReplayFrameProbe.Source.PAGE_PUBLICATION, cell)
    cell.value = current
    return cell
}

/** A new serial consumes a host navigation request, never a model execution state. */
data class ChatScrollRequest(
    val serial: Long,
    val messageId: String? = null,
    val followBottom: Boolean = true,
    /** Exact occurrence of messageId. Null retains legacy first-message navigation. */
    val segmentIndex: Int? = null,
    /** Optional exact projected key; never substitute a database owner id for messageId. */
    val listKey: String? = null,
    val ownerMessageId: String? = null,
    /** A normal sidebar handoff may show its own layout while Markdown catches up. */
    val allowPendingProjection: Boolean = false,
    /** A search sheet hands off to the destination, not a scroll through intervening rows. */
    val snapToTarget: Boolean = false,
    /** Process-local diagnostics only; not a message or conversation identifier. */
    val historyTrace: Long = -1,
    /** Passive restore of a measured list slot, not a search/highlight request. */
    val viewportOffsetPx: Int? = null,
    /** Keep partial history bottom-aligned through archive loading on initial mount or sidebar entry. */
    val bottomAlignRecentWindow: Boolean = false,
)

/** A missing exact target stays pending; it must never fall back to the owner's first segment. */
internal fun ChatScrollRequest.targetIndex(turns: List<ChatTurnUi>): Int = when {
    listKey != null -> turns.indexOfFirst { it.listKey == listKey || it is ChatTurnUi.Assistant && listKey in it.sourceListKeys }
    messageId != null -> turns.indexOfFirst {
        (ownerMessageId == null || it.ownerMessageId == ownerMessageId) && it.id == messageId && (segmentIndex == null || it.segmentIndex == segmentIndex ||
            it is ChatTurnUi.Assistant && segmentIndex in it.sourceSegmentIndices)
    }
    else -> -1
}

sealed interface ChatTurnUi {
    val id: String
    val timestamp: String
    /** Separate from the action/message id: an owner may have several history segments. */
    val listKey: String get() = id
    /** Database window identity only; actions and navigation still use id. */
    val ownerMessageId: String get() = id
    val segmentIndex: Int get() = 0
    fun matchesKey(key: String): Boolean = listKey == key || id == key ||
        this is Assistant && key in sourceListKeys

    data class User(
        override val id: String,
        val text: String,
        override val timestamp: String = "",
        val content: List<MessageContentUi> = emptyList(),
        override val listKey: String = id,
        override val ownerMessageId: String = id,
        override val segmentIndex: Int = 0,
        val pending: Boolean = false,
        val editMedia: ChatEditPreviewMedia? = null,
        val attachmentLabel: String? = null,
        val draftMedia: List<ChatDraftMediaTile> = emptyList(),
        val status: RunStatus = RunStatus.COMPLETED,
    ) : ChatTurnUi

    data class Assistant(
        override val id: String,
        override val timestamp: String = "",
        val workProcess: WorkProcessUi? = null,
        val finalText: String = "",
        val status: RunStatus = RunStatus.COMPLETED,
        val error: String? = null,
        val content: List<MessageContentUi> = emptyList(),
        override val listKey: String = id,
        override val ownerMessageId: String = id,
        override val segmentIndex: Int = 0,
        val reportedReasoning: List<app.daiyu.android.domain.ReportedReasoning> = emptyList(),
        val assistantIdentity: app.daiyu.android.assistants.AssistantReplyIdentity? = null,
        val isStreaming: Boolean = false,
        val stopRequested: Boolean = false,
        /** Exact presentation aliases; persisted/action segment identities are unchanged. */
        val sourceListKeys: List<String> = emptyList(),
        val sourceSegmentIndices: List<Int> = emptyList(),
        val finalContent: List<MessageContentUi.Text> = emptyList(),
        /** Ordered source projection used only for positioned reconnect dividers. */
        val reconnectSource: ReconnectSourceUi? = null,
        val leadingContent: List<MessageContentUi.Text> = emptyList(),
        /** A split run has one live tail; the sealed prefix is static history. */
        val workflowPrefixSealed: Boolean = false,
        val cleanupUnconfirmed: Boolean = false,
    ) : ChatTurnUi {
        /** Reply actions address the final source, never the stable group identity. */
        val actionKey: String get() = sourceListKeys.lastOrNull() ?: listKey
        val reasoningStopped: Boolean get() = stopRequested || status == RunStatus.STOPPED
    }
}

data class WorkProcessUi(
    val segments: List<WorkSegmentUi>,
    val summary: String,
    val running: Boolean = false,
    val controlActivity: ToolActivityUi? = null,
) {
    val title: String get() = "工作流程"
    // Reasoning and narration remain visible but never advance the tool-step counter.
    val completedStepCount: Int get() = segments.sumOf { segment ->
        segment.steps.count { step ->
            when (step.state) {
                WorkStepState.OK, WorkStepState.FAILED, WorkStepState.NOT_EXECUTED -> true
                WorkStepState.UNKNOWN -> step.activity == ToolActivityUi.UNKNOWN ||
                    step.activity == ToolActivityUi.STOPPED || step.activity == ToolActivityUi.INTERRUPTED
                WorkStepState.PENDING, WorkStepState.AWAITING_EXIT -> false
            }
        }
    }
    val failedStepCount: Int get() = segments.sumOf { segment ->
        segment.steps.count { it.state == WorkStepState.FAILED }
    }
    val unconfirmedStepCount: Int get() = segments.sumOf { segment ->
        segment.steps.count { it.state == WorkStepState.UNKNOWN && !(running && it.activity.inFlight) }
    }
    val progressSummary: String get() = buildList {
        add("已完成${completedStepCount}步")
        val status = controlActivity?.label?.takeIf { it.isNotBlank() }
            ?: summary.takeIf { it.isNotBlank() && (!running || (it != "进行中" && it != "已完成")) }
            ?: if (running) segments.asReversed().asSequence().flatMap { it.steps.asReversed().asSequence() }
                .firstNotNullOfOrNull { it.pendingProgressLabel } ?: "进行中" else null
        if (status != null && (running || status != "已完成")) add(status)
    }.joinToString(" · ")
}

data class WorkSegmentUi(
    val narration: String? = null,
    val steps: List<WorkStepUi> = emptyList(),
    val reasoning: app.daiyu.android.domain.ReportedReasoning? = null,
    val narrationId: String? = null,
    val narrationWindow: app.daiyu.android.MarkdownSourceWindow? = null,
    val reasoningWindow: app.daiyu.android.MarkdownSourceWindow? = null,
)

data class WorkStepOwnerUi(val conversationId: String, val runId: String, val messageId: String)
data class ToolDetailSectionUi(val title: String, val text: String)

data class WorkStepUi(
    val id: String,
    val name: String,
    val detail: String,
    val state: WorkStepState = WorkStepState.PENDING,
    val owner: WorkStepOwnerUi? = null,
    val toolName: String = name,
    val category: String = "generic",
    val sections: List<ToolDetailSectionUi> = emptyList(),
    /** Host-validated dedicated projection; never grants execution permission. */
    val dedicatedKey: String? = null,
    val hasBrowserScreenshot: Boolean = false,
    val hasScreenScreenshot: Boolean = false,
    val categoryDetails: ToolCategoryDetailsUi? = null,
    val activity: ToolActivityUi = ToolActivityUi.from(state),
    val operationGlyph: String = "generic",
    val executionTargetLabel: String? = null,
    /** Stable per-render occurrence key; invocation ids may repeat in restored history. */
    val renderKey: String = id,
    val awaitingExecutionTarget: Boolean = false,
    val awaitingDispatch: Boolean = false,
    val waitStartedAtNanos: Long? = null,
    val waitElapsedMillis: Long? = null,
    val liveWaitElapsedMillis: Long? = null,
    val waitTargetMillis: Long? = null,
    val deliveryReceipt: String? = null,
    val batchPreparationNs: Long? = null,
) {
    // Decode once per immutable step, not on every frame or every new reply tail.
    // UNKNOWN is only populated with a receipt by the validated restore projection.
    internal val deliveredFiles = if (deliveryReceipt != null && owner != null &&
        toolName == app.daiyu.android.delivery.DELIVERY_TOOL &&
        (state == WorkStepState.OK || state == WorkStepState.UNKNOWN))
        app.daiyu.android.delivery.DeliveryFiles.decode(deliveryReceipt) else emptyList()

    val displayActivity: ToolActivityUi get() =
        if (awaitingExecutionTarget && activity == ToolActivityUi.RUNNING) ToolActivityUi.PREPARING else activity
    internal val pendingProgressLabel: String? get() = when {
        state != WorkStepState.PENDING -> null
        activity == ToolActivityUi.PENDING -> if (awaitingDispatch) "待派发" else "准备中"
        else -> displayActivity.label
    }
    val isVisibleInWorkflow: Boolean get() =
        // A refused launch has a final outcome to display, not permission to launch.
        (toolName == "launch_app" && state == WorkStepState.NOT_EXECUTED) ||
        // A validated historical question can be read even with no confirmed dispatch receipt.
        (toolName == app.daiyu.android.domain.question.ASK_USER_TOOL_NAME && dedicatedKey != null &&
            state == WorkStepState.UNKNOWN) ||
            (toolName == app.daiyu.android.integration.tools.WaitSecondsTool.NAME &&
                state != WorkStepState.NOT_EXECUTED && (waitStartedAtNanos != null || liveWaitElapsedMillis != null)) ||
            (!awaitingDispatch && (category !in setOf("terminal", "background_job") ||
                !executionTargetLabel.isNullOrBlank() || state == WorkStepState.UNKNOWN))
    val toolCallId: String get() = id
}

enum class WorkStepState { PENDING, AWAITING_EXIT, OK, FAILED, UNKNOWN, NOT_EXECUTED }
enum class ComposerPhase { IDLE, RUNNING, PAUSED }

/** Null means no controllable owner. PAUSED is a UI projection of pauseRequested, never RunStatus. */
internal fun composerPhaseForRun(pauseRequested: Boolean?): ComposerPhase = when (pauseRequested) {
    null -> ComposerPhase.IDLE
    true -> ComposerPhase.PAUSED
    false -> ComposerPhase.RUNNING
}

data class QueuedMessageUi(val id: String, val text: String, val attachments: List<String> = emptyList(),
    val status: String? = null, val cancellable: Boolean = true)

data class ComposerUi(
    val text: String = "",
    val selectionStart: Int = text.length,
    val selectionEnd: Int = text.length,
    val phase: ComposerPhase = ComposerPhase.IDLE,
    val modelLabel: String = "模型",
    val reasoningLabel: String = "默认",
    val gptSpeedMode: app.daiyu.android.model.GptSpeedMode? = null,
    val gptSpeedEnabled: Boolean = false,
    val assistantLabel: String = "助手",
    val contextFraction: Float? = null,
    val contextLabel: String = "上下文",
    val contextUsageText: String? = null,
    val contextTokensText: String? = null,
    val listening: Boolean = false,
    val dictationPreview: Boolean = false,
    val enabled: Boolean = true,
    val controlOwnerKey: String? = null,
    val mainContextCompressing: Boolean = false,
    val supplementAvailable: Boolean = false,
    val supplementPending: Boolean = false,
    val queuedMessages: List<QueuedMessageUi> = emptyList(),
    /** Ready owned images only; never file/folder/path strings or video approval. Idle only. */
    val imageSendAvailable: Boolean = false,
    val editingMessageCanSubmit: Boolean = false,
    val editingMessageBlocked: Boolean = false,
    /** A fenced/importing image draft must not silently fall through to text send. Editing is separate. */
    val imageSendBlocked: Boolean = false,
    val videoSendAvailable: Boolean = false,
    val videoSendBlocked: Boolean = false,
    /** Actual runtime evidence, independent of pause-request/control-button projection. */
    val executionPhase: app.daiyu.android.domain.runtime.ExecutionPhase? = null,
    val editorGeneration: Long = 0,
    val draftRevision: Long = 0,
    val draftOwnerKey: String? = null,
    val voiceMode: ChatMenuAction = ChatMenuAction.VOICE_INPUT,
    val voiceModes: Set<ChatMenuAction> = setOf(ChatMenuAction.VOICE_INPUT, ChatMenuAction.VOICE_CHAT, ChatMenuAction.VOICE_DOUBAO),
    /** Keep colors steady during the owned speed write; enabled still gates every operation. */
    val gptSpeedSaving: Boolean = false,
    val toolsAvailableDuringSend: Boolean = false,
    val drawerKeepsComposerAppearance: Boolean = false,
    val preparingSendKey: String? = null,
    val pendingSendPaused: Boolean? = null,
    val regenerationPreparingKey: String? = null,
    val regenerationPausing: Boolean = false,
    val waitingForPresentation: Boolean = false,
    /** Display-only submission ownership; does not grant cancellation or run control. */
    val mediaSubmissionKey: String? = null,
    val presentationOnly: Boolean = false,
    val mainOutputRate: (() -> String)? = null,
    val stAccount: StComposerAccount? = null,
)

internal val ComposerUi.sendsDirectly: Boolean get() = phase == ComposerPhase.IDLE || presentationOnly

internal fun ComposerUi.textActionEnabled(): Boolean = enabled && preparingSendKey == null && mediaSubmissionKey == null && !editingMessageBlocked && !imageSendBlocked && !videoSendBlocked && !supplementPending && !dictationPreview && when {
    sendsDirectly -> !mainContextCompressing && (text.isNotBlank() || editingMessageCanSubmit || imageSendAvailable || videoSendAvailable)
    else -> (text.isNotBlank() || imageSendAvailable || videoSendAvailable) && supplementAvailable
}
