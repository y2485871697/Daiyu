package app.daiyu.android

import android.app.Instrumentation
import android.view.View
import android.view.ViewTreeObserver
import android.view.Window
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import app.daiyu.android.ui.components.PickerPaintProbe
import org.json.JSONObject

/** One real sheet, including its independent renderer. All view/probe state is UI-thread only. */
internal class PopupReplay(
    private val host: MainActivity,
    private val driver: Instrumentation,
    private val collector: SyntheticFrameCollector,
    private val assistant: Boolean,
) : PickerPaintProbe {
    private val kind = if (assistant) "assistant_picker" else "model_picker"
    private val frames = collector.PopupFrames()
    private var dialog: Window? = null
    private var metricsAttached = false
    private var failure: Throwable? = null
    private var coordinates: LayoutCoordinates? = null
    private var requestDismiss: (() -> Unit)? = null
    private var settled: (() -> Boolean)? = null
    private var progress: (() -> Float)? = null
    private var drawObserver: ViewTreeObserver? = null
    private var firstDraw = 0L
    private var focused = 0L
    private var populated = false
    private var openDraws = 0
    private var exitDraws = 0
    private var closeNs = 0L
    private var disposedNs = 0L
    private var visibleHeight = 0f
    private val observeMotion = ViewTreeObserver.OnDrawListener {
        val value = progress?.invoke() ?: return@OnDrawListener
        if (value > 0f && value < 1f) {
            if (closeNs == 0L) openDraws++ else exitDraws++
        }
    }
    private fun <T> main(block: () -> T) = syntheticMain(driver, block)

    override fun attach(assistant: Boolean, window: Window, progress: () -> Float, settled: () -> Boolean, close: () -> Unit) {
        try {
            check(this.assistant == assistant && dialog == null && window !== host.window) { "popup_wrong_window" }
            dialog = window
            this.progress = progress
            this.settled = settled
            this.requestDismiss = close
            frames.attach(window)
            metricsAttached = true
            drawObserver = window.decorView.viewTreeObserver.also { it.addOnDrawListener(observeMotion) }
        } catch (t: Throwable) { failure = t }
    }
    override fun placed(coordinates: LayoutCoordinates) { this.coordinates = coordinates }
    override fun painted(populated: Boolean) {
        if (firstDraw == 0L) firstDraw = System.nanoTime()
        this.populated = populated
    }
    override fun disposed() {
        disposedNs = System.nanoTime()
        try { detach() } catch (t: Throwable) { failure = t }
    }
    private fun detach() {
        drawObserver?.takeIf { it.isAlive }?.removeOnDrawListener(observeMotion)
        drawObserver = null
        if (metricsAttached) {
            frames.detach(checkNotNull(dialog))
            metricsAttached = false
        }
    }
    private fun shown(view: View) = view.isAttachedToWindow && view.isShown && view.windowVisibility == View.VISIBLE
    private fun ready(): Boolean {
        failure?.let { throw it }
        check(disposedNs == 0L) { "${kind}_premature_dismiss" }
        val decor = dialog?.decorView ?: return false
        if (!shown(decor) || !decor.hasWindowFocus() || host.hasWindowFocus()) return false
        if (focused == 0L) focused = System.nanoTime()
        if (firstDraw == 0L || settled?.invoke() != true || !host.replayPickerContentReady(assistant) ||
            !frames.hasPaintFrame(firstDraw)) return false
        val visible = coordinates?.takeIf { it.isAttached }?.boundsInWindow() ?: return false
        visibleHeight = visible.height
        return visible.width > 0f && visible.height > 0f
    }

    fun run(visit: Int, lane: Int, await: (String, () -> Boolean) -> Unit, current: () -> Boolean): JSONObject {
        fun hostReady() = shown(host.window.decorView) && host.hasWindowFocus() && host.replayPickersClosed()
        await("${kind}_before_focus") { main { current() && hostReady() && host.replayPickerAvailable() } }
        collector.scenario("${kind}_open")
        val hz = main { host.window.decorView.display.refreshRate }.also { check(it > 0f) }
        val start = System.nanoTime()
        val row = JSONObject().put("stage", "popup").put("kind", kind).put("visit", visit).put("lane", lane)
            .put("start_ns", start).put("hz", hz).put("independent_window", true)
        try {
            main {
                check(current() && hostReady() && host.replayPickerProbe == null)
                host.replayPickerProbe = this
                host.replayOpenPicker(assistant)
            }
            await("${kind}_not_painted_or_focused") { main { check(current()); ready() } }
            row.put("ready_ns", System.nanoTime())
            android.util.Log.i("DaiyuDbReplay", JSONObject().put("stage", "popup_draw").put("kind", kind)
                .put("lane", lane).put("draw_ms", (firstDraw - start) / 1e6).put("visible_px", visibleHeight)
                .put("populated", populated).put("opening", openDraws).toString())
            collector.scenario("${kind}_close")
            main {
                check(current() && ready())
                // The same guarded onDismissRequest supplied to this exact PreviewWindowDialog.
                // Window.callback is not required to be an OnBackPressedDispatcherOwner.
                closeNs = System.nanoTime()
                checkNotNull(requestDismiss).invoke()
            }
            await("${kind}_not_closed_or_refocused") { main {
                failure?.let { throw it }
                check(current())
                disposedNs >= closeNs && dialog?.decorView?.isAttachedToWindow == false && hostReady()
            } }
            val end = System.nanoTime()
            row.put("draw_ns", firstDraw).put("focused_ns", focused).put("visible_px", visibleHeight)
                .put("populated", populated).put("open_motion_draws", openDraws).put("exit_motion_draws", exitDraws)
                .put("close_ns", closeNs).put("disposed_ns", disposedNs).put("refocused_ns", end).put("end_ns", end)
                .put("opened", true).put("closed", true).put("refocused", true)
        } finally {
            main {
                if (host.replayPickerProbe === this) host.replayPickerProbe = null
                detach()
            }
        }
        frames.report(row)
        android.util.Log.i("DaiyuDbReplay", JSONObject().put("stage", "popup").put("kind", kind)
            .put("lane", lane).put("exit", exitDraws).put("dialog", row.getJSONObject("dialog")).toString())
        return row
    }
}
