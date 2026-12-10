package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import kotlinx.coroutines.delay

@Composable
internal fun WaitStepElapsedTime(step: WorkStepUi, nanoTime: () -> Long = System::nanoTime) {
    val tag = Modifier.testTag("wait-duration:${step.toolCallId}")
    (step.waitElapsedMillis ?: step.liveWaitElapsedMillis)?.let {
        WorkflowElapsedTime(it, tag)
        return
    }
    val started = step.waitStartedAtNanos ?: return
    key(step.renderKey, started) {
        fun elapsed() = ((nanoTime() - started) / 1_000_000).coerceAtLeast(0)
        val millis by produceState(elapsed(), nanoTime) {
            while (true) {
                value = elapsed()
                delay(100L)
            }
        }
        WorkflowElapsedTime(millis, tag)
    }
}
