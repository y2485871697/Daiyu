package app.daiyu.android.diagnostics

import android.os.Build
import android.os.Looper
import android.os.Trace
import androidx.compose.runtime.Composer
import androidx.compose.runtime.CompositionTracer
import androidx.compose.runtime.InternalComposeTracingApi

/** Compiler names reach both system trace and the narrow automatic back report. */
@OptIn(InternalComposeTracingApi::class)
internal object ComposeSystemTrace {
    private var installed = false
    private val events = ThreadLocal<CompositionTraceEvents>()
    private val samples = BackCompositionSamples(
        observed = BackPerformance.recorder::compositionObserved,
        limited = BackPerformance.recorder::compositionLimited,
        completed = BackPerformance.recorder::composition,
        // FrameMetrics stays active for every frame. Bound compiler probes during route handoff.
        callBudget = 128,
    )

    private val popupSamples = BackCompositionSamples(
        observed = PopupPerformance.capture.recorder::compositionObserved,
        limited = PopupPerformance.capture.recorder::compositionLimited,
        completed = PopupPerformance.capture.recorder::composition,
        rootName = ::popupCompositionRoot,
    )

    fun install() {
        if (installed) return
        Composer.setTracer(SystemTracer)
        installed = true
    }

    private fun systemEnabled(): Boolean = Build.VERSION.SDK_INT >= 29 && Trace.isEnabled()
    private fun onMainThread(): Boolean = Looper.myLooper() === Looper.getMainLooper()

    private object SystemTracer : CompositionTracer {
        private val back = BackPerformance.recorder
        private val popup = PopupPerformance.capture.recorder

        override fun isTraceInProgress(): Boolean = events.get()?.pending == true || systemEnabled() ||
            (onMainThread() && (ReplayFrameProbe.sink != null || back.hasCompositionBudget() && samples.enabled(back.compositionToken()) ||
                popup.hasCompositionBudget() && popupSamples.enabled(popup.compositionToken())))

        override fun traceEventStart(key: Int, dirty1: Int, dirty2: Int, info: String) {
            val stack = events.get() ?: CompositionTraceEvents().also(events::set)
            if (stack.start(systemEnabled())) Trace.beginSection(info.takeLast(BackPerformanceRecorder.MAX_COMPOSE_NAME))
            if (onMainThread()) BackPerformance.safely {
                ReplayFrameProbe.sink?.let { ReplayFrameProbe.composition(it, info) }
                if (back.hasCompositionBudget()) samples.start(back.compositionToken(), info)
                if (popup.hasCompositionBudget()) popupSamples.start(popup.compositionToken(), info)
            }
        }

        override fun traceEventEnd() {
            if (onMainThread()) BackPerformance.safely {
                ReplayFrameProbe.sink?.composeEnd()
                if (back.hasCompositionBudget()) samples.end(back.compositionToken())
                if (popup.hasCompositionBudget()) popupSamples.end(popup.compositionToken())
            }
            if (events.get()?.end() == true) Trace.endSection()
        }
    }
}
