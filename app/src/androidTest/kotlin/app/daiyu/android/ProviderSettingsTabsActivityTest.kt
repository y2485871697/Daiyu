package app.daiyu.android

import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.data.model.AppearanceThemeMode
import app.daiyu.android.ui.app.AgentAppTheme
import app.daiyu.android.ui.app.resolveAppearanceActions
import app.daiyu.android.ui.components.subagent.conversationAgentColors
import app.daiyu.android.ui.screens.settings.ProviderSettingsTabs
import app.daiyu.android.ui.screens.settings.ProviderSettingsTheme
import top.yukonga.miuix.kmp.theme.MiuixTheme

class ProviderSettingsTabsActivityTest : WiredActivityTestCase() {
    fun testRoundedSegmentsKeepSelectionColorsAndDisabledBehavior() {
        val saved = fixture.settings.load()
        val appearances = listOf(AppearanceSettings(), AppearanceSettings(pureBlackEnabled = true))
        for (dark in listOf(false, true)) for (appearance in appearances) {
            val selected = mutableStateOf(false)
            val enabled = mutableStateOf(true)
            val selections = mutableListOf<Boolean>()
            var background = Color.Unspecified
            var primary = Color.Unspecified
            var onPrimary = Color.Unspecified
            var secondary = Color.Unspecified
            var onSecondary = Color.Unspecified
            mainThread {
                activity.setContent {
                    AgentAppTheme(appearance.copy(themeMode = if (dark) AppearanceThemeMode.DARK else AppearanceThemeMode.LIGHT), false) {
                        ProviderSettingsTheme {
                            val colors = conversationAgentColors()
                            val accents = resolveAppearanceActions(dark)
                            background = MiuixTheme.colorScheme.surface
                            primary = if (dark) accents.primary else Color.White
                            onPrimary = if (dark) accents.onPrimary else Color(0xff685080)
                            secondary = if (dark) colors.soft else Color(0xffeaeaf0)
                            onSecondary = if (dark) colors.onSoft else Color(0xff626270)
                            Box(Modifier.fillMaxSize().background(background).systemBarsPadding()) {
                                Column(Modifier.fillMaxSize().testTag("provider-tabs-host")) {
                                    ProviderSettingsTabs(selected.value, enabled.value) {
                                        selections += it
                                        selected.value = it
                                    }
                                }
                            }
                        }
                    }
                }
            }
            ui.waitForIdle()
            val host = node("provider-tabs-host")
            fun assertSegments(modelTab: Boolean) {
                val left = node("settings-radio:配置").fetchSemanticsNode().boundsInRoot
                val right = node("settings-radio:模型").fetchSemanticsNode().boundsInRoot
                assertEquals(left.right, right.left, 1f)
                assertEquals(left.width, right.width, 1f)
                assertEquals(left.center.y, right.center.y, 1f)
                val active = if (modelTab) right else left
                val inactive = if (modelTab) left else right
                val origin = host.fetchSemanticsNode().boundsInRoot.topLeft
                val pixels = captureScreenNode(host).toPixelMap()
                val dp = activity.resources.displayMetrics.density
                fun checkFill(x: Float, y: Float, expected: Color) {
                    val actual = pixels[(x - origin.x).toInt(), (y - origin.y).toInt()]
                    val composed = expected.compositeOver(background)
                    assertTrue("segment dark=$dark appearance=$appearance at ($x,$y) expected=$composed actual=$actual",
                        kotlin.math.abs(actual.red - composed.red) < .03f &&
                            kotlin.math.abs(actual.green - composed.green) < .03f &&
                            kotlin.math.abs(actual.blue - composed.blue) < .03f)
                }
                for ((bounds, fill) in listOf(active to primary, inactive to secondary)) {
                    checkFill(bounds.left + 8f * dp, bounds.center.y, fill)
                    checkFill(bounds.right - 8f * dp, bounds.center.y, fill)
                }
                // Inner corner is track, not a square selected fill or a gap between buttons.
                val innerEdge = if (modelTab) active.left + dp else active.right - dp
                checkFill(innerEdge, active.top + dp, secondary)
                checkFill(left.left - dp, left.top - dp, background)
            }
            fun assertText(title: String, expected: Color) {
                val layouts = mutableListOf<TextLayoutResult>()
                ui.onNodeWithText(title, useUnmergedTree = true)
                    .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
                assertEquals(expected, layouts.single().layoutInput.style.color)
            }
            for (modelTab in listOf(false, true, false)) {
                node("settings-radio:${if (modelTab) "模型" else "配置"}").performClick()
                awaitVisualIdle()
                for ((tag, label) in listOf("配置" to "连接配置", "模型" to "模型管理")) {
                    val active = modelTab == (tag == "模型")
                    val tab = node("settings-radio:$tag").assertIsEnabled().assertHeightIsEqualTo(48.dp)
                        .assertWidthIsAtLeast(48.dp).assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab))
                        .assertTextContains(label)
                    if (active) tab.assertIsSelected() else tab.assertIsNotSelected()
                    assertText(label, if (active) onPrimary else onSecondary)
                }
                assertSegments(modelTab)
            }
            assertEquals(listOf(true, false), selections)
            mainThread { enabled.value = false }
            awaitVisualIdle()
            for (tag in listOf("配置", "模型")) {
                node("settings-radio:$tag").assertIsNotEnabled().performTouchInput { click() }
            }
            assertText("连接配置", onPrimary.copy(alpha = .5f))
            assertText("模型管理", onSecondary.copy(alpha = .5f))
            assertSegments(false)
            assertEquals(listOf(true, false), selections)
            node("settings-radio:配置").assertIsSelected()
            node("settings-radio:模型").assertIsNotSelected()
        }
        assertEquals(saved, fixture.settings.load())
        assertEquals(0, fixture.opens.get())
    }
}
