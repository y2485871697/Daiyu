package app.daiyu.android.diagnostics

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Per-selection timer. The worker checks a main-queue pulse even if no frame or ANR is reported. */
internal class SidebarSwitchTrace(private val owner: String, private val mount: Long) {
    private val token = nextToken.incrementAndGet()
    private val started = SystemClock.uptimeMillis()
    private val main = Handler(Looper.getMainLooper())
    private val closed = AtomicBoolean()
    @Volatile private var phase = "click"
    @Volatile private var pendingPulse = NO_PULSE
    private var shownGeneration: Long? = null // main thread only
    private var stackSamples = 0 // worker only
    private var nextSampleAt = started
    private val pulse = Runnable { pendingPulse = NO_PULSE }
    private val watchdog = worker.scheduleWithFixedDelay(::checkMain, TICK_MS, TICK_MS, TimeUnit.MILLISECONDS)

    init { log("click") }

    fun stage(name: String, attempt: Int, detail: String = "") {
        if (closed.get()) return
        phase = name
        if (attempt < 2) log(name, "attempt=$attempt $detail")
    }

    fun published(generation: Long, attempt: Int) {
        shownGeneration = generation
        stage("published", attempt)
    }

    fun firstDraw(drawnOwner: String?, generation: Long, sidebarOpen: Boolean): Boolean {
        if (drawnOwner != owner || shownGeneration != generation) return false
        finish("first_draw", "drawerOpen=$sidebarOpen")
        return true
    }

    fun finish(reason: String, detail: String = "") {
        if (!closed.compareAndSet(false, true)) return
        watchdog.cancel(false)
        main.removeCallbacks(pulse)
        log(reason, "lastStage=$phase $detail")
    }

    private fun checkMain() {
        if (closed.get()) return
        val now = SystemClock.uptimeMillis()
        val sent = pendingPulse
        val waiting = if (sent == NO_PULSE) 0L else now - sent
        if (waiting >= STALL_MS && stackSamples < 2 && now >= nextSampleAt) {
            val stack = main.looper.thread.stackTrace.asSequence().take(18)
                .joinToString(" <- ") { "${it.className}#${it.methodName}:${it.lineNumber}" }
            if (pendingPulse == sent && !closed.get()) {
                stackSamples++
                nextSampleAt = now + STALL_MS
                Log.w(TAG, "mount=$mount switch=$token phase=main_stall stage=$phase ms=${now - started} " +
                    "mainQueueWaitMs=$waiting stack=$stack")
            }
        }
        if (now - started >= LIMIT_MS) {
            finish("no_first_draw", "mainQueueWaitMs=$waiting stallSamples=$stackSamples")
        } else if (sent == NO_PULSE && !closed.get()) {
            pendingPulse = now
            main.post(pulse)
            if (closed.get()) main.removeCallbacks(pulse)
        }
    }

    private fun log(event: String, detail: String = "") {
        Log.i(TAG, "mount=$mount switch=$token phase=$event ms=${SystemClock.uptimeMillis() - started} $detail")
    }

    private companion object {
        const val TAG = "DaiyuChatSwitch"
        const val NO_PULSE = -1L
        const val TICK_MS = 250L
        const val STALL_MS = 750L
        const val LIMIT_MS = 12_000L
        val nextToken = AtomicLong()
        val worker = ScheduledThreadPoolExecutor(1) { action -> Thread(action, "daiyu-chat-switch") }.apply {
            removeOnCancelPolicy = true
            setKeepAliveTime(15, TimeUnit.SECONDS)
            allowCoreThreadTimeOut(true)
        }
    }
}
