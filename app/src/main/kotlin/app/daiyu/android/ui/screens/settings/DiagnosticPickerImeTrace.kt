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

// Observational only: preserve the existing synchronous, one-shot hide, even with logging off.
internal fun requestDiagnosticPickerImeHide(view: View, scope: CoroutineScope, stillCurrent: () -> Boolean): Job? {
    if (!RuntimeDiagnostics.enabled) {
        hideManagedInputIme(view)
        return null
    }
    val epoch = RuntimeDiagnostics.currentEpoch()
    val controller = if (Build.VERSION.SDK_INT >= 30) ViewCompat.getWindowInsetsController(view) else null
    var control: Boolean? = null
    val listener = WindowInsetsControllerCompat.OnControllableInsetsChangedListener { _, types ->
        control = (types and WindowInsetsCompat.Type.ime()) != 0
    }
    return scope.launch(start = CoroutineStart.UNDISPATCHED) {
        val start = SystemClock.uptimeMillis()
        try {
            controller?.addOnControllableInsetsChangedListener(listener)
            RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.DIAGNOSTIC_PICKER_IME,
                RuntimeDiagnostics.Code.PICKER_IME_HIDE_REQUEST, size = diagnosticPickerImeFlags(view, control),
                sourceEpoch = epoch)
            hideManagedInputIme(view)
            for (atMs in listOf(50L, 250L, 750L)) {
                delay((atMs - (SystemClock.uptimeMillis() - start)).coerceAtLeast(1))
                if (!stillCurrent() || !view.isAttachedToWindow || !view.hasWindowFocus() ||
                    !RuntimeDiagnostics.enabled || RuntimeDiagnostics.currentEpoch() != epoch) break
                RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.DIAGNOSTIC_PICKER_IME,
                    RuntimeDiagnostics.Code.PICKER_IME_SAMPLE, count = SystemClock.uptimeMillis() - start,
                    size = diagnosticPickerImeFlags(view, control), sourceEpoch = epoch)
            }
        } finally {
            controller?.removeOnControllableInsetsChangedListener(listener)
        }
    }
}
