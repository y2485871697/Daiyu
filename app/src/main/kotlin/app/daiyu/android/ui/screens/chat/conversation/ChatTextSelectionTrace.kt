package app.daiyu.android.ui.screens.chat.conversation

import android.os.SystemClock
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.selection.SelectionState
import androidx.compose.foundation.text.selection.rememberSelectionState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.PointerInputModifierNode
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.IntSize
import app.daiyu.android.MarkdownBlock
import app.daiyu.android.diagnostics.ChatGeometryTrace
import org.json.JSONObject

internal enum class ChatSelectionSurface { CHAT, LIST, MARKDOWN }

internal val LocalSelectionSignal = staticCompositionLocalOf<ChatSelectionSignal?> { null }

internal class ChatSelectionSignal(val state: SelectionState) {
    val recovery = InkSelectionRecovery(state)
    val allTableRows = androidx.compose.runtime.mutableStateOf(false)
    var blocks: List<MarkdownBlock>? = null
    var focused = false
    var press: SelectionPress? = null
}

// One touch, scoped to the native selection container. Never serialize text, links or coordinates.
internal class SelectionPress(val started: Long, val hadSelection: Boolean) {
    var feedback = false
    var input: AnnotatedString? = null
    var inkLayout: State<TextLayoutResult?>? = null
    var position = Offset.Unspecified
    var offset: Int? = null
    var path: String? = null
    var inside = false
    var cancelled = false
    var detached = false
    var rebound = false
    var upConsumed: Boolean? = null
    var segments: State<Boolean>? = null
    var forcedAtDown: Boolean? = null

    fun describe(signal: ChatSelectionSignal, inspectRegistry: Boolean): JSONObject {
        val result = JSONObject().put("hit", input != null).put("focused", signal.focused)
            .put("selected_before", hadSelection).put("selected_after", signal.state.selectedTexts.any { it.isNotEmpty() })
        val target = input ?: return result
        result.put("path", path).put("inside", inside).put("cancelled", cancelled).put("detached", detached)
            .put("rebound", rebound).put("main_up_consumed", upConsumed ?: JSONObject.NULL)
            .put("force_before", forcedAtDown ?: JSONObject.NULL).put("force_after", segments?.value ?: JSONObject.NULL)
        if (!inspectRegistry) return result
        val start = offset
        if (start != null && !rebound) {
            var end = 0L
            var afterTable = false
            for (block in signal.blocks.orEmpty()) {
                end += markdownBlockLength(block)
                if (start < end) {
                    result.put("block", when (block) {
                        is MarkdownBlock.Heading -> "heading"
                        is MarkdownBlock.Items -> "list"
                        is MarkdownBlock.Table -> "table"
                        is MarkdownBlock.Paragraph -> "paragraph"
                        is MarkdownBlock.Quote -> "quote"
                        else -> "other"
                    }).put("after_table", afterTable)
                    break
                }
                if (block is MarkdownBlock.Table) afterTable = true
            }
        }
        // Query only after a stationary long press, never while scrolling or during composition.
        // Equal strings may occur in several cells; distinguish an identity match from equality.
        runCatching { signal.state.getSelectableTexts() }.onSuccess { texts ->
            result.put("registered", texts.size).put("empty", texts.count { it.isEmpty() })
                .put("same_instance", texts.any { it === target }).put("equal_inputs", texts.count { it == target })
        }.onFailure { result.put("registry_unavailable", true) }
        return result
    }
}

// Observe the BasicText hit path without a recognizer, timer, consumption or layout callback.
internal fun Modifier.traceSelectionLeaf(input: AnnotatedString, offset: Int?, path: String,
    inkLayout: State<TextLayoutResult?>? = null): Modifier =
    if (offset == null) this else then(SelectionLeafElement(input, offset, path, inkLayout))

private data class SelectionLeafElement(val input: AnnotatedString, val offset: Int, val path: String,
    val inkLayout: State<TextLayoutResult?>?) :
    ModifierNodeElement<SelectionLeafNode>() {
    override fun toString() = "SelectionLeafElement($path)"
    override fun create() = SelectionLeafNode(this)
    override fun update(node: SelectionLeafNode) { node.update(this) }
    override fun InspectorInfo.inspectableProperties() { name = "selectionTrace" }
}

private class SelectionLeafNode(private var leaf: SelectionLeafElement) : Modifier.Node(),
    PointerInputModifierNode, CompositionLocalConsumerModifierNode {
    private var active: SelectionPress? = null

    fun update(value: SelectionLeafElement) {
        active?.rebound = true
        leaf = value
    }

    override fun onPointerEvent(pointerEvent: PointerEvent, pass: PointerEventPass, bounds: IntSize) {
        val change = pointerEvent.changes.singleOrNull() ?: run { active = null; return }
        if (pass == PointerEventPass.Initial && change.pressed && !change.previousPressed) {
            val press = currentValueOf(LocalSelectionSignal)?.press ?: return
            if (press.started != change.uptimeMillis) return
            active = press
            press.input = leaf.input
            press.inkLayout = leaf.inkLayout
            press.position = change.position
            press.offset = leaf.offset
            press.path = leaf.path
            press.inside = change.position.x >= 0f && change.position.x < bounds.width &&
                change.position.y >= 0f && change.position.y < bounds.height
            press.segments = currentValueOf(LocalTableSelection)
            press.forcedAtDown = press.segments?.value
        } else if (pass == PointerEventPass.Main && !change.pressed) {
            active?.upConsumed = change.isConsumed
            active = null
        }
    }

    override fun onCancelPointerInput() { active?.cancelled = true; active = null }
    override fun onDetach() { active?.detached = true; active = null }
}

/** Observe the existing hit path; never take the press away from scrolling or selection. */
internal fun Modifier.traceChatTextSelection(surface: ChatSelectionSurface, signal: ChatSelectionSignal? = null): Modifier =
    pointerInput(surface, signal) {
        awaitPointerEventScope {
            while (true) {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                signal?.recovery?.cancelPending()
                val tracing = ChatGeometryTrace.active
                if ((!tracing && signal == null) || down.type != PointerType.Touch) continue
                val started = down.uptimeMillis
                val press = signal?.let { SelectionPress(started, it.state.selectedTexts.any { text -> text.isNotEmpty() }) }
                signal?.press = press
                val timeout = viewConfiguration.longPressTimeoutMillis
                val slop = viewConfiguration.touchSlop
                var duration = 0L
                var downConsumed = false
                var moved = false
                var movedBeforeTimeout = false
                var consumedMoveBeforeTimeout = false
                var multiplePointers = false
                var observedUp = false
                try {
                    // Final is observational; consumption there is evidence, not attribution.
                    var event = awaitPointerEvent(PointerEventPass.Final)
                    downConsumed = event.changes.firstOrNull { it.id == down.id }?.isConsumed == true
                    while (true) {
                        if (event.changes.size > 1) multiplePointers = true
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        duration = change.uptimeMillis - started
                        if ((change.position - down.position).getDistance() > slop) moved = true
                        if (!change.pressed) {
                            observedUp = true
                            break
                        }
                        if (duration < timeout) {
                            if (moved) movedBeforeTimeout = true
                            if (change.isConsumed && change.position != change.previousPosition)
                                consumedMoveBeforeTimeout = true
                        }
                        event = awaitPointerEvent(PointerEventPass.Final)
                    }
                } finally {
                    val feedback = press?.feedback == true
                    signal?.press = null
                    if (!observedUp) duration = maxOf(duration, SystemClock.uptimeMillis() - started)
                    if (observedUp && duration >= timeout && !multiplePointers && !moved && !consumedMoveBeforeTimeout &&
                        !downConsumed && signal != null && signal.focused && press != null) {
                        signal.recovery.afterHold(press)
                    }
                    if (tracing && (duration >= timeout || feedback)) {
                        ChatGeometryTrace.record("chat_text_selection_press",
                            "surface" to surface.name, "down_uptime_ms" to started, "duration_ms" to duration,
                            "long_press_timeout_ms" to timeout, "down_consumed" to downConsumed,
                            "moved_before_timeout" to movedBeforeTimeout, "consumed_move_before_timeout" to consumedMoveBeforeTimeout,
                            "multiple_pointers" to multiplePointers, "up_observed" to observedUp,
                            "text_handle_feedback_requested" to press?.feedback,
                            "selection_leaf" to signal?.let { press?.describe(it, observedUp && duration >= timeout &&
                                !multiplePointers && !movedBeforeTimeout && !consumedMoveBeforeTimeout) })
                    }
                }
            }
        }
    }

@Composable
internal fun TracedMarkdownSelection(blocks: List<MarkdownBlock>?, content: @Composable () -> Unit) {
    val state = rememberSelectionState()
    val signal = remember(state) { ChatSelectionSignal(state) }
    SideEffect { signal.blocks = blocks }
    val prepareRows = if (LocalMarkdownTableViewport.current != null && LocalMarkdownInk.current != null &&
        remember(blocks) { blocks?.any { it is MarkdownBlock.Table || it is MarkdownBlock.Quote || it is MarkdownBlock.Items } == true })
        signal.allTableRows else null
    signal.recovery.RestoreAfterPlacement()
    val upstream = LocalHapticFeedback.current
    val feedback = remember(signal, upstream) {
        object : HapticFeedback {
            override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) {
                // A positive signal from Compose, independent of whether system haptics are enabled.
                if (hapticFeedbackType == HapticFeedbackType.TextHandleMove) signal.press?.feedback = true
                upstream.performHapticFeedback(hapticFeedbackType)
            }
        }
    }
    CompositionLocalProvider(LocalHapticFeedback provides feedback, LocalSelectionSignal provides signal) {
        SelectionContainer(state = state, modifier = Modifier.traceChatTextSelection(ChatSelectionSurface.MARKDOWN, signal)
            .prepareSegmentSelection(prepareRows)
            .onFocusChanged {
                signal.focused = it.hasFocus
                if (!it.hasFocus) signal.recovery.cancelPending()
            }, content = content)
    }
}
