package app.daiyu.android.ui.screens.chat.conversation

import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import app.daiyu.android.MarkdownBlock
import app.daiyu.android.MarkdownParser
import app.daiyu.android.WiredActivityTestCase
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.data.model.AppearanceThemeMode
import app.daiyu.android.ui.app.AgentAppTheme
import java.io.File
import top.yukonga.miuix.kmp.theme.MiuixTheme

class MarkdownTableFrontierTest : WiredActivityTestCase() {
    override val requiresWindowDraw = true
    private val source = "|阶段|状态|\n|---|---|\n|准备|完成|\n|保存|完成|\n|恢复|就绪|"

    fun testKeptWindowRemeasuresOnlyCurrentNativePrefix() {
        val table = MarkdownParser.parse(source).single() as MarkdownBlock.Table
        val offsets = markdownTableCellOffsets(table)
        val end = markdownBlockLength(table)
        val limit = mutableIntStateOf(end)
        val selection = mutableStateOf(true)
        val viewport = MarkdownTableViewport { null }
        val columns = List(2) { MarkdownTableColumn(Modifier, 90, TextStyle.Default, TextStyle.Default) }
        val widths = List(2) { 110.dp }
        mainThread { activity.setContent {
            // Deliberately retain the window after retraction: the parent composition
            // has not yet switched back to the ordinary incremental row path.
            Box(Modifier.safeDrawingPadding()) {
                WindowedTableRows(table, widths, columns, viewport, selection, limit, offsets, end,
                    null, null, false, false) { i ->
                    if (limit.intValue > offsets[i][0]) BasicText("row-$i")
                }
            }
        } }
        fun checkRows(frontier: Int, count: Int) {
            ui.runOnUiThread { limit.intValue = frontier }
            ui.waitForIdle()
            for (i in 0..3) {
                val node = ui.onNodeWithText("row-$i", useUnmergedTree = true)
                if (i < count) node.assertIsDisplayed() else node.assertDoesNotExist()
            }
        }
        checkRows(end, 4)
        checkRows(offsets[2][0], 2)
        checkRows(offsets[2][0] + 1, 3)
        checkRows(0, 0)
        checkRows(1, 1)
        checkRows(end - 1, 4)
        checkRows(end, 4)
    }

    fun testNativeTableRevealsTailAgainWithoutLosingPreviousRows() {
        val text = "$source\n\n以上为本次进度。"
        val blocks = MarkdownParser.parse(text)
        val table = blocks.first() as MarkdownBlock.Table
        val end = markdownBlocksDisplayText(blocks).length
        val limit = mutableIntStateOf(end)
        val ink = MarkdownInk(end)
        val viewport = MarkdownTableViewport { null }
        mainThread { activity.setContent {
            AgentAppTheme(AppearanceSettings(themeMode = AppearanceThemeMode.LIGHT), applyInterfaceScale = false) {
                CompositionLocalProvider(LocalMarkdownTableViewport provides viewport, LocalMarkdownInk provides ink) {
                    Box(Modifier.safeDrawingPadding().width(300.dp).testTag("frontier")
                        .background(MiuixTheme.colorScheme.background).padding(12.dp)) {
                        ParsedMessageMarkdown(text, blocks, visibility = limit)
                    }
                }
            }
        } }
        val dir = File(activity.getExternalFilesDir(null), "visual-diagnostics/table-frontier")
        check(dir.isDirectory || dir.mkdirs())
        fun view(label: String, tail: Boolean): Float {
            ui.waitForIdle()
            ui.onNodeWithText("保存", useUnmergedTree = true).assertIsDisplayed()
            val last = ui.onNodeWithText("就绪", useUnmergedTree = true)
            if (tail) last.assertIsDisplayed() else last.assertDoesNotExist()
            val image = captureScreenNode(ui.onNodeWithTag("frontier"))
            File(dir, "$label.png").outputStream().use {
                check(image.asAndroidBitmap().compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
            }
            return ui.onNodeWithTag("markdown-table", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.height
        }
        val full = view("before", true)
        ui.runOnUiThread { limit.intValue = markdownTableCellOffsets(table).last().first() }
        val partial = view("prefix", false)
        assertTrue(partial > 0f && partial < full)
        ui.runOnUiThread { limit.intValue = end }
        assertEquals(full, view("after", true), 0.01f)
    }
}
