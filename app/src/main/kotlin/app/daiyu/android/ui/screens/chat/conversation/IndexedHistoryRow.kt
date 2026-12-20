package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import app.daiyu.android.diagnostics.RuntimeDiagnostics
import app.daiyu.android.diagnostics.ScrollTextTiming
import app.daiyu.android.diagnostics.RuntimeDiagnostics.Code as HC
import app.daiyu.android.domain.RunStatus
import app.daiyu.android.timeline.ChatTimelineEntry

internal val LocalArchiveSourceOnly = staticCompositionLocalOf { false }

// The lazy item key belongs to the archive, not the individual message. Never pin a
// bundle of turns just because their combined height exceeds the viewport.
internal fun IndexedChatHistory.retainableReplyKey(index: Int): String? {
    val reply = content(index)?.turns?.singleOrNull() as? ChatTurnUi.Assistant ?: return null
    if (reply.status != RunStatus.COMPLETED || reply.isStreaming || reply.stopRequested ||
        reply.workflowPrefixSealed) return null
    return this.index.rows[index].key
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun IndexedHistoryRow(history: IndexedChatHistory, index: Int, actions: ChatScreenActions,
    imageLoader: MessageImageLoader?, toolContent: @Composable (WorkStepUi) -> Unit,
    request: ChatScrollRequest?, speechKey: String?, speechPreparingKey: String?, onComposed: ((String) -> Unit)?,
    turnExtras: @Composable (ReplySnapshotKey) -> Unit,
    replySegments: ReplySegments?, modifier: Modifier = Modifier, onTargetPlaced: (Long) -> Unit) {
    val failed = remember(history, index) { mutableStateOf(false) }
    val attempt = remember(history, index) { mutableStateOf(0) }
    if (history.needsRow(index)) {
        val active = LocalChatPresentationActive.current && app.daiyu.android.ui.navigation.LocalPageContentActive.current
        DisposableEffect(history, index) {
            history.pin(index)
            onDispose { history.unpin(index) }
        }
        LaunchedEffect(history, index, active, attempt.value) {
            if (active) try {
                history.demand(index)
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) { failed.value = true } // ordinary per-part parser can still run
        }
    }
    val document = history.markdown(index)
    val content = history.content(index)
    if (content == null) {
        // Not a painted message. No placement, copy action or bookmark receipt
        // before loading the exact indexed row. Failed reads can be retried.
        val role = if (history.index.rows[index].role == app.daiyu.android.domain.Message.USER_ROLE) "我" else "助手"
        Text(if (failed.value) "$role · 读取失败，点按重试" else "$role · 正在读取历史消息…",
            modifier.fillMaxWidth().clickable(enabled = failed.value) {
                failed.value = false; attempt.value++
            }.padding(vertical = 20.dp), style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        return
    }
    val details = remember(history, index) { ArchivedToolDetailLoader { key -> history.loadToolDetail(index, key) } }
    val preparedLoader = remember(imageLoader, history.media) {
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
    val archived = actions
    val target = request?.targetIndex(content.turns) ?: -1
    if (request?.snapToTarget == true) LaunchedEffect(request.serial, target) {
        RuntimeDiagnostics.historySearchJump(if (target < 0) HC.HISTORY_HIT_ARCHIVE_SEGMENT_MISSING
            else HC.HISTORY_HIT_ARCHIVE_SEGMENT_FOUND, request.serial, target.toLong())
    }
    val requester = remember { BringIntoViewRequester() }
    val reconnects = remember(content) { content.timeline.filterIsInstance<ChatTimelineEntry.Reconnect>() }
    val parts = remember(content) { reconnectPartsForTurns(content.turns, reconnects) }
    val fallback = remember(content, parts) {
        reconnectFallbackEntriesForTurns(content.turns, content.timeline, parts.values.flatMapTo(hashSetOf()) { it.placedIds })
    }
    val positioned = history.ready(index) || failed.value
    LaunchedEffect(request?.serial, target, positioned) {
        if (positioned && request != null && target >= 0) {
            withFrameNanos { }
            requester.bringIntoView()
            onTargetPlaced(request.serial)
        }
    }
    Column(modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        content.turns.forEachIndexed { ordinal, turn -> key(turn.listKey) {
            val anchored = Modifier.testTag("chat-turn:${turn.id}").then(
                if (ordinal == target) Modifier.bringIntoViewRequester(requester) else Modifier)
            Column(anchored) {
                if (onComposed != null) SideEffect { onComposed(turn.listKey) }
                when (turn) {
                    is ChatTurnUi.User -> UserTurn(turn, archived, preparedLoader)
                    is ChatTurnUi.Assistant -> {
                        val scope = remember { WorkflowVisualScope(baseline = true) }
                        CompositionLocalProvider(LocalScrollTextOrigin provides remember {
                            ScrollTextTiming.Origin(ScrollTextTiming.RowKind.INDEXED, System.nanoTime())
                        }, LocalWorkflowVisualScope provides scope, LocalReplyPlayback provides null, LocalArchivedToolDetail provides details,
                            LocalPreparedHistoryMarkdown provides document,
                            // mapArchivedDisplay seals terminal archive rows too; a seal is not live playback.
                            LocalArchiveSourceOnly provides (!positioned && turn.status == RunStatus.COMPLETED &&
                                !turn.isStreaming && !turn.stopRequested),
                            LocalReplySegments provides replySegments,
                            LocalArchiveTurnCount provides (if (replySegments != null && document != null &&
                                parts[turn.listKey]?.parts.isNullOrEmpty()) content.turns.size else 0)) {
                            ReconnectedAssistantTurn(turn, parts[turn.listKey] ?: ReconnectParts(emptyList(), emptySet()),
                                archived, preparedLoader, toolContent = toolContent, speaking = turn.matchesKey(speechKey.orEmpty()),
                                preparing = turn.matchesKey(speechPreparingKey.orEmpty()))
                            if (hasDeliveries(turn)) turnExtras(ReplySnapshotKey(turn))
                        }
                    }
                }
                fallback[turn.listKey].orEmpty().forEach { entry -> key(entry.id) { ChatTimelineDivider(entry) } }
            }
        } }
    }
}
