package app.daiyu.android.ui.screens.chat.conversation

import android.graphics.Bitmap
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import app.daiyu.android.MainActivity
import app.daiyu.android.MarkdownBlock
import app.daiyu.android.MarkdownParser
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.ui.app.AgentAppTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

/** Run the same renderer and assertions in the regular suite and the isolated physical-device host. */
internal class MarkdownCodeScenarios(
    private val ui: ComposeTestRule,
    private val activity: MainActivity,
    private val export: ((Bitmap) -> Unit)? = null,
) {
    private fun mainThread(action: () -> Unit) = ui.runOnUiThread(action)

    private fun show(content: @Composable () -> Unit) {
        mainThread { activity.setContent {
            AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) { content() }
        } }
        ui.waitForIdle()
    }

    private fun awaitNodes(matcher: SemanticsMatcher) {
        ui.waitUntil(5_000) { ui.onAllNodes(matcher, useUnmergedTree = true).fetchSemanticsNodes().size == 1 }
    }

    @Composable
    @Suppress("DEPRECATION")
    private fun WithCodeClipboard(density: Float, onCopy: (String) -> Unit, content: @Composable () -> Unit) {
        val clipboard = LocalClipboardManager.current
        val isolated = remember(clipboard, onCopy) {
            object : androidx.compose.ui.platform.ClipboardManager by clipboard {
                override fun setText(annotatedString: AnnotatedString) { onCopy(annotatedString.text) }
            }
        }
        CompositionLocalProvider(LocalClipboardManager provides isolated,
            LocalDensity provides Density(density, fontScale = 1f), content = content)
    }

    fun testListContinuationCodeUsesBodyWidthAndKeepsTextIndent() {
        val path = "/workspace/示例/start-demo.sh"
        val source = "本次按以下步骤操作：\n- 脚本位置：`$path`\n- 直接执行下面的命令：\n" +
            "  ```bash\n  bash $path\n  ```\n\n  执行前请确认路径。\n\n完成后查看输出。"
        val density = activity.resources.displayMetrics.density
        val blocks = MarkdownParser.parse(source)
        val list = blocks.filterIsInstance<MarkdownBlock.Items>().single()
        assertTrue(list.items.last().blocks[1] is MarkdownBlock.Code)
        lateinit var layer: GraphicsLayer
        var copied: String? = null
        show {
            WithCodeClipboard(density, { copied = it }) {
                layer = rememberGraphicsLayer()
                Column(Modifier.width(374.dp).drawWithContent {
                    layer.record { this@drawWithContent.drawContent() }; drawLayer(layer)
                }.background(top.yukonga.miuix.kmp.theme.MiuixTheme.colorScheme.background).padding(12.dp)) {
                    ParsedMessageMarkdown(source, blocks, Modifier.testTag("list-code-host"))
                }
            }
        }
        awaitNodes(hasTestTag("markdown-code-block"))
        fun bounds(tag: String) = ui.onNodeWithTag(tag, true).fetchSemanticsNode().boundsInRoot
        val host = bounds("list-code-host")
        val card = bounds("markdown-code-block")
        val before = ui.onNodeWithText("直接执行下面的命令：", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val after = ui.onNodeWithText("执行前请确认路径。", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertEquals(4f * density, card.left - host.left, 2f)
        assertEquals(4f * density, host.right - card.right, 2f)
        assertTrue(before.left > card.left && before.bottom < card.top && card.bottom < after.top)
        assertEquals(before.left, after.left, 1f)
        ui.onNodeWithTag("markdown-code-text", true).assertTextEquals("bash $path")
        if (export != null) {
            ui.waitForIdle()
            val bitmap = runBlocking {
                checkNotNull(layer.toImageBitmap().asAndroidBitmap().copy(Bitmap.Config.ARGB_8888, false))
            }
            export(bitmap)
        }
        ui.onNodeWithTag("markdown-code-copy", true).performClick()
        mainThread { assertEquals("bash $path\n", copied) }
    }

    fun testListCodeRespectsNumberAndRevealBudget() {
        val code = MarkdownBlock.Code("echo 1\n", "sh")
        val lead = MarkdownBlock.Paragraph(listOf(app.daiyu.android.MarkdownInline.Text("执行")))
        var item by mutableStateOf(MarkdownBlock.Item(listOf(lead, code)))
        var visible by mutableStateOf(2)
        show {
            val numbered = MarkdownBlock.Items(true, 123, listOf(item))
            Column(Modifier.width(300.dp).testTag("number-code-host")) {
                ParsedMessageMarkdown("", listOf(numbered), visibleCharacters = visible)
            }
        }
        ui.onNodeWithTag("markdown-code-block", true).assertDoesNotExist()
        mainThread { visible = 6 }
        awaitNodes(hasTestTag("markdown-code-text") and hasText("echo"))
        val host = ui.onNodeWithTag("number-code-host", true).fetchSemanticsNode().boundsInRoot
        fun card() = ui.onNodeWithTag("markdown-code-block", true).fetchSemanticsNode().boundsInRoot
        assertEquals(host.center.x, card().center.x, 1f)
        mainThread { item = MarkdownBlock.Item(listOf(code)); visible = Int.MAX_VALUE }
        awaitNodes(hasTestTag("markdown-code-text") and hasText("echo 1"))
        val number = ui.onNodeWithText("123.", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertTrue("a leading card must not cover its number", number.right <= card().left)
        mainThread { item = item.copy(showMarker = false) }
        ui.waitForIdle()
        assertEquals("continuation window has no marker", host.center.x, card().center.x, 1f)
    }

    fun testClosedCodeHasCompactVerticalSpacingAndKeepsExactPayload() {
        val original = "  echo 代鱼  \n"
        val density = activity.resources.displayMetrics.density
        var copied: String? = null
        show {
            WithCodeClipboard(density, { copied = it }) {
                Column(Modifier.width(300.dp)) {
                    MessageMarkdown("```sh\n${original}```")
                }
            }
        }
        awaitNodes(hasTestTag("markdown-code-block"))
        val text = ui.onNodeWithTag("markdown-code-text", useUnmergedTree = true)
        text.assertTextEquals(original.removeSuffix("\n"))
        val layouts = mutableListOf<TextLayoutResult>()
        text.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
        assertEquals("closing fence must not add an empty display line", 1, layouts.single().lineCount)
        val textBounds = text.fetchSemanticsNode().boundsInRoot
        val viewportBounds = ui.onNodeWithTag("markdown-code-viewport", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertEquals("compact top padding", 8f * density, textBounds.top - viewportBounds.top, 2f)
        assertEquals("compact bottom padding", 8f * density, viewportBounds.bottom - textBounds.bottom, 2f)
        ui.onNodeWithTag("markdown-code-copy", useUnmergedTree = true).performClick()
        mainThread { assertEquals(original, copied) }
    }

    fun testCodeKeepsReadableWidthAndAdaptsHeightAcrossUpdates() {
        var code by mutableStateOf("ls -la")
        val density = activity.resources.displayMetrics.density
        var maxBodyHeightPx = 0f
        show {
            CompositionLocalProvider(LocalDensity provides Density(density, fontScale = 1f)) {
                val maximum = (LocalConfiguration.current.screenHeightDp * .25f).coerceIn(128f, 220f)
                SideEffect { maxBodyHeightPx = maximum * density }
                Column(Modifier.width(300.dp).testTag("code-size-host")) {
                    MarkdownCodeBlock(MarkdownBlock.Code(code, "sh"), Int.MAX_VALUE, true)
                }
            }
        }
        awaitNodes(hasTestTag("markdown-code-block"))
        val host = ui.onNodeWithTag("code-size-host", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val viewport = ui.onNodeWithTag("markdown-code-viewport", useUnmergedTree = true)
        fun cardBounds() = ui.onNodeWithTag("markdown-code-block", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        fun viewportHeight() = viewport.fetchSemanticsNode().boundsInRoot.height
        fun horizontalRange() = viewport.fetchSemanticsNode().config[SemanticsProperties.HorizontalScrollAxisRange]
        fun verticalRange() = viewport.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
        fun assertReadableWidth() {
            val card = cardBounds()
            assertEquals("code must not collapse to its toolbar width", host.width - 8f * density, card.width, 2f)
            assertEquals(host.center.x, card.center.x, 1f)
        }
        assertReadableWidth()
        val oneLineHeight = viewportHeight()
        val textHeight = ui.onNodeWithTag("markdown-code-text", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.height
        assertEquals("one line needs only its text and padding", textHeight + 16f * density, oneLineHeight, 2f)
        val headerHeight = ui.onNodeWithTag("markdown-code-header", true).fetchSemanticsNode().boundsInRoot.height
        assertTrue("single line should be at least as tall as its toolbar", oneLineHeight >= headerHeight - 1f)
        assertTrue("the cap is not a minimum height", oneLineHeight < 128f * density)
        assertEquals(0f, verticalRange().maxValue(), 1f)
        assertEquals(0f, horizontalRange().maxValue(), 1f)
        val language = ui.onNodeWithText("sh", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val buttons = listOf("download", "expand", "copy").map {
            ui.onNodeWithTag("markdown-code-$it", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        }
        val card = cardBounds()
        assertTrue("language remains visible", language.width > 0f && language.right <= buttons.first().left)
        buttons.forEach { assertTrue(it.left >= card.left && it.right <= card.right + 1f) }
        buttons.zipWithNext().forEach { (a, b) -> assertTrue(a.right <= b.left + 1f) }
        ui.onNodeWithTag("markdown-code-unlock", useUnmergedTree = true).assertDoesNotExist()

        mainThread { code = "ls\nls -l\nls -a" }
        ui.waitForIdle()
        assertReadableWidth()
        assertTrue("height grows with the visible lines", viewportHeight() > oneLineHeight + 1f)
        assertTrue("three lines do not fill the maximum viewport", viewportHeight() < maxBodyHeightPx - 1f)
        val threeLineTextHeight = ui.onNodeWithTag("markdown-code-text", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.height
        assertEquals("three lines leave no unused body height", threeLineTextHeight + 16f * density, viewportHeight(), 2f)
        assertEquals(0f, verticalRange().maxValue(), 1f)
        ui.onNodeWithTag("markdown-code-unlock", useUnmergedTree = true).assertDoesNotExist()

        mainThread { code = "wide ".repeat(100) }
        ui.waitForIdle()
        assertReadableWidth()
        assertEquals("a long single line only scrolls horizontally", oneLineHeight, viewportHeight(), 2f)
        assertTrue(horizontalRange().maxValue() > 0f)
        assertEquals(0f, verticalRange().maxValue(), 1f)
        ui.onNodeWithTag("markdown-code-unlock", useUnmergedTree = true).assertDoesNotExist()
        viewport.performTouchInput { swipeLeft() }
        ui.waitForIdle()
        assertTrue(horizontalRange().value() > 0f)

        mainThread { code = (1..80).joinToString("\n") { "echo $it" } }
        ui.waitUntil(5_000) { verticalRange().maxValue() > 0f }
        assertReadableWidth()
        assertEquals("only overflowing content reaches the cap", maxBodyHeightPx, viewportHeight(), 2f)
        ui.onNodeWithTag("markdown-code-unlock", useUnmergedTree = true).assertIsDisplayed().performClick()
        viewport.performTouchInput { swipeUp() }
        ui.waitForIdle()
        assertTrue(verticalRange().value() > 0f)

        mainThread { code = "ls -la" }
        ui.waitUntil(5_000) { verticalRange().maxValue() == 0f }
        assertReadableWidth()
        assertEquals("shrinking content releases the extra height", oneLineHeight, viewportHeight(), 2f)
        assertEquals(0f, verticalRange().value(), 1f)
        assertEquals(0f, horizontalRange().maxValue(), 1f)
        assertEquals(0f, horizontalRange().value(), 1f)
        ui.onNodeWithTag("markdown-code-unlock", useUnmergedTree = true).assertDoesNotExist()
    }
}
