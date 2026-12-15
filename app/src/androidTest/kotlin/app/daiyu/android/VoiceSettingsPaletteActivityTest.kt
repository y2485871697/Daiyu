package app.daiyu.android

import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.data.model.AppearanceThemeMode
import app.daiyu.android.ui.app.AgentAppTheme
import app.daiyu.android.ui.components.OptionSelectionItem
import app.daiyu.android.ui.components.UsagePalette
import top.yukonga.miuix.kmp.theme.MiuixTheme
import app.daiyu.android.ui.screens.settings.LocalSettingsPageStyle
import app.daiyu.android.ui.screens.settings.SettingsCard
import app.daiyu.android.ui.screens.settings.SettingsScaffoldPage

class VoiceSettingsPaletteActivityTest : WiredActivityTestCase() {
    override val requiresWindowDraw = true
    private var settingsStyle = false

    private fun mount(appearance: AppearanceSettings, reference: Boolean, title: String = "豆包语音") {
        settingsStyle = false
        val visit = Any()
        mainThread { activity.setContent { key(visit) {
            AgentAppTheme(appearance, applyInterfaceScale = false) {
                Box(Modifier.fillMaxSize().safeDrawingPadding().testTag("voice-theme-sample")) {
                    if (reference) SettingsScaffoldPage(title, onBack = {}) {
                        item { SettingsCard(Modifier.testTag("voice-theme-card")) { cardContent() } }
                    } else VoicePersonalScaffold(title, onBack = {}, enabled = true) {
                        item { VoiceSettingsCard(Modifier.testTag("voice-theme-card")) { cardContent() } }
                    }
                }
            }
        } } }
        awaitUniqueTag("voice-theme-card")
        awaitVisualIdle()
    }

    @Composable
    private fun cardContent() {
        val grouped = LocalSettingsPageStyle.current
        SideEffect { settingsStyle = grouped }
        Spacer(Modifier.height(64.dp))
    }

    private fun sample(tag: String, background: Boolean): Color {
        val pixels = node(tag).captureToImage().toPixelMap()
        return pixels[if (background) 2 else pixels.width / 2, pixels.height / 2]
    }

    private fun assertColor(expected: Color, actual: Color) {
        assertEquals(expected.red, actual.red, .025f)
        assertEquals(expected.green, actual.green, .025f)
        assertEquals(expected.blue, actual.blue, .025f)
    }

    fun testPersonalScaffoldKeepsSettingsCardsWithinStudioGuttersAcrossThemeChanges() {
        for (dark in listOf(false, true)) {
            for (pureBlack in if (dark) listOf(false, true) else listOf(false)) {
                val appearance = AppearanceSettings(
                    themeMode = if (dark) AppearanceThemeMode.DARK else AppearanceThemeMode.LIGHT,
                    pureBlackEnabled = pureBlack,
                )
                mount(appearance, reference = true)
                val expectedBackground = sample("voice-theme-sample", background = true)
                if (dark && pureBlack) assertColor(Color.Black, expectedBackground)
                val expectedCard = sample("voice-theme-card", background = false)
                val studioBackground = if (dark) Color(0xFF17151E) else expectedBackground
                for (title in listOf("豆包语音", "同步音色名额", "导入已有声音", "用录音制作声音")) {
                    mount(appearance, reference = false, title = title)
                    assertTrue("$title enables the settings card style", settingsStyle)
                    assertColor(studioBackground, sample("voice-theme-sample", background = true))
                    assertColor(expectedCard, sample("voice-theme-card", background = false))
                    val actual = node("voice-theme-card").fetchSemanticsNode().boundsInRoot
                    val list = node("page:$title").fetchSemanticsNode().boundsInRoot
                    assertEquals(list.left, actual.left, 1f)
                    assertEquals(list.width, actual.width, 1f)
                }
                // The account editor owns its toolbar, scrolling body and pure-black override.
                val draft = DoubaoAccessDraft()
                mainThread { activity.setContent {
                    AgentAppTheme(appearance, applyInterfaceScale = false) {
                        DoubaoAccountForm("", draft, savedKey = "", hasSavedAccess = false,
                            enabled = true, current = { true }, busy = false, onBack = {},
                            onEdit = {}, onSave = { error("Unexpected save") }, notices = {})
                    }
                } }
                awaitUniqueTag("page:声音复刻账户")
                val surface = if (dark) Color(0xFF24212D) else Color.White
                for (mode in listOf("form", "compact")) {
                    if (mode == "compact") node("voice-account-compact").scrollToVisible().performClick()
                    node("voice-account-$mode").assertIsSelected()
                    awaitVisualIdle()
                    assertColor(if (pureBlack) Color.Black else studioBackground, sample("voice-account", true))
                    val body = node("page:声音复刻账户").fetchSemanticsNode().boundsInRoot
                    val speech = node("voice-account-speech-card").fetchSemanticsNode().boundsInRoot
                    assertTrue(speech.left > body.left && speech.right < body.right)
                    assertEquals(body.center.x, speech.center.x, 1f)
                    for (tag in listOf("voice-account-speech-card", "voice-account-credentials-card")) {
                        val card = reveal(tag, "声音复刻账户").fetchSemanticsNode().boundsInRoot
                        assertEquals(speech.left, card.left, 1f)
                        assertEquals(speech.right, card.right, 1f)
                        // Sample the inset, away from labels, input fills and the compact divider.
                        val pixels = node(tag).captureToImage().toPixelMap()
                        assertColor(surface, pixels[pixels.width / 50, pixels.height / 2])
                    }
                }
            }
        }
        assertEquals(0, fixture.opens.get())
    }

    fun testUnconfiguredHomeSharesSettingsBackgroundAndKeepsItsActions() {
        for (dark in listOf(false, true)) {
            val appearance = AppearanceSettings(
                themeMode = if (dark) AppearanceThemeMode.DARK else AppearanceThemeMode.LIGHT,
            )
            mount(appearance, reference = true)
            val expected = if (dark) Color(0xFF17151E) else sample("voice-theme-sample", background = true)
            var configured = 0
            mainThread { activity.setContent {
                AgentAppTheme(appearance, applyInterfaceScale = false) {
                    Box(Modifier.fillMaxSize().safeDrawingPadding().testTag("voice-theme-sample")) {
                        VoicePersonalEmptyPage(isCurrent = { true }, onConfigure = { configured++ }, onBack = {})
                    }
                }
            } }
            awaitUniqueTag("voice-account-empty")
            awaitVisualIdle()
            assertColor(expected, sample("voice-theme-sample", background = true))
            node("voice-account-menu").assertIsDisplayed()
            reveal("voice-account-configure", "豆包语音").assertIsEnabled().performClick()
            ui.waitForIdle()
            assertEquals(1, configured)
            node("voice-account-menu").performClick()
            awaitUniqueTag("voice-personal-action:ACCOUNT")
            node("voice-personal-action:SYNC").assertIsNotEnabled()
            node("voice-personal-action:ACCOUNT").performClick()
            ui.waitUntil(5_000) { configured == 2 }
        }
        assertEquals(0, fixture.opens.get())
    }

    fun testQuotaChoicesUseSheetFillAndKeepSelectionAndDisabledActions() {
        for (dark in listOf(false, true)) {
            val selected = mutableStateOf(false)
            var choices = 0
            val appearance = AppearanceSettings(
                themeMode = if (dark) AppearanceThemeMode.DARK else AppearanceThemeMode.LIGHT,

            )
            mainThread { activity.setContent {
                AgentAppTheme(appearance, applyInterfaceScale = false) {
                    CompositionLocalProvider(LocalSettingsPageStyle provides true) {
                        Column(Modifier.fillMaxSize().safeDrawingPadding()
                            .background(MiuixTheme.colorScheme.surfaceContainerHigh)) {
                            Spacer(Modifier.padding(horizontal = 16.dp).fillMaxWidth().height(48.dp)
                                .background(Brush.linearGradient(UsagePalette(dark).sheet)).testTag("quota-fill-reference"))
                            OptionSelectionItem("名额", selected.value, cardStyle = true,
                                modifier = Modifier.padding(horizontal = 16.dp).testTag("quota-fill-choice")) {
                                choices++; selected.value = true
                            }
                            OptionSelectionItem("不可用", selected = false, cardStyle = true, enabled = false,
                                modifier = Modifier.testTag("quota-disabled")) { choices++ }
                        }
                    }
                }
            } }
            awaitUniqueTag("quota-fill-choice")
            awaitVisualIdle()
            fun fill(tag: String): Color {
                val pixels = node(tag).captureToImage().toPixelMap()
                return pixels[pixels.width * 3 / 4, pixels.height / 2]
            }
            assertColor(fill("quota-fill-reference"), fill("quota-fill-choice"))
            node("quota-fill-choice").assertIsNotSelected().performClick().assertIsSelected()
            assertColor(UsagePalette(dark).selectionContainer, fill("quota-fill-choice"))
            assertEquals(1, choices)
            node("quota-disabled").assertIsNotEnabled().performTouchInput { click() }
            assertEquals(1, choices)
        }
        assertEquals(0, fixture.opens.get())
    }

}
