package app.daiyu.android.attachments

import android.app.AlertDialog
import android.content.Context
import android.content.DialogInterface
import android.graphics.Bitmap
import android.os.CancellationSignal
import android.view.View
import android.widget.Button
import androidx.lifecycle.lifecycleScope
import app.daiyu.android.ChatApplication
import app.daiyu.android.ChatOnboarding
import app.daiyu.android.WiredActivityTestCase
import app.daiyu.android.domain.haptics.HapticDelivery
import app.daiyu.android.domain.haptics.HapticKind
import app.daiyu.android.domain.haptics.HapticPort
import app.daiyu.android.domain.haptics.HapticRequest
import app.daiyu.android.haptics.HapticsRuntime
import app.daiyu.android.haptics.LocalHapticSettingsStore
import app.daiyu.android.ui.haptics.TouchHaptics
import kotlinx.coroutines.launch
import java.io.File

/** Actual native controls and app settings; record motor requests, never open a provider. */
class ImportPanelHapticsTest : WiredActivityTestCase() {
    override val requiresWindowDraw = true
    private val feedback = mutableListOf<HapticKind>()
    private val port = object : HapticPort {
        override fun play(request: HapticRequest): HapticDelivery {
            feedback.add(request.kind)
            return HapticDelivery.PLAYED
        }
        override fun cancel() = Unit
    }

    // A new fixture normally opens first-use UI. The progress bar belongs to
    // the activity, not that dialog. Keep the focused two-draw check below.
    override fun createFixture() = super.createFixture().also { fixture ->
        val startup = fixture.controller.startupContext
        val visitor = ChatOnboarding(startup.getSharedPreferences(ChatOnboarding.PREFERENCES, 0)) { true }
        check(!visitor.needsMode(false))
        visitor.guideShown()
        check(startup.getSharedPreferences("release-reminders", 0).edit()
            .putBoolean("auto_check_releases", false).commit())
    }

    private fun withFeedback(test: (Boolean) -> Unit) {
        val context = instrumentation.targetContext
        val name = "import-feedback-${System.nanoTime()}"
        val store = LocalHapticSettingsStore(context.getSharedPreferences(name, Context.MODE_PRIVATE))
        var runtime: HapticsRuntime? = null
        var registration: AutoCloseable? = null
        try {
            awaitHostWindowFocus(activity)
            dismissIme()
            mainThread {
                runtime = HapticsRuntime(store) { port }
                registration = TouchHaptics.install(checkNotNull(runtime))
            }
            for (enabled in listOf(true, false)) {
                mainThread { feedback.clear(); check(store.write(store.read().copy(touch = enabled))) }
                test(enabled)
            }
            assertEquals(0, fixture.opens.get())
        } finally {
            mainThread {
                registration?.close(); runtime?.close()
                TouchHaptics.install((context.applicationContext as ChatApplication).hapticsRuntime)
            }
            context.deleteSharedPreferences(name)
        }
    }

    private fun capture(view: View, name: String) {
        awaitStableWindowFrame(view) { if (view.isShown && view.width > 0) view.width to view.height else null }
        val dir = File(checkNotNull(activity.getExternalFilesDir(null)), "visual-diagnostics/import-panel")
        check(dir.isDirectory || dir.mkdirs())
        val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            File(dir, "$name.png").outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally { bitmap.recycle() }
    }

    private fun button(label: String): Button {
        val matches = arrayListOf<View>()
        activity.findViewById<View>(android.R.id.content).findViewsWithText(matches, label, View.FIND_VIEWS_WITH_TEXT)
        return matches.filterIsInstance<Button>().single { it.isShown && it.text.toString() == label }
    }

    fun testRetrySkipCancelAndSilentClose() = withFeedback { enabled ->
        val signal = CancellationSignal()
        val decisions = mutableListOf<Boolean>()
        lateinit var panel: ImportPanel
        fun prompt(skip: Boolean) = mainThread {
            activity.lifecycleScope.launch { decisions.add(panel.retry(SecurityException(), skip)) }
        }
        fun click(label: String, count: Int) = mainThread {
            assertTrue(button(label).performClick())
            assertEquals(List(if (enabled) count else 0) { HapticKind.CLICK }, feedback)
        }
        mainThread { panel = ImportPanel(activity, signal); panel.loading(); panel.report("示例.txt", 1, 2) }
        try {
            if (enabled) capture(activity.window.decorView, "progress")
            prompt(true)
            if (enabled) capture(activity.window.decorView, "retry-skip")
            mainThread {
                val retry = button("重试")
                retry.isEnabled = false; retry.performClick(); retry.isEnabled = true
                assertTrue(decisions.isEmpty() && feedback.isEmpty())
            }
            click("重试", 1)
            assertEquals(listOf(true), decisions)
            prompt(true); click("跳过", 2)
            assertEquals(listOf(true, false), decisions)
            prompt(false); click("取消", 3)
            assertEquals(listOf(true, false, false), decisions)
            assertFalse(signal.isCanceled)
            mainThread { panel.loading() }
            click("取消", 4)
            assertTrue(signal.isCanceled)
            mainThread { panel = ImportPanel(activity, CancellationSignal()) }
            prompt(true)
            mainThread { panel.close() }
            assertEquals(listOf(true, false, false, false), decisions)
            assertEquals(if (enabled) 4 else 0, feedback.size)
        } finally { mainThread { panel.close() } }
    }

    fun testDirectorySelectCancelAndPassiveDismiss() = withFeedback { enabled ->
        val decisions = mutableListOf<Int>()
        lateinit var dialog: AlertDialog
        for (index in listOf(0, 1, -1, -2)) {
            mainThread {
                dialog = importChoiceDialog(activity, false, listOf("示例.txt", "下一页")) { decisions.add(it) }.show()
            }
            try {
                val list = dialog.listView
                awaitStableWindowFrame(list) { list.childCount.takeIf { it == 2 } }
                if (enabled && index == 0) capture(list, "directory")
                mainThread {
                    when (index) {
                        -2 -> dialog.cancel()
                        -1 -> assertTrue(dialog.getButton(DialogInterface.BUTTON_NEGATIVE).performClick())
                        else -> assertTrue(list.performItemClick(list.getChildAt(index), index, list.getItemIdAtPosition(index)))
                    }
                }
                assertFalse(dialog.isShowing)
                assertEquals(index.coerceAtLeast(-1), decisions.last())
                assertEquals(List(if (enabled) decisions.size.coerceAtMost(3) else 0) { HapticKind.CLICK }, feedback)
            } finally { mainThread { dialog.dismiss() } }
        }
        assertEquals(listOf(0, 1, -1, -1), decisions)
    }
}
