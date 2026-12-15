package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.dp
import app.daiyu.android.diagnostics.ScrollDrawTiming
import app.daiyu.android.diagnostics.ScrollTextTiming
import app.daiyu.android.domain.RunStatus

/** Keep one reply/action owner while the display alone is divided at accepted content. */
// Forward before Compose can compare an entire reply at the restart boundary.
@androidx.compose.runtime.NonRestartableComposable
@Composable
internal fun ReconnectedAssistantTurn(
    turn: ChatTurnUi.Assistant,
    parts: ReconnectParts,
    actions: ChatScreenActions,
    imageLoader: MessageImageLoader? = null,
    dedicatedTool: @Composable (WorkStepUi) -> Boolean = { false },
    toolContent: @Composable (WorkStepUi) -> Unit = {},
    speaking: Boolean = false,
    revealResetEpoch: Long = 0L,
    onVisibleAdvance: () -> Unit = {},
    onRevealSettled: (Boolean) -> Unit = {},
    onContentDisplayed: (Boolean) -> Unit = {},
    onContentReady: (Boolean) -> Unit = {},
    onResumeSectionsLaidOut: (Boolean) -> Unit = {},
    preparing: Boolean = false,
    onTerminalDrawn: (Boolean) -> Unit = {},
) = ReconnectedAssistantTurnContent(
    ReplySnapshotKey(turn), parts, actions, imageLoader, dedicatedTool,
    toolContent, speaking, revealResetEpoch, onVisibleAdvance, onRevealSettled,
    onContentDisplayed, onContentReady, onResumeSectionsLaidOut, preparing, onTerminalDrawn,
)

@Composable
private fun ReconnectedAssistantTurnContent(
    snapshot: ReplySnapshotKey,
    parts: ReconnectParts,
    actions: ChatScreenActions,
    imageLoader: MessageImageLoader?,
    dedicatedTool: @Composable (WorkStepUi) -> Boolean,
    toolContent: @Composable (WorkStepUi) -> Unit,
    speaking: Boolean,
    revealResetEpoch: Long,
    onVisibleAdvance: () -> Unit,
    onRevealSettled: (Boolean) -> Unit,
    onContentDisplayed: (Boolean) -> Unit,
    onContentReady: (Boolean) -> Unit,
    onResumeSectionsLaidOut: (Boolean) -> Unit,
    preparing: Boolean,
    onTerminalDrawn: (Boolean) -> Unit,
) {
    val turn = snapshot.reply
    val timing = ScrollTextTiming.active?.draws
    val start = if (timing != null) System.nanoTime() else 0L
    if (parts.parts.isEmpty()) {
        AssistantTurn(turn, actions, imageLoader, dedicatedTool, toolContent, speaking, revealResetEpoch,
            onVisibleAdvance, onRevealSettled, onContentDisplayed, onContentReady = onContentReady,
            onResumeSectionsLaidOut = onResumeSectionsLaidOut,
            preparing = preparing, onTerminalDrawn = onTerminalDrawn)
        timing?.add(ScrollDrawTiming.Kind.PLAIN_COMPOSE, start, System.nanoTime())
        return
    }
    val ready = remember(turn.listKey) { mutableStateMapOf<String, ReconnectPart>() }
    val displayed = remember(turn.listKey) { mutableStateMapOf<String, ReconnectPart>() }
    val settled = remember(turn.listKey) { mutableStateMapOf<String, ReconnectPart>() }
    val terminalDrawn = remember(turn.listKey) { mutableStateMapOf<String, ReconnectPart>() }
    val resumeSections = remember(turn.listKey) { mutableStateMapOf<String, ReconnectPart>() }
    // Read the snapshot receipts in composition, not in the post-apply callback.
    val allReady = parts.parts.all { ready[it.turn.listKey] == it }
    val allDisplayed = parts.parts.all { displayed[it.turn.listKey] == it }
    val allSettled = parts.parts.all { settled[it.turn.listKey] == it }
    val allDrawn = turn.status == RunStatus.COMPLETED && parts.parts.all { terminalDrawn[it.turn.listKey] == it }
    val allResumeSectionsLaidOut = parts.parts.all { resumeSections[it.turn.listKey] == it }
    SideEffect {
        onContentReady(allReady)
        onContentDisplayed(allDisplayed)
        onRevealSettled(allSettled)
        onTerminalDrawn(allDrawn)
        onResumeSectionsLaidOut(allResumeSectionsLaidOut)
    }
    val actionsReady = turn.status != RunStatus.RUNNING && !turn.stopRequested && (
        turn.status == RunStatus.STOPPED ||
            turn.status == RunStatus.COMPLETED && LocalReplyPlayback.current?.control?.stopped == true ||
            allReady && allSettled)
    val identityIndex = parts.parts.indexOfFirst { it.turn.hasVisibleResponse() }.coerceAtLeast(0)
    val liveScope = LocalWorkflowVisualScope.current
    val traceOwner = remember(turn.listKey) { app.daiyu.android.diagnostics.ChatGeometryTrace.newId() }
    val coordinates = remember(turn.listKey) { arrayOfNulls<LayoutCoordinates>(1) }
    ReconnectColumn(Modifier.onGloballyPositioned { coordinates[0] = it }.drawWithContent {
        drawContent()
        if (app.daiyu.android.diagnostics.ChatGeometryTrace.active)
            app.daiyu.android.diagnostics.ChatGeometryTrace.record("reconnect_parts_draw",
                "owner" to traceOwner, "parts" to parts.parts.size, "cuts" to parts.placedIds.size,
                "running" to (turn.status == RunStatus.RUNNING), "stopped" to (turn.status == RunStatus.STOPPED),
                "source_units" to turn.reconnectSource?.content?.sumOf { item -> when (item) {
                    is MessageContentUi.Text -> item.text.length.toLong()
                    is MessageContentUi.Reasoning -> item.reported.text.length.toLong()
                    else -> 1L
                } }, "top_px" to coordinates[0]?.takeIf { it.isAttached }?.positionInWindow()?.y,
                "height_px" to size.height)
    }) {
        parts.parts.forEachIndexed { index, part -> key(part.turn.listKey) {
            // A reconnect changes the display key, not the presentation age of accepted content.
            val partScope = if (part.after.isNotEmpty()) remember { WorkflowVisualScope(baseline = true) } else liveScope
            CompositionLocalProvider(LocalWorkflowVisualScope provides partScope, LocalReasoningSourceWindows provides
                part.turn.content.filterIsInstance<MessageContentUi.Reasoning>().mapNotNull { item ->
                    item.markdownWindow?.let { item.reported.itemId to it }
                }.toMap()) {
                AssistantTurn(part.turn, actions, imageLoader, dedicatedTool, toolContent, speaking,
                    revealResetEpoch, onVisibleAdvance,
                    onRevealSettled = { if (it) settled[part.turn.listKey] = part else settled.remove(part.turn.listKey) },
                    onContentDisplayed = { if (it) displayed[part.turn.listKey] = part else displayed.remove(part.turn.listKey) },
                    onContentReady = { if (it) ready[part.turn.listKey] = part else ready.remove(part.turn.listKey) },
                    onResumeSectionsLaidOut = { if (it) resumeSections[part.turn.listKey] = part else resumeSections.remove(part.turn.listKey) },
                    showIdentity = index == identityIndex, showActions = index == parts.parts.lastIndex && actionsReady, actionTurn = turn,
                    actionSlotOwner = index == parts.parts.lastIndex,
                    workflowContent = part.workflow, preparing = preparing,
                    onTerminalDrawn = { if (it) terminalDrawn[part.turn.listKey] = part else terminalDrawn.remove(part.turn.listKey) })
            }
            part.after.forEach { entry -> key(entry.id) { ChatTimelineDivider(entry) } }
        } }
    }
    timing?.add(ScrollDrawTiming.Kind.RECONNECT_COMPOSE, start, System.nanoTime())
}

/** Keep invisible parts composed for reply receipts without reserving a gap for them. */
@Composable
private fun ReconnectColumn(modifier: Modifier, content: @Composable () -> Unit) {
    Layout(content = content, modifier = modifier) { children, constraints ->
        val timing = ScrollTextTiming.active?.draws
        val start = if (timing != null) System.nanoTime() else 0L
        val spacing = 10.dp.roundToPx()
        val positions = IntArray(children.size)
        var width = 0
        var height = 0
        val placeables = children.mapIndexed { index, child ->
            val remaining = (constraints.maxHeight - height).coerceAtLeast(0)
            val gap = if (height == 0) 0 else spacing.coerceAtMost(remaining)
            val placeable = child.measure(constraints.copy(minWidth = 0, minHeight = 0,
                maxHeight = if (constraints.hasBoundedHeight) remaining - gap else constraints.maxHeight))
            if (placeable.height > 0) height += gap
            positions[index] = height
            height += placeable.height
            width = maxOf(width, placeable.width)
            placeable
        }
        timing?.add(ScrollDrawTiming.Kind.RECONNECT_MEASURE, start, System.nanoTime())
        layout(constraints.constrainWidth(width), constraints.constrainHeight(height)) {
            ScrollDrawTiming.timed(ScrollDrawTiming.Kind.RECONNECT_PLACE) {
                placeables.forEachIndexed { index, placeable -> placeable.placeRelative(0, positions[index]) }
            }
        }
    }
}
