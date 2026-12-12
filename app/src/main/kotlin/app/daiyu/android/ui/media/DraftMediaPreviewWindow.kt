package app.daiyu.android.ui.media

import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.Window
import android.view.WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM
import android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND
import android.view.WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
import android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
import android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
import android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
import android.view.WindowManager.LayoutParams.FLAG_SECURE
import android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
import androidx.activity.ComponentDialog
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCompositionContext
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat

/** Touches still reach the preview, but the composer keeps its window focus and IME. */
@Composable
internal fun DraftMediaPreviewWindow(content: @Composable () -> Unit) {
    val host = LocalView.current
    val parent = rememberCompositionContext()
    val currentContent by rememberUpdatedState(content)
    DisposableEffect(host, parent) {
        val dialog = ComponentDialog(host.context, app.daiyu.android.R.style.Theme_Daiyu_DraftMediaPreview)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val window = checkNotNull(dialog.window)
        window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        window.clearFlags(FLAG_DIM_BEHIND)
        // Keep the editor focused, but draw and intercept touches above the IME.
        // Combining these flags would instead place this window behind the IME.
        window.clearFlags(FLAG_ALT_FOCUSABLE_IM)
        window.addFlags(FLAG_NOT_FOCUSABLE)
        window.setSoftInputMode(SOFT_INPUT_ADJUST_NOTHING)
        val hostFlags = (host.rootView.layoutParams as? android.view.WindowManager.LayoutParams)?.flags ?: 0
        if (hostFlags and FLAG_SECURE != 0) window.addFlags(FLAG_SECURE)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.addFlags(FLAG_LAYOUT_IN_SCREEN)
        // Keep the preview's frame independent of whichever insets the editor window fits.
        window.attributes = window.attributes.apply {
            if (Build.VERSION.SDK_INT >= 30) {
                setFitInsetsTypes(0)
                layoutInDisplayCutoutMode = LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else if (Build.VERSION.SDK_INT >= 28) layoutInDisplayCutoutMode = LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        val preview = ComposeView(host.context).apply {
            setParentCompositionContext(parent)
            setContent { currentContent() }
        }
        dialog.setContentView(preview)
        window.setLayout(MATCH_PARENT, MATCH_PARENT)
        dialog.show()
        onDispose { dialog.dismiss(); preview.disposeComposition() }
    }
}
