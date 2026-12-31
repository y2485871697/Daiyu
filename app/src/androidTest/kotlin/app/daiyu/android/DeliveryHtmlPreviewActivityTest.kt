package app.daiyu.android

import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import androidx.activity.BackEventCompat
import androidx.activity.ComponentDialog
import androidx.activity.findViewTreeOnBackPressedDispatcherOwner
import androidx.activity.compose.setContent
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.test.SemanticsNodeInteraction
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.delivery.DeliveryHtmlDocument
import app.daiyu.android.diagnostics.ChatGeometryTrace
import app.daiyu.android.ui.app.AgentAppTheme
import app.daiyu.android.ui.screens.browser.DeliveryHtmlBrowser
import org.json.JSONObject
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicReference

/** Replays the reported file in the production delivery sheet, not in a standalone browser. */
class DeliveryHtmlPreviewActivityTest : WiredActivityTestCase() {
    @OptIn(ExperimentalComposeUiApi::class)
    fun testSoftInkComparesSameStreamInsideDeliverySheet() {
        val name = "Daiyu-Soft-Ink.html"
        val markup = instrumentation.context.assets.open("delivery/$name").bufferedReader().use { it.readText() }
        assertDocumentPaints(name, markup, "h1", "正文追赶对比")
        val target = node("delivery-html-webview")
        val root = (target.fetchSemanticsNode().root as ViewRootForTest).view
        fun inspect(js: String): JSONObject {
            val result = AtomicReference<String>()
            mainThread { checkNotNull(findWebView(root)).evaluateJavascript("(function(){ $js })()") { result.set(it ?: "null") } }
            ui.waitUntil(5_000) { result.get() != null }
            return JSONObject(checkNotNull(result.get()))
        }
        val sample = inspect("""
            const q = s => document.querySelector(s);
            q('[data-rate="0.25"]').click(); q('[data-size="15"]').click();
            const seek=q('#seek');seek.value=1000*158/end;seek.dispatchEvent(new Event('input'));
            const a=q('#old'),b=q('#soft');
            return {count:events[0].batch, mask:Array.from(b.querySelectorAll('span')).some(el=>el.style.webkitMaskImage.includes('gradient')),
                match:a.textContent===b.textContent && a.textContent.length>20, playing, rate,
                fits:document.documentElement.scrollWidth<=innerWidth+1, feedback:q('#beats').textContent};
        """.trimIndent())
        assertTrue(sample.toString(), sample.getBoolean("match") && sample.getBoolean("mask") && sample.getBoolean("fits"))
        assertEquals(3, sample.getInt("count"))
        assertEquals("反馈 1 次", sample.getString("feedback"))
        assertFalse(sample.getBoolean("playing"))
        assertEquals(.25, sample.getDouble("rate"), .001)
        val dir = java.io.File(activity.getExternalFilesDir(null), "visual-diagnostics").apply { mkdirs() }
        val bitmap = captureScreenNode(target).asAndroidBitmap()
        try { java.io.File(dir, "soft-ink.png").outputStream().use {
            check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
        } } finally { bitmap.recycle() }
        val result = inspect("""
            const q=s=>document.querySelector(s);
            const batches=[1,2,6,15].map(n=>{q('[data-size="'+n+'"]').click();return events[0].speed});
            q('#burst').click();const total=packets.reduce((v,p)=>v+p[1],0);
            q('#settings').click();q('#dur').value=65;q('#dur').dispatchEvent(new Event('input'));q('#done').click();
            const seek=q('#seek');seek.value=1000;seek.dispatchEvent(new Event('input'));
            return {total, batches:batches.join(','), dur, equal:q('#old').textContent===q('#soft').textContent, end:time===end};
        """.trimIndent())
        assertEquals("64,50,80,64", result.getString("batches"))
        assertEquals(27, result.getInt("total"))
        assertEquals(65, result.getInt("dur"))
        assertTrue(result.getBoolean("equal") && result.getBoolean("end"))
    }

    fun testReportedNavPreviewPaintsMoreThanAFlatBackground() {
        assertBundledPreviewPaints("Daiyu-Nav-Line-Preview.html", requirePhoneHeight = true)
    }

    fun testReportedContourOriginalPaints() {
        assertBundledPreviewPaints("Daiyu-Nav-Contour.html", requirePhoneHeight = true)
    }

    fun testReportedContourWithExplicitHeightPaints() {
        assertBundledPreviewPaints("Daiyu-Nav-Contour-Fixed.html", requirePhoneHeight = true)
    }

    private fun assertBundledPreviewPaints(name: String, requirePhoneHeight: Boolean) {
        val markup = instrumentation.context.assets.open("delivery/$name").bufferedReader().use { it.readText() }
        assertDocumentPaints(name, markup, selector = "#phone h1", text = "末班车经过的海", requirePhoneHeight = requirePhoneHeight)
    }

    fun testMinimalOfflineHtmlPaintsInTheSameSheet() {
        assertDocumentPaints(
            name = "paint-control.html",
            markup = """<!doctype html><meta name="viewport" content="width=device-width,initial-scale=1">
                <style>body{background:white}h1{color:white;background:#222;padding:24px}</style>
                <h1>Offline control</h1>""".trimIndent(),
            selector = "h1",
            text = "Offline control",
        )
    }

    @OptIn(ExperimentalComposeUiApi::class)
    fun testCancelBothEdgesRestoresExactBoundsWithoutRemountAndCommitClosesOnce() {
        val phases = ConcurrentLinkedQueue<JSONObject>()
        val observer = ChatGeometryTrace.observe { row ->
            if (row.optString("event") == "delivery_html_preview") phases.add(row)
        }
        val dismissed = java.util.concurrent.atomic.AtomicInteger()
        val document = DeliveryHtmlDocument("back.html", "<body style='background:#102f37'>Back</body>")
        try {
            mainThread { activity.setContent {
                AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                    DeliveryHtmlBrowser(document, onDismiss = { dismissed.incrementAndGet() })
                }
            } }
            awaitUniqueTag("delivery-html-webview")
            val page = node("delivery-html-webview")
            awaitNodeWindowFocus(page)
            ui.waitUntil(15_000) { phases.any { it.optString("phase") == "visual_state_ready" } }
            ui.waitForIdle()
            val root = (page.fetchSemanticsNode().root as ViewRootForTest).view
            val original = page.fetchSemanticsNode().boundsInRoot
            lateinit var dialog: ComponentDialog
            lateinit var web: WebView
            mainThread {
                dialog = root.findViewTreeOnBackPressedDispatcherOwner() as ComponentDialog
                web = checkNotNull(findWebView(root))
            }
            for ((index, edge) in listOf(BackEventCompat.EDGE_LEFT, BackEventCompat.EDGE_RIGHT).withIndex()) {
                mainThread {
                    dialog.onBackPressedDispatcher.dispatchOnBackStarted(BackEventCompat(0f, 0f, 0f, edge))
                    dialog.onBackPressedDispatcher.dispatchOnBackProgressed(BackEventCompat(0f, 0f, .55f, edge))
                }
                ui.waitForIdle()
                val during = page.fetchSemanticsNode().boundsInRoot
                assertTrue("The sheet did not follow the gesture", during.width < original.width)
                assertEquals(original.bottom, during.bottom, 1f)
                mainThread { dialog.onBackPressedDispatcher.dispatchOnBackCancelled() }
                ui.waitUntil(5_000) { phases.count { it.optString("phase") == "back_restored" } == index + 1 }
                ui.waitForIdle()
                assertEquals(original, page.fetchSemanticsNode().boundsInRoot)
                mainThread { assertSame(web, findWebView(root)) }
                assertEquals(0, dismissed.get())
            }
            assertEquals(1, phases.count { it.optString("phase") == "created" })
            mainThread { dialog.onBackPressedDispatcher.onBackPressed() }
            ui.waitUntil(5_000) { dismissed.get() > 0 }
            ui.waitForIdle()
            assertEquals(1, dismissed.get())
        } finally { observer.close() }
    }

    private fun assertDocumentPaints(
        name: String,
        markup: String,
        selector: String,
        text: String,
        requirePhoneHeight: Boolean = false,
    ) {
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
            val dom = readFixtureGeometry(webView, selector, text)
            Log.i("DaiyuDeliveryHtmlTest", "fixture=$name dom=$dom")
            val pixels = captureScreenNode(webView).toPixelMap()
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
            Log.i("DaiyuDeliveryHtmlTest", "fixture=$name viewport=${pixels.width}x${pixels.height} light=$light ink=$ink")
            assertTrue("Expected fixture content was not parsed: $dom", dom.optBoolean("expectedText"))
            assertTrue("Expected heading has no layout: $dom",
                dom.optDouble("headingWidth", 0.0) > 0 && dom.optDouble("headingHeight", 0.0) > 0)
            if (requirePhoneHeight) {
                val viewport = dom.optInt("viewportHeight")
                val phone = dom.optInt("phoneHeight")
                assertTrue("The page container collapsed or exceeds the viewport: $dom",
                    viewport > 0 && phone in (viewport / 2)..viewport)
                assertTrue("The heading is clipped despite being in the DOM: $dom", dom.optBoolean("headingHit"))
            }
            assertTrue("Sheet opened but fixture content did not paint: light=$light ink=$ink DOM=$dom",
                light > 100 && ink > 20)
        } finally {
            Log.i("DaiyuDeliveryHtmlTest", "fixture=$name webview=$webViewVersion phases=$phases")
            observer.close()
        }
    }

    @OptIn(ExperimentalComposeUiApi::class)
    private fun readFixtureGeometry(target: SemanticsNodeInteraction, selector: String, text: String): JSONObject {
        val root = (target.fetchSemanticsNode().root as ViewRootForTest).view
        val result = AtomicReference<String>()
        // This inspects only test fixtures packaged in the test APK.
        val script = """
            (function() {
                var heading = document.querySelector(${JSONObject.quote(selector)});
                var rect = heading && heading.getBoundingClientRect();
                var style = heading && getComputedStyle(heading);
                var phone = document.getElementById('phone');
                var phoneRect = phone && phone.getBoundingClientRect();
                var phoneStyle = phone && getComputedStyle(phone);
                var bodyRect = document.body && document.body.getBoundingClientRect();
                var hit = rect && document.elementFromPoint(rect.left + rect.width / 2, rect.top + rect.height / 2);
                return {
                    ready: document.readyState,
                    expectedText: !!heading && heading.textContent.trim() === ${JSONObject.quote(text)},
                    headingX: rect && rect.x, headingY: rect && rect.y,
                    headingWidth: rect && rect.width, headingHeight: rect && rect.height,
                    headingDisplay: style && style.display, headingVisibility: style && style.visibility,
                    headingColor: style && style.color,
                    viewportWidth: innerWidth, viewportHeight: innerHeight,
                    devicePixelRatio: devicePixelRatio,
                    viewportUnit: CSS.supports('height', '100dvh'),
                    standardsMode: document.compatMode === 'CSS1Compat',
                    bodyHeight: bodyRect && bodyRect.height,
                    phoneHeight: phone && phone.clientHeight,
                    phoneWidth: phoneRect && phoneRect.width,
                    phoneTop: phoneRect && phoneRect.top,
                    phoneComputedHeight: phoneStyle && phoneStyle.height,
                    phoneOverflow: phoneStyle && phoneStyle.overflow,
                    headingHit: !!hit && heading.contains(hit),
                    styles: document.styleSheets.length,
                    scriptedRows: document.querySelectorAll('.by').length
                };
            })()
        """.trimIndent()
        mainThread {
            val webView = checkNotNull(findWebView(root)) { "No native WebView under the delivery sheet" }
            assertEquals("Native layout must keep viewport-relative CSS enabled",
                ViewGroup.LayoutParams.MATCH_PARENT, webView.layoutParams.height)
            webView.evaluateJavascript(script) { result.set(it ?: "null") }
        }
        ui.waitUntil(5_000) { result.get() != null }
        return JSONObject(checkNotNull(result.get()))
    }

    private fun findWebView(view: View): WebView? {
        if (view is WebView) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) {
            findWebView(view.getChildAt(i))?.let { return it }
        }
        return null
    }
}
