package app.daiyu.android.ui.components

import app.daiyu.android.ui.haptics.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider

// Page section gaps do not belong inside bottom-sheet content.
internal val LocalReplayPickerDismiss = staticCompositionLocalOf<(() -> Unit)?> { null }
internal val LocalBottomSheetContent = staticCompositionLocalOf { false }

/** Shared window coordinates for preview overlays; design insets are applied by each surface. */
@Composable
internal fun PreviewDialog(onDismiss: () -> Unit, scrimColor: Color? = null, scrimBlurRadius: Float = 0f,
    bottomSheet: Boolean = false, onOutsideDismiss: () -> Unit = onDismiss, dismissEnabled: Boolean = true,
    automaticPopup: app.daiyu.android.diagnostics.PopupPerformanceCapture.Type? = null,
    content: @Composable BoxWithConstraintsScope.() -> Unit) {
    val density = LocalDensity.current
    val inheritedDimStack = LocalDialogDimStack.current
    val dialogDimStack = inheritedDimStack ?: remember { DialogDimStack() }
    val motion = remember(bottomSheet) { if (bottomSheet) BottomSheetMotion() else null }
    val requestDismiss: () -> Unit = {
        if (dismissEnabled) motion?.requestDismiss(BottomSheetDismissSource.System) ?: onDismiss()
    }
    PreviewWindowDialog(onDismissRequest = requestDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false,
            dismissOnBackPress = dismissEnabled, dismissOnClickOutside = dismissEnabled)) {
        app.daiyu.android.diagnostics.ObserveDialogFrames(if (bottomSheet) "sheet" else "dialog", automaticPopup)
        val window = (LocalView.current.parent as? DialogWindowProvider)?.window
        val dimAmount = remember(window) { window?.attributes?.dimAmount ?: 0f }
        DisposableEffect(window, bottomSheet) {
            window?.setDimAmount(0f)
            if (bottomSheet) window?.setWindowAnimations(0) else window?.usePlatformDialogFade()
            // Measure the sheet against the full window, including the API26 IME handoff.
            if (bottomSheet) {
                window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
                window?.setLayout(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.MATCH_PARENT)
            }
            onDispose { }
        }
        DialogMotionProvider(motion, onDismiss, onOutsideDismiss = onOutsideDismiss) {
            Box(Modifier.fillMaxSize().testTag("preview-dialog-viewport").dialogDismissInputGuard()) {
                Box(Modifier.matchParentSize().testTag("preview-dialog-scrim")
                    .then(if (scrimBlurRadius > 0f) Modifier.previewGlassBlur(androidx.compose.ui.graphics.RectangleShape, radius = scrimBlurRadius, saturation = 1f) else Modifier)
                    .previewDialogDimBackground(dialogDimStack, scrimColor ?: Color.Black.copy(alpha = dimAmount), motion)
                    .clickable(enabled = dismissEnabled, interactionSource = remember { MutableInteractionSource() }, indication = null,
                        clickFeedback = false, onClick = {
                        if (dismissEnabled) motion?.requestDismiss(BottomSheetDismissSource.Outside) ?: onOutsideDismiss()
                    }))
                CompositionLocalProvider(LocalDensity provides density, LocalBottomSheetContent provides bottomSheet,
                    LocalReplayPickerDismiss provides (if (app.daiyu.android.BuildConfig.APPLICATION_ID == "app.daiyu.android.synthetic" && bottomSheet) requestDismiss else null),
                    LocalDialogDimStack provides dialogDimStack) {
                    val motion = if (bottomSheet) Modifier.dialogEnterMotion() else Modifier
                    BoxWithConstraints(motion.fillMaxSize()
                        .windowInsetsPadding(WindowInsets.safeDrawing).imePadding(), content = content)
                }
            }
        }
    }
}
