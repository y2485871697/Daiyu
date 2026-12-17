package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.dp
import app.daiyu.android.BuildConfig
import app.daiyu.android.ui.components.rememberSheetPastRise

/** One main-thread expectation, supplied by the isolated replay. No text or IDs in receipts. */
internal class TimelineBoundaryPaint(val id: String, val expected: String, val sheet: Boolean) {
    var atNs = 0L
    var visiblePx = 0
    var action: (() -> Unit)? = null

    companion object {
        var pending by mutableStateOf<TimelineBoundaryPaint?>(null)
    }
}

@Composable
internal fun Modifier.boundaryPaint(id: String, text: String, sheet: Boolean = false,
    action: (() -> Unit)? = null): Modifier {
    if (BuildConfig.APPLICATION_ID != "app.daiyu.android.synthetic") return this
    val target = TimelineBoundaryPaint.pending ?: return this
    if (target.id != id || target.sheet != sheet || target.expected != text) return this
    val view = LocalView.current
    val window = LocalWindowInfo.current
    val risen = !sheet || rememberSheetPastRise()
    var placed by remember(target) { mutableStateOf<LayoutCoordinates?>(null) }
    return onGloballyPositioned { placed = it }.drawWithContent {
        drawContent()
        if (target.atNs == 0L && risen && window.isWindowFocused && view.isShown && view.hasWindowFocus()) {
            val rect = placed?.takeIf { it.isAttached }?.boundsInWindow()
            if (rect != null && rect.width > 0 && rect.height >= minOf(size.height * .8f, 80.dp.toPx())) {
                target.visiblePx = rect.height.toInt()
                target.action = action
                target.atNs = System.nanoTime()
            }
        }
    }
}
