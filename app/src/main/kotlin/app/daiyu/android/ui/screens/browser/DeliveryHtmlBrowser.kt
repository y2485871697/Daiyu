package app.daiyu.android.ui.screens.browser

import android.annotation.SuppressLint
import android.content.Context
import android.view.ViewGroup.LayoutParams
import android.view.ViewTreeObserver
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentDialog
import androidx.activity.findViewTreeOnBackPressedDispatcherOwner
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.daiyu.android.R
import app.daiyu.android.browser.ported.ui.chat.StandardChatSheet
import app.daiyu.android.browser.ported.ui.theme.OpenMinisBrowserTheme
import app.daiyu.android.delivery.DeliveryHtmlDocument
import app.daiyu.android.diagnostics.ChatGeometryTrace
import app.daiyu.android.diagnostics.WindowFramePerformance
import app.daiyu.android.ui.haptics.material.IconButton
import top.yukonga.miuix.kmp.theme.MiuixTheme

// This preview uses the browser's sheet but never loads a delivered file into a task/network tab.
private const val OFFLINE_HTML_PREFIX = "<!doctype html><meta charset=utf-8><meta http-equiv=\"Content-Security-Policy\" " +
    "content=\"default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; " +
    "img-src data: blob:; font-src data:; media-src data: blob:; base-uri 'none'; form-action 'none'\">"

// Report only lifecycle, dimensions and numeric errors, never a filename, URL or page content.
private fun htmlPreviewTrace(attempt: Long, phase: String, view: WebView? = null, error: Int? = null) {
    if (!ChatGeometryTrace.active) return
    ChatGeometryTrace.sample("delivery_html_preview", "attempt" to attempt, "phase" to phase,
        "width_px" to view?.width, "height_px" to view?.height, "attached" to view?.isAttachedToWindow,
        "error_code" to error)
}

// Time the constructor alone. The view may be remounted after pause; measure each
// factory call instead of counting the time while the host was in the background.
private fun createPreviewView(context: Context, attempt: Long): WebView {
    if (!ChatGeometryTrace.active) return WebView(context)
    htmlPreviewTrace(attempt, "factory_entered")
    val start = System.nanoTime()
    val view = WebView(context)
    val elapsed = System.nanoTime() - start
    ChatGeometryTrace.sample("delivery_html_preview", "attempt" to attempt,
        "phase" to "webview_constructed", "constructor_ns" to elapsed)
    return view
}

// Predictive back can move graphics layers without a new layout. Compare both
// bounds in the sheet root during drawing, not just on size/placement callbacks.
// This is geometry, not a pixel readback or a gesture interceptor.
private class PreviewEdgeProbe {
    var panel: LayoutCoordinates? = null
    var page: LayoutCoordinates? = null
    private var last: List<Int>? = null

    fun sample(attempt: Long, inset: Int, correction: Float) {
        val outer = panel?.takeIf { it.isAttached } ?: return
        val inner = page?.takeIf { it.isAttached } ?: return
        val root = outer.findRootCoordinates()
        if (inner.findRootCoordinates() !== root) return
        val a = outer.localToRoot(Offset.Zero)
        val b = outer.localToRoot(Offset(outer.size.width.toFloat(), outer.size.height.toFloat()))
        val c = inner.localToRoot(Offset.Zero)
        val d = inner.localToRoot(Offset(inner.size.width.toFloat(), inner.size.height.toFloat()))
        // Quantize to 1/10 px; repeated static frames must not evict the transition.
        val values = listOf(root.size.width, root.size.height, inset, outer.size.width, inner.size.width,
            inner.size.height, (a.x * 10).toInt(), ((root.size.width - b.x) * 10).toInt(),
            ((root.size.height - inset - b.y) * 10).toInt(), ((c.x - a.x) * 10).toInt(),
            ((b.x - d.x) * 10).toInt(), ((b.y - d.y) * 10).toInt(), (correction * 10).toInt())
        if (values == last) return
        last = values
        ChatGeometryTrace.sample("delivery_html_preview", "attempt" to attempt, "phase" to "edge_draw",
            "root_w" to values[0], "root_h" to values[1], "inset_b" to values[2],
            "panel_w" to values[3], "page_w" to values[4], "page_h" to values[5],
            "panel_l_x10" to values[6], "panel_r_x10" to values[7], "panel_b_x10" to values[8],
            "gap_l_x10" to values[9], "gap_r_x10" to values[10], "gap_b_x10" to values[11],
            "correction_x10" to values[12])
    }
}

@SuppressLint("SetJavaScriptEnabled") // Inline interactions run with no network, file access or native bridge.
@Composable
internal fun DeliveryHtmlBrowser(document: DeliveryHtmlDocument, onDismiss: () -> Unit) {
    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    var revision by remember(document) { mutableIntStateOf(0) }
    val attempt = remember(document, revision) {
        val id = if (revision == 0) document.openAttempt ?: ChatGeometryTrace.newId() else ChatGeometryTrace.newId()
        htmlPreviewTrace(id, "composition_entered")
        id
    }
    LaunchedEffect(attempt, lifecycleState) {
        if (ChatGeometryTrace.active) ChatGeometryTrace.sample("delivery_html_preview", "attempt" to attempt,
            "phase" to "host_lifecycle", "resumed" to lifecycleState.isAtLeast(Lifecycle.State.RESUMED))
    }
    DisposableEffect(attempt) {
        htmlPreviewTrace(attempt, "host_effect")
        onDispose { }
    }
    OpenMinisBrowserTheme(darkTheme = MiuixTheme.colorScheme.surface.luminance() < 0.5f) {
        val motion = remember(document) { DeliverySheetMotion() }
        StandardChatSheet(title = stringResource(R.string.om_browser_title), onDismiss = onDismiss,
            sheetModifier = motion::modifier, bindBack = { dismiss -> motion.Bind(attempt, dismiss) }) {
            // Material stretches the sheet surface on overshoot but counter-scales its
            // contents. Measure the unscaled parent, never the layer we correct below.
            val safeDrawing = WindowInsets.safeDrawing
            val density = LocalDensity.current
            val bottomGap = remember(document) { mutableFloatStateOf(0f) }
            val edgeProbe = remember(attempt) {
                htmlPreviewTrace(attempt, "sheet_entered")
                PreviewEdgeProbe()
            }
            val host = LocalView.current
            // One latch per dialog. Refresh, resize and predictive back must not detach a live page.
            var sheetInView by remember(host) { mutableStateOf(false) }
            DisposableEffect(host) {
                // Observe the actual Material dialog, never the underlying Activity window.
                val window = (host.findViewTreeOnBackPressedDispatcherOwner() as? ComponentDialog)?.window
                val metrics = WindowFramePerformance.forContext(host.context)
                if (window != null) metrics?.registerWindow(window, "html-sheet")
                onDispose { if (window != null) metrics?.unregisterWindow(window) }
            }
            DisposableEffect(host, edgeProbe, safeDrawing, density) {
                htmlPreviewTrace(attempt, "sheet_effect")
                var firstDraw = true
                val tree = host.viewTreeObserver
                val listener = ViewTreeObserver.OnDrawListener {
                    if (firstDraw) {
                        firstDraw = false
                        htmlPreviewTrace(attempt, "sheet_draw_started")
                    }
                    // Read the translated panel in the draw pass, even with diagnostics off.
                    // Starting Chromium's first frame mid-slide can stall the shared renderer.
                    if (!sheetInView) {
                        val panel = edgeProbe.panel
                        if (panel != null && panel.isAttached && panel.size.height > 0) {
                            val rootHeight = panel.findRootCoordinates().size.height
                            val bottom = panel.localToRoot(Offset(0f, panel.size.height.toFloat())).y
                            if (rootHeight > 0 && bottom > 0f && bottom <= rootHeight + 1f) {
                                sheetInView = true
                                if (ChatGeometryTrace.active) ChatGeometryTrace.sample("delivery_html_preview",
                                    "attempt" to attempt, "phase" to "sheet_in_view", "root_h" to rootHeight,
                                    "bottom_px" to bottom)
                            }
                        }
                    }
                    if (ChatGeometryTrace.active) edgeProbe.sample(attempt, safeDrawing.getBottom(density), bottomGap.floatValue)
                }
                tree.addOnDrawListener(listener)
                onDispose {
                    if (tree.isAlive) tree.removeOnDrawListener(listener)
                    else host.viewTreeObserver.takeIf { it.isAlive }?.removeOnDrawListener(listener)
                }
            }
            Column(Modifier.fillMaxSize().testTag("delivery-html-browser").onGloballyPositioned { panel ->
                edgeProbe.panel = panel
                val rootHeight = panel.findRootCoordinates().size.height
                val bottom = panel.localToRoot(Offset(0f, panel.size.height.toFloat())).y
                val gap = rootHeight - safeDrawing.getBottom(density) - bottom
                // Only bridge a small rebound. Never fill intentional margins or the IME.
                val correction = if (!motion.moving && gap >= .5f && gap <= rootHeight * .005f) gap else 0f
                if (bottomGap.floatValue != correction) {
                    bottomGap.floatValue = correction
                    if (ChatGeometryTrace.active) ChatGeometryTrace.sample("delivery_html_preview",
                        "attempt" to attempt, "phase" to "sheet_edge", "correction_px" to correction)
                }
            }) {
                Row(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainer).padding(start = 16.dp, end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(document.name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodyMedium)
                    IconButton(onClick = { revision++ }) { Icon(Icons.Default.Refresh, "刷新网页") }
                }
                if (lifecycleState.isAtLeast(Lifecycle.State.RESUMED)) key(revision) {
                    var failed by remember { mutableStateOf(false) }
                    var ready by remember { mutableStateOf(DeliveryWebViewStartup.ready) }
                    if (!ready && !failed) {
                        val app = host.context.applicationContext
                        LaunchedEffect(attempt) {
                            htmlPreviewTrace(attempt, "engine_start_requested")
                            if (DeliveryWebViewStartup.awaitReady(app)) {
                                htmlPreviewTrace(attempt, "engine_ready")
                                ready = true
                            } else {
                                htmlPreviewTrace(attempt, "engine_start_failed")
                                failed = true
                            }
                        }
                    }
                    if (failed || !ready || !sheetInView) Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                        Text(if (failed) "网页无法显示，请尝试刷新" else "正在打开网页…")
                    } else AndroidView(
                        modifier = Modifier.fillMaxWidth().weight(1f).testTag("delivery-html-webview").onSizeChanged { size ->
                            if (ChatGeometryTrace.active) ChatGeometryTrace.sample("delivery_html_preview", "attempt" to attempt,
                                "phase" to "layout", "width_px" to size.width, "height_px" to size.height)
                        }.graphicsLayer {
                            // Draw only: keep the CSS viewport, scroll extent and header fixed.
                            transformOrigin = TransformOrigin(.5f, 0f)
                            scaleY = if (!motion.moving && size.height > 0f) 1f + bottomGap.floatValue / size.height else 1f
                        }.onGloballyPositioned { edgeProbe.page = it },
                        factory = { context -> createPreviewView(context, attempt).apply {
                            // Compose's AndroidView can give the native child WRAP_CONTENT even
                            // with fixed Compose bounds. Chromium then uses a zero layout height
                            // for viewport-relative CSS, clipping otherwise valid HTML.
                            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
                            // Do not flash native scroll indicators on the first layout.
                            // This does not disable scrolling or change the document CSS.
                            isVerticalScrollBarEnabled = false
                            isHorizontalScrollBarEnabled = false
                            htmlPreviewTrace(attempt, "created", this)
                            settings.apply {
                                allowFileAccess = false
                                allowContentAccess = false
                                blockNetworkLoads = true
                                domStorageEnabled = false
                                javaScriptCanOpenWindowsAutomatically = false
                                setSupportMultipleWindows(false)
                                javaScriptEnabled = true
                            }
                            webViewClient = object : WebViewClient() {
                                private var visualStateRequested = false

                                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
                                override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
                                    htmlPreviewTrace(attempt, "page_started", view)
                                }
                                override fun onPageCommitVisible(view: WebView, url: String?) {
                                    htmlPreviewTrace(attempt, "page_commit_visible", view)
                                }
                                override fun onPageFinished(view: WebView, url: String?) {
                                    htmlPreviewTrace(attempt, "page_finished", view)
                                    if (ChatGeometryTrace.active && !visualStateRequested) {
                                        visualStateRequested = true
                                        view.postVisualStateCallback(attempt, object : WebView.VisualStateCallback() {
                                            override fun onComplete(requestId: Long) {
                                                // Ready for the next draw; not proof of visible pixels on screen.
                                                htmlPreviewTrace(requestId, "visual_state_ready", view)
                                            }
                                        })
                                    }
                                }
                                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                                    if (request.isForMainFrame) htmlPreviewTrace(attempt, "main_frame_error", view, error.errorCode)
                                }
                                override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                                    htmlPreviewTrace(attempt, if (detail.didCrash()) "renderer_crashed" else "renderer_gone")
                                    failed = true
                                    return true
                                }
                            }
                            // No trusted HTTP origin, file URL, workspace path or shared browser lease.
                            htmlPreviewTrace(attempt, "load_requested", this)
                            loadDataWithBaseURL(null, OFFLINE_HTML_PREFIX + document.markup, "text/html", "UTF-8", null)
                            htmlPreviewTrace(attempt, "load_returned", this)
                        } },
                        onReset = null,
                        onRelease = { htmlPreviewTrace(attempt, "released", it); it.destroy() },
                    )
                }
            }
        }
    }
}
