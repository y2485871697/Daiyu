package app.daiyu.android.ui.screens.chat.conversation

import android.util.Log
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.snapshots.SnapshotStateObserver
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import app.daiyu.android.MarkdownBlock
import app.daiyu.android.MarkdownParser
import app.daiyu.android.WiredActivityTestCase
import app.daiyu.android.data.model.AppearanceSettings
import app.daiyu.android.diagnostics.ScrollTextTiming
import app.daiyu.android.domain.RunStatus
import app.daiyu.android.ui.app.AgentAppTheme
import java.util.concurrent.atomic.AtomicReference

/** Attribution witness, not a frame-rate threshold on a shared emulator. All input is synthetic. */
class LongReplyScrollTriggerTest : WiredActivityTestCase() {
    override val requiresWindowDraw get() = true

    fun testOnlyCursorRangeContainingProgressInvalidatesDraw() {
        mainThread {
            val ink = MarkdownInk(8)
            val earlier = MarkdownInkDrawCursor(ink, 0)
            val active = MarkdownInkDrawCursor(ink, 8)
            val later = MarkdownInkDrawCursor(ink, 20)
            val invalidated = mutableSetOf<MarkdownInkDrawCursor>()
            val onChanged: (MarkdownInkDrawCursor) -> Unit = { invalidated.add(it) }
            val reads = SnapshotStateObserver { it() }
            reads.start()
            try {
                reads.observeReads(earlier, onChanged) { assertEquals(8.0, earlier.read(8, 0), 0.0) }
                reads.observeReads(active, onChanged) { assertEquals(8.0, active.read(4, 1), 0.0) }
                reads.observeReads(later, onChanged) { assertEquals(Double.NEGATIVE_INFINITY, later.read(4, 0), 0.0) }
                ink.restorePrefix(9)
                Snapshot.sendApplyNotifications()
                assertEquals("The shared endpoint must invalidate both adjacent leaves", setOf(earlier, active), invalidated)
                invalidated.clear()
                reads.observeReads(earlier, onChanged) { assertEquals(Double.POSITIVE_INFINITY, earlier.read(8, 0), 0.0) }
                reads.observeReads(active, onChanged) { assertEquals(9.0, active.read(4, 1), 0.0) }
                ink.restorePrefix(13)
                Snapshot.sendApplyNotifications()
                assertEquals("Past and future leaves must not redraw on a cursor step", setOf(active), invalidated)
                assertEquals("Include the nonvisual final newline for native draw receipts", 13.0, active.read(4, 1), 0.0)
                ink.paintPosition(8, 4, false, active.read(4, 1))
                ink.acknowledgeDraw(12, 1, active.read(4, 1))
                assertEquals(13, ink.layoutEnd(24, stopped = true))
            } finally { reads.stop(); reads.clear() }
        }
    }

    fun testPaintedBaselineDoesNotSubcomposeUntilWordPlanIsNeeded() {
        val initial = "A paragraph that was already painted."
        val extended = "$initial Then the reply continues with several more words."
        val source = mutableStateOf(initial)
        val ink = MarkdownInk(initial.length)
        val width = mutableStateOf(260.dp)
        val timing = ScrollTextTiming()
        val previous = ScrollTextTiming.active
        try {
            mainThread {
                ScrollTextTiming.active = timing
                activity.setContent {
                    AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                        CompositionLocalProvider(LocalMarkdownInk provides ink) {
                            Box(Modifier.width(width.value)) {
                                ParsedMessageMarkdown(source.value, MarkdownParser.parse(source.value))
                            }
                        }
                    }
                }
            }
            ui.onNodeWithText(initial).assertExists()
            assertEquals("The painted baseline has no width-dependent plan", 0, timing.inlineWidthCompositionCount())
            mainThread {
                source.value = extended
                ink.restorePrefix(extended.length)
            }
            ui.onNodeWithText(extended).assertExists()
            val afterAppend = timing.inlineWidthCompositionCount()
            assertTrue("An extension still uses the native width to plan wrapping", afterAppend > 0)
            mainThread { width.value = 180.dp }
            ui.onNodeWithText(extended).assertExists()
            assertTrue("A real constraint change must still reenter the width scope", timing.inlineWidthCompositionCount() > afterAppend)
        } finally {
            mainThread { ScrollTextTiming.active = previous }
        }
    }

    fun testStreamedParagraphsShareWidthAcrossRemountAndClearanceRelease() {
        // Unlike received history, all these paragraphs were generated after the initial baseline.
        val paragraphs = List(36) { "Streamed $it: some words that wrap across several native lines." }
        val source = paragraphs.joinToString("\n\n")
        val blocks = MarkdownParser.parse(source)
        val ink = MarkdownInk(0).apply { restorePrefix(markdownBlocksLength(blocks)) }
        val guard = StreamingTextClearance().apply { update(null, null, 0, 0, 0, false, false) }
        val clearance = mutableStateOf<StreamingTextClearance?>(guard)
        val width = mutableStateOf(280.dp)
        val mount = mutableStateOf(0)
        val row = ScrollTextTiming.Origin(ScrollTextTiming.RowKind.EARLIER, System.nanoTime())
        val timing = ScrollTextTiming()
        val previous = ScrollTextTiming.active
        fun layout(paragraph: String = paragraphs.first()): TextLayoutResult {
            val results = mutableListOf<TextLayoutResult>()
            ui.onNodeWithText(paragraph, useUnmergedTree = true)
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(results)) }
            return results.single()
        }
        try {
            mainThread {
                ScrollTextTiming.active = timing
                activity.setContent {
                    AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                        CompositionLocalProvider(LocalScrollTextOrigin provides row,
                            LocalMarkdownInk provides ink, LocalStreamingTextClearance provides clearance.value) {
                            Box(Modifier.width(width.value)) {
                                androidx.compose.runtime.key(mount.value) { ParsedMessageMarkdown(source, blocks) }
                            }
                        }
                    }
                }
            }
            val first = layout()
            val initial = timing.inlineWidthCompositionCount()
            assertTrue("One column, not one width scope per paragraph: $initial", initial in 1..5)
            assertTrue("The shared width must still create line cuts", first.layoutInput.text.paragraphStyles.isNotEmpty())
            val start = System.nanoTime()
            mainThread { mount.value++ }
            assertEquals(first.layoutInput.text, layout().layoutInput.text)
            val group = checkNotNull(timing.sample(start, System.nanoTime(), countMeasureInputs = true).firstGroup)
            assertEquals(ScrollTextTiming.RowKind.EARLIER, group.kind)
            assertTrue("Earlier row must stay mounted", checkNotNull(group.rowOffsetNs) < 0L)
            assertTrue("Body must have remounted in this window", checkNotNull(group.bodyOffsetNs) >= 0L)
            assertTrue("All initial measurements must be attributed to the body: $group", group.clearanceFirst >= paragraphs.size)
            val remount = timing.inlineWidthCompositionCount() - initial
            assertTrue("Remount must share the width too: $remount", remount in 1..5)
            // The measure input counter alone cannot prove the native cache survived the handoff.
            val protectedLayouts = paragraphs.map { layout(it).multiParagraph }
            val releaseStart = System.nanoTime()
            mainThread { clearance.value = null }
            assertEquals(first.layoutInput.text, layout().layoutInput.text)
            val releaseSample = timing.sample(releaseStart, System.nanoTime(), countMeasureInputs = true)
            val releasedLayouts = paragraphs.map { layout(it).multiParagraph }
            val reused = protectedLayouts.indices.count { protectedLayouts[it] === releasedLayouts[it] }
            val counts = checkNotNull(releaseSample.measureCounts)
            Log.i("LongReplyScrollTrigger", "phase=clearance_release reused=$reused/${paragraphs.size} " +
                "first_changed_same=${counts.joinToString()} measure_ns=${releaseSample.totals[ScrollTextTiming.Part.MEASURE.ordinal]} " +
                "group=${releaseSample.firstGroup}")
            assertSame(timing, ScrollTextTiming.active)
            assertEquals(0L, releaseSample.totals.last())
            assertEquals("Unchanged paragraphs must retain their actual native layout", paragraphs.size, reused)
            assertEquals(0, counts[ScrollTextTiming.InputChange.FIRST_LAYOUT.ordinal])
            assertEquals(0, counts[ScrollTextTiming.InputChange.CHANGED_TEXT.ordinal])
            val released = timing.inlineWidthCompositionCount() - initial - remount
            assertTrue("Release must not revisit every width scope: $released", released < 6)
            mainThread { width.value = 140.dp }
            val narrow = layout()
            assertNotSame("Changed constraints still require a new layout", releasedLayouts.first(), narrow.multiParagraph)
            assertTrue(narrow.layoutInput.constraints.maxWidth < first.layoutInput.constraints.maxWidth)
            assertTrue(narrow.layoutInput.text.paragraphStyles.size > first.layoutInput.text.paragraphStyles.size)
            ui.onNodeWithText(paragraphs.last(), useUnmergedTree = true).assertExists()
            Log.i("LongReplyScrollTrigger", "phase=streamed_column leaves=${paragraphs.size} " +
                "initial=$initial remount=$remount released=$released lines=${first.lineCount}->${narrow.lineCount} group=$group")
        } finally { mainThread { ScrollTextTiming.active = previous } }
    }

    fun testLiveTableColumnWidthMatchesPerCellPlanOnRemount() {
        // A detached tail can re-enter with its cursor near the end but no native layouts.
        val probe = "Words crossing a column boundary 行内换行 example"
        val source = (1..3).joinToString("\n\n") { table ->
            val rows = (1..13).map { row ->
                val cell = if (table == 1 && row == 1) probe else "表$table 行$row"
                "|**$cell**|参考$row|`code$row`|"
            }
            (listOf("|甲|乙|丙|", "|:---|:---:|---:|") + rows).joinToString("\n")
        }
        val blocks = MarkdownParser.parse(source)
        val ink = MarkdownInk(0).apply { restorePrefix(markdownBlocksLength(blocks)) }
        val guard = StreamingTextClearance().apply { update(null, null, 0, 0, 0, false, false) }
        val trial = mutableStateOf(-1)
        val width = mutableStateOf(310.dp)
        val scale = mutableStateOf(1.35f)
        val firstMeasure = LongArray(14)
        val previous = ScrollTextTiming.active
        fun shared(index: Int) = index % 4 == 1 || index % 4 == 2
        fun probeLayout(): TextLayoutResult {
            val results = mutableListOf<TextLayoutResult>()
            ui.onNodeWithText(probe, useUnmergedTree = true)
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(results)) }
            return results.single()
        }
        try {
            mainThread {
                activity.setContent {
                    AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                        val i = trial.value
                        if (i >= 0) androidx.compose.runtime.key(i) {
                            CompositionLocalProvider(LocalDensity provides Density(scale.value, 1f),
                                LocalMarkdownInk provides ink, LocalStreamingTextClearance provides guard,
                                LocalShareTableInlineWidth provides shared(i)) {
                                Box(Modifier.requiredWidth(width.value).verticalScroll(rememberScrollState()).layout { child, c ->
                                    val start = System.nanoTime()
                                    val size = child.measure(c)
                                    if (firstMeasure[i] == 0L) firstMeasure[i] = System.nanoTime() - start
                                    layout(size.width, size.height) { size.placeRelative(0, 0) }
                                }) { ParsedMessageMarkdown(source, blocks) }
                            }
                        }
                    }
                }
            }
            ui.waitForIdle()
            var reference: TextLayoutResult? = null
            for (index in firstMeasure.indices) {
                val timing = ScrollTextTiming()
                val start = System.nanoTime()
                mainThread { ScrollTextTiming.active = timing; trial.value = index }
                ui.waitForIdle()
                val sample = timing.sample(start, System.nanoTime(), countMeasureInputs = true)
                val first = checkNotNull(sample.measureCounts)[0]
                val scopes = timing.inlineWidthCompositionCount()
                Log.i("LiveTableWidth", "trial=$index shared=${shared(index)} first=$first scopes=$scopes ns=${firstMeasure[index]}")
                assertEquals(0L, sample.totals.last())
                assertTrue("Missing native layouts: $first", first >= 126)
                assertTrue(firstMeasure[index] > 0L)
                if (shared(index)) assertTrue("Extra width scopes: $scopes", scopes in 1..5)
                else assertTrue("Missing reference scopes: $scopes", scopes >= 126)
                val actual = probeLayout()
                assertTrue(actual.lineCount > 1)
                assertTrue(actual.layoutInput.text.paragraphStyles.isNotEmpty())
                if (reference == null) reference = actual
                val expected = checkNotNull(reference)
                assertEquals(expected.layoutInput.text, actual.layoutInput.text)
                assertEquals(expected.layoutInput.constraints.maxWidth, actual.layoutInput.constraints.maxWidth)
                assertEquals(expected.size, actual.size)
            }
            // Keep the last (shared) tree alive: density can change without a new Dp column width.
            val before = probeLayout()
            mainThread { scale.value = 1.55f }
            val scaled = probeLayout()
            assertTrue(scaled.layoutInput.constraints.maxWidth > before.layoutInput.constraints.maxWidth)
            mainThread { width.value = 500.dp }
            val wide = probeLayout()
            assertTrue(wide.layoutInput.constraints.maxWidth > scaled.layoutInput.constraints.maxWidth)
            assertTrue(wide.layoutInput.text.paragraphStyles.size < scaled.layoutInput.text.paragraphStyles.size)
        } finally { mainThread { ScrollTextTiming.active = previous } }
    }

    fun testVisitedLongHistorySurvivesRepeatedTailCrossingsOnlyDuringLiveReply() {
        val paragraphs = List(87) { "Previous paragraph $it with enough words to wrap." }
        val prior = ChatTurnUi.Assistant("previous-long", finalText = paragraphs.joinToString("\n\n"))
        val gap = List(14) { ChatTurnUi.User("gap-$it", "Question $it") }
        val tail = ChatTurnUi.Assistant("live-tail", status = RunStatus.RUNNING, isStreaming = true,
            finalText = "Streaming answer")
        val current = mutableStateOf(tail)
        val request = mutableStateOf(ChatScrollRequest(1))
        val entries = java.util.concurrent.atomic.AtomicInteger()
        val exits = java.util.concurrent.atomic.AtomicInteger()
        val old = ScrollTextTiming.active
        val timing = ScrollTextTiming()
        fun go(serial: Long, key: String) {
            mainThread { request.value = ChatScrollRequest(serial, followBottom = false, listKey = key, snapToTarget = true) }
            ui.waitUntil(10_000) { ui.onNodeWithTag("chat-turn:$key", useUnmergedTree = true).isDisplayed() }
            ui.waitForIdle()
        }
        try {
            mainThread {
                activity.setContent {
                    AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                        Box(Modifier.size(320.dp, 260.dp)) {
                            ChatMessageList(listOf(prior) + gap + current.value, ChatScreenActions(),
                                scrollRequest = request.value, turnExtras = { row ->
                                    if (row.listKey == prior.listKey) androidx.compose.runtime.DisposableEffect(Unit) {
                                        entries.incrementAndGet()
                                        onDispose { exits.incrementAndGet() }
                                    }
                                })
                        }
                    }
                }
            }
            ui.waitUntil(12_000) { ui.onNodeWithText(tail.finalText, useUnmergedTree = true).isDisplayed() }
            assertEquals("Must not preload the old reply", 0, entries.get())
            mainThread { ScrollTextTiming.active = timing }
            val entered = System.nanoTime()
            go(2L, prior.listKey)
            ui.waitUntil(12_000) { ui.onNodeWithText(paragraphs.first(), useUnmergedTree = true).isDisplayed() }
            ui.onNodeWithText(paragraphs.last(), useUnmergedTree = true).assertExists()
            ui.waitForIdle()
            val mounts = entries.get()
            assertEquals(1, mounts)
            val cold = timing.sample(entered, System.nanoTime(), countMeasureInputs = true)
            Log.i("LongReplyScrollTrigger", "phase=history_first leaves=${paragraphs.size} " +
                "first_changed_same=${cold.measureCounts?.joinToString()} ns=${cold.measureNsByInput?.joinToString()} " +
                "lost=${cold.totals.last()} group=${cold.firstGroup}")
            assertSame(timing, ScrollTextTiming.active)
            assertEquals(0L, cold.totals.last())
            val first = checkNotNull(cold.firstGroup)
            assertEquals(ScrollTextTiming.RowKind.EARLIER, first.kind)
            assertEquals(paragraphs.size, first.inkFirst)
            assertEquals(0, first.changed)
            assertTrue(checkNotNull(cold.measureNsByInput)[0] > 0L)
            repeat(3) { pass ->
                go(3L + pass * 2, tail.listKey)
                ui.onNodeWithTag("chat-turn:${prior.id}", useUnmergedTree = true).assertIsNotDisplayed()
                val start = System.nanoTime()
                go(4L + pass * 2, prior.listKey)
                ui.onNodeWithText(paragraphs.first(), useUnmergedTree = true).assertIsDisplayed()
                val sample = timing.sample(start, System.nanoTime(), countMeasureInputs = true)
                Log.i("LongReplyScrollTrigger", "phase=history_return pass=$pass mounts=${entries.get()} " +
                    "first_changed_same=${sample.measureCounts?.joinToString()} group=${sample.firstGroup}")
                assertSame(timing, ScrollTextTiming.active)
                assertEquals(0L, sample.totals.last())
                assertTrue("No whole history body remeasurement on return", checkNotNull(sample.measureCounts)[0] < 10)
                assertEquals(mounts, entries.get())
                assertEquals(0, exits.get())
            }
            go(9L, tail.listKey)
            mainThread { current.value = tail.copy(status = RunStatus.COMPLETED, isStreaming = false) }
            ui.waitUntil(10_000) { exits.get() == 1 }
            Log.i("LongReplyScrollTrigger", "phase=history_release exits=${exits.get()}")
        } finally { mainThread { ScrollTextTiming.active = old } }
    }

    fun testLongReplyAppendDuringDetachedDrag() {
        val seed = (0 until 88).joinToString("\n\n") { "Stable **paragraph $it**: sample text in the longer reply." } +
            "\n\nEnd of seed"
        val source = mutableStateOf(seed)
        val parsedSource = AtomicReference("")
        val parser: (String) -> List<MarkdownBlock> = { value ->
            MarkdownParser.parse(value).also { parsedSource.set(value) }
        }
        val live = ChatTurnUi.Assistant("long-reply-witness", status = RunStatus.RUNNING, isStreaming = true)
        val playback = ReplyPlayback(ReplyPresentationControl(live.listKey, true), false)
        val history = (0 until 6).map { ChatTurnUi.Assistant("witness-history-$it", status = RunStatus.COMPLETED,
            finalText = "Earlier message $it") }
        mainThread { activity.setContent {
            AgentAppTheme(AppearanceSettings(), applyInterfaceScale = false) {
                CompositionLocalProvider(LocalMarkdownParser provides parser) {
                    Box(Modifier.size(320.dp, 360.dp)) {
                        ChatMessageList(history + live.copy(finalText = source.value), ChatScreenActions(),
                            scrollRequest = ChatScrollRequest(1), replyPlayback = playback)
                    }
                }
            }
        } }
        val list = ui.onNodeWithTag("chat-messages")
        val rowTag = hasTestTag("chat-turn:${live.id}")
        val tail = ui.onNode(rowTag, useUnmergedTree = true)
        ui.waitUntil(15_000) { tail.isDisplayed() && ui.onNodeWithText("End of seed", useUnmergedTree = true).isDisplayed() }
        val priorTiming = ScrollTextTiming.active
        ui.mainClock.autoAdvance = false
        try {
            fun frames(count: Int) = repeat(count) { ui.mainClock.advanceTimeByFrame(); ui.waitForIdle() }
            fun append(marker: String) {
                val next = source.value + " $marker" + " sample".repeat(24)
                ui.runOnUiThread { source.value = next }
                ui.waitUntil(12_000) {
                    frames(1)
                    parsedSource.get() == next
                }
                frames(12)
                ui.waitUntil(8_000) {
                    frames(1)
                    ui.onAllNodes(hasText(marker, substring = true) and hasAnyAncestor(rowTag), useUnmergedTree = true)
                        .fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
                }
            }
            fun probe(phase: String, work: () -> Unit) {
                val timing = ScrollTextTiming()
                ui.runOnUiThread { ScrollTextTiming.active = timing }
                val start = System.nanoTime()
                try { work() } finally {
                    val capture = timing.sample(start, System.nanoTime(), countMeasureInputs = true)
                    Log.i("LongReplyScrollTrigger", "draw_phase=$phase calls_ns_complete_partial_workflow_geometry_lost=" +
                        capture.drawStats?.joinToString(","))
                    Log.i("LongReplyScrollTrigger", "phase=$phase " +
                        "prepare_candidate_nextLine_measure_wordWrap_partial=${capture.totals.joinToString(",")} " +
                        "measure_first_changed_same=${capture.measureCounts?.joinToString(",")} " +
                        "changed_leaf_offsets=${capture.changedMeasureOffsets?.toSortedMap()?.entries?.take(12)} " +
                        "changed_leaf_count=${capture.changedMeasureOffsets?.size} group=${capture.firstGroup} " +
                        "inline_width_compositions=${timing.inlineWidthCompositionCount()} " +
                        "maxMeasure=${capture.longestMeasure} captureStillActive=${ScrollTextTiming.active === timing}")
                }
                assertTrue("$phase must not visit a width subcomposition for each of the 88 baseline paragraphs",
                    timing.inlineWidthCompositionCount() < 44)
            }
            probe("append_only") { append("alpha-mark") }
            val anchor = ui.onNode(hasText("paragraph 85", substring = true), useUnmergedTree = true)
            val beforeDrag = anchor.fetchSemanticsNode().positionInRoot.y
            list.performTouchInput { down(Offset(width * .5f, height * .2f)) }
            probe("drag_only") {
                list.performTouchInput { moveTo(Offset(width * .5f, height * .43f), delayMillis = 32) }
                frames(4)
            }
            val afterDrag = anchor.fetchSemanticsNode().positionInRoot.y
            assertTrue("Pointer drag must move the long reply away from the bottom", afterDrag > beforeDrag + 1f)
            probe("drag_and_append") {
                list.performTouchInput { moveTo(Offset(width * .5f, height * .62f), delayMillis = 32) }
                append("beta-mark")
                list.performTouchInput {
                    moveTo(Offset(width * .5f, height * .78f), delayMillis = 32)
                    up()
                }
                frames(6)
            }
            assertTrue("Appends cannot pull the detached reader back to the reply end",
                anchor.fetchSemanticsNode().positionInRoot.y > beforeDrag + 1f)
            assertEquals(0, fixture.opens.get())
        } finally {
            ui.runOnUiThread { ScrollTextTiming.active = priorTiming }
            ui.mainClock.autoAdvance = true
        }
    }
}
