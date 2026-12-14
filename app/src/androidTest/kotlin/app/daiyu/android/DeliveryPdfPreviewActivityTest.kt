package app.daiyu.android

import android.graphics.Color
import android.graphics.pdf.PdfDocument
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.performClick
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.ui.app.AgentAppTheme
import app.daiyu.android.ui.screens.chat.conversation.DeliveryPdfPreview
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class DeliveryPdfPreviewActivityTest : WiredActivityTestCase() {
    fun testTwoPagePdfPaintsBothPagesAndCleansUpOnClose() {
        val folder = java.nio.file.Files.createTempDirectory(activity.cacheDir.toPath(), "delivery-pdf-test-").toFile()
        val pdf = File(folder, "two-pages.pdf")
        val document = PdfDocument()
        try {
            listOf(Color.RED, Color.BLUE).forEachIndexed { index, color ->
                val page = document.startPage(PdfDocument.PageInfo.Builder(240, 320, index + 1).create())
                page.canvas.drawColor(color)
                document.finishPage(page)
            }
            pdf.outputStream().use { document.writeTo(it) }
        } finally { document.close() }
        val staged = AtomicInteger()
        val show = mutableStateOf(true)
        try {
            mainThread { activity.setContent {
                AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                    if (show.value) DeliveryPdfPreview(pdf.name, { staged.incrementAndGet(); pdf },
                        onDismiss = { show.value = false }, onExternalOpen = { error("Unexpected external open") })
                }
            } }
            assertPaintedPage(1, red = true)
            node("delivery-pdf-prev").assertIsNotEnabled()
            node("delivery-pdf-next").assertIsEnabled().assertIsDisplayed().performClick()
            assertPaintedPage(2, red = false)
            node("delivery-pdf-next").assertIsNotEnabled()
            node("delivery-pdf-prev").assertIsEnabled().assertIsDisplayed().performClick()
            assertPaintedPage(1, red = true)
            assertEquals(1, staged.get())
            assertTrue(pdf.exists())
            mainThread { show.value = false }
            ui.waitUntil(5_000) { !folder.exists() }
        } finally {
            mainThread { show.value = false }
            folder.deleteRecursively()
        }
    }

    private fun assertPaintedPage(page: Int, red: Boolean) {
        awaitUniqueTag("delivery-pdf-page")
        node("delivery-pdf-count").assertTextEquals("第 $page 页 · 共 2 页")
        val target = node("delivery-pdf-page").assertContentDescriptionEquals("PDF 第 $page 页")
        val pixels = captureScreenNode(target).toPixelMap()
        val center = pixels[pixels.width / 2, pixels.height / 2]
        val dominant = if (red) center.red else center.blue
        val other = if (red) center.blue else center.red
        assertTrue("Page $page did not render its expected color: $center", dominant > .7f && other < .25f && center.green < .25f)
    }
}
