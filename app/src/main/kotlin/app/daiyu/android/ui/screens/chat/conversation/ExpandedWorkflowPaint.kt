package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.platform.InspectorInfo
import app.daiyu.android.BuildConfig
import app.daiyu.android.diagnostics.ChatGeometryTrace
import app.daiyu.android.diagnostics.ChatGeometryTrace.PaintStage

// Sampling a handoff must not force a collapsed card or its children open.
internal val replayWorkflowSampling: Boolean
    get() = BuildConfig.APPLICATION_ID == "app.daiyu.android.synthetic" && ChatGeometryTrace.replayWorkflow != null

internal val replayExpandedCards: Boolean
    get() = BuildConfig.APPLICATION_ID == "app.daiyu.android.synthetic" && ChatGeometryTrace.replayWorkflow?.expandCards == true

internal val LocalReplayTool = staticCompositionLocalOf<String?> { null }
private class Placement(var node: LayoutCoordinates? = null)

// A composed modifier can be discarded before it reaches a node. Observe actual
// attachment, including reuse of the node for another invocation. No layout/draw hook.
internal data class ReplayMount(val binding: ChatGeometryTrace.PaintBinding) : ModifierNodeElement<ReplayMountNode>() {
    override fun create() = ReplayMountNode(this)
    override fun update(node: ReplayMountNode) = node.bind(this)
    override fun InspectorInfo.inspectableProperties() { name = "replayMount" }

    fun observe(stage: PaintStage) {
        Snapshot.withoutReadObservation { ChatGeometryTrace.replayWorkflow?.paintStage(binding, stage) }
    }
    fun missed(located: Boolean, sized: Boolean) = observe(when {
        !located -> PaintStage.UNLOCATED
        !sized -> PaintStage.EMPTY
        else -> PaintStage.CLIPPED
    })
}

internal class ReplayMountNode(private var target: ReplayMount) : Modifier.Node() {
    override fun onAttach() = target.observe(PaintStage.ATTACH)
    override fun onDetach() = target.observe(PaintStage.DETACH)
    fun bind(next: ReplayMount) {
        if (target == next) return
        if (isAttached) target.observe(PaintStage.DETACH)
        target = next
        if (isAttached) target.observe(PaintStage.ATTACH)
    }
}

/** Only credit the actual content after draw, not a mounted or clipped-out placeholder. */
@Composable
internal fun Modifier.replayContentPaint(key: String, part: Int, chars: () -> Int): Modifier {
    // A normally opened thought can paint without a forced expansion. Keep
    // the detail, terminal and detached-body probes exclusive to expanded runs.
    val sampling = if (part == 0) replayWorkflowSampling else replayExpandedCards
    if (!sampling || !LocalChatPresentationActive.current) return this
    val placement = remember(key, part) { Placement() }
    val mount = if (part == 0) remember(key) {
        ChatGeometryTrace.replayWorkflow?.bindPaint(key, thought = true)?.let(::ReplayMount)
    } else null
    return then(mount ?: Modifier).onPlaced {
        placement.node = it
        mount?.observe(PaintStage.PLACED)
    }.drawWithContent {
        drawContent()
        Snapshot.withoutReadObservation {
            val bounds = placement.node?.takeIf { it.isAttached }?.boundsInWindow()
            if (bounds != null && size.width > 0f && size.height > 0f && bounds.width >= size.width * .5f &&
                bounds.height >= minOf(size.height * .9f, 48f * density)) {
                val count = chars()
                ChatGeometryTrace.replayWorkflow?.content(checkNotNull(ChatGeometryTrace.replayOwnerId(key)), part, count)
                if (count <= 0) mount?.observe(PaintStage.NO_INK)
            } else if (part in 0..2) {
                mount?.missed(bounds != null, size.width > 0f && size.height > 0f)
                ChatGeometryTrace.replayWorkflow?.clippedContent(checkNotNull(ChatGeometryTrace.replayOwnerId(key)), part)
            }
        }
    }
}

@Composable
internal fun Modifier.replayTerminalPaint(document: ToolDisclosureUi): Modifier {
    if (!replayExpandedCards) return this
    val key = LocalReplayTool.current ?: return this
    val part = when (document.title) {
        "执行命令" -> 1
        "终端输出" -> 2
        else -> return this
    }
    return replayContentPaint(key, part) { document.text.length }
}
