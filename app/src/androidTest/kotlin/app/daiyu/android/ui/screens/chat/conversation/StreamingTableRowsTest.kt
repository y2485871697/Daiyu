package app.daiyu.android.ui.screens.chat.conversation

import android.graphics.Bitmap
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import app.daiyu.android.MarkdownBlock
import app.daiyu.android.MarkdownParser
import app.daiyu.android.WiredActivityTestCase
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.data.model.AppearanceThemeMode
import app.daiyu.android.diagnostics.ScrollTextTiming
import app.daiyu.android.ui.app.AgentAppTheme
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.floor

/** Component oracle only, not a frame benchmark. Both variants run in the same
 * window; no screenshot or observation ever advances or acknowledges the ink. */
class StreamingTableRowsTest : WiredActivityTestCase() {
    override val requiresWindowDraw = true

    fun testStreamingTableRowRedrawAndPixels() {
        val intro = "已完成的段落"
        val last = "持续更新验证"
        val source = "$intro\n\n|分组|进度|\n|---|---|\n|第一组|已完成|\n|第二组|已完成|\n|第三组|已完成|\n|第四组|$last|\n"
        val blocks = MarkdownParser.parseStreaming(source)
        check(blocks.size == 2 && blocks.first() is MarkdownBlock.Paragraph)
        val table = blocks.last() as MarkdownBlock.Table
        val display = markdownBlocksDisplayText(blocks)
        val base = markdownBlockLength(blocks.first())
        val offsets = markdownTableCellOffsets(table).last()
        val earlier = base until base + offsets.first()
        val start = base + offsets.last()
        check(display.substring(start) == last && display.take(base) == intro)
        val boundaries = MarkdownTextBoundaries(display)
        val directory = File(activity.getExternalFilesDir(null), "visual-diagnostics/row-ink")
        check(directory.isDirectory || directory.mkdirs())
        val summary = File(directory, "visits.csv")
        summary.writeText("mode,step,cursor,old_text_draws,old_grid_draws,old_measures,prose_draws,prose_measures,painted_end\n")
        val samples = mutableListOf<Bitmap>()
        val timing = ScrollTextTiming()
        val draws = AtomicInteger()
        val grids = AtomicInteger()
        val measures = AtomicInteger()
        val proseDraws = AtomicInteger()
        val proseMeasures = AtomicInteger()
        val painted = AtomicInteger()
        timing.measureTap = object : ScrollTextTiming.MeasureTap {
            override fun record(start: Long, end: Long, path: ScrollTextTiming.MeasurePath,
                change: ScrollTextTiming.InputChange, kind: ScrollTextTiming.RowKind, rowNs: Long, bodyNs: Long,
                offset: Int, length: Int, width: Int) {
                if (offset in earlier) measures.incrementAndGet()
                if (offset in 0 until base) proseMeasures.incrementAndGet()
            }
            override fun drawn(kind: ScrollTextTiming.RowKind, offset: Int, whole: Int) {
                if (whole <= 0) return
                if (offset in earlier) draws.incrementAndGet()
                if (offset in 0 until base) proseDraws.incrementAndGet()
                if (offset == start) painted.set(offset + whole)
            }
            override fun tableGridDrawn(offset: Int) {
                if (offset in earlier) grids.incrementAndGet()
            }
        }
        fun body(text: String) = ui.onNode(hasText(text) and hasAnyAncestor(hasTestTag("row-ink")), useUnmergedTree = true)
        fun oldNodes() = listOf(intro, "分组", "第一组", "第二组", "第三组").map {
            val node = body(it).assertIsDisplayed().fetchSemanticsNode()
            node.id to node.boundsInRoot
        }
        val controlSteps = mutableListOf<Double>()
        var sharedCounts: Pair<Int, Int>? = null
        fun visit(isolated: Boolean) {
            val mode = if (isolated) "rows" else "shared"
            val ink = MarkdownInk(base).apply { targetLength(display.length) }
            val guard = StreamingTextClearance()
            var host: LayoutCoordinates? = null
            val viewport = MarkdownTableViewport { host }
            mainThread {
                painted.set(0)
                draws.set(0); grids.set(0); proseDraws.set(0)
            }
            mainThread {
                activity.setContent {
                    AgentAppTheme(AppearanceSettings(themeMode = AppearanceThemeMode.LIGHT), applyInterfaceScale = false) {
                        Box(Modifier.fillMaxSize().safeDrawingPadding()) {
                            key(isolated) {
                                Box(Modifier.width(320.dp).height(320.dp).background(Color.White)
                                    .testTag("row-ink").onGloballyPositioned {
                                        host = it
                                        guard.update(it, it, 0, 0, it.size.height, protect = true, clampToViewport = true)
                                    }) {
                                    CompositionLocalProvider(LocalMarkdownInk provides ink, LocalMarkdownTableViewport provides viewport,
                                        LocalStreamingTextClearance provides guard,
                                        LocalStreamRowLayers provides (isolated && LocalStreamRowLayers.current)) {
                                        ParsedMessageMarkdown(source, blocks, generationComplete = false)
                                    }
                                }
                            }
                        }
                    }
                }
            }
            val root = ui.onNodeWithTag("row-ink", useUnmergedTree = true)
            fun snapshot(stage: String): Bitmap {
                val bitmap = captureScreenNode(root).asAndroidBitmap()
                File(directory, "$mode-$stage.png").outputStream().use { out ->
                    check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out))
                }
                samples.add(bitmap)
                return bitmap
            }
            fun advance(limit: Int) {
                mainThread {
                    check(ink.canStep(display, limit))
                    ink.advance(display, boundaries, limit, 1.0 / 60)
                }
                ui.waitUntil(5000) { ink.diagnosticDrawCursor == ink.position }
            }
            // Traverse the earlier table rows with live ink. Do not turn an old
            // row into a restored-baseline cell just for this comparison.
            val warmEnd = start + 1
            ui.waitUntil(5000) { ink.diagnosticDrawCursor == ink.position }
            var warmSteps = 0
            while (ink.position < warmEnd) {
                check(++warmSteps <= (warmEnd - base) * 2 + 8)
                advance(warmEnd)
            }
            ui.waitUntil(5000) { painted.get() == warmEnd }
            check(draws.get() > 0 && grids.get() > 0 && proseDraws.get() > 0) { "$mode missing initial draw observations" }
            val old = oldNodes()
            val rootTop = root.fetchSemanticsNode().boundsInRoot.top
            val lastTop = body("第四组").assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top
            val oldHeight = floor(lastTop - rootTop).toInt() - 2
            val before = snapshot("start")
            mainThread {
                check(ink.canStep(display, display.length))
                draws.set(0); grids.set(0); measures.set(0); proseDraws.set(0); proseMeasures.set(0)
            }
            var steps = 0
            while (ink.position < display.length) {
                check(++steps <= 20)
                advance(display.length)
                if (isolated) check(controlSteps[steps - 1] == ink.position) else controlSteps.add(ink.position)
                check(old == oldNodes()) { "$mode old node or bounds changed at step $steps" }
                summary.appendText("$mode,$steps,${ink.position},$draws,$grids,$measures,$proseDraws,$proseMeasures,$painted\n")
            }
            check(controlSteps.size == steps && steps > 1)
            ui.waitUntil(5000) { painted.get() == display.length }
            body(last).assertIsDisplayed()
            val after = snapshot("end")
            check(!before.sameAs(after)) { "$mode no visible ink advance" }
            check(before.width == after.width && before.height == after.height && oldHeight in 1 until before.height)
            val unchanged = IntArray(before.width * oldHeight)
            val current = IntArray(unchanged.size)
            before.getPixels(unchanged, 0, before.width, 0, 0, before.width, oldHeight)
            after.getPixels(current, 0, after.width, 0, 0, after.width, oldHeight)
            check(unchanged.contentEquals(current)) { "$mode earlier pixels changed" }
            // Compare the default path with the entire shared run, not a fixed
            // number of frames. Extra system redraws may vary between devices.
            val counts = draws.get() to grids.get()
            if (!isolated) {
                check(counts.first > 0 && counts.second > 0)
                sharedCounts = counts
            } else {
                val reference = checkNotNull(sharedCounts)
                check(counts.first < reference.first && counts.second < reference.second) {
                    "earlier row recording did not fall: $reference -> $counts"
                }
            }
        }
        ScrollTextTiming.beginReplay(timing)
        try {
            visit(false)
            visit(true)
            check(samples[0].sameAs(samples[2]) && samples[1].sameAs(samples[3])) { "row pixels changed" }
        } finally {
            ScrollTextTiming.endReplay(timing)
            samples.forEach { it.recycle() }
        }
    }
}
