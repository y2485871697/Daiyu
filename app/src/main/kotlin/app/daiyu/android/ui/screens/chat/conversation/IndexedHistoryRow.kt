package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.daiyu.android.diagnostics.RuntimeDiagnostics
import app.daiyu.android.diagnostics.NavigationWork.Stage as NavigationStage
import app.daiyu.android.diagnostics.navigationDetail
import app.daiyu.android.diagnostics.ScrollDrawTiming
import app.daiyu.android.diagnostics.ScrollTextTiming
import app.daiyu.android.diagnostics.SidebarLandingWork
import app.daiyu.android.diagnostics.RuntimeDiagnostics.Code as HC
import app.daiyu.android.domain.RunStatus
import app.daiyu.android.timeline.ChatTimelineEntry

// An interrupted database reply can have dozens of static sections. It is not
// COMPLETED: only share offscreen geometry and lazy detail construction. A positive
// archive count requires a prepared row without reconnect parts or full semantics.
// Never promote this to a pin, a workflow handoff, a draw or an execution receipt.
internal fun ChatTurnUi.Assistant.staticInterruptedArchive(archiveTurns: Int, section: AssistantWorkflowContent): Boolean =
    archiveTurns > 0 && status == RunStatus.INTERRUPTED && !isStreaming && !stopRequested &&
        !cleanupUnconfirmed && !workflowPrefixSealed && section.pending.isEmpty() &&
        // A split section can lose the active tail's control projection. Check both.
        (workProcess == null || workProcess.inactiveForArchive()) && section.work?.inactiveForArchive() == true

private fun WorkProcessUi.inactiveForArchive() = !running &&
    (controlActivity == null || controlActivity == ToolActivityUi.INTERRUPTED)

// On a stopped/failed archive only an earlier, closed tool group can borrow its own
// measured size. Never defer the error/stop footer, an active or ambiguous step, a
// delivery, or a live thought. This grants no receipt and does not affect pinning.
internal fun ChatTurnUi.Assistant.staticArchivePrefix(section: AssistantWorkflowContent): Boolean {
    return !workflowPrefixSealed && (status == RunStatus.STOPPED || status == RunStatus.FAILED) &&
        closedArchiveTools(section)
}

// Sealing alone is not terminal: a live run can also own a sealed prefix. The
// caller additionally requires an indexed, prepared, multi-section/turn row,
// historical baseline and no playback. Do not infer any presentation receipts.
internal fun ChatTurnUi.Assistant.staticSealedArchive(section: AssistantWorkflowContent): Boolean =
    workflowPrefixSealed && status == RunStatus.COMPLETED && reconnectSource == null && error == null &&
        closedArchiveTools(section)

private fun ChatTurnUi.Assistant.closedArchiveTools(section: AssistantWorkflowContent): Boolean {
    if (cleanupUnconfirmed || stopRequested || isStreaming || workProcess?.running == true ||
        workProcess?.controlActivity != null || section.work?.running != false ||
        section.work.controlActivity != null || section.pending.isNotEmpty() || section.steps.isEmpty()) return false
    if (section.leading.any { it !is MessageContentUi.Text || it.replyImageOwner != null || it.markdownWindow != null } ||
        section.body.any { it !is MessageContentUi.Text || it.replyImageOwner != null || it.markdownWindow != null }) return false
    return section.steps.all { item ->
        item is MessageContentUi.Tool && with(item.step) {
            !awaitingDispatch && !awaitingExecutionTarget && dedicatedKey == null && deliveryReceipt == null &&
                waitStartedAtNanos == null && liveWaitElapsedMillis == null &&
                (state == WorkStepState.OK && (activity == ToolActivityUi.SUCCESS || activity == ToolActivityUi.OUTPUT_READ) ||
                    state == WorkStepState.FAILED && activity == ToolActivityUi.FAILED)
        }
    }
}

// The lazy item key belongs to the archive, not the individual message. Never pin a
// bundle of turns just because their combined height exceeds the viewport.
internal fun IndexedChatHistory.retainableReplyKey(index: Int): String? {
    if (turnSlice(index)) return null
    val reply = content(index)?.turns?.singleOrNull() as? ChatTurnUi.Assistant ?: return null
    if (reply.status != RunStatus.COMPLETED || reply.isStreaming || reply.stopRequested ||
        reply.workflowPrefixSealed) return null
    return slotKey(index)
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun IndexedHistoryRow(history: IndexedChatHistory, index: Int, actions: ChatScreenActions,
    imageLoader: MessageImageLoader?, toolContent: @Composable (WorkStepUi) -> Unit,
    request: ChatScrollRequest?, speechKey: String?, speechPreparingKey: String?, onComposed: ((String) -> Unit)?,
    turnExtras: @Composable (ReplySnapshotKey) -> Unit,
    replySegments: ReplySegments?, modifier: Modifier = Modifier, pages: ArchiveRenderPages? = null,
    landing: SidebarLandingWork.Detail? = null, trailingGap: Dp = ChatTurnSpacing, onTargetPlaced: (Long) -> Unit) {
    val dispatch = navigationDetail(NavigationStage.INDEXED_DISPATCH)
    // Revoke callbacks and media in the same composition, even when the turn
    // loop skips. This state must not follow a recycled slot to another row.
    val bindings = key(history, index) {
        rememberSectionDispatchers(actions, {}, { false }, toolContent)
    }
    val preparedLoader = remember(NavigationInput(imageLoader), NavigationInput(history.media)) {
        val source = imageLoader
        val previews = history.media
        if (source == null || previews == null) source else object : MessageImageLoader by source {
            override val keepPreparedPreviewOnUnavailable = true
            override fun cached(owner: app.daiyu.android.domain.MessageImageOwner,
                ref: app.daiyu.android.domain.MessageImageReference, maxEdge: Int) =
                source.cached(owner, ref, maxEdge) ?: previews.images[ref].takeIf { owner == ref.owner }
            override fun cachedVideo(owner: app.daiyu.android.media.video.MessageVideoOwner,
                ref: app.daiyu.android.media.video.MessageVideoReference, maxEdge: Int) =
                source.cachedVideo(owner, ref, maxEdge) ?: previews.videos[ref].takeIf { owner == ref.owner }
        }
    }
    bindings.bindImages(preparedLoader)
    val extras = rememberUpdatedState(turnExtras)
    dispatch?.finish()
    // Rebinding the covered page must update the controls immediately, but
    // doesn't by itself change the history request or placement. Keep those
    // in a skippable scope, not behind a second publication or a delayed effect.
    IndexedHistoryBody(history, index, bindings, request, speechKey, speechPreparingKey,
        onComposed, extras, replySegments, modifier, pages, landing, trailingGap, onTargetPlaced)
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun IndexedHistoryBody(history: IndexedChatHistory, index: Int, bindings: ReplySectionBindings,
    request: ChatScrollRequest?, speechKey: String?, speechPreparingKey: String?,
    onComposed: ((String) -> Unit)?, turnExtras: State<@Composable (ReplySnapshotKey) -> Unit>,
    replySegments: ReplySegments?, modifier: Modifier, pages: ArchiveRenderPages?,
    landing: SidebarLandingWork.Detail?, trailingGap: Dp, onTargetPlaced: (Long) -> Unit) {
    ChatPageHostProbe.sampleRebuild?.invoke("indexedBody")
    val rowWork = navigationDetail(NavigationStage.INDEXED_ROW)
    val content = checkNotNull(history.content(index))
    if (landing != null) {
        landing.row(content.turns.size)
        androidx.compose.runtime.DisposableEffect(landing, history, index) {
            landing.mounted()
            onDispose { }
        }
    }
    val details = remember(history, index) { ArchivedToolDetailLoader { key -> history.loadToolDetail(index, key) } }
    val markdown = history.markdown(index)
    val target = request?.targetIndex(content.turns) ?: -1
    if (request?.snapToTarget == true) LaunchedEffect(request.serial, target) {
        RuntimeDiagnostics.historySearchJump(if (target < 0) HC.HISTORY_HIT_ARCHIVE_SEGMENT_MISSING
            else HC.HISTORY_HIT_ARCHIVE_SEGMENT_FOUND, request.serial, target.toLong())
    }
    val requester = if (request != null && target >= 0) remember { BringIntoViewRequester() } else null
    // Probe once at the real lookup. Turning on tracing later must not re-probe
    // an existing row, turn an earlier miss into a hit or invent a timestamp.
    val timing = remember(history, index, pages) {
        if (pages != null && app.daiyu.android.diagnostics.ChatGeometryTrace.active) ArchiveRenderPages.LookupTiming() else null
    }
    val plan = remember(history, index, pages) {
        if (pages != null && timing != null) timing.measure(pages, index) else pages?.lookup(index)
    }
    val mount = remember(history, index, pages) {
        ScrollTextTiming.IndexedMount(content.turns.size, if (pages == null) null else plan != null, timing?.startNs)
    }
    val unplanned = if (plan == null) remember(history, index) {
        UnplannedArchiveRow.at(content, markdown, index)
    } else null
    val parts = plan?.parts ?: remember(history, index) {
        val events = content.timeline.filterIsInstance<ChatTimelineEntry.Reconnect>()
        if (events.isEmpty()) emptyMap() else reconnectPartsForTurns(content.turns, events)
    }
    val fallback = plan?.fallback ?: remember(history, index) {
        if (content.timeline.isEmpty()) emptyMap() else reconnectFallbackEntriesForTurns(
            content.turns, content.timeline, parts.values.flatMapTo(hashSetOf()) { it.placedIds })
    }
    if (request != null && requester != null) {
        LaunchedEffect(request.serial, target) {
            withFrameNanos { }
            requester.bringIntoView()
            onTargetPlaced(request.serial)
        }
    }
    IndexedHistoryTurns(NavigationInput(content), bindings, details, markdown, plan, unplanned, parts, fallback,
        mount, landing, target, requester, speechKey, speechPreparingKey, onComposed,
        turnExtras, replySegments, modifier, trailingGap)
    if (pages != null && timing != null) {
        LaunchedEffect(history, pages, index) {
            pages.reportMount(index, plan != null, timing, mount, markdown != null, replySegments != null, parts.size)
        }
    }
    // Flags describe the lookup, not the row identity or any delivery receipt.
    rowWork?.finish(if (plan == null) 0 else 1)
}

// A page cover changes input authority, not the archive publication. Subscribe
// to current actions only in actual consumers (user controls / reply footer).
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun IndexedHistoryTurns(
    publication: NavigationInput<IndexedChatHistory.Content>, bindings: ReplySectionBindings,
    details: ArchivedToolDetailLoader, markdown: PreparedHistoryMarkdown?, plan: ArchiveRenderPlan?,
    unplanned: UnplannedArchiveRow?, parts: Map<String, ReconnectParts>, fallback: Map<String, List<ChatTimelineEntry>>,
    mount: ScrollTextTiming.IndexedMount, landing: SidebarLandingWork.Detail?, target: Int,
    requester: BringIntoViewRequester?, speechKey: String?, speechPreparingKey: String?, onComposed: ((String) -> Unit)?,
    turnExtras: State<@Composable (ReplySnapshotKey) -> Unit>, replySegments: ReplySegments?, modifier: Modifier, trailingGap: Dp,
) {
    val work = navigationDetail(NavigationStage.INDEXED_TURNS)
    val timing = ScrollTextTiming.active?.draws
    val start = if (timing != null) System.nanoTime() else 0L
    ChatPageHostProbe.sampleRebuild?.invoke("indexedTurns")
    val content = publication.value
    Column(modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(ArchiveTurnSpacing)) {
        content.turns.forEachIndexed { ordinal, turn -> key(turn.listKey) {
            val anchored = Modifier.testTag("chat-turn:${turn.id}").then(
                if (ordinal == target && requester != null) Modifier.bringIntoViewRequester(requester) else Modifier)
            Column(anchored) {
                if (onComposed != null) SideEffect { onComposed(turn.listKey) }
                when (turn) {
                    is ChatTurnUi.User -> IndexedUserTurn(turn, bindings)
                    is ChatTurnUi.Assistant -> {
                        val scope = remember { WorkflowVisualScope(baseline = true) }
                        CompositionLocalProvider(LocalScrollTextOrigin provides remember(landing, mount) {
                            ScrollTextTiming.Origin(ScrollTextTiming.RowKind.INDEXED, System.nanoTime(), landing = landing, indexed = mount)
                        }, LocalWorkflowVisualScope provides scope, LocalReplyPlayback provides null, LocalArchivedToolDetail provides details,
                            LocalPreparedHistoryMarkdown provides markdown, LocalArchivePlan provides plan,
                            LocalUnplannedArchiveRow provides unplanned,
                            LocalGeneratedReplyKey provides turn.listKey,
                            LocalReplySegments provides replySegments,
                            LocalArchiveTurnCount provides (if (replySegments != null && markdown != null &&
                                parts[turn.listKey]?.parts.isNullOrEmpty()) content.turns.size else 0)) {
                            val snapshot = ReplySnapshotKey(turn)
                            BoundAssistantTurn(snapshot, NavigationInput(parts[turn.listKey] ?: noReconnectParts), bindings,
                                speaking = turn.matchesKey(speechKey.orEmpty()), preparing = turn.matchesKey(speechPreparingKey.orEmpty()))
                            if (hasDeliveries(turn)) IndexedTurnExtras(turnExtras, snapshot)
                        }
                    }
                }
                fallback[turn.listKey]?.let { entries ->
                    TurnTimelineNotices(entries, if (ordinal == content.turns.lastIndex) trailingGap else ArchiveTurnSpacing)
                }
            }
        } }
    }
    timing?.add(ScrollDrawTiming.Kind.INDEXED_TURNS, start, System.nanoTime())
    work?.finish()
}

@Composable
private fun IndexedUserTurn(turn: ChatTurnUi.User, bindings: ReplySectionBindings) {
    val images = if (turn.pending) bindings.images.value else bindings.images.forInlineMedia(turn.content)
    UserTurn(turn, bindings.current.value, images)
}

@Composable
private fun IndexedTurnExtras(extras: State<@Composable (ReplySnapshotKey) -> Unit>, snapshot: ReplySnapshotKey) {
    extras.value(snapshot)
}

private val noReconnectParts = ReconnectParts(emptyList(), emptySet())
