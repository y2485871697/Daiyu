package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import app.daiyu.android.timeline.ChatTimelineEntry

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun IndexedHistoryRow(history: IndexedChatHistory, index: Int, actions: ChatScreenActions,
    imageLoader: MessageImageLoader?, toolContent: @Composable (WorkStepUi) -> Unit,
    request: ChatScrollRequest?, speechKey: String?, speechPreparingKey: String?, onComposed: ((String) -> Unit)?,
    onTargetPlaced: (Long) -> Unit) = BoxWithConstraints {
    val row = history.index.rows[index]
    val content = history.content(index)
    val density = LocalDensity.current
    val failed = history.failed(index)
    val measurementKey = Triple(constraints.maxWidth, density.density, density.fontScale)
    if (content == null) {
        Box(Modifier.fillMaxWidth().height(history.height(index, measurementKey)?.let { with(density) { it.toDp() } }
            ?: if (row.role == "user") 72.dp else 120.dp)
            .background(conversationColors().soft, RoundedCornerShape(12.dp)).testTag("indexed-history-slot")) {
            if (failed) ConversationTextButton("历史消息读取失败，重试", onClick = { history.retry(index) })
        }
        return@BoxWithConstraints
    }
    val archived = actions
    val target = request?.targetIndex(content.turns) ?: -1
    val requester = remember { BringIntoViewRequester() }
    val reconnects = remember(content) { content.timeline.filterIsInstance<ChatTimelineEntry.Reconnect>() }
    val parts = remember(content) { reconnectPartsForTurns(content.turns, reconnects) }
    val fallback = remember(content, parts) {
        reconnectFallbackEntriesForTurns(content.turns, content.timeline, parts.values.flatMapTo(hashSetOf()) { it.placedIds })
    }
    LaunchedEffect(request?.serial, target) {
        if (request != null && target >= 0) {
            withFrameNanos { }
            requester.bringIntoView()
            onTargetPlaced(request.serial)
        }
    }
    Column(Modifier.fillMaxWidth().onSizeChanged { history.recordHeight(index, measurementKey, it.height) },
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        content.turns.forEachIndexed { ordinal, turn -> key(turn.listKey) {
            val anchored = Modifier.testTag("chat-turn:${turn.id}").then(
                if (ordinal == target) Modifier.bringIntoViewRequester(requester) else Modifier)
            Column(anchored) {
                if (onComposed != null) SideEffect { onComposed(turn.listKey) }
                when (turn) {
                    is ChatTurnUi.User -> UserTurn(turn, archived, imageLoader)
                    is ChatTurnUi.Assistant -> {
                        val scope = remember { WorkflowVisualScope(baseline = true) }
                        CompositionLocalProvider(LocalWorkflowVisualScope provides scope, LocalReplyPlayback provides null) {
                            ReconnectedAssistantTurn(turn, parts[turn.listKey] ?: ReconnectParts(emptyList(), emptySet()),
                                archived, imageLoader, toolContent = toolContent, speaking = turn.matchesKey(speechKey.orEmpty()),
                                preparing = turn.matchesKey(speechPreparingKey.orEmpty()))
                        }
                    }
                }
                fallback[turn.listKey].orEmpty().forEach { entry -> key(entry.id) { ChatTimelineDivider(entry) } }
            }
        } }
    }
}
