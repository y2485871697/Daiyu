package app.daiyu.android.model.generation

import app.daiyu.android.diagnostics.RuntimeDiagnostics.Code
import app.daiyu.android.domain.ModelEvent
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Idle only, never a total time limit. The timer must remain runnable while ModelSession.next blocks on IO. */
internal class MediaLookupIdleTimeout(
    private val timerDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private companion object {
        const val IDLE_MS = 60_000L
    }

    suspend fun <T> run(block: suspend ((ModelEvent) -> Unit) -> T): T = withDocument { progress, _ -> block(progress) }

    suspend fun <T> withDocument(block: suspend ((ModelEvent) -> Unit, () -> Unit) -> T): T = coroutineScope {
        val last = AtomicLong(nowMs())
        val timer = launch(timerDispatcher) {
            while (true) {
                val now = nowMs()
                val idle = IDLE_MS - (now - last.get())
                if (idle <= 0) throw MediaLookupFailure("参数查询连续 60 秒没有新进展，已停止", Code.LOOKUP_TIMEOUT)
                delay(idle)
            }
        }
        try {
            block({ event ->
                val progress = when (event) {
                    is ModelEvent.NativeSearch, is ModelEvent.ProtocolOutput -> true
                    is ModelEvent.TextDelta -> event.text.isNotEmpty()
                    is ModelEvent.TextFinal -> event.text.isNotEmpty()
                    is ModelEvent.ReasoningDelta -> event.text.isNotEmpty()
                    is ModelEvent.ReasoningFinal -> event.text.isNotEmpty()
                    is ModelEvent.InputEstimate, is ModelEvent.Usage, is ModelEvent.ToolReady, is ModelEvent.OutputDelta -> false
                }
                if (progress) last.set(nowMs())
            }, { last.set(nowMs()) })
        } finally {
            timer.cancel()
        }
    }
}
