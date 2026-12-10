package app.daiyu.android.integration.tools

import app.daiyu.android.domain.runtime.WaitTiming
import app.daiyu.android.domain.tools.*
import java.util.concurrent.TimeUnit
import org.json.JSONObject

/** A foreground tool step; no shell, system alarm, or detached work. */
internal object WaitSecondsTool : RegisteredTool {
    const val NAME = "wait_seconds"
    const val CAPABILITY = "run.wait"
    const val MAX_SECONDS = 300L

    override val definition = ToolDefinition(NAME, 1,
        "在当前任务内等待指定秒数，结束后继续。不会启动后台任务或系统计时器，可随任务停止。",
        CAPABILITY, ToolEffect.READ_ONLY, ToolSchema(listOf(ArgumentField("seconds", ArgumentType.Integer(1, MAX_SECONDS)))))

    override fun prepare(arguments: ToolArguments): PreparedTool {
        val seconds = arguments.integer("seconds")
        return PreparedTool.contextual { context -> wait(seconds, context.cancelled, context::reportWaitTiming) }
    }

    internal fun wait(seconds: Long, cancelled: () -> Boolean, onTiming: (WaitTiming) -> Unit,
        nanoTime: () -> Long = System::nanoTime,
        sleepNanos: (Long) -> Unit = { TimeUnit.NANOSECONDS.sleep(it) }): ExecutionReceipt {
        if (cancelled() || Thread.currentThread().isInterrupted) return ExecutionReceipt.NotExecuted("cancelled_before_execution")
        val duration = TimeUnit.SECONDS.toNanos(seconds)
        val started = nanoTime()
        onTiming(WaitTiming(started))
        fun receipt(elapsed: Long, stopped: Boolean): ExecutionReceipt.Confirmed {
            val millis = TimeUnit.NANOSECONDS.toMillis(elapsed.coerceAtLeast(0))
            onTiming(WaitTiming(started, millis))
            return ExecutionReceipt.Confirmed(JSONObject().put("ok", !stopped)
                .put("seconds", seconds).put("elapsed_ms", millis)
                .apply { if (stopped) put("error", "wait_cancelled") }.toString(), isError = stopped)
        }
        while (true) {
            val elapsed = nanoTime() - started
            if (cancelled() || Thread.currentThread().isInterrupted) return receipt(elapsed, stopped = true)
            if (elapsed >= duration) return receipt(elapsed, stopped = false)
            try {
                sleepNanos(minOf(duration - elapsed, TimeUnit.MILLISECONDS.toNanos(100)))
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return receipt(nanoTime() - started, stopped = true)
            }
        }
    }
}
