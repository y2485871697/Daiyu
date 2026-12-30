package app.daiyu.android.ui.screens.chat.conversation

import android.view.View
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.positionOnScreen
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import app.daiyu.android.diagnostics.ChatGeometryTrace

/** Layout and inset samples; neither inset is a measurement of the keyboard surface. */
internal class DrawerImeGeometryTrace(private val event: String = "drawer_ime_geometry") {
    private val decorLocation = IntArray(2)
    private var armed = false

    fun reset() { armed = false }

    fun record(view: View, composer: LayoutCoordinates?, drawerBlocksInput: Boolean,
        ime: Int, source: Int, target: Int, nav: Int, composerBottomPadding: Int) {
        val keyboardPresent = maxOf(ime, source, target) > nav
        if (!keyboardPresent && !armed) return
        armed = keyboardPresent
        if (composer == null || !composer.isAttached) return
        val decor = view.rootView
        decor.getLocationOnScreen(decorLocation)
        val windowBottom = decorLocation[1] + decor.height
        // ChatComposer's outer coordinates include its fixed bottom padding, unlike the visible card.
        val composerBottom = composer.positionOnScreen().y + composer.size.height - composerBottomPadding
        if (!composerBottom.isFinite()) return
        val rootInsets = ViewCompat.getRootWindowInsets(view)
        val imeType = WindowInsetsCompat.Type.ime()
        // Unlike the normal deduplicated geometry log, retain stationary pre-draws
        // while the IME endpoints disagree. A missing draw is not a missing callback.
        if (source != target && event == "drawer_ime_geometry") {
            ChatGeometryTrace.sample("ime_compose_predraw", "ime_inset_px" to ime,
                "ime_source_px" to source, "ime_target_px" to target,
                "composer_bottom_px" to composerBottom, "navigation_inset_px" to nav)
        }
        ChatGeometryTrace.record(event, "drawer_blocks_input" to drawerBlocksInput,
            "ime_inset_px" to ime, "ime_source_px" to source, "ime_target_px" to target,
            "navigation_inset_px" to nav, "root_ime_inset_px" to rootInsets?.getInsets(imeType)?.bottom,
            "root_ime_visible" to rootInsets?.isVisible(imeType), "window_bottom_px" to windowBottom,
            "composer_bottom_px" to composerBottom,
            "gap_to_animated_insets_px" to (windowBottom - maxOf(ime, nav) - composerBottom))
    }
}
