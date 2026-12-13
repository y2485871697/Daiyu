package app.daiyu.android.ui.screens.settings

import android.os.Build
import android.os.SystemClock
import android.view.View
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import app.daiyu.android.diagnostics.RuntimeDiagnostics
import app.daiyu.android.ui.components.hideManagedInputIme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

// Bit flags: focused window (1), root insets available (2), IME visible (4),
// IME control known (8), IME controllable (16). No editor data or file information.
internal fun diagnosticPickerImeFlags(view: View, control: Boolean? = null): Long {
    val insets = ViewCompat.getRootWindowInsets(view)
    return (if (view.hasWindowFocus()) 1L else 0L) or
        (if (insets != null) 2L else 0L) or
        (if (insets?.isVisible(WindowInsetsCompat.Type.ime()) == true) 4L else 0L) or
        (if (control != null) 8L else 0L) or (if (control == true) 16L else 0L)
}

private const val PICKER_IME_HANDOFF_MS = 750L

// Focus can arrive before both the IME insets and control are transferred from the picker.
// On older Android versions the compat controller cannot report controllability.
internal fun requestDiagnosticPickerImeHide(view: View, scope: CoroutineScope, stillCurrent: () -> Boolean): Job {
    val epoch = RuntimeDiagnostics.currentEpoch()
    val controller = if (Build.VERSION.SDK_INT >= 30) ViewCompat.getWindowInsetsController(view) else null
    var control: Boolean? = null
    val listener = WindowInsetsControllerCompat.OnControllableInsetsChangedListener { _, types ->
        control = (types and WindowInsetsCompat.Type.ime()) != 0
    }
    return scope.launch(start = CoroutineStart.UNDISPATCHED) {
        val start = SystemClock.uptimeMillis()
        val sampleTimes = longArrayOf(50L, 250L, PICKER_IME_HANDOFF_MS)
        var nextSample = 0
        var requested = false
        fun traceActive() = RuntimeDiagnostics.enabled && RuntimeDiagnostics.currentEpoch() == epoch
        try {
            controller?.addOnControllableInsetsChangedListener(listener)
            while (stillCurrent() && view.isAttachedToWindow && view.hasWindowFocus()) {
                val elapsed = SystemClock.uptimeMillis() - start
                val imeVisible = ViewCompat.getRootWindowInsets(view)?.isVisible(WindowInsetsCompat.Type.ime()) == true
                if (!requested && elapsed <= PICKER_IME_HANDOFF_MS && imeVisible && (controller == null || control == true)) {
                    requested = true
                    if (traceActive()) RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.DIAGNOSTIC_PICKER_IME,
                        RuntimeDiagnostics.Code.PICKER_IME_HIDE_REQUEST, count = elapsed,
                        size = diagnosticPickerImeFlags(view, control), sourceEpoch = epoch)
                    if (controller != null) controller.hide(WindowInsetsCompat.Type.ime()) else hideManagedInputIme(view)
                }
                val tracing = traceActive()
                if (tracing && nextSample < sampleTimes.size && elapsed >= sampleTimes[nextSample]) {
                    RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.DIAGNOSTIC_PICKER_IME,
                        RuntimeDiagnostics.Code.PICKER_IME_SAMPLE, count = elapsed,
                        size = diagnosticPickerImeFlags(view, control), sourceEpoch = epoch)
                    // Skip missed sample slots instead of recording duplicate observations after a stall.
                    do { nextSample++ } while (nextSample < sampleTimes.size && elapsed >= sampleTimes[nextSample])
                }
                if (elapsed >= PICKER_IME_HANDOFF_MS || (requested && !tracing)) break
                val wait = when {
                    !requested -> minOf(16L, PICKER_IME_HANDOFF_MS - elapsed)
                    nextSample < sampleTimes.size -> sampleTimes[nextSample] - elapsed
                    else -> break
                }
                delay(wait)
            }
        } finally {
            controller?.removeOnControllableInsetsChangedListener(listener)
        }
    }
}
