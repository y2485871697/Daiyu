package app.daiyu.android.ui.screens.assistants

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View.MeasureSpec
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import app.daiyu.android.ui.app.LocalAppearanceDark
import java.io.File
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** Host rendering of the production section, independent of the assistant database and device. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AssistantMemorySectionTest {
    @Test fun singleManagementRowKeepsItsHeightAcrossStatesAndThemes() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val output = File("build/reports/assistant-memory").apply { mkdirs() }
        fun render(locale: String, dark: Boolean, read: Boolean, manage: Boolean): Bitmap {
            val strings = File("src/main/res/$locale/assistant_ui.xml").readText()
            fun label(key: String) = strings.substringAfter("<string name=\"$key\">", "")
                .substringBefore("</string>").also { check(it.isNotBlank()) }
            val view = ComposeView(activity.get())
            activity.get().setContentView(view)
            try {
                view.setContent {
                    CompositionLocalProvider(LocalDensity provides Density(2f), LocalAppearanceDark provides dark) {
                        MiuixTheme {
                            Box(Modifier.background(assistantPreviewPalette().background).padding(12.dp)) {
                                AssistantMemorySection(label("ui_memory_b55ff5"), label("assistant_manage_memory"),
                                    read, manage, false, {}, {}, "", label("assistant_memory_placeholder"), Modifier, {})
                            }
                        }
                    }
                }
                view.measure(MeasureSpec.makeMeasureSpec(720, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(900, MeasureSpec.AT_MOST))
                view.layout(0, 0, view.measuredWidth, view.measuredHeight)
                val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
                view.draw(Canvas(bitmap))
                val file = File(output, "$locale-dark-$dark-read-$read-manage-$manage.png")
                file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                return bitmap
            } finally { view.disposeComposition() }
        }
        try {
            for ((locale, dark) in listOf("values-b+zh+Hans" to false, "values-b+zh+Hans" to true,
                "values-b+zh+Hant" to false, "values" to false)) {
                val off = render(locale, dark, false, false)
                val readOnly = render(locale, dark, true, false)
                val manage = render(locale, dark, true, true)
                assertEquals(off.height, readOnly.height)
                assertEquals(readOnly.height, manage.height)
                assertFalse(off.sameAs(readOnly))
                assertFalse(readOnly.sameAs(manage))
                // Only the second 36 x 22 dp switch should change when management is enabled.
                val changed = (0 until manage.height).filter { y ->
                    (0 until manage.width).any { x -> manage.getPixel(x, y) != readOnly.getPixel(x, y) }
                }
                assertTrue(changed.isNotEmpty() && changed.last() - changed.first() < 46)
            }
        } finally { activity.pause().stop().destroy() }
    }
}
