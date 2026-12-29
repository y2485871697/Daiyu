package app.daiyu.android

import androidx.activity.compose.setContent
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.data.model.AppearanceThemeMode
import app.daiyu.android.proxy.ProxyRuntime
import app.daiyu.android.ui.app.AgentAppTheme
import app.daiyu.android.ui.screens.settings.DaiyuSettingsScreen
import java.io.File

class ProxySettingsActivityTest : WiredActivityTestCase() {
    private fun capture(name: String, sheet: Boolean = false) {
        ui.waitForIdle()
        val image = (if (sheet) node("chat-selection-sheet") else ui.onRoot()).captureToImage().asAndroidBitmap()
        File(activity.filesDir, "proxy-$name.png").outputStream().use {
            check(image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
        }
    }
    fun testChannelPickerScrollsAndUsesIds() {
        val names = listOf("WorkBuddy 国内版", "WorkBuddy 国际版", "Raccoon", "CodeArts", "LobsterAI", "Qoder 国际版",
            "Qoder 国内版", "TRAE", "Cline", "Loomy", "MiniMax Code", "ZCode", "豆包工作", "Gemini Code Assist")
        val providers = names.mapIndexed { index, name ->
            val qr = index in listOf(2, 9, 10, 11, 12)
            val label = when (index) {
                2, 9, 12 -> "扫码授权"
                5, 6, 8, 10 -> "设备授权"
                else -> "网页授权"
            }
            app.daiyu.android.proxy.ProxyProvider("test-$index", name, if (qr) "qr" else "browser", label,
                index in listOf(0, 1, 5, 6, 8, 11), "credits")
        }
        val selected = mutableListOf<String>()
        mainThread {
            activity.setContent {
                AgentAppTheme(AppearanceSettings(themeMode = AppearanceThemeMode.LIGHT), true) {
                    app.daiyu.android.ui.screens.settings.ProxyProviderSheet(providers, {}) { selected.add(it) }
                }
            }
        }
        ui.onNodeWithText("添加渠道").assertIsDisplayed()
        ui.onNodeWithText(names.first()).assertIsDisplayed()
        capture("providers", true)
        ui.onNodeWithText(names.last()).performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("添加渠道").assertIsDisplayed()
        capture("providers-tail", true)
        node("settings-row:${names.last()}").performClick()
        ui.runOnIdle { assertEquals(listOf("test-13"), selected) }
    }
    fun testPreparingDoesNotShowRunning() {
        val state = app.daiyu.android.proxy.ProxyState(busy = true, status = ProxyRuntime.PACKAGES)
        mainThread {
            activity.setContent {
                AgentAppTheme(AppearanceSettings(themeMode = AppearanceThemeMode.LIGHT), true) {
                    app.daiyu.android.ui.screens.settings.SettingsScaffoldPage("反代", {}) {
                        item {
                            app.daiyu.android.ui.screens.settings.SettingsCard {
                                app.daiyu.android.ui.screens.settings.ProxyPowerRow(state) { error("busy") }
                            }
                        }
                    }
                }
            }
        }
        node("proxy-power").assertIsOff().assertIsNotEnabled()
        ui.onNodeWithText(ProxyRuntime.PACKAGES).assertIsDisplayed()
        capture("preparing")
    }
    fun testCreditsScheduleEditor() {
        val commands = mutableListOf<Pair<String, String>>()
        mainThread {
            activity.setContent {
                AgentAppTheme(AppearanceSettings(themeMode = AppearanceThemeMode.LIGHT), true) {
                    app.daiyu.android.ui.screens.settings.SettingsScaffoldPage("积分自动化", {}) {
                        item {
                            app.daiyu.android.ui.screens.settings.ProxyCreditsPanel(
                                app.daiyu.android.proxy.CreditStatus(false, false, false, 0, "interval", 180,
                                    "09:00", "", "UTC", "", emptyList()), false,
                            ) { op, value -> commands.add(op to value) }
                        }
                    }
                }
            }
        }
        node("proxy-auto").assertIsOff()
        capture("credits")
        node("settings-row:托管节奏").performClick()
        capture("schedule", true)
        ui.onNodeWithText("每日定点").performClick()
        node("credits-value").performTextReplacement("08:45")
        ui.onNodeWithText("保存").performClick()
        ui.runOnIdle { assertEquals(listOf("credits_daily" to "08:45"), commands) }
    }
    fun testNoEnvironmentDoesNotStart() {
        mainThread {
            activity.setContent {
                AgentAppTheme(AppearanceSettings(themeMode = AppearanceThemeMode.LIGHT), true) {
                    DaiyuSettingsScreen(onBack = {}, onRoute = { error("not local") })
                }
            }
        }
        reveal("settings-row:反代", "设置").performClick()
        node("proxy-power").assertIsOff()
        capture("home")
        node("proxy-power").performClick()
        ui.waitUntil(20000) { !ProxyRuntime.state.value.busy && ProxyRuntime.state.value.status == "需要 Linux 环境" }
        node("proxy-power").assertIsOff()
        assertFalse(ProxyRuntime.state.value.running)
        assertTrue(ProxyRuntime.state.value.channels.isEmpty())
        capture("missing")
        val usage = reveal("settings-row:用量统计", "反代")
        fun scroll() = node("page:反代").fetchSemanticsNode().config[
            androidx.compose.ui.semantics.SemanticsProperties.VerticalScrollAxisRange].value()
        val offset = scroll()
        assertTrue("Must leave the top before testing return", offset > 0f)
        val top = usage.fetchSemanticsNode().boundsInRoot.top
        capture("before-back")
        usage.performClick()
        ui.onNodeWithText("暂无用量数据").assertIsDisplayed()
        ui.onNodeWithText("请求次数").assertDoesNotExist()
        capture("usage")
        ui.onNodeWithContentDescription(activity.getString(R.string.action_back)).performClick()
        fun assertRestored(name: String) {
            awaitUniqueTag("page:反代")
            ui.waitForIdle()
            capture(name)
            // Do not reveal/scroll on return: measure the real first visible position.
            assertEquals("$name: scroll", offset, scroll(), 1f)
            assertEquals("$name: usage Y", top, usage.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top, 1f)
        }
        assertRestored("after-back")
        usage.performClick()
        awaitUniqueTag("page:用量统计")
        androidx.test.espresso.Espresso.pressBack()
        assertRestored("system-back")
    }
}
