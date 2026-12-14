package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import app.daiyu.android.diagnostics.RuntimeDiagnostics
import app.daiyu.android.diagnostics.RuntimeDiagnostics.DeleteStep

/** Observe only the existing button hit path, including disabled presses. No coordinates or IDs. */
internal fun Modifier.traceDeleteDown(step: DeleteStep): Modifier =
    if (!RuntimeDiagnostics.enabled) this else pointerInput(step) {
        awaitPointerEventScope {
            while (true) {
                awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                RuntimeDiagnostics.messageDelete(step)
            }
        }
    }
