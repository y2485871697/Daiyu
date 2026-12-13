package app.daiyu.android.ui.screens.chat.conversation

import android.os.SystemClock
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import app.daiyu.android.diagnostics.ChatGeometryTrace

internal enum class ChatSelectionSurface { CHAT, LIST, MARKDOWN }

internal class ChatSelectionSignal {
    var tracking = false
    var textHandleFeedback = false
}

/** Observe the existing hit path; never take the press away from scrolling or selection. */
internal fun Modifier.traceChatTextSelection(surface: ChatSelectionSurface, signal: ChatSelectionSignal? = null): Modifier =
    pointerInput(surface, signal) {
        awaitPointerEventScope {
            while (true) {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                if (!ChatGeometryTrace.active || down.type != PointerType.Touch) continue
                if (signal != null) {
                    signal.textHandleFeedback = false
                    signal.tracking = true
                }
                val started = down.uptimeMillis
                val timeout = viewConfiguration.longPressTimeoutMillis
                val slop = viewConfiguration.touchSlop
                var duration = 0L
                var downConsumed = false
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
                        if (!change.pressed) {
                            observedUp = true
                            break
                        }
                        if (duration < timeout) {
                            if ((change.position - down.position).getDistance() > slop) movedBeforeTimeout = true
                            if (change.isConsumed && change.position != change.previousPosition)
                                consumedMoveBeforeTimeout = true
                        }
                        event = awaitPointerEvent(PointerEventPass.Final)
                    }
                } finally {
                    val feedback = signal?.textHandleFeedback == true
                    if (signal != null) signal.tracking = false
                    if (!observedUp) duration = maxOf(duration, SystemClock.uptimeMillis() - started)
                    if (duration >= timeout || feedback) {
                        ChatGeometryTrace.record("chat_text_selection_press",
                            "surface" to surface.name, "down_uptime_ms" to started, "duration_ms" to duration,
                            "long_press_timeout_ms" to timeout, "down_consumed" to downConsumed,
                            "moved_before_timeout" to movedBeforeTimeout, "consumed_move_before_timeout" to consumedMoveBeforeTimeout,
                            "multiple_pointers" to multiplePointers, "up_observed" to observedUp,
                            "text_handle_feedback_requested" to signal?.let { feedback })
                    }
                }
            }
        }
    }

@Composable
internal fun TracedMarkdownSelection(content: @Composable () -> Unit) {
    val signal = remember { ChatSelectionSignal() }
    val upstream = LocalHapticFeedback.current
    val feedback = remember(signal, upstream) {
        object : HapticFeedback {
            override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) {
                // A positive signal from Compose, independent of whether system haptics are enabled.
                if (signal.tracking && hapticFeedbackType == HapticFeedbackType.TextHandleMove)
                    signal.textHandleFeedback = true
                upstream.performHapticFeedback(hapticFeedbackType)
            }
        }
    }
    CompositionLocalProvider(LocalHapticFeedback provides feedback) {
        SelectionContainer(Modifier.traceChatTextSelection(ChatSelectionSurface.MARKDOWN, signal), content = content)
    }
}
