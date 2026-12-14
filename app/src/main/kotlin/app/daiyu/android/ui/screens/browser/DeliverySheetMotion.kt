package app.daiyu.android.ui.screens.browser

import androidx.activity.BackEventCompat
import androidx.activity.ComponentDialog
import androidx.activity.OnBackPressedCallback
import androidx.activity.findViewTreeOnBackPressedDispatcherOwner
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import app.daiyu.android.diagnostics.ChatGeometryTrace
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

// One transform for the whole sheet, including the WebView. Scaling the inner content
// separately from the surface exposes the surface and amplifies residual back progress.
internal class DeliverySheetMotion {
    private val easing = CubicBezierEasing(.1f, .1f, 0f, 1f)
    private var progress by mutableFloatStateOf(0f)
    val moving get() = progress != 0f
    fun modifier(sheetOffset: () -> Float) = Modifier.graphicsLayer {
        val factor = if (size.width > 0f) 1f - progress * (48.dp.toPx() / size.width).coerceAtMost(.2f) else 1f
        transformOrigin = TransformOrigin(.5f, 1f)
        // Material applies the draggable offset *inside* this layer. The visible
        // bottom is height + offset, not height. Undo only the offset lost to scale.
        translationY = if (factor == 1f) 0f else sheetOffset() * (1f - factor)
        scaleX = factor
        scaleY = factor
    }

    @Composable
    fun Bind(attempt: Long, dismiss: suspend () -> Unit) {
        val view = LocalView.current
        val close by rememberUpdatedState(dismiss)
        val currentAttempt by rememberUpdatedState(attempt)
        val scope = rememberCoroutineScope()
        DisposableEffect(view, this@DeliverySheetMotion) {
            // Never register against the Activity. A missing dialog owner leaves the
            // standard Material callback and its dismissal semantics untouched.
            val dialog = view.findViewTreeOnBackPressedDispatcherOwner() as? ComponentDialog
                ?: return@DisposableEffect onDispose { }
            var restore: Job? = null
            var closing = false
            fun trace(phase: String) {
                if (ChatGeometryTrace.active) ChatGeometryTrace.sample("delivery_html_preview",
                    "attempt" to currentAttempt, "phase" to phase, "progress" to progress)
            }
            fun reset() {
                restore?.cancel()
                restore = null
                progress = 0f
            }
            val callback = object : OnBackPressedCallback(true) {
                override fun handleOnBackStarted(backEvent: BackEventCompat) {
                    if (closing) return
                    reset()
                    handleOnBackProgressed(backEvent)
                    trace("back_start")
                }
                override fun handleOnBackProgressed(backEvent: BackEventCompat) {
                    if (!closing) progress = easing.transform(backEvent.progress.coerceIn(0f, 1f))
                }
                override fun handleOnBackCancelled() {
                    if (closing) return
                    restore?.cancel()
                    trace("back_cancel")
                    restore = scope.launch {
                        if (progress > 0f) animate(progress, 0f, animationSpec = tween(160)) { value, _ ->
                            progress = value
                        }
                        progress = 0f
                        trace("back_restored")
                    }
                }
                override fun handleOnBackPressed() {
                    if (closing) return
                    closing = true
                    restore?.cancel()
                    scope.launch {
                        try { close() } finally { closing = false; reset() }
                    }
                }
            }
            val lifecycle = dialog.lifecycle
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_STOP) reset()
            }
            lifecycle.addObserver(observer)
            dialog.onBackPressedDispatcher.addCallback(dialog, callback)
            onDispose {
                callback.remove()
                lifecycle.removeObserver(observer)
                reset()
            }
        }
    }
}
