package app.daiyu.android

import androidx.activity.compose.setContent
import androidx.compose.runtime.key
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextLayoutResult
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.data.model.AppearanceThemeMode
import app.daiyu.android.data.repository.UsageStatsSnapshot
import app.daiyu.android.ui.app.AgentAppTheme
import app.daiyu.android.ui.app.resolveAppearanceActions
import app.daiyu.android.ui.screens.stats.UsageStatsScreen

class UsageTabColorActivityTest : WiredActivityTestCase() {
    fun testUsageTabsUseSettingsActionColorsInLightAndDarkThemes() {
        for (dark in listOf(false, true)) {
            val colors = resolveAppearanceActions(dark)
            mainThread { activity.setContent {
                AgentAppTheme(AppearanceSettings(themeMode = if (dark) AppearanceThemeMode.DARK else AppearanceThemeMode.LIGHT),
                    applyInterfaceScale = false) {
                    // Each palette starts on the overview, independent of the previous selected tab.
                    key(dark) { UsageStatsScreen(onBack = {}, load = { UsageStatsSnapshot() }) }
                }
            } }
            for (label in listOf(R.string.stats_tab_overview, R.string.stats_tab_models)) {
                val title = activity.getString(label)
                val active = node("usage-tab:$title").assertIsDisplayed()
                if (label == R.string.stats_tab_models) active.performClick()
                ui.mainClock.advanceTimeBy(300)
                awaitVisualIdle()
                active.assertIsSelected()
                val pixels = captureScreenNode(active).toPixelMap()
                assertEquals("selected tab fill: $title, dark=$dark", (if (dark) colors.primary else Color.White).toArgb(),
                    // Sample the center strip below the label, not the leading icon in English.
                    pixels[pixels.width / 2, pixels.height * 5 / 6].toArgb())
                val layouts = mutableListOf<TextLayoutResult>()
                ui.onNodeWithText(title, useUnmergedTree = true)
                    .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
                assertEquals(if (dark) colors.onPrimary else Color(0xFF6C5189), layouts.single().layoutInput.style.color)
            }
        }
    }
}
