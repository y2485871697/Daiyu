package app.daiyu.android.ui.screens.chat.conversation

import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.daiyu.android.WiredActivityTestCase
import java.io.File

class ReplyInkSweepTest : WiredActivityTestCase() {
    override val requiresWindowDraw = true

    fun testNativeSweepAndFeedback() {
        val row = "追赶时文字向右渐显\n"
        val text = row.repeat(12)
        val bounds = MarkdownTextBoundaries(text)
        val ink = MarkdownInk(0).apply { dynamicPlayback = true }
        val cursor = MarkdownInkDrawCursor(ink, 0)
        var pulses = 0
        ink.onGlyphDrawn = { pulses += it }
        mainThread { activity.setContent {
            var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
            BasicText(text.take(row.length * 3),
                Modifier.padding(20.dp).testTag("body-sweep").background(Color.White).drawWithContent {
                    drawMarkdownInk(layout, ink, 0, false, cursor)
                }, maxLines = 3, style = TextStyle(color = Color.Black, fontSize = 18.sp, lineHeight = 28.sp),
                onTextLayout = { layout = it })
        } }
        val node = ui.onNodeWithTag("body-sweep", useUnmergedTree = true)
        val dir = File(activity.getExternalFilesDir(null), "visual-diagnostics/reasoning").apply { mkdirs() }
        fun sample(ms: Int): List<Int> {
            val image = captureScreenNode(node).asAndroidBitmap()
            try {
                File(dir, "sweep-$ms.png").outputStream().use { check(image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)) }
                return (0..2).map { line ->
                    var dark = 0
                    for (y in image.height * line / 3 until image.height * (line + 1) / 3) {
                        for (x in 0 until image.width) if (android.graphics.Color.red(image.getPixel(x, y)) < 180) dark++
                    }
                    dark
                }
            } finally { image.recycle() }
        }
        sample(0)
        var elapsed = 0
        fun frame(ms: Int) {
            mainThread {
                val from = ink.position.toInt()
                if (elapsed == 0) ink.advance(text, bounds, text.length, .016)
                ink.sweepFrame(from, (ms - elapsed) * 1_000_000L)
                elapsed = ms
            }
        }
        frame(16)
        val early = sample(16)
        frame(32)
        val mid = sample(32)
        assertEquals(3 * row.length, ink.position.toInt())
        assertEquals(0, pulses)
        assertFalse(ink.canStep(text, text.length))
        frame(48)
        val later = sample(48)
        assertEquals(0, pulses)
        frame(64)
        sample(64)
        frame(78)
        val full = sample(78)
        assertTrue("early=$early middle=$mid later=$later full=$full", early[2] == 0 && mid[0] > mid[1] &&
            mid[1] > mid[2] && mid[2] > 0 && (0..2).all { later[it] > mid[it] && full[it] >= later[it] })
        assertEquals(1, pulses)
        assertTrue(ink.canStep(text, text.length))
        mainThread {
            assertFalse(ink.drain(true, 0L, text.length))
            ink.advance(text, bounds, text.length, .080)
            ink.sweepFrame(3 * row.length, 16_000_000L)
            assertNotNull(ink.sweep)
            assertTrue(ink.drain(true, 200_000_000L, text.length))
            assertNull(ink.sweep)
        }
        ui.waitForIdle()
        assertEquals(1, pulses)
    }
}
