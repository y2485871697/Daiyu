package app.daiyu.android.ui.screens.chat.conversation

import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.size
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.unit.Constraints
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextLayoutResult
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

    fun testEntirelyDeferredTableAloneHoldsPublicationUntilDisposed() {
        val table = MarkdownParser.parse(source).single() as MarkdownBlock.Table
        val offsets = markdownTableCellOffsets(table)
        val end = markdownBlockLength(table)
        val limit = mutableIntStateOf(end)
        val selection = mutableStateOf(false)
        val mounted = mutableStateOf(true)
        val guard = StreamingTextClearance()
        val publication = MarkdownPaintPublication().apply { active = true }
        var list: LayoutCoordinates? = null
        val viewport = MarkdownTableViewport { list }
        val columns = List(2) { MarkdownTableColumn(Modifier, 90, TextStyle.Default, TextStyle.Default) }
        val widths = List(2) { 110.dp }
        mainThread { activity.setContent {
            if (mounted.value) Layout(content = {
                CompositionLocalProvider(LocalMarkdownPaintPublication provides publication) {
                    WindowedTableRows(table, widths, columns, viewport, selection, limit, offsets, end,
                        guard, null, false, false) { i -> BasicText("deferred-$i") }
                }
            }, modifier = Modifier.size(300.dp, 196.dp).clipToBounds().onPlaced {
                list = it
                guard.update(it, it, 0, 0, it.size.height, protect = true, clampToViewport = true)
            }) { items, constraints ->
                val child = items.single().measure(Constraints())
                layout(constraints.maxWidth, constraints.maxHeight) {
                    child.placeRelative(0, constraints.maxHeight + 180.dp.roundToPx())
                }
            }
        } }
        ui.waitForIdle()
        for (i in 0..3) ui.onNodeWithText("deferred-$i", useUnmergedTree = true).assertDoesNotExist()
        mainThread {
            // There are no other native leaves, reservations or source installations.
            assertFalse(publication.ready)
            mounted.value = false
        }
        ui.waitForIdle()
        mainThread { assertTrue(publication.ready) }
    }

    fun testGuardedSpentRowsRetainPendingUntilNativeReturnAndDraw() {
        val text = buildString {
            append("|阶段|状态|\n|---|---|\n")
            for (i in 1..16) append("|记录$i|完成$i|\n")
            append("\n以上为本次进度。")
        }
        val blocks = MarkdownParser.parse(text)
        val end = markdownBlocksDisplayText(blocks).length
        val ink = MarkdownInk(0).apply { restorePrefix(end) }
        val guard = StreamingTextClearance()
        val publication = MarkdownPaintPublication().apply { active = true }
        var list: LayoutCoordinates? = null
        val viewport = MarkdownTableViewport { list }
        val showEnd = mutableStateOf(false)
        val mounted = mutableStateOf(true)
        mainThread { activity.setContent {
            AgentAppTheme(AppearanceSettings(themeMode = AppearanceThemeMode.LIGHT), applyInterfaceScale = false) {
                if (mounted.value) Box(Modifier.safeDrawingPadding()) {
                    Layout(content = {
                        CompositionLocalProvider(LocalMarkdownTableViewport provides viewport,
                            LocalMarkdownInk provides ink, LocalStreamingTextClearance provides guard,
                            LocalMarkdownPaintPublication provides publication) {
                            Box { ParsedMessageMarkdown(text, blocks) }
                        }
                    }, modifier = Modifier.size(300.dp, 196.dp).testTag("guarded-table").clipToBounds()
                        .background(MiuixTheme.colorScheme.background).onPlaced {
                            list = it
                            guard.update(it, it, 0, 0, it.size.height, protect = true, clampToViewport = true)
                        }) { items, constraints ->
                        val child = items.single().measure(constraints.copy(minHeight = 0, maxHeight = Constraints.Infinity))
                        val height = constraints.maxHeight
                        layout(constraints.maxWidth, height) {
                            child.placeRelative(0, if (showEnd.value) height - child.height else 0)
                        }
                    }
                }
            }
        } }
        val dir = File(activity.getExternalFilesDir(null), "visual-diagnostics/table-guard")
        check(dir.isDirectory || dir.mkdirs())
        fun frame(name: String) {
            ui.waitForIdle()
            val image = captureScreenNode(ui.onNodeWithTag("guarded-table"))
            File(dir, "$name.png").outputStream().use {
                check(image.asAndroidBitmap().compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
            }
        }
        frame("top")
        ui.onNodeWithText("记录1", useUnmergedTree = true).assertIsDisplayed()
        ui.onNodeWithText("记录16", useUnmergedTree = true).assertDoesNotExist()
        mainThread {
            assertFalse(publication.ready)
            assertTrue(ink.diagnosticDrawCursor < end.toDouble())
            showEnd.value = true
        }
        frame("end")
        ui.onNodeWithText("记录16", useUnmergedTree = true).assertIsDisplayed()
        ui.onNodeWithText("以上为本次进度。", useUnmergedTree = true).assertIsDisplayed()
        ui.waitUntil(5_000) { publication.ready && ink.diagnosticDrawCursor == end.toDouble() }
        mainThread { showEnd.value = false }
        frame("return")
        ui.onNodeWithText("记录1", useUnmergedTree = true).assertIsDisplayed()
        ui.onNodeWithText("记录16", useUnmergedTree = true).assertDoesNotExist()
        mainThread { assertFalse(publication.ready); mounted.value = false }
        ui.waitForIdle()
        mainThread { assertTrue(publication.ready) }
    }

    fun testDetachedReturnSkipsPlacementAndRearmsActualCells() {
        val text = "$source\n\n最新进度。"
        val blocks = MarkdownParser.parse(text)
        val end = markdownBlocksDisplayText(blocks).length
        val ink = MarkdownInk(0).apply { restorePrefix(end); detached = true }
        val playback = ReplyPlayback(ReplyPresentationControl("test", true), false)
        val guard = StreamingTextClearance()
        val publication = MarkdownPaintPublication().apply { active = true }
        val away = mutableStateOf(false)
        val mounted = mutableStateOf(true)
        var list: LayoutCoordinates? = null
        val viewport = MarkdownTableViewport { list }
        var pulses = 0
        ink.onGlyphDrawn = { pulses += it }
        mainThread { activity.setContent {
            AgentAppTheme(AppearanceSettings(themeMode = AppearanceThemeMode.LIGHT), applyInterfaceScale = false) {
                if (mounted.value) Box(Modifier.safeDrawingPadding()) {
                    Layout(content = {
                        CompositionLocalProvider(LocalMarkdownTableViewport provides viewport,
                            LocalMarkdownInk provides ink, LocalStreamingTextClearance provides guard,
                            LocalReplyPlayback provides playback, LocalReplyCursorDetached provides true,
                            LocalMarkdownPaintPublication provides publication) {
                            Box { ParsedMessageMarkdown(text, blocks) }
                        }
                    }, modifier = Modifier.size(300.dp, 330.dp).testTag("return-table").clipToBounds()
                        .background(MiuixTheme.colorScheme.background).onPlaced {
                            list = it
                            guard.update(it, it, 0, 0, it.size.height, protect = false, clampToViewport = false)
                        }) { items, constraints ->
                        val child = items.single().measure(constraints.copy(minHeight = 0, maxHeight = Constraints.Infinity))
                        layout(constraints.maxWidth, constraints.maxHeight) {
                            child.placeRelative(0, if (away.value) constraints.maxHeight + 108.dp.roundToPx() else 0)
                        }
                    }
                }
            }
        } }
        val dir = File(activity.getExternalFilesDir(null), "visual-diagnostics/table-guard")
        check(dir.isDirectory || dir.mkdirs())
        fun frame(name: String) {
            ui.waitForIdle()
            val image = captureScreenNode(ui.onNodeWithTag("return-table"))
            File(dir, "detached-$name.png").outputStream().use {
                check(image.asAndroidBitmap().compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
            }
        }
        frame("visible")
        ui.onNodeWithText("恢复", useUnmergedTree = true).assertIsDisplayed()
        ui.waitUntil(5_000) { publication.ready && ink.paintedLength(0) == 2 }
        mainThread { assertEquals(0, viewport.returns.held); away.value = true }
        frame("away")
        mainThread {
            assertTrue(viewport.returns.held in 1..4)
            assertFalse(publication.ready)
            away.value = false
        }
        frame("back")
        ui.onNodeWithText("恢复", useUnmergedTree = true).assertIsDisplayed()
        ui.waitUntil(5_000) { publication.ready }
        mainThread {
            assertEquals(0, viewport.returns.held)
            assertEquals(0, pulses)
            away.value = true
        }
        ui.waitForIdle()
        mainThread { assertFalse(publication.ready); mounted.value = false }
        ui.waitForIdle()
        mainThread { assertEquals(0, viewport.returns.held); assertTrue(publication.ready) }
    }

    private val wide = "|head|b|c|d|e|right|\n|---|---|---|---|---|---|\n" +
        "|alpha|beta|charlie|delta|echo|omega|\n|next|2|3|4|5|tail|\n|last|B|C|D|E|end|\n\nDone."

    fun testColumnChangeCarriesOnlySameRowCellsInBothDirections() {
        val table = MarkdownParser.parse(wide).first() as MarkdownBlock.Table
        val offsets = markdownTableCellOffsets(table)
        val end = markdownBlockLength(table)
        val ink = MarkdownInk(0).apply { restorePrefix(end + 1) }
        val viewport = MarkdownTableViewport { null }
        val limit = mutableIntStateOf(end)
        val selecting = mutableStateOf(false)
        val direction = mutableStateOf(androidx.compose.ui.unit.LayoutDirection.Ltr)
        val paint = TablePaint(1, androidx.compose.ui.graphics.Color.Black, androidx.compose.ui.graphics.Color.White)
        lateinit var plan: MovingTable
        mainThread { activity.setContent {
            CompositionLocalProvider(LocalMarkdownInk provides ink,
                androidx.compose.ui.platform.LocalLayoutDirection provides direction.value) {
                val inset = with(androidx.compose.ui.platform.LocalDensity.current) { 10.dp.roundToPx() }
                val widths = IntArray(6) { 160 + 2 * inset }
                val columns = List(6) { MarkdownTableColumn(Modifier, 160, TextStyle.Default, TextStyle.Default) }
                val grid = checkNotNull(rememberMovingTable(viewport, table, columns, widths, offsets,
                    0, end, limit, selecting, null, null, paint))
                androidx.compose.runtime.SideEffect { plan = grid }
            }
        } }
        ui.waitForIdle()
        fun verify(rtl: Boolean): MovingLine {
            val left = checkNotNull(plan.observedLine(1, 0b001011).value)
            val overlap = checkNotNull(plan.observedLine(1, 0b101110).value)
            val full = checkNotNull(plan.observedLine(1, -1).value)
            assertEquals(listOf(1, 2, 3, 5), overlap.cells.map { it.column })
            assertSame(left.cells[1], overlap.cells[0])
            assertSame(left.cells[2], overlap.cells[2])
            for (cell in overlap.cells) assertSame(cell, full.cells[cell.column])
            assertEquals(listOf("alpha", "beta", "charlie", "delta", "echo", "omega"),
                full.cells.map { it.layout.layoutInput.text.text })
            assertEquals(offsets[1], full.cells.map { it.offset })
            assertEquals(rtl, full.cells.first().origin.x > full.cells.last().origin.x)
            val next = checkNotNull(plan.observedLine(2, -1).value)
            assertEquals("next", next.cells.first().layout.layoutInput.text.text)
            assertTrue(next.cells.first() !== full.cells.first())
            return full
        }
        lateinit var first: MovingLine
        mainThread { first = verify(false); direction.value = androidx.compose.ui.unit.LayoutDirection.Rtl }
        ui.waitForIdle()
        mainThread { assertTrue(first.cells[1] !== verify(true).cells[1]) }
    }

    private fun saveWide(name: String) {
        ui.waitForIdle()
        val dir = File(activity.getExternalFilesDir(null), "visual-diagnostics/table-guard")
        check(dir.isDirectory || dir.mkdirs())
        val image = captureScreenNode(ui.onNodeWithTag("wide-clip"))
        File(dir, "wide-$name.png").outputStream().use {
            check(image.asAndroidBitmap().compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
        }
    }

    // Move the real subtree through two placements before settling at its
    // original coordinates. The paired screenshots must match pixel for pixel;
    // assert the hit target survived the intermediate offset too.
    private fun moveWide(shift: androidx.compose.runtime.MutableState<Int>, label: String): Int {
        val node = ui.onNodeWithText(label, useUnmergedTree = true)
        val before = node.fetchSemanticsNode()
        val start = before.boundsInRoot.top
        val id = before.id
        mainThread { shift.value = -2 }
        ui.waitForIdle()
        val shifted = node.fetchSemanticsNode()
        assertEquals(id, shifted.id)
        assertTrue(shifted.boundsInRoot.top < start)
        mainThread { shift.value = 0 }
        ui.waitForIdle()
        assertEquals(id, node.fetchSemanticsNode().id)
        return id
    }

    fun testRetiredWideRowsReturnWithFreshNativeCellsAndNoParkedDebt() {
        val text = buildString {
            append("|head|b|c|d|e|right|\n|---|---|---|---|---|---|\n")
            repeat(48) { append("|label$it|beta|c|d|e|last$it|\n") }
            append("\nDone.")
        }
        val blocks = MarkdownParser.parse(text)
        val end = markdownBlocksDisplayText(blocks).length
        val ink = MarkdownInk(0).apply { restorePrefix(end); detached = true }
        val playback = ReplyPlayback(ReplyPresentationControl("recycle", true), false)
        val guard = StreamingTextClearance()
        val publication = MarkdownPaintPublication().apply { active = true }
        val mounted = mutableStateOf(true)
        val bottom = mutableStateOf(false)
        var list: LayoutCoordinates? = null
        val viewport = MarkdownTableViewport { list }
        mainThread { activity.setContent {
            AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                if (mounted.value) Box(Modifier.safeDrawingPadding()) {
                    Layout(content = {
                        CompositionLocalProvider(LocalMarkdownTableViewport provides viewport,
                            LocalMarkdownInk provides ink, LocalStreamingTextClearance provides guard,
                            LocalReplyPlayback provides playback, LocalReplyCursorDetached provides true,
                            LocalMarkdownPaintPublication provides publication) {
                            Box { ParsedMessageMarkdown(text, blocks) }
                        }
                    }, modifier = Modifier.size(300.dp, 320.dp).clipToBounds().onPlaced {
                        list = it
                        guard.update(it, it, 0, 0, it.size.height, protect = false, clampToViewport = false)
                    }) { items, constraints ->
                        val child = items.single().measure(constraints.copy(minHeight = 0, maxHeight = Constraints.Infinity))
                        layout(constraints.maxWidth, constraints.maxHeight) {
                            child.placeRelative(0, if (bottom.value) constraints.maxHeight - child.height else 0)
                        }
                    }
                }
            }
        } }
        // A jump greater than the return reach must retire even an unexpired
        // seat. Exercise reuse in both directions, not just a held anchor.
        repeat(4) { step ->
            val atEnd = step % 2 != 0
            mainThread { bottom.value = atEnd }
            ui.waitForIdle()
            val visible = if (atEnd) "label47" else "label0"
            val retired = if (atEnd) "label0" else "label47"
            ui.onNodeWithText(visible, useUnmergedTree = true).assertIsDisplayed()
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { read ->
                    val layouts = mutableListOf<TextLayoutResult>()
                    assertTrue(read(layouts))
                    assertEquals(visible, layouts.single().layoutInput.text.text)
                }
            ui.onNodeWithText(retired, useUnmergedTree = true).assertDoesNotExist()
            mainThread { assertEquals(0, viewport.returns.held); assertFalse(publication.ready) }
        }
        mainThread { mounted.value = false }
        ui.waitForIdle()
        mainThread { assertTrue(publication.ready); assertEquals(0, viewport.returns.held) }
    }

    fun testDetachedWideColumnsOweRealDrawsOnHorizontalScrollAndFollow() {
        val blocks = MarkdownParser.parse(wide)
        val end = markdownBlocksDisplayText(blocks).length
        val offsets = markdownTableCellOffsets(blocks.first() as MarkdownBlock.Table)[1]
        val ink = MarkdownInk(0).apply { restorePrefix(end); detached = true }
        val playback = ReplyPlayback(ReplyPresentationControl("wide", true), false)
        val guard = StreamingTextClearance()
        val publication = MarkdownPaintPublication().apply { active = true }
        var list: LayoutCoordinates? = null
        val shift = mutableStateOf(0)
        val viewport = MarkdownTableViewport { list }
        mainThread { activity.setContent {
            AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                Box(Modifier.safeDrawingPadding()) {
                    Layout(content = {
                        CompositionLocalProvider(LocalMarkdownTableViewport provides viewport,
                            LocalMarkdownInk provides ink, LocalStreamingTextClearance provides guard,
                            LocalReplyPlayback provides playback, LocalReplyCursorDetached provides true,
                            LocalMarkdownPaintPublication provides publication) {
                            Box { ParsedMessageMarkdown(wide, blocks) }
                        }
                    }, modifier = Modifier.size(300.dp, 360.dp).clipToBounds().testTag("wide-clip")
                        .background(MiuixTheme.colorScheme.background).onPlaced {
                            list = it
                            guard.update(it, it, 0, 0, it.size.height, protect = false, clampToViewport = false)
                        }) { items, constraints ->
                        val child = items.single().measure(constraints.copy(minHeight = 0, maxHeight = Constraints.Infinity))
                        layout(constraints.maxWidth, constraints.maxHeight) { child.placeRelative(0, shift.value) }
                    }
                }
            }
        } }
        val initialId = moveWide(shift, "alpha")
        saveWide("drag")
        val duringDrag = ui.onNodeWithText("alpha", useUnmergedTree = true)
        duringDrag.assertIsDisplayed()
        val motionId = duringDrag.fetchSemanticsNode().id
        mainThread {
            assertEquals(5, ink.paintedLength(offsets[0]))
            assertEquals(0, ink.paintedLength(offsets[5]))
            assertFalse(publication.ready)
        }
        assertEquals(initialId, motionId)
        saveWide("start")
        assertEquals(motionId, duringDrag.fetchSemanticsNode().id)
        ui.onNodeWithText("alpha", useUnmergedTree = true).assertIsDisplayed()
        ui.onNodeWithText("omega", useUnmergedTree = true).assertDoesNotExist()
        mainThread {
            assertEquals(5, ink.paintedLength(offsets[0])); assertEquals(0, ink.paintedLength(offsets[5]))
            assertFalse(publication.ready)
        }
        ui.onNodeWithTag("markdown-table", true).performSemanticsAction(SemanticsActions.ScrollBy) { it(10000f, 0f) }
        ui.waitUntil(5_000) { ink.paintedLength(offsets[5]) == 5 }
        saveWide("end")
        ui.onNodeWithText("omega", useUnmergedTree = true).assertIsDisplayed()
        ui.onNodeWithText("alpha", useUnmergedTree = true).assertDoesNotExist()
        val picked = ui.onNodeWithText("omega", useUnmergedTree = true).fetchSemanticsNode().id
        mainThread { assertFalse(publication.ready); ink.detached = false }
        ui.waitUntil(5_000) { publication.ready }
        assertEquals(picked, ui.onNodeWithText("omega", useUnmergedTree = true).fetchSemanticsNode().id)
        ui.onNodeWithText("alpha", useUnmergedTree = true).assertExists()
        saveWide("follow")
    }

    fun testRestoredEndpointKeepsLastRowNativeDuringMotion() {
        val blocks = MarkdownParser.parse(source)
        val table = blocks.single() as MarkdownBlock.Table
        val offsets = markdownTableCellOffsets(table)
        val ink = MarkdownInk(markdownBlockLength(table))
        var list: LayoutCoordinates? = null
        val shift = mutableStateOf(0)
        val viewport = MarkdownTableViewport { list }
        mainThread { activity.setContent {
            AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                Box(Modifier.safeDrawingPadding()) {
                    Layout(content = {
                        CompositionLocalProvider(LocalMarkdownTableViewport provides viewport,
                            LocalTableHistory provides true, LocalMarkdownInk provides ink) {
                            Box { ParsedMessageMarkdown(source, blocks) }
                        }
                    }, modifier = Modifier.size(340.dp, 320.dp).clipToBounds().testTag("wide-clip")
                        .background(MiuixTheme.colorScheme.background).onPlaced { list = it }) { items, constraints ->
                        val child = items.single().measure(constraints.copy(minHeight = 0, maxHeight = Constraints.Infinity))
                        layout(constraints.maxWidth, constraints.maxHeight) { child.placeRelative(0, shift.value) }
                    }
                }
            }
        } }
        val initialId = moveWide(shift, "准备")
        saveWide("endpoint-motion")
        // The prefix keeps its native range anchors. The complete last row
        // is still native, including the only leaf that can acknowledge the end.
        val prefix = ui.onNodeWithText("准备", useUnmergedTree = true)
        prefix.assertIsDisplayed()
        val prefixId = prefix.fetchSemanticsNode().id
        ui.onNodeWithText("恢复", useUnmergedTree = true).assertIsDisplayed()
        val last = ui.onNodeWithText("就绪", useUnmergedTree = true)
        last.assertIsDisplayed()
        val id = last.fetchSemanticsNode().id
        mainThread {
            assertEquals(2, ink.paintedLength(offsets[1][0]))
            assertEquals(2, ink.paintedLength(offsets.last().last()))
        }
        assertEquals(initialId, prefixId)
        saveWide("endpoint-idle")
        ui.onNodeWithText("准备", useUnmergedTree = true).assertIsDisplayed()
        assertEquals(prefixId, prefix.fetchSemanticsNode().id)
        assertEquals(id, last.fetchSemanticsNode().id)
    }

    private fun mountRestoredWide(): androidx.compose.runtime.MutableState<Int> {
        val blocks = MarkdownParser.parse(wide)
        val projection = MarkdownProjection(listOf(wide), mapOf(wide to blocks), defaultMarkdownParser)
        var list: LayoutCoordinates? = null
        val shift = mutableStateOf(0)
        val viewport = MarkdownTableViewport { list }
        val segments = ReplySegments { list }
        mainThread { activity.setContent {
            AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                Box(Modifier.safeDrawingPadding()) {
                    Layout(content = {
                        CompositionLocalProvider(LocalMarkdownTableViewport provides viewport,
                            LocalReplySegments provides segments, LocalEarlierHistory provides true) {
                            val reveal = rememberMarkdownReveal(listOf(MarkdownTypingSource("final", wide)),
                                projection, streaming = false, terminal = true, streamSnapshot = true)
                            Box { RevealedMessageMarkdown(wide, blocks, reveal, "final", bodyPaintFeedback = true) }
                        }
                    }, modifier = Modifier.size(300.dp, 360.dp).clipToBounds().testTag("wide-clip")
                        .background(MiuixTheme.colorScheme.background).onPlaced { list = it }) { items, constraints ->
                        val child = items.single().measure(constraints.copy(minHeight = 0, maxHeight = Constraints.Infinity))
                        layout(constraints.maxWidth, constraints.maxHeight) { child.placeRelative(0, shift.value) }
                    }
                }
            }
        } }
        return shift
    }

    fun testRestoredWideColumnsExpandForFirstSelectionWithoutReplacingTarget() {
        val shift = mountRestoredWide()
        val initialId = moveWide(shift, "alpha")
        saveWide("settled-drag")
        val motionId = ui.onNodeWithText("alpha", useUnmergedTree = true).fetchSemanticsNode().id
        assertEquals(initialId, motionId)
        saveWide("settled")
        val first = ui.onNodeWithText("alpha", useUnmergedTree = true)
        first.assertIsDisplayed()
        ui.onNodeWithText("omega", useUnmergedTree = true).assertDoesNotExist()
        val target = first.fetchSemanticsNode().id
        assertEquals(motionId, target)
        first.performTouchInput { longClick() }
        ui.waitForIdle()
        ui.onNodeWithText("omega", useUnmergedTree = true).assertExists()
        assertEquals(target, first.fetchSemanticsNode().id)
    }

    fun testFirstHoldAfterHorizontalDragExpandsRestoredTableInPlace() {
        val shift = mountRestoredWide()
        moveWide(shift, "alpha")
        val grid = ui.onNodeWithTag("markdown-table", useUnmergedTree = true)
        val left = ui.onNodeWithText("alpha", useUnmergedTree = true)
        val right = ui.onNodeWithText("omega", useUnmergedTree = true)
        val handle = SemanticsMatcher("native selection handle") { node ->
            node.config.any { it.key.name == "SelectionHandleInfo" }
        }
        fun handles() = ui.onAllNodes(handle, useUnmergedTree = true).fetchSemanticsNodes().size
        awaitNodeTouchReady(grid)
        val axis = grid.fetchSemanticsNode().config[SemanticsProperties.HorizontalScrollAxisRange]
        assertTrue(axis.maxValue() > 0f)
        assertEquals(0f, axis.value(), .01f)
        left.assertIsDisplayed()
        right.assertDoesNotExist()
        // Real touch drags from inside the inset. Settle at the far edge without
        // a fling; do not use scroll-to, a preparatory tap or a second hold.
        for (drag in 1..5) {
            if (axis.value() >= axis.maxValue() - .5f) break
            val previous = axis.value()
            grid.performTouchInput {
                down(Offset(width * .9f, center.y))
                for (n in 1..8) moveTo(Offset(width * (.9f - n * .1f), center.y), delayMillis = 28L)
                moveTo(Offset(width * .1f, center.y), delayMillis = 180L)
                up()
            }
            awaitVisualIdle()
            assertTrue("horizontal drag $drag did not move the table", axis.value() > previous)
        }
        val scroll = axis.value()
        assertTrue(scroll > 0f && scroll >= axis.maxValue() - .5f)
        right.assertIsDisplayed()
        left.assertDoesNotExist()
        awaitNodeTouchReady(right)
        val target = right.fetchSemanticsNode().id
        val layouts = mutableListOf<TextLayoutResult>()
        right.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
        val point = layouts.single().getBoundingBox(2).center
        assertEquals(0, handles())
        right.performTouchInput { longClick(point) }
        ui.waitForIdle()
        val deadline = android.os.SystemClock.uptimeMillis() + 5_000L
        while (handles() != 2 && android.os.SystemClock.uptimeMillis() < deadline) awaitVisualIdle()
        left.assertExists()
        for (text in listOf("beta", "charlie", "delta", "echo"))
            ui.onNodeWithText(text, useUnmergedTree = true).assertExists()
        right.assertIsDisplayed()
        assertEquals(target, right.fetchSemanticsNode().id)
        val after = grid.fetchSemanticsNode().config[SemanticsProperties.HorizontalScrollAxisRange]
        assertEquals(scroll, after.value(), .5f)
        assertEquals(2, handles())
    }

    fun testShortReturnBudgetHasNoAdmissionOrCrossSlotTransfer() {
        val budget = ShortReturnBudget()
        val events = mutableListOf<Boolean>()
        val owner = object : ShortRowSeat.Owner {
            override fun setAside(hidden: Boolean) { events.add(hidden) }
        }
        val slots = List(25) { ShortRowSeat(budget, 8, 48) }
        val first = slots.first()
        assertFalse(first.keep())
        first.bind(owner)
        assertFalse(first.keep())
        for (seat in slots) { seat.bind(owner); seat.placed() }
        for (i in 0 until 24) assertTrue(slots[i].keep())
        assertFalse(slots.last().keep())
        assertEquals(24, budget.held)
        repeat(7) { assertTrue(first.keep()) }
        assertFalse(first.keep())
        assertEquals(8, first.returning())
        assertFalse(events.last())
        assertFalse(first.keep())
        assertEquals(23, budget.held)
        assertTrue(slots.last().keep())
        slots.forEach { it.unbind(owner); it.unbind(owner) }
        assertEquals(0, budget.held)
        repeat(4) { assertTrue(budget.claim(1, 2048)) }
        assertFalse(budget.claim(1, 1))
        repeat(4) { budget.release(1, 2048) }
        repeat(6) { assertTrue(budget.claim(32, 1)) }
        assertFalse(budget.claim(1, 1))
        repeat(6) { budget.release(32, 1) }
        assertEquals(0, budget.held)
    }

    fun testSpentRowWaitsForTheTallCellWithoutHidingItsShortSibling() {
        val tall = "换行检查".repeat(16)
        val text = "|短列|$tall|\n|---|---|\n|准备|完成|\n|保存|完成|\n|恢复|就绪|\n\n结束"
        val blocks = MarkdownParser.parse(text)
        val table = blocks.first() as MarkdownBlock.Table
        val offsets = markdownTableCellOffsets(table).first()
        val end = markdownBlocksDisplayText(blocks).length
        val ink = MarkdownInk(0).apply { restorePrefix(end) }
        val guard = StreamingTextClearance()
        val publication = MarkdownPaintPublication().apply { active = true }
        var list: LayoutCoordinates? = null
        val viewport = MarkdownTableViewport { list }
        var pulses = 0
        ink.onGlyphDrawn = { pulses += it }
        mainThread { activity.setContent {
            AgentAppTheme(AppearanceSettings(themeMode = AppearanceThemeMode.LIGHT), applyInterfaceScale = false) {
                val cut = with(androidx.compose.ui.platform.LocalDensity.current) { 54.dp.roundToPx() }
                Box(Modifier.safeDrawingPadding()) {
                    Layout(content = {
                        CompositionLocalProvider(LocalMarkdownTableViewport provides viewport,
                            LocalMarkdownInk provides ink, LocalStreamingTextClearance provides guard,
                            LocalMarkdownPaintPublication provides publication) {
                            Box { ParsedMessageMarkdown(text, blocks) }
                        }
                    }, modifier = Modifier.size(320.dp, 420.dp).clipToBounds().onPlaced {
                        if (list == null) guard.update(it, it, 0, it.size.height - cut, it.size.height,
                            protect = true, clampToViewport = true)
                        list = it
                    }) { items, constraints ->
                        val child = items.single().measure(constraints.copy(minHeight = 0, maxHeight = Constraints.Infinity))
                        layout(constraints.maxWidth, constraints.maxHeight) { child.placeRelative(0, 0) }
                    }
                }
            }
        } }
        ui.waitForIdle()
        ui.onNodeWithText("短列", useUnmergedTree = true).assertIsDisplayed()
        mainThread {
            assertEquals(2, ink.paintedLength(offsets[0]))
            assertEquals(0, ink.paintedLength(offsets[1]))
            assertTrue(ink.diagnosticDrawCursor < end.toDouble())
            assertFalse(publication.ready)
            val here = checkNotNull(list)
            // No text or position change: the clearance observer alone must re-arm the row.
            guard.update(here, here, 0, 0, here.size.height, protect = false, clampToViewport = false)
        }
        ui.waitUntil(5_000) { publication.ready && ink.diagnosticDrawCursor == end.toDouble() }
        mainThread {
            assertEquals(tall.length, ink.paintedLength(offsets[1]))
            assertEquals(0, pulses)
        }
    }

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
