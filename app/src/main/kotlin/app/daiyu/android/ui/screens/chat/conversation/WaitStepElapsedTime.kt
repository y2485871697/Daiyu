package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import kotlinx.coroutines.delay

internal data class WaitTimerDisplay(val millis: Long, val reachedTarget: Boolean)

internal fun waitTimerDisplay(step: WorkStepUi, elapsedMillis: Long): WaitTimerDisplay {
    val target = step.waitTargetMillis
    val reached = target != null && elapsedMillis >= target && (step.state == WorkStepState.OK ||
        step.state == WorkStepState.PENDING && (step.displayActivity == ToolActivityUi.RUNNING ||
            step.displayActivity == ToolActivityUi.PAUSING))
    return WaitTimerDisplay(if (target == null) elapsedMillis else minOf(elapsedMillis, target), reached)
}

@Composable
internal fun WaitStepElapsedTime(step: WorkStepUi, nanoTime: () -> Long = System::nanoTime) {
    val elapsed = step.waitElapsedMillis ?: step.liveWaitElapsedMillis
    val started = step.waitStartedAtNanos
    val target = step.waitTargetMillis
    val millis = when {
        elapsed != null -> elapsed
        started != null -> key(step.renderKey, started, target) {
            fun elapsedNow() = ((nanoTime() - started) / 1_000_000).coerceAtLeast(0)
            val liveMillis by produceState(elapsedNow(), nanoTime) {
                while (true) {
                    val current = elapsedNow()
                    value = current
                    if (target != null && current >= target) break
                    delay(target?.let { minOf(100L, it - current) } ?: 100L)
                }
            }
            liveMillis
        }
        target != null && step.state == WorkStepState.PENDING -> 0L
        else -> return
    }
    val timer = waitTimerDisplay(step, millis)
    val colors = conversationColors()
    WorkflowElapsedTime(timer.millis, Modifier.testTag("wait-duration:${step.toolCallId}"),
        color = if (timer.reachedTarget) colors.success else colors.text)
}
