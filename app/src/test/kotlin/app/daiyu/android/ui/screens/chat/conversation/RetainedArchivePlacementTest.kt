package app.daiyu.android.ui.screens.chat.conversation

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import app.daiyu.android.diagnostics.ChatGeometryTrace
import app.daiyu.android.diagnostics.ReplayFrameProbe
import app.daiyu.android.diagnostics.ReplayRebindTrail
import app.daiyu.android.diagnostics.SidebarLandingWork
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.data.model.AppearanceThemeMode
import app.daiyu.android.domain.ConversationId
import app.daiyu.android.storage.ChatHistoryIndex
import app.daiyu.android.ui.app.AgentAppTheme
import app.daiyu.android.ui.components.ConversationDrawerControlsState
import app.daiyu.android.ui.components.ConversationSidePaneScaffold
import app.daiyu.android.ui.model.ConversationModeUi
import app.daiyu.android.ui.model.ConversationPaneUiState
import app.daiyu.android.ui.model.ConversationSummaryUi
import app.daiyu.android.ui.navigation.PageRetainedContent
import top.yukonga.miuix.kmp.squircle.LocalSquircleEnabled
import app.daiyu.android.ui.screens.settings.DaiyuSettingsScreen
import java.io.File
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Real Compose rendering of controlled inputs; no device history, endpoints or gesture timings. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = android.app.Application::class, sdk = [34], qualifiers = "zh-rCN-w400dp-h800dp-xhdpi")
class RetainedArchivePlacementTest {
    private fun render(name: String, dark: Boolean = false, pixels: IntArray? = null,
        beforeFinal: ((ComposeView, Bitmap) -> Unit)? = null, content: @Composable () -> Unit,
    ) {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val view = ComposeView(activity.get())
        activity.get().setContentView(view)
        val bitmap = Bitmap.createBitmap(800, 1600, Bitmap.Config.ARGB_8888)
        try {
            val mode = if (dark) AppearanceThemeMode.DARK else AppearanceThemeMode.LIGHT
            val appearance = AppearanceSettings(themeMode = mode, blurEnabled = false)
            view.setContent {
                // Robolectric 4.16's native RuntimeShader parser does not accept the
                // AGSL color layout qualifier used by Miuix's squircle brush. Keep the
                // real page composition and rendering, but use its supported shape path.
                CompositionLocalProvider(LocalSquircleEnabled provides false) {
                    AgentAppTheme(appearance, applyInterfaceScale = true) {
                        PageRetainedContent(visible = true, active = true) { content() }
                    }
                }
            }
            beforeFinal?.invoke(view, bitmap)
            view.measure(View.MeasureSpec.makeMeasureSpec(bitmap.width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(bitmap.height, View.MeasureSpec.EXACTLY))
            view.layout(0, 0, bitmap.width, bitmap.height)
            bitmap.eraseColor(if (dark) Color.BLACK else Color.WHITE)
            view.draw(Canvas(bitmap))
            if (pixels != null) bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            System.getenv("GITHUB_WORKSPACE")?.let {
                val file = File(it, "archive-placements/$name.png")
                file.parentFile?.mkdirs()
                file.outputStream().use { out -> assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) }
            }
            val base = bitmap.getPixel(0, 0)
            assertTrue("empty $name", (0 until bitmap.height step 4).count { y ->
                (0 until bitmap.width step 4).any { x -> bitmap.getPixel(x, y) != base }
            } > 20)
        } finally {
            bitmap.recycle()
            view.disposeComposition()
            activity.pause().stop().destroy()
        }
    }

    @Test fun retainedDestinationMeasuresHomeInBothAppearanceModes() {
        for (dark in listOf(false, true)) render(if (dark) "entry-dark" else "entry-light", dark) {
            DaiyuSettingsScreen(onBack = {}, onRoute = {})
        }
    }

    @Test fun openDrawerKeepsFullWidthUnderlayAndVisiblePanel() {
        val pane = ConversationPaneUiState(List(4) {
            ConversationSummaryUi("row-$it", "历史会话 ${it + 1}", "归档与滚动检查", "10:2$it", mode = ConversationModeUi.Chat, isToday = true)
        }, "row-0", "")
        var contentWidth = 0
        render("drawer") {
            ConversationSidePaneScaffold(pane, ConversationDrawerControlsState(), visible = true, backHandlerEnabled = true,
                onOpen = {}, onDismiss = {}, onSearchChange = {}, onConversationSelected = {}, onConversationRename = {},
                onConversationDelete = {}, onNewConversation = {}, onSelectAssistant = {}, onEditAssistant = {},
                onOpenAssistants = {}, onOpenSettings = {}, onOpenModelProviders = {}, onOpenUsageStats = {},
                onOpenSkills = {}, onOpenPermissions = {}) {
                Layout(content = {}) { _, constraints ->
                    contentWidth = constraints.maxWidth
                    layout(contentWidth, constraints.maxHeight) {}
                }
            }
        }
        assertEquals(800, contentWidth)
    }

    @Test fun detachedShortGridDrawsEachNativeCellWithoutNewFeedback() {
        drawBodyGrid("short-grid", null, null)
    }

    @Test fun tracedBodyStillMeasuresOnceAndKeepsEmptyGridsOutOfTheRowPass() {
        val expected = IntArray(800 * 1600)
        drawBodyGrid("grid-body", expected, null)
        val actual = IntArray(expected.size)
        var empty = 0
        var drawn = 0
        var measured = 0
        val tap = object : ReplayFrameProbe.Sink {
            override val rebinds = ReplayRebindTrail(Thread.currentThread())
            override val needsGroup = false
            override fun composeStart(group: ReplayFrameProbe.Area?) = Unit
            override fun composeEnd() = Unit
            override fun sample(work: ReplayFrameProbe.Work, start: Long, end: Long) = Unit
            override fun source(kind: ReplayFrameProbe.Source, state: Any) = Unit
            override fun event(kind: ReplayFrameProbe.Event) = Unit
            override fun region(area: ReplayFrameProbe.Area, start: Long, end: Long, work: ReplayFrameProbe.Work?) {
                if (work == ReplayFrameProbe.Work.COLUMN_EMPTY) empty++
                if (area == ReplayFrameProbe.Area.ROW_DRAW) drawn++
            }
        }
        val lease = ChatGeometryTrace.observe { row ->
            if (row.optString("event") == "markdown_table_first_measure") measured++
        }
        try {
            ReplayFrameProbe.attach(tap)
            drawBodyGrid("grid-observed", actual) { view, bitmap ->
                for (h in 1596..1598) {
                    view.measure(View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
                    view.layout(0, 0, 800, h)
                    view.draw(Canvas(bitmap))
                }
                assertTrue("lost direct frame under observation", empty > 0)
                assertEquals(0, drawn)
            }
            assertEquals(1, measured)
            assertTrue("return must draw native rows", drawn >= 4)
            assertTrue("observer changed the returned body", expected.contentEquals(actual))
        } finally {
            ReplayFrameProbe.detach(tap)
            lease.close()
        }
    }

    private fun drawBodyGrid(name: String, pixels: IntArray?, before: ((ComposeView, Bitmap) -> Unit)?) {
        val text = "|阶段|状态|\n|---|---|\n|准备|完成|\n|保存|完成|\n|恢复|就绪|\n\n最新进度。"
        val blocks = app.daiyu.android.MarkdownParser.parse(text)
        val offsets = markdownTableCellOffsets(blocks.first() as app.daiyu.android.MarkdownBlock.Table)
        val end = markdownBlocksDisplayText(blocks).length
        val ink = MarkdownInk(0).apply { restorePrefix(end); detached = true }
        val playback = ReplyPlayback(ReplyPresentationControl("grid", true), false)
        val guard = StreamingTextClearance()
        val publication = MarkdownPaintPublication().apply { active = true }
        var host: LayoutCoordinates? = null
        val viewport = MarkdownTableViewport { host }
        var pulses = 0
        ink.onGlyphDrawn = { pulses += it }
        render(name, pixels = pixels, beforeFinal = before) {
            Layout(modifier = Modifier.onPlaced {
                host = it
                guard.update(it, it, 0, 0, it.size.height, protect = false, clampToViewport = false)
            }, content = {
                CompositionLocalProvider(LocalMarkdownTableViewport provides viewport,
                    LocalMarkdownInk provides ink, LocalStreamingTextClearance provides guard,
                    LocalReplyPlayback provides playback, LocalReplyCursorDetached provides true,
                    LocalMarkdownPaintPublication provides publication) {
                    androidx.compose.foundation.layout.Box { ParsedMessageMarkdown(text, blocks) }
                }
            }) { items, constraints ->
                val child = items.single().measure(Constraints(maxWidth = constraints.maxWidth - 64))
                val top = if (before != null && constraints.maxHeight != 1600) 3600 + constraints.maxHeight else 60
                layout(constraints.maxWidth, constraints.maxHeight) { child.placeRelative(32, top) }
            }
        }
        assertEquals(4, offsets.size)
        for (row in offsets) {
            assertEquals(2, row.size)
            for (offset in row) assertEquals("offset=$offset", 2, ink.paintedLength(offset))
        }
        assertEquals(0, pulses)
    }

    @Test fun landingCountsRealRowMountsAndBothPlacementPathsDrawUnderTheGuard() {
        drawGrid("grid-window", expand = false)
        drawGrid("grid-expanded", expand = true)
    }

    @Test fun rightAlignedGridMatchesASeparateScrollingFrameAndStillPaintsEveryCell() {
        val before = IntArray(800 * 1600)
        val after = IntArray(before.size)
        drawGrid("grid-rtl-reference", expand = false, merged = false, pixels = before)
        drawGrid("grid-rtl-frame", expand = false, merged = true, pixels = after)
        assertArrayEquals(before, after)
    }

    private fun drawGrid(name: String, expand: Boolean, merged: Boolean? = null, pixels: IntArray? = null) {
        val table = app.daiyu.android.MarkdownParser.parse(
            "|阶段|状态|\n|---|---|\n|准备|完成|\n|保存|完成|\n|恢复|就绪|"
        ).single() as app.daiyu.android.MarkdownBlock.Table
        val end = markdownBlockLength(table)
        val offsets = markdownTableCellOffsets(table)
        val trace = SidebarLandingWork.Detail(java.util.concurrent.atomic.AtomicBoolean(false))
        val guard = StreamingTextClearance()
        val publication = MarkdownPaintPublication().apply { active = true }
        val ink = MarkdownInk(0).apply { restorePrefix(end + 1); detached = true }
        val playback = ReplyPlayback(ReplyPresentationControl("grid", true), false)
        val painted = mutableMapOf<Int, TextLayoutResult>()
        val selection = mutableStateOf(expand)
        val visibility = mutableStateOf(end)
        var host: LayoutCoordinates? = null
        val viewport = MarkdownTableViewport { host }
        var readyAfterDraw = false
        render(name, pixels = pixels) {
            val width = 160.dp
            val inner = with(LocalDensity.current) { width.roundToPx() - 2 * 10.dp.roundToPx() }
            val columns = List(2) { MarkdownTableColumn(Modifier, inner, TextStyle.Default, TextStyle.Default) }
            val horizontal = ShortTableColumns(rememberScrollState(), 740,
                TablePaint(2, androidx.compose.ui.graphics.Color.Gray, androidx.compose.ui.graphics.Color.LightGray))
            Layout(modifier = Modifier.onPlaced {
                host = it
                guard.update(it, it, 0, 0, it.size.height, protect = false, clampToViewport = false)
            }.drawWithContent {
                drawContent()
                readyAfterDraw = publication.ready
            }, content = {
                CompositionLocalProvider(LocalMarkdownInk provides ink, LocalStreamingTextClearance provides guard,
                    LocalReplyPlayback provides playback, LocalReplyCursorDetached provides true,
                    LocalMarkdownPaintedText provides painted, LocalMarkdownPaintPublication provides publication) {
                    val rows: @Composable (Modifier?) -> Unit = { frame ->
                        WindowedTableRows(table, listOf(width, width), columns, viewport, selection, visibility,
                            offsets, end, guard, playback, false, false, paintOffset = 0, horizontal = horizontal,
                            directInk = ink, rowTrace = trace, frame = frame) { error("unexpected fallback for full grid") }
                    }
                    if (merged == null) rows(null) else CompositionLocalProvider(
                        LocalLayoutDirection provides LayoutDirection.Rtl,
                    ) {
                        val frame = Modifier.fillMaxWidth().padding(3.dp).markdownTableScroll(horizontal.scroll)
                        if (merged) rows(frame) else Column(frame) { rows(null) }
                    }
                }
            }) { items, bounds ->
                val child = items.single().measure(if (merged == null) Constraints() else Constraints(maxWidth = 736))
                if (merged != null) assertEquals(736, child.width)
                layout(bounds.maxWidth, bounds.maxHeight) { child.placeRelative(32, 60) }
            }
        }
        assertTrue(trace.fields(), "stMount=4" in trace.fields().split(' '))
        assertTrue(readyAfterDraw)
        assertEquals(offsets.flatten().toSet(), painted.keys)
        for (offset in offsets.flatten()) assertEquals(2, ink.paintedLength(offset))
    }

    @Test fun emptyGridCrossesBothPhysicalCutsAndPaintsOnTheFirstReturningPlacement() {
        val table = app.daiyu.android.MarkdownParser.parse(
            "|阶段|状态|\n|---|---|\n|准备|完成|\n|保存|完成|\n|恢复|就绪|"
        ).single() as app.daiyu.android.MarkdownBlock.Table
        val end = markdownBlockLength(table)
        val offsets = markdownTableCellOffsets(table)
        val ink = MarkdownInk(0).apply { restorePrefix(end + 1); detached = true }
        val playback = ReplyPlayback(ReplyPresentationControl("jump", true), false)
        val clearance = StreamingTextClearance()
        var bodyHeight = 0
        var shared = 0
        val guard = object : TableViewportBounds by clearance {
            override fun whollyAboveViewport(coordinates: LayoutCoordinates?, height: Int,
                host: LayoutCoordinates?, projectedTop: Float): Boolean {
                val proved = clearance.whollyAboveViewport(coordinates, height, host, projectedTop)
                if (proved && coordinates?.size?.height == bodyHeight && projectedTop.isFinite()) shared++
                return proved
            }
        }
        val publication = MarkdownPaintPublication().apply { active = true }
        val painted = mutableMapOf<Int, TextLayoutResult>()
        val selection = mutableStateOf(false)
        val visibility = mutableStateOf(end)
        var list: LayoutCoordinates? = null
        val viewport = MarkdownTableViewport { list }
        var y = 3100
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val view = ComposeView(activity.get())
        val bitmap = Bitmap.createBitmap(800, 1600, Bitmap.Config.ARGB_8888)
        fun show(top: Int, height: Int) {
            y = top
            view.measure(View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
            view.layout(0, 0, 800, height)
            bitmap.eraseColor(Color.WHITE)
            view.draw(Canvas(bitmap))
        }
        try {
            activity.get().setContentView(view)
            view.setContent {
                val width = 200.dp
                val inner = with(LocalDensity.current) { width.roundToPx() - 2 * 10.dp.roundToPx() }
                val inset = with(LocalDensity.current) { 3.dp.roundToPx() }
                val columns = List(2) { MarkdownTableColumn(Modifier, inner, TextStyle.Default, TextStyle.Default) }
                val horizontal = ShortTableColumns(rememberScrollState(), 736,
                    TablePaint(2, androidx.compose.ui.graphics.Color.Gray, androidx.compose.ui.graphics.Color.LightGray))
                Layout(modifier = Modifier.onPlaced {
                    list = it
                    clearance.update(it, it, 0, 0, it.size.height, protect = false, clampToViewport = false)
                }, content = {
                    CompositionLocalProvider(LocalMarkdownInk provides ink, LocalStreamingTextClearance provides clearance,
                        LocalReplyPlayback provides playback, LocalReplyCursorDetached provides true,
                        LocalMarkdownPaintedText provides painted, LocalMarkdownPaintPublication provides publication,
                        LocalLayoutDirection provides LayoutDirection.Rtl) {
                        MarkdownBodyColumn(unbounded = true) {
                            Layout(content = {}) { _, _ -> layout(101, 120) {} }
                            val frame = Modifier.fillMaxWidth().padding(3.dp).markdownTableScroll(horizontal.scroll)
                            WindowedTableRows(table, listOf(width, width), columns, viewport, selection, visibility,
                                offsets, end, guard, playback, false, false, paintOffset = 0, horizontal = horizontal,
                                directInk = ink, frame = frame, directInset = inset) { error("unexpected fallback") }
                        }
                    }
                }) { items, bounds ->
                    val body = items.single().measure(Constraints(maxWidth = 736))
                    assertEquals(736, body.width)
                    if (bodyHeight != 0) assertEquals(bodyHeight, body.height)
                    bodyHeight = body.height
                    layout(bounds.maxWidth, bounds.maxHeight) { body.placeRelativeWithLayer(32, y) }
                }
            }
            show(3100, 1596)
            show(3110, 1597)
            assertFalse(publication.ready)
            assertTrue(painted.isEmpty())
            show(-3200, 1598)
            show(-3210, 1599)
            assertTrue("no real column cut", shared > 0)
            assertTrue(publication.ready)
            assertTrue(painted.isEmpty())
            show(32, 1600)
            assertEquals(offsets.flatten().toSet(), painted.keys)
            for (offset in offsets.flatten()) assertEquals(2, ink.paintedLength(offset))
            assertTrue(publication.ready)
            // Force the populated window completely out of the return band.
            // A cached layout is not evidence that its replacement leaf drew.
            val firstVisit = painted.toMap()
            val pixels = IntArray(bitmap.width * bitmap.height)
            bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            show(5400, 1596)
            assertFalse(publication.ready)
            painted.clear()
            show(5410, 1597)
            assertTrue(painted.isEmpty())
            assertFalse(publication.ready)
            show(32, 1600)
            assertEquals(firstVisit.keys, painted.keys)
            for (offset in firstVisit.keys) assertTrue(firstVisit[offset] === painted[offset])
            assertTrue(publication.ready)
            val again = IntArray(pixels.size)
            bitmap.getPixels(again, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            assertTrue("row return changed the rendered grid", pixels.contentEquals(again))
            // Accessibility can ask for the layout on either side of measure.
            val early = RichAnchor(null)
            val late = RichAnchor(null)
            assertTrue(early.layout == null)
            for (native in firstVisit.values) {
                early.update(native)
                late.update(native)
                assertTrue(early.layout === native && late.layout === native)
            }
            System.getenv("GITHUB_WORKSPACE")?.let {
                val file = File(it, "archive-placements/grid-jump.png")
                file.parentFile?.mkdirs()
                file.outputStream().use { out -> assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) }
            }
        } finally {
            bitmap.recycle()
            view.disposeComposition()
            activity.pause().stop().destroy()
        }
    }

    @Test fun retainedArchiveKeepsHeightWhenJumpingFromFirstToLastWorkflow() {
        val turns = List(8) { i ->
            val text = "### 第 ${i + 1} 组\n\n已整理本次阅读记录。\n\n项目 | 状态\n--- | ---\n历史 | 已恢复\n正文 | 已显示\n表格 | 已排版"
            val items = listOf(MessageContentUi.Tool(WorkStepUi("call-$i", "整理记录", "完成", WorkStepState.OK)),
                MessageContentUi.Text("body-$i", text))
            ChatTurnUi.Assistant("turn-$i", content = items)
        }
        val index = ChatHistoryIndex(ConversationId("archive"), listOf(
            ChatHistoryIndex.Row(1L, "answer", "run", "assistant", 0, emptyList(), "bundle")))
        val history = IndexedChatHistory.prepare(index, 1, {}, load = {
            IndexedChatHistory.Content(turns, emptyList(), emptyMap(), emptyList(), 1000L)
        }, prepareMarkdown = { PreparedHistoryMarkdown(it.turns) {} }, detail = { _, _ -> error("unexpected detail") })
        var viewport: LayoutCoordinates? = null
        val session = ReplySegments { viewport }
        var firstHeight = 0
        for (pass in listOf("cold", "bottom", "return")) {
            viewport = null
            var height = 0
            render(pass) {
                Layout(modifier = Modifier.onPlaced { viewport = it }, content = {
                    IndexedHistoryRow(history, 0, ChatScreenActions(), null, {}, null, null, null, null, {}, session) {}
                }) { children, limits ->
                    val row = children.single().measure(Constraints(maxWidth = limits.maxWidth))
                    height = row.height
                    layout(limits.maxWidth, limits.maxHeight) {
                        row.place(0, if (pass == "bottom") limits.maxHeight - row.height else 0)
                    }
                }
            }
            if (pass == "cold") { assertTrue(height > 1600); firstHeight = height }
            else assertEquals(firstHeight, height)
        }
    }
}
