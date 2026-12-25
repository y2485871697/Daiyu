package app.daiyu.android

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.test.InstrumentationTestCase
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.daiyu.android.ui.screens.chat.conversation.ClearanceText
import app.daiyu.android.ui.screens.chat.conversation.LocalMarkdownPaintPublication
import app.daiyu.android.ui.screens.chat.conversation.LocalStreamingTextClearance
import app.daiyu.android.ui.screens.chat.conversation.MarkdownPaintPublication
import app.daiyu.android.ui.screens.chat.conversation.StreamingTextClearance
import java.io.File
import java.util.UUID

/** Run in isolation on a disposable API 34 emulator, never during heap or frame collection. */
@Suppress("DEPRECATION")
class MarkdownAdmissionVisualTest : InstrumentationTestCase() {
    private fun <T> main(block: () -> T) = syntheticMain(instrumentation, block)

    private fun await(label: String, test: () -> Boolean) {
        val end = System.nanoTime() + 10_000_000_000L
        while (!main(test)) {
            check(System.nanoTime() < end) { label }
            Thread.sleep(25)
        }
    }

    fun testReleaseWithoutResizingPaintsFullText() {
        val target = instrumentation.targetContext
        check(target.packageName == "app.daiyu.android.synthetic" &&
            instrumentation.context.packageName == "${target.packageName}.test")
        check(Build.VERSION.SDK_INT == 34 && target.applicationInfo.isProfileableByShell)
        val app = target.applicationContext as ChatApplication
        val original = main { app.controller }
        await("original_controller_not_ready") { original.ready }
        PerformanceFixture(target, UUID.randomUUID().toString()).use { fixture ->
            // Use the same isolated returning-visitor setup as the replay. A first-run
            // Dialog is a separate window and can still cover an already drawn Compose leaf.
            val prefs = fixture.context.getSharedPreferences(ChatOnboarding.PREFERENCES, Context.MODE_PRIVATE)
            val visitor = ChatOnboarding(prefs) { true }
            check(!visitor.needsMode(false))
            visitor.guideShown()
            check(!ChatOnboarding(fixture.context).needsGuide)
            check(fixture.context.getSharedPreferences("release-reminders", Context.MODE_PRIVATE).edit()
                .putBoolean("auto_check_releases", false).commit())
            await("visual_controller_not_ready") { fixture.controller.ready && fixture.controller.problem == null }
            main { app.controller = fixture.controller }
            try {
                val activity = instrumentation.startActivitySync(Intent(target, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
                try { verifyAndCapture(target, activity) }
                finally {
                    main { activity.finish() }
                    await("visual_activity_not_destroyed") { activity.isDestroyed }
                }
            } finally { main { app.controller = original } }
        }
    }

    private fun verifyAndCapture(target: Context, activity: MainActivity) {
        val clearance = StreamingTextClearance()
        val publication = MarkdownPaintPublication()
        val sample = AnnotatedString("Markdown text\nLine stays visible\nFinal line is painted")
        var viewport: LayoutCoordinates? = null
        var guarded = true
        fun publish(coordinates: LayoutCoordinates) {
            clearance.update(coordinates, coordinates, offset = 0,
                clearance = if (guarded) coordinates.size.height else 0, height = 0,
                protect = guarded, clampToViewport = true)
        }
        main {
            activity.setContent {
                CompositionLocalProvider(LocalStreamingTextClearance provides clearance,
                    LocalMarkdownPaintPublication provides publication) {
                    Box(Modifier.fillMaxSize().background(Color.White).padding(36.dp)) {
                        Box(Modifier.widthIn(max = 288.dp).fillMaxWidth().height(156.dp)
                            .background(Color(0xffF0F4FA)).onGloballyPositioned {
                                viewport = it
                                publish(it)
                            }) {
                            ClearanceText(sample, 0, Modifier.fillMaxWidth().padding(12.dp),
                                TextStyle(color = Color(0xff25324A), fontSize = 18.sp, lineHeight = 28.sp))
                        }
                    }
                }
            }
        }
        await("guarded_leaf_has_paint_debt") {
            viewport?.isAttached == true && activity.hasWindowFocus() && !publication.ready
        }
        val initial = main { checkNotNull(viewport) }
        val size = main {
            val before = initial.size
            guarded = false
            publish(initial) // update only the guard, not the text, style, or constraints
            before
        }
        await("released_leaf_owes_actual_draw") {
            viewport === initial && initial.size == size && activity.hasWindowFocus() && publication.ready
        }
        val original = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            val width = minOf(original.width, 480)
            val scaled = Bitmap.createScaledBitmap(original, width,
                (original.height.toLong() * width / original.width).toInt(), true)
            try {
                val output = File(checkNotNull(target.getExternalFilesDir("db-replay")), "markdown-admission.png")
                output.outputStream().use { check(scaled.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            } finally { if (scaled !== original) scaled.recycle() }
        } finally { original.recycle() }
    }
}
