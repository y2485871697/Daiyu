package app.daiyu.android

import android.graphics.Bitmap
import androidx.activity.compose.setContent
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.data.model.AppearanceThemeMode
import app.daiyu.android.proxy.ProxyRuntime
import app.daiyu.android.ui.app.AgentAppTheme
import app.daiyu.android.ui.screens.settings.ProxySettingsScreen
import java.io.File

/** Run each method in a fresh app process, in order, in the proxy workflow. */
class ProxyRestartActivityTest : WiredActivityTestCase() {
    fun testSeedPreviousEnabledState() {
        ui.waitUntil(20000) { !ProxyRuntime.state.value.busy }
        assertFalse(ProxyRuntime.state.value.enabled)
        // Stand in for a previously confirmed start; the emulator has no selected Linux guest.
        assertTrue(activity.getSharedPreferences("local_proxy", 0).edit()
            .putBoolean("enabled", true).putInt("port", 18178).commit())
    }

    fun testColdStartKeepsEnabledPreferenceAndReportsFailureThenTurnsOff() {
        // Check before composing settings so the test cannot rely on opening the route to start.
        ui.waitUntil(20000) {
            ProxyRuntime.state.value.let { !it.busy && it.enabled && it.status == "需要 Linux 环境" }
        }
        val restored = ProxyRuntime.state.value
        assertFalse(restored.running)
        assertEquals(18178, restored.port)
        mainThread {
            activity.setContent {
                AgentAppTheme(AppearanceSettings(themeMode = AppearanceThemeMode.LIGHT), true) {
                    ProxySettingsScreen(onBack = {})
                }
            }
        }
        node("proxy-power").assertIsOn().assertIsEnabled()
        ui.onNodeWithText("需要 Linux 环境").assertIsDisplayed()
        ui.onNodeWithText("运行中").assertDoesNotExist()
        val image = ui.onRoot().captureToImage().asAndroidBitmap()
        File(activity.filesDir, "restart-setting.png").outputStream().use {
            assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
        node("proxy-power").performClick()
        ui.waitUntil(20000) { ProxyRuntime.state.value.let { !it.busy && !it.enabled } }
        node("proxy-power").assertIsOff()
        assertFalse(activity.getSharedPreferences("local_proxy", 0).getBoolean("enabled", true))
    }

    fun testColdStartAfterManualOffDoesNotStartGateway() {
        ui.waitUntil(20000) { !ProxyRuntime.state.value.busy }
        val state = ProxyRuntime.state.value
        assertFalse(state.enabled)
        assertFalse(state.running)
        assertEquals("未开启", state.status)
        assertEquals(18178, state.port)
    }
}
