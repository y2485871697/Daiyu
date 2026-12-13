package app.daiyu.android

import android.util.Log
import android.webkit.WebView
import androidx.activity.compose.setContent
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.delivery.DeliveryHtmlDocument
import app.daiyu.android.diagnostics.ChatGeometryTrace
import app.daiyu.android.ui.app.AgentAppTheme
import app.daiyu.android.ui.screens.browser.DeliveryHtmlBrowser
import org.json.JSONObject
import java.util.concurrent.ConcurrentLinkedQueue

/** Replays the reported file in the production delivery sheet, not in a standalone browser. */
class DeliveryHtmlPreviewActivityTest : WiredActivityTestCase() {
    fun testReportedNavPreviewPaintsMoreThanAFlatBackground() {
        val name = "Daiyu-Nav-Line-Preview.html"
        val markup = instrumentation.context.assets.open("delivery/$name").bufferedReader().use { it.readText() }
        val phases = ConcurrentLinkedQueue<JSONObject>()
        val observer = ChatGeometryTrace.observe { row ->
            if (row.optString("event") == "delivery_html_preview") phases.add(row)
        }
        val webViewVersion = WebView.getCurrentWebViewPackage()?.versionName ?: "unknown"
        try {
            val document = DeliveryHtmlDocument(name, markup)
            mainThread {
                activity.setContent {
                    AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                        DeliveryHtmlBrowser(document, onDismiss = {})
                    }
                }
            }
            awaitUniqueTag("delivery-html-browser")
            awaitNodeWindowFocus(node("delivery-html-browser"))
            ui.waitUntil(15_000) {
                phases.any { it.optString("phase") in setOf("visual_state_ready", "main_frame_error", "renderer_crashed", "renderer_gone") }
            }
            assertTrue("WebView did not reach a drawable state: $phases",
                phases.any { it.optString("phase") == "visual_state_ready" })
            val webView = node("delivery-html-webview").assertIsDisplayed()
            val pixels = webView.captureToImage().toPixelMap()
            var light = 0
            var ink = 0
            // The fixture has a light surface and dark text. Exclude the edges, which may clip at the sheet.
            for (y in pixels.height / 20 until pixels.height * 19 / 20 step maxOf(1, pixels.height / 225)) {
                for (x in pixels.width / 20 until pixels.width * 19 / 20 step maxOf(1, pixels.width / 175)) {
                    val pixel = pixels[x, y]
                    if (minOf(pixel.red, pixel.green, pixel.blue) > 0.80f) light++
                    if (maxOf(pixel.red, pixel.green, pixel.blue) < 0.55f) ink++
                }
            }
            Log.i("DaiyuDeliveryHtmlTest", "viewport=${pixels.width}x${pixels.height} light=$light ink=$ink")
            assertTrue("Sheet opened but fixture content did not paint: light=$light ink=$ink", light > 100 && ink > 20)
        } finally {
            Log.i("DaiyuDeliveryHtmlTest", "webview=$webViewVersion phases=$phases")
            observer.close()
        }
    }
}
