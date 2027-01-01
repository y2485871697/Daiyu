package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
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
    listImages: State<MessageImageLoader?>? = null,
    onTerminalDrawn: (Boolean) -> Unit = {},
) = ReconnectedAssistantTurnContent(
    ReplySnapshotKey(turn), NavigationInput(parts), actions,
    listImages ?: rememberListImages(NavigationInput(imageLoader)), dedicatedTool,
    toolContent, speaking, revealResetEpoch, onVisibleAdvance, onRevealSettled,
    onContentDisplayed, onContentReady, onResumeSectionsLaidOut, preparing, onTerminalDrawn,
)

@Composable
private fun ReconnectedAssistantTurnContent(
    snapshot: ReplySnapshotKey,
    publication: NavigationInput<ReconnectParts>,
    actions: ChatScreenActions,
    images: State<MessageImageLoader?>,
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
    val source = snapshot.reply
    val playback = LocalReplyPlayback.current
    val live = source.status == RunStatus.RUNNING && !source.stopRequested && !source.workflowPrefixSealed &&
        playback?.paused != true && playback?.control?.stopped != true && playback?.control?.finished != true &&
        LocalMarkdownParser.current === defaultMarkdownParser
    val mount = if (live) remember(source.listKey, source.ownerMessageId, source.actionKey, revealResetEpoch,
        playback?.control) { ReconnectMount() } else null
    val prior = mount?.committed
    val split = publication.value
    val newCut = prior != null && split.parts.isNotEmpty() &&
        split.placedIds.any { it !in prior.parts.value.placedIds }
    val prepared = if (newCut) prepareReconnectPrefix(publication) else null
    val waiting = newCut && prepared == null
    val rendered = if (waiting) checkNotNull(prior).snapshot else snapshot
    val parts = if (waiting) checkNotNull(prior).parts else publication
    val turn = rendered.reply
    val hints = when {
        parts.value.parts.isEmpty() -> emptyList()
        prepared != null -> prepared
        else -> prior?.hints.orEmpty()
    }
    if (mount != null && !waiting) SideEffect { mount.committed = MountedReply(snapshot, publication, hints) }
    val bindings = rememberReplySectionBindings(SectionReplies(turn, turn), actions, onVisibleAdvance,
        dedicatedTool, toolContent)
    BindReplyImages(bindings, images)
    // Keep the applied subtree in its original slot. Its old callbacks must not grant
    // any of the new partition's five receipts, even if the previous turn was settled.
    val bodies = if (hints.isEmpty()) LocalSealedBodies.current else hints
    CompositionLocalProvider(LocalSealedBodies provides bodies) {
        BoundAssistantTurn(rendered, parts, bindings, speaking, preparing, revealResetEpoch,
            { onRevealSettled(!waiting && it) }, { onContentDisplayed(!waiting && it) },
            { onContentReady(!waiting && it) }, { onResumeSectionsLaidOut(!waiting && it) },
            { onTerminalDrawn(!waiting && it) })
    }
}

private class ReconnectMount { var committed: MountedReply? = null }
private class MountedReply(val snapshot: ReplySnapshotKey, val parts: NavigationInput<ReconnectParts>,
    val hints: List<MarkdownProjection>)

// Switching from an expanded workflow to a reconnect divider before its accepted
// Markdown is parsed lets LazyColumn clamp to a header-only row. Keep the previous
// publication until the exact non-streaming windows can be measured together.
// Never prepare the live suffix or turn a projection into a paint receipt.
@Composable
private fun prepareReconnectPrefix(publication: NavigationInput<ReconnectParts>): List<MarkdownProjection>? {
    val requests = remember(publication) {
        publication.value.parts.dropLast(1).flatMap { part ->
            part.workflow.presentationSections().mapNotNull { section ->
                val inputs = section.admitAnswerTail(true).bodyTypingSources()
                if (inputs.isEmpty()) null else MarkdownProjectionRequest(inputs.map { it.text },
                    inputs.map { it.window }.takeIf { it.any { window -> window != null } }.orEmpty())
            }
        }.distinct()
    }
    val ready = ArrayList<MarkdownProjection>(requests.size)
    for (request in requests) {
        val parsed = rememberMarkdownProjection(request.sources, windows = request.windows)
        if (parsed != null && parsed.sources == request.sources && parsed.windows == request.windows) ready.add(parsed)
    }
    return ready.takeIf { it.size == requests.size }
}

// Indexed and ordinary rows share the render and gate paths. The former have
// no outer playback callbacks; the five independent gates inside still run.
@androidx.compose.runtime.NonRestartableComposable
@Composable
internal fun BoundAssistantTurn(
    snapshot: ReplySnapshotKey, publication: NavigationInput<ReconnectParts>,
    bindings: ReplySectionBindings, speaking: Boolean, preparing: Boolean,
    revealResetEpoch: Long = 0L,
    onRevealSettled: (Boolean) -> Unit = {}, onContentDisplayed: (Boolean) -> Unit = {},
    onContentReady: (Boolean) -> Unit = {}, onResumeSectionsLaidOut: (Boolean) -> Unit = {},
    onTerminalDrawn: (Boolean) -> Unit = {},
) {
    val turn = snapshot.reply
    val timing = ScrollTextTiming.active?.draws
    val start = if (timing != null) System.nanoTime() else 0L
    val current = publication.value
    if (current.parts.isEmpty()) {
        AssistantTurn(turn, bindings, speaking, revealResetEpoch, onRevealSettled, onContentDisplayed,
            showIdentity = true, showActions = true, actionTurn = turn, onContentReady = onContentReady,
            onResumeSectionsLaidOut = onResumeSectionsLaidOut, workflowContent = null, preparing = preparing,
            actionSlotOwner = true, onTerminalDrawn = onTerminalDrawn)
        timing?.add(ScrollDrawTiming.Kind.PLAIN_COMPOSE, start, System.nanoTime())
        return
    }
    val ready = remember(turn.listKey) { mutableStateMapOf<String, ReconnectPart>() }
    val displayed = remember(turn.listKey) { mutableStateMapOf<String, ReconnectPart>() }
    val settled = remember(turn.listKey) { mutableStateMapOf<String, ReconnectPart>() }
    val terminalDrawn = remember(turn.listKey) { mutableStateMapOf<String, ReconnectPart>() }
    val resumeSections = remember(turn.listKey) { mutableStateMapOf<String, ReconnectPart>() }
    // Share the exact comparison across the five gates. Render only the live publication.
    val parts = rememberReconnectReceiptSources(publication)
    val receipts = NavigationInput(parts)
    ReconnectGates(snapshot, receipts, ready, displayed, settled, terminalDrawn, resumeSections,
        onContentReady, onContentDisplayed, onRevealSettled, onTerminalDrawn, onResumeSectionsLaidOut) { actionsReady ->
        ReconnectBody(snapshot, publication, receipts, bindings, speaking, revealResetEpoch,
            preparing, actionsReady, ready, displayed, settled, terminalDrawn, resumeSections)
    }
    timing?.add(ScrollDrawTiming.Kind.RECONNECT_COMPOSE, start, System.nanoTime())
}

// This restart scope deliberately takes no per-visit callbacks. The five gates above
// remain subscribed even when this scope skips. A new owner or live publication always
// invalidates the body, including equal-looking rows with different action targets.
@Composable
private fun ReconnectBody(
    snapshot: ReplySnapshotKey, publication: NavigationInput<ReconnectParts>,
    receipts: NavigationInput<ReconnectParts>, actions: ReplySectionBindings,
    speaking: Boolean, revealResetEpoch: Long,
    preparing: Boolean, actionsReady: Boolean,
    ready: MutableMap<String, ReconnectPart>, displayed: MutableMap<String, ReconnectPart>,
    settled: MutableMap<String, ReconnectPart>, terminalDrawn: MutableMap<String, ReconnectPart>,
    resumeSections: MutableMap<String, ReconnectPart>,
) {
    val parts = receipts.value
    val current = publication.value
    val turn = snapshot.reply
    ChatPageHostProbe.sampleRebuild?.invoke("parts")
    val identityIndex = current.parts.indexOfFirst { it.turn.hasVisibleResponse() }.coerceAtLeast(0)
    val liveScope = LocalWorkflowVisualScope.current
    // Synthetic retained-row counter only: distinguish a new mount, a changed
    // publication, and a restart with the very same rendering inputs. No text,
    // identifiers, state observations or production-held diagnostic objects.
    if (ChatPageHostProbe.sampleRebuild != null) {
        val prior = remember { arrayOfNulls<Any>(8) }
        val imageLoader = androidx.compose.runtime.snapshots.Snapshot.withoutReadObservation { actions.images.value }
        val incoming = arrayOf<Any?>(turn, current, parts, actions, liveScope, imageLoader,
            revealResetEpoch, (if (actionsReady) 1 else 0) + (if (preparing) 2 else 0) + (if (speaking) 4 else 0))
        val cause = when {
            prior[0] == null -> "newBody"
            prior[0] !== turn || prior[1] !== current -> "newInput"
            prior[2] !== parts -> "newReceipt"
            prior[3] !== actions -> "newBinding"
            prior[4] !== liveScope || prior[5] !== imageLoader -> "newScope"
            prior[6] != incoming[6] || prior[7] != incoming[7] -> "newFlags"
            else -> "sameBody"
        }
        SideEffect { incoming.copyInto(prior); ChatPageHostProbe.sampleRebuild?.invoke(cause) }
    }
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
        current.parts.forEachIndexed { index, part -> key(part.turn.listKey) {
            val receipt = parts.parts[index]
            // A reconnect changes the display key, not the presentation age of accepted content.
            val partScope = if (part.after.isNotEmpty()) remember { WorkflowVisualScope(baseline = true) } else liveScope
            CompositionLocalProvider(LocalWorkflowVisualScope provides partScope, LocalReasoningSourceWindows provides
                part.turn.content.filterIsInstance<MessageContentUi.Reasoning>().mapNotNull { item ->
                    item.markdownWindow?.let { item.reported.itemId to it }
                }.toMap()) {
                AssistantTurn(part.turn, actions, speaking, revealResetEpoch,
                    onRevealSettled = { settled.recordReconnectReceipt(receipt, it) },
                    onContentDisplayed = { displayed.recordReconnectReceipt(receipt, it) },
                    onContentReady = { ready.recordReconnectReceipt(receipt, it) },
                    onResumeSectionsLaidOut = { resumeSections.recordReconnectReceipt(receipt, it) },
                    showIdentity = index == identityIndex, showActions = index == parts.parts.lastIndex && actionsReady, actionTurn = turn,
                    actionSlotOwner = index == parts.parts.lastIndex,
                    workflowContent = part.workflow, preparing = preparing,
                    onTerminalDrawn = { terminalDrawn.recordReconnectReceipt(receipt, it) })
            }
            // ReconnectColumn inserts a gap before each nonempty child, including
            // adjacent cuts. Only the final visible notice needs bottom padding.
            val last = part.after.lastOrNull { it.showsDivider() }
            part.after.forEach { entry -> key(entry.id) {
                ChatTimelineDivider(entry, padding = noticePadding(10.dp, 10.dp, last = entry === last))
            } }
        } }
    }
}

/** Only the footer permission is a render input. Publish the other receipt
 * changes in the same apply pass without walking all the live parts again. */
@Composable
private fun ReconnectGates(
    snapshot: ReplySnapshotKey, receipts: NavigationInput<ReconnectParts>,
    ready: Map<String, ReconnectPart>, displayed: Map<String, ReconnectPart>,
    settled: Map<String, ReconnectPart>, terminalDrawn: Map<String, ReconnectPart>,
    resumeSections: Map<String, ReconnectPart>,
    onContentReady: (Boolean) -> Unit, onContentDisplayed: (Boolean) -> Unit,
    onRevealSettled: (Boolean) -> Unit, onTerminalDrawn: (Boolean) -> Unit,
    onResumeSectionsLaidOut: (Boolean) -> Unit, content: @Composable (Boolean) -> Unit,
) {
    ChatPageHostProbe.sampleRebuild?.invoke("gates")
    val parts = receipts.value
    val turn = snapshot.reply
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
    content(actionsReady)
}

/** Reconnected prefixes can be republished as equal but distinct objects. State maps keep
 * the old value on an equal put, so even an unchanged visit used to recompare the entire
 * tool history for each map on every frame. Only receipt keys may reuse a prior value;
 * a new part is checked in full, including the cut and nested workflow. */
@Composable
internal fun rememberReconnectReceiptSources(publication: NavigationInput<ReconnectParts>): ReconnectParts {
    val current = publication.value
    var matched: MutableList<ReconnectPart>? = null
    current.parts.forEachIndexed { index, part -> key(part.turn.listKey) {
        val source = rememberEqualNavigationInput(NavigationInput(part))
        if (source !== part) {
            val result = matched ?: current.parts.toMutableList().also { matched = it }
            result[index] = source
        }
    } }
    // Selection is keyed by each part above. On a callback-only rebind the live
    // publication and its receipt sources are unchanged, including copied lists.
    // Do not allocate a fresh wrapper and invalidate ReconnectBody in that case.
    return remember(publication) { matched?.let { current.copy(parts = it) } ?: current }
}

internal fun MutableMap<String, ReconnectPart>.recordReconnectReceipt(part: ReconnectPart, granted: Boolean) {
    val key = part.turn.listKey
    if (!granted) remove(key) else if (this[key] !== part) this[key] = part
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
