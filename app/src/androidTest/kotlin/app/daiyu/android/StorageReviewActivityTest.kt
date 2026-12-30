package app.daiyu.android

import android.graphics.Bitmap
import androidx.activity.compose.setContent
import androidx.compose.ui.test.*
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.spacemanagement.StorageUsage
import app.daiyu.android.ui.app.AgentAppTheme
import app.daiyu.android.ui.screens.settings.StorageSettingsScreen
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class StorageReviewActivityTest : WiredActivityTestCase() {
    fun testReviewReusesCompletedScan() {
        val scans = AtomicInteger()
        mainThread {
            activity.setContent {
                AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                    StorageSettingsScreen(onBack = {}, scan = { context ->
                        scans.incrementAndGet()
                        StorageUsage.scan(context)
                    })
                }
            }
        }
        ui.waitUntil(20_000) {
            ui.onAllNodes(hasTestTag("storage-review") and isEnabled()).fetchSemanticsNodes().size == 1
        }
        captureStorage("overview")
        node("storage-review").performClick()
        awaitUniqueTag("storage-panel:REVIEW")
        node("storage-check:TEMP").assertIsDisplayed()
        node("storage-check:DELIVERY").assertIsDisplayed()
        node("storage-check:APT").assertIsDisplayed()
        captureStorage("review")
        assertEquals(1, scans.get())
    }

    private fun captureStorage(name: String) {
        awaitVisualIdle()
        instrumentation.waitForIdleSync()
        val image = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            val dir = File(checkNotNull(activity.getExternalFilesDir(null)), "visual-diagnostics")
            check(dir.isDirectory || dir.mkdirs())
            File(dir, "storage-$name.png").outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally { image.recycle() }
    }
}
