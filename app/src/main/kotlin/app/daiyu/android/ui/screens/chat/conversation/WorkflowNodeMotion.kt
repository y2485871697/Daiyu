package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.withSaveLayer
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.first

internal data class WorkflowEdge(val from: String, val to: String)

/** Owned above disclosure and lazy-item content; revisiting an admitted event is silent. */
internal class WorkflowNodeMotions(initial: List<MessageContentUi> = emptyList()) {
    private val appeared = mutableSetOf<String>()
    // Composed rows can still be queued behind a connector. Only an actual arrival
    // establishes a frontier that an earlier, late-resolving card must not retract.
    private val reached = mutableSetOf<String>()
    fun arrive(key: String) { reached.add(key) }
    fun arrived(key: String) = key in reached
    private val completed = mutableSetOf<String>()
    private val failed = mutableSetOf<String>()
    private val connected = mutableSetOf<WorkflowEdge>()
    private val baselineNodes = mutableSetOf<String>()
    private val backgroundNodes = mutableStateMapOf<String, Unit>()
    fun reachedInBackground(key: String) = key in backgroundNodes
    // Immutable publications only. Do not keep the last tool payload alive after eviction.
    private var lastBaseline: java.lang.ref.WeakReference<List<MessageContentUi>>? = null
    init { suppress(initial) }
    fun appear(key: String) = appeared.add(key)
    fun terminalSeen(key: String, failure: Boolean = false) = if (failure) key in failed else key in completed
    fun complete(key: String) = completed.add(key)
    fun fail(key: String) = failed.add(key)
    // A baseline is monotonic. Both ends stay silent even when other steps are inserted
    // between them, so there is no need to materialize the graph for a folded workflow.
    fun connect(edge: WorkflowEdge) =
        !(edge.from in baselineNodes && edge.to in baselineNodes) && connected.add(edge)
    fun suppressBackground(items: List<MessageContentUi>) = suppress(items, background = true)
    fun suppress(items: List<MessageContentUi>) {
        // Background admission has its own observable receipt and must never use this shortcut.
        if (items.isEmpty() || lastBaseline?.get() === items) return
        suppress(items, background = false)
        lastBaseline = java.lang.ref.WeakReference(items)
    }
    private fun suppress(items: List<MessageContentUi>, background: Boolean) {
        items.forEachIndexed { index, item ->
            if (item !is MessageContentUi.Tool && item !is MessageContentUi.Reasoning) return@forEachIndexed
            val key = item.workflowKey(index)
            baselineNodes.add(key)
            arrive(key)
            appeared.add(key)
            if (item is MessageContentUi.Tool) {
                if (item.step.state == WorkStepState.OK) completed.add(key)
                if (item.step.state == WorkStepState.FAILED) failed.add(key)
            } else if (item is MessageContentUi.Reasoning && item.reported.activeSinceNanos == null) {
                completed.add(key)
            }
            if (background) backgroundNodes[key] = Unit
        }
    }
}

internal val LocalWorkflowNodeMotions = staticCompositionLocalOf<WorkflowNodeMotions?> { null }
internal val LocalWorkflowNodeMotionEnabled = androidx.compose.runtime.compositionLocalOf { true }
internal val LocalWorkflowMotionOwner = staticCompositionLocalOf<String?> { null }

/** Count actual animation starts, not composition or a card merely entering the viewport. */
private object WorkflowMotionReplayTrace {
    private data class Key(val owner: String, val item: Any, val phase: String)
    private data class Seen(val motionId: Int, val reported: Boolean, val itemTraceId: Long)
    private val recent = object : LinkedHashMap<Key, Seen>(64, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, Seen>?) = size > 256
    }

    fun started(owner: String?, item: Any, phase: String, motions: WorkflowNodeMotions) {
        if (owner == null) return
        val key = Key(owner, item, phase)
        val id = System.identityHashCode(motions)
        val previous = recent[key]
        val trace = app.daiyu.android.diagnostics.ChatGeometryTrace
        if (previous?.reported == true) return
        val itemTraceId = previous?.itemTraceId ?: trace.newId()
        if (trace.active) trace.record("workflow_node_animation_start", "row" to trace.replayOwnerId(owner),
            "item" to itemTraceId, "phase" to phase,
            "repeat" to (previous != null), "owner_changed" to (previous != null && previous.motionId != id))
        recent[key] = Seen(id, reported = previous != null, itemTraceId = itemTraceId)
        if (previous != null) android.util.Log.w("DaiyuWorkflowMotion",
            "repeated_animation phase=$phase motionOwnerChanged=${previous.motionId != id}")
    }
}


// Layout matches each edge by clock identity. Never share a single 1f state
// between unrelated completed edges, even when both belong to the same owner.
private class SettledWorkflowLine : State<Float> { override val value = 1f }

internal data class WorkflowLinePart(val progress: State<Float>, val index: Int, val count: Int) {
    fun fraction() = (progress.value * count - index).coerceIn(0f, 1f)
}

internal data class WorkflowLineMotion(
    val incoming: WorkflowLinePart? = null,
    val outgoing: WorkflowLinePart? = null,
    val through: WorkflowLinePart? = null,
    val spacingAfter: Dp = 0.dp,
    val preparingAtGate: Boolean = false,
    val backfill: Boolean = false,
)

// A new connector must not invalidate the entire retained markdown subtree.
internal val LocalWorkflowLineMotion = androidx.compose.runtime.compositionLocalOf { WorkflowLineMotion() }

// A publication can coalesce both batch edges. Accept the start only if this exact
// active timeline was already mounted before it. Never store a step, status or timer.
internal class AppliedWorkflowTimeline {
    private var appliedNs: Long? = null
    fun applied(now: Long) { appliedNs = now }
    fun covers(start: Long?): Boolean {
        val prior = appliedNs ?: return false
        return start != null && start - prior > 0L
    }
}

@Composable
internal fun rememberWorkflowLineMotions(items: List<MessageContentUi>, visible: List<Int>, continuous: Boolean,
    flowRunning: Boolean = false): Map<Int, WorkflowLineMotion> {
    val owner = LocalWorkflowNodeMotions.current ?: return emptyMap()
    val enabled = LocalWorkflowNodeMotionEnabled.current
    val diagnosticOwner = LocalWorkflowMotionOwner.current
    val nodes = visible.filter { items[it] is MessageContentUi.Tool || items[it] is MessageContentUi.Reasoning }
    // A late read can split A -> C into A -> B -> C after C has already painted.
    // Settle only the newly created edges inside the reached prefix. Existing clocks
    // and normal tail appends still use the original sequential animation.
    val lastReached = if (continuous) nodes.indexOfLast { owner.arrived(items[it].workflowKey(it)) } else -1
    val result = mutableMapOf<Int, WorkflowLineMotion>()
    // The loop emits one positional group per edge *outside* its key(edge).
    // Bound those groups even when there are zero edges: inserting the first edge
    // must not replace the next group's applied timeline and pending tool keys.
    androidx.compose.runtime.key(owner) {
        var cursor = 0
        for (at in 1 until nodes.size) {
            val from = nodes[at - 1]
            val to = nodes[at]
            if (!continuous && to != from + 1) continue
            val edge = WorkflowEdge(items[from].workflowKey(from), items[to].workflowKey(to))
            androidx.compose.runtime.key(edge) {
                val animate = remember(owner, edge) { owner.connect(edge) }
                val insidePrefix = remember(owner, edge) { at <= lastReached }
                val clock: State<Float> = if (!animate || insidePrefix) {
                    remember(owner, edge) { SettledWorkflowLine() }
                } else {
                    val upstream = rememberUpdatedState(result[from]?.incoming)
                    val progress = remember(owner, edge) { Animatable(0f) }
                    val alreadyReached = owner.reachedInBackground(edge.from) && owner.reachedInBackground(edge.to)
                    LaunchedEffect(progress, enabled, alreadyReached) {
                        if (!enabled || alreadyReached) progress.snapTo(1f)
                        else if (progress.value < 1f) {
                            snapshotFlow { upstream.value?.fraction() ?: 1f }.first { it >= 1f }
                            WorkflowMotionReplayTrace.started(diagnosticOwner, edge, "connector", owner)
                            progress.animateTo(1f, tween(300, easing = LinearEasing))
                        }
                    }
                    progress.asState()
                }
                // Both sequences are sorted. Visit each intervening entry once, not once per edge.
                while (cursor < visible.size && visible[cursor] <= from) cursor++
                val begin = cursor
                while (cursor < visible.size && visible[cursor] < to) cursor++
                val count = cursor - begin + 2
                val outgoing = WorkflowLinePart(clock, 0, count)
                // A partial new slot above a painted row would clip the entire suffix
                // before the inserted tool's own fade has even started.
                val backfill = insidePrefix && !owner.arrived(edge.from)
                result[from] = result[from]?.copy(outgoing = outgoing, backfill = backfill)
                    ?: WorkflowLineMotion(outgoing = outgoing, backfill = backfill)
                for (index in begin until cursor) {
                    result[visible[index]] = WorkflowLineMotion(through = WorkflowLinePart(clock, index - begin + 1, count))
                }
                result[to] = WorkflowLineMotion(incoming = WorkflowLinePart(clock, count - 1, count))
            }
        }
    }
    // A real preparation can start and finish while the preceding text/thought still owns
    // admission. Keep just the entrance bit, not the step or its payload. The sorted visible
    // indices still exclusively determine edges, clocks and layout. Losing eligibility
    // removes the keyed group; neither background admission nor a remount restores it.
    if (continuous && flowRunning && enabled && LocalChatPresentationActive.current) {
        val timeline = remember(owner, diagnosticOwner) { AppliedWorkflowTimeline() }
        SideEffect { timeline.applied(System.nanoTime()) }
        items.forEachIndexed { index, item ->
            val step = (item as? MessageContentUi.Tool)?.step ?: return@forEachIndexed
            if (step.state != WorkStepState.PENDING || step.owner == null || step.dedicatedKey != null ||
                step.awaitingDispatch || step.awaitingExecutionTarget || !step.isVisibleInWorkflow ||
                step.toolName == app.daiyu.android.integration.tools.WaitSecondsTool.NAME ||
                (step.activity != ToolActivityUi.PREPARING && step.activity != ToolActivityUi.RUNNING)) return@forEachIndexed
            val key = item.workflowKey(index)
            if (owner.reachedInBackground(key)) return@forEachIndexed
            val preparing = androidx.compose.runtime.key(key) {
                remember(owner, step.owner, step.renderKey, step.toolCallId, step.toolName) {
                    (step.activity == ToolActivityUi.PREPARING && visible.binarySearch(index) < 0) ||
                        (step.activity == ToolActivityUi.RUNNING && step.category != "terminal" &&
                            step.category != "background_job" && timeline.covers(step.batchPreparationNs))
                }
            }
            val line = result[index]
            if (preparing && line?.incoming != null) result[index] = line.copy(preparingAtGate = true)
        }
    }
    return result
}

@Composable
internal fun WorkflowLineScope(motion: WorkflowLineMotion?, spacingAfter: Dp, content: @Composable () -> Unit) {
    val visibleMotion = if (LocalWorkflowNodeMotionEnabled.current) motion else null
    CompositionLocalProvider(LocalWorkflowLineMotion provides (visibleMotion ?: WorkflowLineMotion()).copy(spacingAfter = spacingAfter), content = content)
}

internal class WorkflowToolAppearance(animate: Boolean) {
    val progress = Animatable(if (animate) 0f else 1f)
    var arrived by mutableStateOf(!animate)
    var settled by mutableStateOf(!animate)
}

@Composable
internal fun rememberWorkflowToolAppearance(key: String): WorkflowToolAppearance? {
    val owner = LocalWorkflowNodeMotions.current ?: return null
    val enabled = LocalWorkflowNodeMotionEnabled.current
    val diagnosticOwner = LocalWorkflowMotionOwner.current
    val incoming = rememberUpdatedState(LocalWorkflowLineMotion.current.incoming)
    val alreadyReached = owner.reachedInBackground(key)
    val appearance = remember(owner, key, alreadyReached) { WorkflowToolAppearance(owner.appear(key) && enabled && !alreadyReached) }
    val layout = LocalWorkflowItemLayout.current
    if (layout != null) SideEffect { layout.appearance = appearance }
    if (!appearance.settled) LaunchedEffect(appearance, enabled) {
        if (!appearance.settled) {
            if (enabled) {
                snapshotFlow { incoming.value?.fraction() ?: 1f }.first { it >= 1f }
                appearance.arrived = true
                owner.arrive(key)
                // A connected row is ready to paint now, not after another zero-alpha spring frame.
                if (incoming.value != null) appearance.progress.snapTo(.12f)
                WorkflowMotionReplayTrace.started(diagnosticOwner, key, "appearance", owner)
                appearance.progress.animateTo(1f, spring(dampingRatio = .7f, stiffness = 600f))
            } else appearance.progress.snapTo(1f)
            appearance.arrived = true
            owner.arrive(key)
            appearance.settled = true
        }
    }
    return appearance
}

internal fun Modifier.workflowToolAppearance(appearance: WorkflowToolAppearance?): Modifier {
    if (appearance == null || appearance.settled) return this
    val paint = Paint()
    return drawWithContent {
        val fraction = appearance.progress.value.coerceIn(0f, 1f)
        if (fraction >= 1f) drawContent()
        else if (fraction > 0f) {
            paint.alpha = fraction
            drawContext.canvas.withSaveLayer(Rect(Offset.Zero, size), paint) { drawContent() }
        }
    }
}

@Composable
internal fun Modifier.workflowCompletion(key: String, complete: Boolean, failed: Boolean = false,
    appearance: WorkflowToolAppearance? = null): Modifier {
    val owner = LocalWorkflowNodeMotions.current ?: return this
    val enabled = LocalWorkflowNodeMotionEnabled.current
    val diagnosticOwner = LocalWorkflowMotionOwner.current
    val alreadyReached = owner.reachedInBackground(key)
    val animate = remember(owner, key, complete, failed, enabled, alreadyReached) {
        val fresh = if (failed) owner.fail(key) else complete && owner.complete(key)
        fresh && enabled
    }
    val sharedAppearance = remember(owner, key, complete, failed, enabled, appearance) { appearance?.takeUnless { it.settled } }
    if (!animate && sharedAppearance == null) return this
    val progress = sharedAppearance?.progress ?: remember(owner, key, complete, failed, enabled, alreadyReached) { Animatable(0f) }
    if (animate && sharedAppearance == null) {
        val incoming = rememberUpdatedState(LocalWorkflowLineMotion.current.incoming)
        LaunchedEffect(progress) {
            snapshotFlow { incoming.value?.fraction() ?: 1f }.first { it >= 1f }
            WorkflowMotionReplayTrace.started(diagnosticOwner, key, if (failed) "failure" else "completion", owner)
            progress.animateTo(1f, spring(dampingRatio = .7f, stiffness = 600f))
        }
    }
    return graphicsLayer {
        val fraction = progress.value
        alpha = fraction.coerceIn(0f, 1f)
        scaleX = .65f + .35f * fraction
        scaleY = scaleX
    }
}

@Composable
internal fun WorkflowWaitingIndicator(key: String, tint: Color) {
    CircularProgressIndicator(Modifier.size(10.dp).testTag("workflow-waiting:$key"),
        color = tint, strokeWidth = 1.5.dp, trackColor = Color.Transparent)
}
