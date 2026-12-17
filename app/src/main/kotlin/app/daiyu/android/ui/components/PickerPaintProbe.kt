package app.daiyu.android.ui.components

import android.view.Window
import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider
import app.daiyu.android.BuildConfig
import app.daiyu.android.MainActivity

/** Main-thread, visit-scoped observation only. The driver reads motion outside Compose;
 * never invalidate a cached picker layer just to count its animation frames. */
internal interface PickerPaintProbe {
    fun attach(assistant: Boolean, window: Window, progress: () -> Float, settled: () -> Boolean, close: () -> Unit)
    fun placed(coordinates: LayoutCoordinates)
    fun painted(populated: Boolean)
    fun disposed()
}

@Composable
internal fun Modifier.pickerPaintProbe(assistant: Boolean, ready: Boolean, populated: Boolean): Modifier {
    if (!BuildConfig.APPLICATION_ID.endsWith(".synthetic")) return this
    val probe = (LocalActivity.current as? MainActivity)?.replayPickerProbe ?: return this
    val window = (LocalView.current.parent as? DialogWindowProvider)?.window ?: return this
    // Both real selectors use PreviewDialog(bottomSheet = true), sharing its actual Animatable.
    val motion = rememberDialogEnterProgress(largeScreen = false)
    val dismiss = androidx.compose.runtime.rememberUpdatedState(checkNotNull(LocalReplayPickerDismiss.current))
    DisposableEffect(probe, window) {
        probe.attach(assistant, window, { motion.value }, { motion.value == 1f && !motion.isRunning }, { dismiss.value.invoke() })
        onDispose { probe.disposed() }
    }
    return onGloballyPositioned(probe::placed).drawWithContent {
        drawContent()
        if (ready && size.width > 0 && size.height > 0) probe.painted(populated)
    }
}
