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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import app.daiyu.android.MarkdownParser
import app.daiyu.android.WiredActivityTestCase
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.diagnostics.ChatGeometryTrace
import app.daiyu.android.diagnostics.ScrollTextTiming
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

    private fun mount(segmented: Boolean, assistant: Boolean, source: String = body,
        restored: Boolean = false, earlier: Boolean = restored) {
        var viewport: LayoutCoordinates? = null
        val segments = if (segmented) ReplySegments { viewport } else null
        val blocks = MarkdownParser.parse(source)
        val projection = if (restored) MarkdownProjection(listOf(source), mapOf(source to blocks), defaultMarkdownParser) else null
        val reply = ChatTurnUi.Assistant("table-selection", status = RunStatus.COMPLETED, finalText = source)
        android.util.Log.i("TablePressProbe", "mount assistant=$assistant segmented=$segmented restored=$restored")
        mainThread {
            activity.setMarkdownClockContent({ (ui.mainClock.currentTime + 1L) * 1_000_000L }) {
                AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                    Box(Modifier.safeDrawingPadding()) {
                        // The 320px instrumentation window is 320dp at its native density. Forcing
                        // 2.625 here shrinks it to 122dp, putting the cell below the viewport:
                        // performScrollTo on a cell addresses its horizontal scroll parent first.
                        CompositionLocalProvider(LocalReplySegments provides segments, LocalEarlierHistory provides earlier) {
                            key(generation.intValue) {
                                Column(Modifier.size(366.dp, 610.dp).testTag("table-press-viewport")
                                    .onPlaced { viewport = it }.verticalScroll(rememberScrollState())) {
                                    if (restored) {
                                        val reveal = rememberMarkdownReveal(listOf(MarkdownTypingSource("final", source)),
                                            projection, streaming = false, terminal = true, streamSnapshot = true)
                                        RevealedMessageMarkdown(source, blocks, reveal, "final", bodyPaintFeedback = true)
                                    } else if (assistant) AssistantTurn(reply, ChatScreenActions(), showIdentity = false, showActions = false)
                                    else ParsedMessageMarkdown(source, blocks)
                                }
                            }
                        }
                    }
                }
            }
        }
        awaitBody()
        android.util.Log.i("TablePressProbe", "mounted")
    }

    private fun remount() {
        android.util.Log.i("TablePressProbe", "remount")
        ui.runOnIdle { generation.intValue++ }
        awaitBody()
    }

    private fun checkPress(label: String, text: String, segmented: Boolean? = null, sustained: Boolean = false,
        afterTable: Boolean = text != before) {
        val target = textLeaf(text)
        android.util.Log.i("TablePressProbe", "$label before scroll")
        if (!afterTable && text != before) {
            ui.onNodeWithTag("markdown-table", useUnmergedTree = true).scrollToVisible()
        }
        target.scrollToVisible()
        ui.waitForIdle()
        android.util.Log.i("TablePressProbe", "$label target=${target.fetchSemanticsNode().boundsInRoot}")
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
        if (segmented == true) assertEquals(report, true, leaf?.optBoolean("force_after"))
        if (segmented != null) assertEquals(report, segmented, leaf?.isNull("force_before") == false)
        assertEquals(report, afterTable, leaf?.optBoolean("after_table"))
    }

    fun testDistinctSelectionPressesSurviveIdenticalPointerUptime() {
        // Each fresh test clock may deliver its first long press at the same instant.
        // Exercise the trace boundary deterministically; real presses are checked separately.
        val sequences = mutableListOf<Long>()
        mainThread {
            repeat(2) {
                ChatGeometryTrace.observe { row ->
                    if (row.optString("event") == "chat_text_selection_press") sequences += row.getLong("seq")
                }.use {
                    ChatGeometryTrace.record("chat_text_selection_press", "surface" to "MARKDOWN",
                        "down_uptime_ms" to 368L, "duration_ms" to 500L)
                }
            }
        }
        assertEquals(2, sequences.size)
        assertTrue(sequences[1] > sequences[0])
    }

    fun testColdRestoredTableCellKeepsNativeTextAndSelection() {
        val mounts = CopyOnWriteArrayList<JSONObject>()
        ChatGeometryTrace.observe { row ->
            if (row.optString("event") == "history_table_mount") mounts += row
        }.use {
            mount(segmented = true, assistant = false, restored = true)
            assertTrue("expected cold restored table: $mounts", mounts.any {
                it.optBoolean("restored") && it.optBoolean("direct")
            })
        }
        checkPress("cold-restored-cell", "版本三（当前安装）", segmented = true, afterTable = false)
    }

    fun testColdRestoredStyledCellKeepsSpansAndFirstPress() {
        val label = "版本三（当前安装）"
        mount(segmented = true, assistant = false, restored = true,
            source = body.replace(label, "**$label**"))
        val styled = textLeaf(label).fetchSemanticsNode().config[SemanticsProperties.Text].single()
        assertTrue(styled.spanStyles.any { it.item.fontWeight == androidx.compose.ui.text.font.FontWeight.Bold })
        checkPress("cold-restored-styled", label, segmented = true, afterTable = false)
    }

    fun testSettledLastTableKeepsSelectionAcrossMeasuredReturn() {
        val label = "版本三（当前安装）"
        val events = CopyOnWriteArrayList<JSONObject>()
        ChatGeometryTrace.observe { row ->
            if (row.optString("event") in listOf("history_table_mount", "markdown_table_first_measure")) events += row
        }.use {
            mount(segmented = true, assistant = false, restored = true, earlier = false,
                source = body.replace(label, "**$label**"))
            fun verify(direct: Boolean): Long {
                val mount = events.last { it.getString("event") == "history_table_mount" }
                assertFalse(mount.getBoolean("restored"))
                assertTrue(mount.getBoolean("compact"))
                assertEquals(direct, mount.getBoolean("direct"))
                val id = mount.getLong("layout")
                val span = events.single { it.getString("event") == "markdown_table_first_measure" && it.getLong("layout") == id }
                assertTrue(span.getLong("measure_us") > 0L)
                assertFalse(events.toString().contains(label))
                val styled = textLeaf(label).fetchSemanticsNode().config[SemanticsProperties.Text].single()
                assertTrue(styled.spanStyles.any { it.item.fontWeight == androidx.compose.ui.text.font.FontWeight.Bold })
                return id
            }
            val cold = verify(true)
            remount()
            assertTrue(cold != verify(false))
        }
        checkPress("settled-return-cell", label, segmented = true, afterTable = false)
    }

    fun testTwoSettledTablesPairedColdEntryKeepsNativeLayouts() {
        // Synthetic geometry from a completed last reply. Alternate AB/BA, always using
        // an empty size cache. The diagnostic timer surrounds the entire table measure.
        val probe = "Words crossing a column boundary 行内换行 example"
        val dimensions = listOf(10 to 2, 3 to 3)
        val source = dimensions.mapIndexed { tableIndex, (rows, columns) ->
            fun line(r: Int) = (1..columns).joinToString("|", "|", "|") { c ->
                when {
                    r < 0 -> "---"
                    tableIndex == 0 && r == 1 && c == 1 -> "**$probe**"
                    c == 2 -> "`code$r`"
                    else -> "第$r 行第$c 列"
                }
            }
            (listOf(line(0), line(-1)) + (1..rows).map(::line)).joinToString("\n")
        }.joinToString("\n\n")
        val blocks = MarkdownParser.parse(source)
        val projection = MarkdownProjection(listOf(source), mapOf(source to blocks), defaultMarkdownParser)
        val index = mutableIntStateOf(-1)
        fun compact(i: Int) = i % 4 == 1 || i % 4 == 2
        val events = CopyOnWriteArrayList<JSONObject>()
        val previous = ScrollTextTiming.active
        ChatGeometryTrace.observe { row ->
            when (row.optString("event")) {
                "history_table_mount", "markdown_table_first_measure" -> events += row
            }
        }.use {
            try {
                mainThread {
                    activity.setMarkdownClockContent({ (ui.mainClock.currentTime + 1L) * 1_000_000L }) {
                        AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                            val trial = index.intValue
                            if (trial >= 0) key(trial) {
                                val segments = androidx.compose.runtime.remember { ReplySegments { null } }
                                CompositionLocalProvider(LocalReplySegments provides segments,
                                    LocalCompactSettledTable provides compact(trial)) {
                                    val reveal = rememberMarkdownReveal(listOf(MarkdownTypingSource("final", source)),
                                        projection, streaming = false, terminal = true, streamSnapshot = true)
                                    Column(Modifier.size(310.dp, 500.dp).verticalScroll(rememberScrollState())) {
                                        RevealedMessageMarkdown(source, blocks, reveal, "final", bodyPaintFeedback = true)
                                    }
                                }
                            }
                        }
                    }
                }
                ui.waitForIdle()
                var reference: TextLayoutResult? = null
                var heights: List<Int>? = null
                for (trial in 0 until 16) {
                    val timing = ScrollTextTiming()
                    val start = System.nanoTime()
                    mainThread { events.clear(); ScrollTextTiming.active = timing; index.intValue = trial }
                    ui.waitForIdle()
                    ui.onAllNodesWithTag("markdown-table", useUnmergedTree = true).assertCountEquals(2)
                    val sample = timing.sample(start, System.nanoTime(), countMeasureInputs = true)
                    val count = checkNotNull(sample.measureCounts)[0]
                    assertEquals(0L, sample.totals.last())
                    assertTrue("missing native layouts: $count", count >= 34)
                    val mounts = events.filter { it.getString("event") == "history_table_mount" }
                    assertEquals(dimensions, mounts.map { it.getInt("rows") to it.getInt("columns") })
                    val measures = mounts.map { mount ->
                        assertEquals(compact(trial), mount.getBoolean("direct"))
                        assertEquals(compact(trial), mount.getBoolean("compact"))
                        assertFalse(mount.getBoolean("restored"))
                        events.single { it.getString("event") == "markdown_table_first_measure" &&
                            it.getLong("layout") == mount.getLong("layout") }
                    }
                    val elapsed = measures.sumOf { it.getLong("measure_us") }
                    assertTrue(elapsed > 0L)
                    val actualHeights = measures.map { it.getInt("height_px") }
                    if (heights == null) heights = actualHeights
                    assertEquals(heights, actualHeights)
                    val results = mutableListOf<TextLayoutResult>()
                    textLeaf(probe).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(results)) }
                    val actual = results.single()
                    assertTrue(actual.lineCount > 1)
                    if (reference == null) reference = actual
                    val ref = checkNotNull(reference)
                    assertEquals(ref.layoutInput.text, actual.layoutInput.text)
                    assertEquals(ref.size, actual.size)
                    assertEquals(ref.lineCount, actual.lineCount)
                    repeat(ref.lineCount) { assertEquals(ref.getLineEnd(it), actual.getLineEnd(it)) }
                    android.util.Log.i("SettledTablePair", "trial=$trial compact=${compact(trial)} first=$count us=$elapsed")
                }
            } finally { mainThread { ScrollTextTiming.active = previous } }
        }
    }

    fun testRestoredTableBurstMeasuresEveryColdCellWithAndWithoutWarmup() {
        checkTableBurst(listOf(9 to 5, 5 to 4, 10 to 2), styled = false)
    }

    fun testFourRestoredTablesWithMixedSpansMeasureEveryCell() {
        checkTableBurst(listOf(9 to 2, 5 to 2, 11 to 4, 14 to 2), styled = true)
    }

    private fun checkTableBurst(dimensions: List<Pair<Int, Int>>, styled: Boolean) {
        // Log timing rather than asserting emulator speed; either arm must still lay out all cells.
        val expected = dimensions.sumOf { (rows, columns) -> (rows + 1) * columns }
        val sources = List(10) { trial ->
            dimensions.mapIndexed { tableIndex, (rows, columns) ->
                fun line(row: Int) = (1..columns).joinToString("|", "|", "|") { col ->
                    val label = "内容$trial$tableIndex-$row-$col 排版示例"
                    when {
                        row < 0 -> "---"
                        !styled -> label
                        col == 1 -> "**$label**"
                        row % 4 == 0 -> "`$label`"
                        else -> label
                    }
                }
                (listOf(line(0), line(-1)) + (1..rows).map(::line)).joinToString("\n")
            }.joinToString("\n\n")
        }
        val parsed = sources.map { text -> MarkdownProjection(listOf(text), mapOf(text to MarkdownParser.parse(text)), defaultMarkdownParser) }
        val previous = ScrollTextTiming.active
        val trial = mutableIntStateOf(-1)
        fun warm(index: Int) = index % 4 == 1 || index % 4 == 2
        try {
            mainThread {
                activity.setMarkdownClockContent({ (ui.mainClock.currentTime + 1L) * 1_000_000L }) {
                    AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                        val index = trial.intValue
                        if (index >= 0) key(index) {
                            val segments = androidx.compose.runtime.remember { ReplySegments { null } }
                            CompositionLocalProvider(LocalReplySegments provides segments, LocalEarlierHistory provides true,
                                LocalTableTextWarmup provides warm(index)) {
                                val text = sources[index]
                                val reveal = rememberMarkdownReveal(listOf(MarkdownTypingSource("final", text)), parsed[index],
                                    streaming = false, terminal = true, streamSnapshot = true)
                                Column(Modifier.size(366.dp, 610.dp).verticalScroll(rememberScrollState())) {
                                    RevealedMessageMarkdown(text, parsed[index].blocks.getValue(text), reveal, "final", bodyPaintFeedback = true)
                                }
                            }
                        }
                    }
                }
            }
            ui.waitForIdle()
            sources.indices.forEach { index ->
                val timing = ScrollTextTiming()
                val start = System.nanoTime()
                mainThread { ScrollTextTiming.active = timing; trial.intValue = index }
                ui.waitForIdle()
                ui.onAllNodesWithTag("markdown-table", useUnmergedTree = true).assertCountEquals(dimensions.size)
                val sample = timing.sample(start, System.nanoTime(), countMeasureInputs = true)
                val count = checkNotNull(sample.measureCounts)[0]
                val ns = checkNotNull(sample.measureNsByInput)[0]
                android.util.Log.i("TableBurst", "trial=$index warm=${warm(index)} first=$count ns=$ns")
                assertEquals(0L, sample.totals.last())
                assertTrue("missing first layouts: $count of $expected", count >= expected)
                assertTrue(ns > 0L)
            }
        } finally { mainThread { ScrollTextTiming.active = previous } }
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
        awaitNodeTouchReady(grid)
        val axis = grid.fetchSemanticsNode().config[SemanticsProperties.HorizontalScrollAxisRange]
        assertEquals(0f, axis.value(), .01f)
        // The tag covers the outer border, but only the inset viewport scrolls. Start inside it,
        // then pause before lifting so that the next long press isn't stopping a fling.
        grid.performTouchInput {
            down(Offset(width * .85f, center.y))
            repeat(5) { moveBy(Offset(-width * .09f, 0f), delayMillis = 32L) }
            moveTo(Offset(width * .4f, center.y), delayMillis = 180L)
            up()
        }
        awaitVisualIdle()
        assertTrue("table did not move: ${axis.value()} of ${axis.maxValue()}", axis.value() > 0f)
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
        // Exercise the real scrolling container. A nested performScrollTo on clipped text can
        // keep asking for the same delta at an edge; bound the trip and verify both endpoints.
        val viewport = node("table-press-viewport")
        val last = textLeaf("第 20 段补充说明，滚动后仍应可以选择。")
        repeat(6) {
            if (!last.isDisplayed()) viewport.performTouchInput { swipeUp() }
        }
        last.assertIsDisplayed()
        textLeaf(before).assertIsNotDisplayed()
        repeat(6) {
            if (!textLeaf(before).isDisplayed()) viewport.performTouchInput { swipeDown() }
        }
        textLeaf(before).assertIsDisplayed()
        last.assertIsNotDisplayed()
        checkPress("scroll-return", after, true)
    }

    fun testCompletedAssistantTableBeforeControl() {
        mount(segmented = true, assistant = true)
        checkPress("assistant-before", before)
    }
}
