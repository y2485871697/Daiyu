package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import app.daiyu.android.MarkdownParser
import app.daiyu.android.WiredActivityTestCase
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.diagnostics.ChatGeometryTrace
import app.daiyu.android.domain.RunStatus
import app.daiyu.android.ui.app.AgentAppTheme
import java.util.concurrent.CopyOnWriteArrayList
import org.json.JSONObject

/** First touch after placement, including the history path disabled by instrumented chat semantics. */
class MarkdownTableSelectionTest : WiredActivityTestCase() {
    override val requiresWindowDraw = true
    private val before = "表格之前的正文可以正常选中。"
    private val after = "上次优化有改善，但距离流畅仍有明显差距。"
    private val heading = "本次继续优化"
    private val item = "避免文件卡片反复计算文件大小文字。"
    private val table = """
        | 版本 | 最慢首帧 | 动画前最慢 | 备注 |
        | --- | ---: | ---: | --- |
        | 旧版 | 68.0 ms | 98.1 ms | 记录甲 |
        | 对比版 | 69.5 ms | 96.4 ms | 记录乙 |
        | 版本三（当前安装） | 54.1 ms | 74.3 ms | 记录丙 |
    """.trimIndent()
    private val body = "$before\n\n## 真机数据对比\n\n$table\n\n**$after**\n\n## $heading\n\n" +
        "- 避免空草稿触发整页重组。\n- $item\n- 检查滚动位置。\n\n## 验证结果\n\n" +
        (1..20).joinToString("\n\n") { "第 $it 段补充说明，滚动后仍应可以选择。" }
    private val generation = mutableIntStateOf(0)
    private val presses = CopyOnWriteArrayList<JSONObject>()
    private val handle = SemanticsMatcher("native selection handle") { node ->
        node.config.any { it.key.name == "SelectionHandleInfo" }
    }
    private fun handles() = ui.onAllNodes(handle, useUnmergedTree = true).fetchSemanticsNodes().size
    private fun textLeaf(text: String) = ui.onNodeWithText(text, useUnmergedTree = true)
    private fun awaitBody() {
        ui.waitUntil(10_000) { ui.onAllNodesWithText(after, useUnmergedTree = true).fetchSemanticsNodes().size == 1 }
        ui.waitForIdle()
        assertTrue(ui.onNodeWithTag("markdown-table", useUnmergedTree = true).fetchSemanticsNode()
            .config[SemanticsProperties.HorizontalScrollAxisRange].maxValue() > 0f)
    }

    private fun mount(segmented: Boolean, assistant: Boolean, source: String = body) {
        var viewport: LayoutCoordinates? = null
        val segments = if (segmented) ReplySegments { viewport } else null
        val blocks = MarkdownParser.parse(source)
        val reply = ChatTurnUi.Assistant("table-selection", status = RunStatus.COMPLETED, finalText = source)
        mainThread {
            activity.setMarkdownClockContent({ (ui.mainClock.currentTime + 1L) * 1_000_000L }) {
                AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                    Box(Modifier.safeDrawingPadding()) {
                        CompositionLocalProvider(LocalDensity provides Density(2.625f), LocalReplySegments provides segments) {
                            key(generation.intValue) {
                                Column(Modifier.size(366.dp, 610.dp).onPlaced { viewport = it }.verticalScroll(rememberScrollState())) {
                                    if (assistant) AssistantTurn(reply, ChatScreenActions(), showIdentity = false, showActions = false)
                                    else ParsedMessageMarkdown(source, blocks)
                                }
                            }
                        }
                    }
                }
            }
        }
        awaitBody()
    }

    private fun remount() {
        ui.runOnIdle { generation.intValue++ }
        awaitBody()
    }

    private fun checkPress(label: String, text: String, segmented: Boolean? = null, sustained: Boolean = false) {
        val target = textLeaf(text)
        target.performScrollTo()
        ui.waitForIdle()
        awaitNodeTouchReady(target)
        assertEquals("$label stale handles", 0, handles())
        val layouts = mutableListOf<TextLayoutResult>()
        target.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
        val point = layouts.single().getBoundingBox(3).center
        presses.clear()
        ChatGeometryTrace.observe { row ->
            if (row.optString("event") == "chat_text_selection_press" && row.optString("surface") == "MARKDOWN") presses += row
        }.use {
            if (sustained) {
                target.performTouchInput { down(point) }
                ui.mainClock.advanceTimeBy(800L)
                ui.waitForIdle()
                target.performTouchInput { advanceEventTime(800L); up() }
            } else target.performTouchInput { longClick(point) }
            ui.waitForIdle()
        }
        val trace = presses.lastOrNull()
        val leaf = trace?.optJSONObject("selection_leaf")
        // Popups attach in a later window traversal. Keep the up-time trace even on timeout.
        val deadline = android.os.SystemClock.uptimeMillis() + 5_000L
        var count = handles()
        while (count != 2 && android.os.SystemClock.uptimeMillis() < deadline) {
            ui.mainClock.advanceTimeByFrame()
            ui.waitForIdle()
            count = handles()
        }
        val report = "$label handles=$count trace=$trace"
        android.util.Log.i("TablePressProbe", report)
        assertTrue(report, leaf?.optBoolean("hit") == true && leaf.optBoolean("inside"))
        assertTrue(report, leaf?.optBoolean("selected_after") == true && count == 2)
        if (segmented != null) assertEquals(report, segmented, leaf?.isNull("force_before") == false)
        assertEquals(report, text != before, leaf?.optBoolean("after_table"))
    }

    fun testUnsegmentedBeforeAndAfterWideTable() {
        mount(segmented = false, assistant = false)
        checkPress("plain-before", before, false)
        remount()
        checkPress("plain-after", after, false)
    }

    fun testSegmentedFirstPressAfterWideTable() {
        mount(segmented = true, assistant = false)
        checkPress("first-after", after, true)
    }

    fun testSegmentedHeadingOnCachedReturn() {
        mount(segmented = true, assistant = false)
        remount()
        checkPress("cached-heading", heading, true)
    }

    fun testSegmentedListAfterHorizontalScroll() {
        mount(segmented = true, assistant = false)
        val grid = ui.onNodeWithTag("markdown-table", useUnmergedTree = true)
        grid.performTouchInput { swipeLeft() }
        ui.waitForIdle()
        assertTrue(grid.fetchSemanticsNode().config[SemanticsProperties.HorizontalScrollAxisRange].value() > 0f)
        checkPress("scrolled-list", item, true)
    }

    fun testCompletedAssistantStationaryHoldAfterTable() {
        mount(segmented = true, assistant = true)
        checkPress("assistant-hold", after, sustained = true)
    }

    fun testCompletedAssistantCachedReturnAfterTable() {
        mount(segmented = true, assistant = true)
        remount()
        checkPress("assistant-return", after)
    }

    fun testScrollPastTableAndBackThenSelect() {
        mount(segmented = true, assistant = false)
        textLeaf("第 20 段补充说明，滚动后仍应可以选择。").performScrollTo().assertIsDisplayed()
        textLeaf(before).performScrollTo().assertIsDisplayed()
        checkPress("scroll-return", after, true)
    }

    fun testCompletedAssistantTableBeforeControl() {
        mount(segmented = true, assistant = true)
        checkPress("assistant-before", before)
    }
}
