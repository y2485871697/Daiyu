@file:Suppress("DEPRECATION")

package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.lazy.LazyListItemInfo
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.LazyListPrefetchScope
import androidx.compose.foundation.lazy.layout.LazyLayoutPrefetchState
import androidx.compose.ui.layout.PinnableContainer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntSize
import app.daiyu.android.memory.DmrArea
import app.daiyu.android.memory.DmrBook
import java.lang.reflect.Proxy
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalFoundationApi::class)
class ChatRowPrefetchStrategyTest {
    @Test fun segmentGeometryRequiresTheExactProjectionAndConstraintsAndDoesNotPromoteReads() {
        val sizes = SegmentSizes(capacity = 2)
        val block = Any()
        val prose = ReplySegment.Prose(block)
        val tool = ReplySegment.Tool("step", "ok", true)
        val constraints = Constraints(maxWidth = 640)
        val size = IntSize(640, 83)
        sizes.record(prose, constraints, IntSize.Zero)
        assertEquals(null, sizes.lookup(prose, constraints))
        sizes.record(prose, constraints, size)
        sizes.record(tool, constraints, size)
        assertEquals(null, sizes.lookup(tool.copy(label = "failed"), constraints))
        assertEquals(null, sizes.lookup(tool.copy(terminal = false), constraints))
        assertEquals(null, sizes.lookup(prose, Constraints(maxWidth = 641)))
        assertEquals(null, sizes.lookup(ReplySegment.Prose(Any()), constraints))
        assertEquals(size, sizes.lookup(ReplySegment.Prose(block), constraints))
        sizes.record(ReplySegment.Thought(1000, true), constraints, size)
        assertEquals(null, sizes.lookup(prose, constraints))
        assertEquals(size, sizes.lookup(tool, constraints))
    }

    @Test fun coldProseTracksDistinctWidthsUntilLastEvictionWithoutRetainingNodes() {
        val sizes = SegmentSizes(capacity = 2)
        val block = Any()
        val prose = ReplySegment.Prose(block)
        val body = ReplySegment.RestoredBody(prose)
        val narrow = Constraints(maxWidth = 320)
        val wide = Constraints(maxWidth = 640)
        val size = IntSize(320, 80)
        assertFalse(sizes.coldProse(body))
        assertFalse(sizes.coldProse(null))
        sizes.record(prose, narrow, IntSize.Zero)
        assertTrue(sizes.coldProse(prose))
        sizes.record(prose, narrow, size)
        sizes.record(prose, narrow, IntSize(320, 100))
        assertFalse(sizes.coldProse(ReplySegment.Prose(block)))
        assertNull(sizes.lookup(prose, wide))
        sizes.record(prose, wide, size)
        sizes.record(body, wide, size)
        assertNull(sizes.lookup(prose, narrow))
        assertFalse(sizes.coldProse(prose))
        sizes.record(body, narrow, size)
        assertTrue(sizes.coldProse(ReplySegment.Prose(block)))
    }

    @Test fun coldGroupsTrackWidthsWithoutPromotingOrSharingParagraphHints() {
        val sizes = SegmentSizes(2)
        val row = Any()
        val body = ReplySegment.RestoredBody(ReplySegment.Prose(row))
        val section = ReplySegment.Section(ReplySegment.Prose(row), 1, false, true)
        val narrow = Constraints(maxWidth = 320)
        val wide = Constraints(maxWidth = 640)
        val size = IntSize(300, 80)
        assertTrue(sizes.coldGroup(body))
        assertTrue(sizes.coldGroup(section))
        sizes.record(section, narrow, size)
        sizes.record(section, narrow, IntSize(300, 90))
        sizes.record(section, wide, size)
        assertFalse(sizes.coldGroup(section.copy(reply = ReplySegment.Prose(row))))
        assertTrue(sizes.coldProse(section.reply))
        assertTrue(sizes.coldGroup(body))
        assertNull(sizes.lookup(section.copy(index = 2), narrow))
        sizes.record(body, wide, size)
        assertNull(sizes.lookup(section, narrow))
        assertFalse(sizes.coldGroup(section))
        sizes.record(body, narrow, size)
        assertTrue(sizes.coldGroup(section))
        assertFalse(sizes.coldGroup(body))
    }

    @Test fun staticHintsNeverAuthorizeACollidingStepOrAnEvictedTableRow() {
        val sizes = SegmentSizes(2)
        val width = Constraints(maxWidth = 320)
        val step = ReplySegment.Tool("Aa", "ok", true)
        val collision = step.copy(title = "BB")
        val table = Any()
        val row = ReplySegment.TableRow(ReplySegment.Prose(table), 2, 320)
        val measured = IntSize(320, 90)
        assertTrue(sizes.coldLeaf(step))
        assertTrue(sizes.coldLeaf(row))
        sizes.record(step, width, measured)
        assertEquals(step.hashCode(), collision.hashCode())
        assertFalse(sizes.coldLeaf(collision))
        assertNull(sizes.lookup(collision, width))
        sizes.record(row, width, measured)
        sizes.record(row.copy(index = 3), width, measured)
        assertTrue(sizes.coldLeaf(step))
        sizes.record(ReplySegment.Thought(4L, true), width, measured)
        assertTrue(sizes.hasTableRows(row.table, 320))
        assertTrue(sizes.coldLeaf(row))
        assertNull(sizes.lookup(row, width))
    }

    @Test fun earlierHeaderAndBodyNeverBorrowStepOrParagraphMeasurements() {
        val sizes = SegmentSizes()
        val width = Constraints(maxWidth = 670)
        val title = ReplySegment.WorkflowHeader("工具", "完成")
        val blocks = Any()
        val body = ReplySegment.RestoredBody(ReplySegment.Prose(blocks))
        sizes.record(title, width, IntSize(670, 140))
        sizes.record(body, width, IntSize(670, 970))
        assertEquals(null, sizes.lookup(title.copy(progress = "进行中"), width))
        assertEquals(null, sizes.lookup(ReplySegment.Tool("工具", "完成", false), width))
        assertEquals(null, sizes.lookup(ReplySegment.Prose(blocks), width))
        assertEquals(null, sizes.lookup(body.copy(blocks = ReplySegment.Prose(Any())), width))
        assertEquals(IntSize(670, 970), sizes.lookup(body.copy(blocks = ReplySegment.Prose(blocks)), width))
        assertEquals(IntSize(670, 140), sizes.lookup(title, width))
    }

    @Test fun sectionSizesNeverCrossTurnsPositionsOrChrome() {
        val reply = ChatTurnUi.Assistant("reply")
        val key = ReplySegment.Section(ReplySegment.Prose(reply), 0, true, false)
        val sizes = SegmentSizes()
        val width = Constraints(maxWidth = 720)
        val value = IntSize(720, 144)
        sizes.record(key, width, value)
        assertEquals(value, sizes.lookup(key.copy(reply = ReplySegment.Prose(reply)), width))
        assertEquals(null, sizes.lookup(key.copy(reply = ReplySegment.Prose(reply.copy())), width))
        assertEquals(null, sizes.lookup(key.copy(index = 1), width))
        assertEquals(null, sizes.lookup(key.copy(identity = false), width))
        assertEquals(null, sizes.lookup(key.copy(actions = true), width))
        assertEquals(null, sizes.lookup(key, Constraints(maxWidth = 721)))
    }

    @Test fun coldTableDetectionRequiresAnExactProjectionAndWidthAndDoesNotPromoteRows() {
        val sizes = SegmentSizes(2)
        val table = Any()
        val other = Any()
        val key = ReplySegment.Prose(table)
        val row = ReplySegment.TableRow(key, 1, 500)
        val otherRow = row.copy(table = ReplySegment.Prose(other))
        val bounds = Constraints()
        val size = IntSize(600, 100)
        assertFalse(sizes.hasTableRows(key, 500))
        sizes.record(row, bounds, size)
        assertTrue(sizes.hasTableRows(ReplySegment.Prose(table), 500))
        assertFalse(sizes.hasTableRows(key, 501))
        assertFalse(sizes.hasTableRows(otherRow.table, 500))
        assertNull(sizes.lookup(row.copy(index = 2), bounds))
        sizes.record(otherRow, bounds, size)
        assertTrue(sizes.hasTableRows(key, 500))
        sizes.record(otherRow.copy(index = 2), bounds, size)
        assertFalse(sizes.hasTableRows(key, 500))
        assertTrue(sizes.hasTableRows(otherRow.table, 500))
    }

    @Test fun horizontalTableRowsRequireTheSameTableIndexAndOuterWidth() {
        val table = Any()
        val row = ReplySegment.TableRow(ReplySegment.Prose(table), 2, 960)
        val constraints = Constraints()
        val sizes = SegmentSizes()
        val value = IntSize(1200, 140)
        sizes.record(row, constraints, value)
        assertEquals(value, sizes.lookup(row.copy(table = ReplySegment.Prose(table)), constraints))
        assertEquals(null, sizes.lookup(row.copy(outerWidth = 640), constraints))
        assertEquals(null, sizes.lookup(row.copy(index = 1), constraints))
        assertEquals(null, sizes.lookup(row.copy(table = ReplySegment.Prose(Any())), constraints))
    }

    @Test fun distantReturnUsesCurrentPlacementWithNoDirectionalAssumption() {
        fun window(offset: Int) = (0 until 64).filter {
            segmentNearViewport((it * 180 - offset).toFloat(), 180, 2640, 270)
        }
        assertEquals((0..16).toList(), window(0))
        assertEquals((47..63).toList(), window(8880))
        assertEquals((0..16).toList(), window(0))
        assertEquals(false, segmentNearViewport(-450f, 180, 2640, 270))
        assertEquals(true, segmentNearViewport(-449.9f, 180, 2640, 270))
        assertEquals(true, segmentNearViewport(-5000f, 11590, 2640, 270))
        assertEquals(true, segmentNearViewport(Float.NaN, 180, 2640, 270))
        assertEquals(true, segmentNearViewport(9000f, 180, 0, 270))
    }

    @Test fun onlyTheVisitedTailGetsAGraceWindowAcrossThePreviousQuestion() {
        assertEquals(ReplyPinWindow.VISIBLE, replyPinWindow(true, 5, 5))
        assertEquals(ReplyPinWindow.NEAR, replyPinWindow(false, 4, 5))
        assertEquals(ReplyPinWindow.NEAR, replyPinWindow(false, 3, 5))
        assertEquals(ReplyPinWindow.RELEASE, replyPinWindow(false, 2, 5))
        assertEquals(ReplyPinWindow.RELEASE, replyPinWindow(false, -1, 0))
        assertEquals(ReplyPinWindow.RELEASE, replyPinWindow(false, 5, 5))
    }

    private inline fun <reified T> stub(crossinline invoke: (String, Array<out Any?>) -> Any?): T =
        T::class.java.cast(Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, args ->
            invoke(method.name, args.orEmpty())
        })

    @Test fun settledRetentionRequiresAnActuallyVisibleOverscreenReply() {
        fun window(size: Int, offset: Int, key: String = "answer"): ReplyPinWindow {
            val row = stub<LazyListItemInfo> { method, _ -> when (method) {
                "getKey" -> key
                "getSize" -> size
                "getOffset" -> offset
                else -> error(method)
            } }
            val layout = stub<LazyListLayoutInfo> { method, _ -> when {
                method == "getVisibleItemsInfo" -> listOf(row)
                method == "getViewportStartOffset" -> -384
                method == "getViewportEndOffset" -> 2256
                else -> error(method)
            } }
            return settledReplyWindow(layout, "answer")
        }
        assertEquals(ReplyPinWindow.VISIBLE, window(4895, -3222))
        assertEquals(ReplyPinWindow.VISIBLE, window(4253, 2255))
        assertEquals(ReplyPinWindow.NEAR, window(4253, 2256))
        assertEquals(ReplyPinWindow.NEAR, window(4253, -4637))
        assertEquals(ReplyPinWindow.NEAR, window(4895, 0, "different"))
        assertEquals(ReplyPinWindow.RELEASE, window(2640, 0))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun rapidSettledReversalsKeepTwoMountsAndReleaseOnExpiryEvictionOrExit() = runTest {
        val pins = SettledReplyPins()
        val events = mutableListOf<String>()
        val windows = List(3) { MutableStateFlow(ReplyPinWindow.NEAR) }
        val jobs = windows.mapIndexed { index, window ->
            val container = stub<PinnableContainer> { op, _ ->
                check(op == "pin")
                events.add("+$index")
                stub<PinnableContainer.PinnedHandle> { action, _ ->
                    check(action == "release")
                    events.add("-$index")
                    null
                }
            }
            launch { pins.watch(container, window) }
        }
        fun show(index: Int, state: ReplyPinWindow) { windows[index].value = state; runCurrent() }
        runCurrent()
        assertEquals(emptyList<String>(), events)
        show(0, ReplyPinWindow.VISIBLE)
        repeat(3) {
            show(0, ReplyPinWindow.NEAR); show(1, ReplyPinWindow.VISIBLE)
            advanceTimeBy(950); runCurrent()
            show(1, ReplyPinWindow.NEAR); show(0, ReplyPinWindow.VISIBLE)
            advanceTimeBy(950); runCurrent()
        }
        assertEquals(listOf("+0", "+1"), events)
        show(2, ReplyPinWindow.VISIBLE)
        assertEquals(listOf("+0", "+1", "-1", "+2"), events)
        show(0, ReplyPinWindow.NEAR)
        advanceTimeBy(1_801); runCurrent()
        assertEquals(listOf("+0", "+1", "-1", "+2", "-0"), events)
        show(2, ReplyPinWindow.NEAR)
        jobs.forEach { it.cancelAndJoin() }
        assertEquals(listOf("+0", "+1", "-1", "+2", "-0", "-2"), events)
    }

    private fun item(index: Int, offset: Int) = stub<LazyListItemInfo> { name, _ ->
        when (name) {
            "getIndex" -> index
            "getOffset" -> offset
            "getSize" -> 100
            else -> error(name)
        }
    }

    private fun layout(first: Int, total: Int = 8) = stub<LazyListLayoutInfo> { name, _ ->
        when (name) {
            "getVisibleItemsInfo" -> listOf(item(first, -20), item(first + 1, 80))
            "getTotalItemsCount" -> total
            "getViewportStartOffset", "getMainAxisItemSpacing" -> 0
            "getViewportEndOffset" -> 150
            else -> error(name)
        }
    }

    @Test fun motionSamplesAggregateBurstsAndRestartAfterPauseOrReversal() {
        val motion = ArchiveMotionSample()
        motion.move(-10f, 1_000_000L)
        motion.move(-10f, 2_000_000L)
        motion.move(-90f, 11_000_000L)
        assertTrue(motion.forward)
        assertEquals(10000f, motion.pixelsPerSecond, .1f)
        motion.move(10f, 13_000_000L)
        assertFalse(motion.forward)
        assertEquals(0f, motion.pixelsPerSecond, 0f)
        motion.move(10f, 200_000_000L)
        assertEquals(0f, motion.pixelsPerSecond, 0f)
    }

    @Test fun bandsUseViewportVelocityAndLatencyWithoutCrossingThePublishedPrefix() {
        val fast = ArchiveBand.estimate(10, 13, 1000, 1000, 20000f, true, 100_000_000L)
        assertEquals(16, fast.after)
        assertEquals(8, fast.before)
        assertEquals(listOf(14, 9, 15, 8), fast.candidates(16).take(4))
        assertTrue(fast.candidates(16).all { it in 0..9 || it in 14..15 })
        val slow = ArchiveBand.estimate(10, 13, 1000, 1000, 20000f, true, 5_000_000L)
        assertEquals(4, slow.after)
        val reverse = ArchiveBand.estimate(10, 13, 1000, 1000, 20000f, false, 100_000_000L)
        assertEquals(9, reverse.candidates(200).first())
        assertEquals(fast.after, reverse.before)
        assertTrue(reverse.candidates(0).isEmpty())
        assertEquals(1, ArchiveBand.estimate(2, 2, 20000, 1000, 1e6f, false, 500_000_000L).before)
    }

    @Test fun tallRowCannotEraseShortRowLookaheadOrMultiplyItsWeightByFrameCount() {
        val sample = ArchiveRowExtents()
        repeat(3) { sample.record(it, 125) }
        assertEquals(Int.MAX_VALUE, sample.shortRow())
        repeat(100) { sample.record(3, 20000) }
        assertEquals(125, sample.shortRow())
        val band = ArchiveBand.estimate(100, 100, 20000, 1000, 20000f, false, 100_000_000L, sample.shortRow())
        assertEquals(32, band.before)
        assertEquals(16, band.after)
        assertEquals(99, band.candidates(200).first())
        repeat(16) { sample.record(4 + it, 500) }
        assertEquals(500, sample.shortRow())
    }

    // Exercise the real optional reservation ledger with a 2 MiB cap. The shared
    // test worker's heap/trim history is not an input to ticket ordering.
    private fun archiveDemand(pressure: Boolean = false): ArchiveDemand {
        val book = DmrBook(12L * 2 * 1024 * 1024)
        if (pressure) book.trim()
        return ArchiveDemand(ChatCacheWindow(DmrArea.PAGE, admit = book::cache, pressure = { book.level }))
    }

    @Test fun pressureBlocksTheSameArchiveBandBeforeTicketCreation() {
        val band = ArchiveBand(5, 7, 2, 2, true)
        val blocked = archiveDemand(pressure = true)
        blocked.update(band, 16, 10L) { error("blocked demand must not even weigh rows") }
        assertNull(blocked.next())
        val admitted = archiveDemand()
        admitted.update(band, 16, 10L) { 0L }
        assertEquals(8, admitted.next()?.index)
        admitted.clear()
    }

    @Test fun overlappingWindowKeepsWorkButRetiredTicketCannotRepopulateSameIndex() {
        val demand = archiveDemand()
        val start = ArchiveBand(5, 7, 2, 2, true)
        demand.update(start, 16, 10L) { 0L }
        val first = checkNotNull(demand.next())
        assertEquals(8, first.index)
        demand.update(start.copy(first = 4, last = 6, forward = false), 16, 20L) { 0L }
        assertEquals(3, demand.next()?.index)
        val plan = ArchiveRenderPlan(IndexedChatHistory.Content(emptyList(), emptyList(), emptyMap(), emptyList(), 0L), null)
        assertTrue(demand.publish(first, plan))
        assertTrue(demand.lookup(8) === plan)
        demand.update(start.copy(first = 10, last = 12, before = 1), 16, 30L) { 0L }
        assertNull(demand.lookup(8))
        demand.update(start, 16, 40L) { 0L }
        assertFalse(demand.publish(first, plan))
        val replacement = checkNotNull(demand.next())
        assertEquals(40L, replacement.requestedNs)
        demand.clear()
        assertFalse(demand.publish(replacement, plan))
        assertNull(demand.next())
    }

    @Test fun movingFrontierReusesOnlyFinishedPlansAndYieldsToNewDemand() {
        val demand = archiveDemand()
        val plan = ArchiveRenderPlan(IndexedChatHistory.Content(emptyList(), emptyList(), emptyMap(), emptyList(), 0L), null)
        val wide = ArchiveBand(10, 11, 0, 6, true, moving = true)
        val narrow = wide.copy(after = 1)
        demand.update(wide, 30, 1L) { 0L }
        repeat(5) { assertTrue(demand.publish(checkNotNull(demand.next()), plan)) }
        val pending = checkNotNull(demand.next())
        demand.update(narrow.copy(after = 2), 30, 2L) { 0L }
        assertFalse(demand.publish(pending, plan))
        assertNull(demand.next())
        demand.update(wide, 30, 3L) { 0L }
        assertEquals(17, demand.next()?.index)
        assertTrue(demand.publish(checkNotNull(demand.next()), plan))
        demand.update(narrow, 30, 4L) { 0L }
        assertTrue(demand.lookup(16) === plan)
        assertNull(demand.lookup(17))
        demand.update(narrow.copy(before = 1, forward = false), 30, 5L) { if (it == 9) 2093056L else 0L }
        assertEquals(9, demand.next()?.index)
        assertTrue(demand.lookup(12) === plan)
        assertNull(demand.lookup(13))
        demand.update(narrow.copy(after = 0, moving = false), 30, 6L) { 0L }
        assertNull(demand.lookup(12))
    }

    @Test fun completedPlanCrossesViewportWithoutRebuildButPendingVisibleWorkExpires() {
        val demand = archiveDemand()
        val band = ArchiveBand(5, 7, 0, 2, true)
        val plan = ArchiveRenderPlan(IndexedChatHistory.Content(emptyList(), emptyList(), emptyMap(), emptyList(), 0L), null)
        demand.update(band, 20, 1L) { 0L }
        val eight = checkNotNull(demand.next())
        assertEquals(8, eight.index)
        assertTrue(demand.publish(eight, plan))
        val nine = checkNotNull(demand.next())
        demand.update(ArchiveBand(7, 9, 0, 0, true), 20, 2L) { 0L }
        assertNull(demand.next())
        assertFalse(demand.publish(nine, plan))
        demand.update(ArchiveBand(9, 11, 1, 0, true), 20, 3L) { 0L }
        assertTrue(demand.lookup(8) === plan)
        assertNull(demand.next())
        demand.update(band, 20, 4L) { 0L }
        assertEquals(9, demand.next()?.index)
        assertFalse(demand.publish(nine, plan))
        demand.clear()
        assertNull(demand.lookup(8))
    }

    @Test fun crossingUsesOnlySpareSlotsAndBytesAndNeverExtendsPublishedPrefix() {
        val plan = ArchiveRenderPlan(IndexedChatHistory.Content(emptyList(), emptyList(), emptyMap(), emptyList(), 0L), null)
        val demand = archiveDemand()
        fun prime() {
            demand.clear()
            demand.update(ArchiveBand(38, 39, 0, 1, true), 100, 1L) { 4096L }
            assertTrue(demand.publish(checkNotNull(demand.next()), plan))
        }
        prime()
        demand.update(ArchiveBand(40, 41, 32, 32, true), 100, 2L) { 4096L }
        assertNull(demand.lookup(40))
        assertEquals(42, demand.next()?.index)
        prime()
        demand.update(ArchiveBand(40, 41, 0, 1, true), 100, 3L) { if (it == 42) 2093057L else 4096L }
        assertNull(demand.lookup(40))
        assertEquals(42, demand.next()?.index)
        prime()
        demand.update(ArchiveBand(40, 41, 0, 0, true), 40, 4L) { error("outside prefix") }
        assertNull(demand.lookup(40))
    }

    @Test fun speculativeWeightNeverChargesSkippedRowsOrAllowsAnOverBudgetPlan() {
        val demand = archiveDemand()
        val band = ArchiveBand(5, 7, 3, 3, true)
        demand.update(band, 13, 1L) { i -> when (i) {
            8 -> Long.MAX_VALUE
            4 -> -1L
            9 -> 2L * 1024 * 1024
            else -> 0L
        } }
        val ticket = checkNotNull(demand.next())
        assertEquals(9, ticket.index)
        val plan = ArchiveRenderPlan(IndexedChatHistory.Content(emptyList(), emptyList(), emptyMap(), emptyList(), 0L), null)
        assertTrue(demand.publish(ticket, plan))
        assertNull(demand.next())
        demand.update(band, 9, 2L) { 0L }
        assertNull(demand.lookup(9))
    }

    @Test fun bundledRepliesKeepIndependentSourceIdentity() {
        val a = ChatTurnUi.Assistant("a", finalText = "first **A**")
        val b = ChatTurnUi.Assistant("b", finalText = "then **B**")
        val live = b.copy(id = "c", listKey = "c", isStreaming = true)
        val row = IndexedChatHistory.Content(listOf(a, ChatTurnUi.User("u", "q"), b, live),
            emptyList(), emptyMap(), emptyList(), 12L)
        val prepared = PreparedHistoryMarkdown(row.turns) {}
        val plan = ArchiveRenderPlan(row, prepared)
        for (reply in listOf(a, b)) {
            val source = checkNotNull(plan.workflow(reply))
            assertEquals(reply.workflowContent(), source)
            assertEquals(source.presentationSections(), plan.sections(reply, source))
            assertTrue(plan.sections(reply, source) === plan.sections(reply, source))
            assertNull(plan.sections(reply, source.copy()))
            assertNull(plan.sections(reply.copy(), source))
            assertNull(plan.workflow(reply.copy()))
            assertTrue(plan.projection(prepared, listOf(reply.finalText), emptyList()) != null)
        }
        assertNull(plan.workflow(live))
    }

    private fun singleBody(turn: ChatTurnUi.Assistant): ArchiveRenderPlan.Body? {
        val row = IndexedChatHistory.Content(listOf(turn), emptyList(), emptyMap(), emptyList(), 2048L)
        val md = PreparedHistoryMarkdown(row.turns) {}
        val plan = ArchiveRenderPlan(row, md)
        val workflow = plan.workflow(turn) ?: return null
        val section = plan.sections(turn, workflow)?.singleOrNull() ?: return null
        return plan.body(md, turn, 0, section)
    }

    @Test fun fixedArchiveUsesDisplayCoordinatesButNeverBorrowsInkOrPaintReceipts() {
        val turn = ChatTurnUi.Assistant("old", finalText = "# **Title**\n\nA 👩🏽‍💻 and `code`\n\nlast")
        val body = checkNotNull(singleBody(turn))
        val fixed = checkNotNull(body.prose)
        val source = body.inputs.single()
        val display = body.projection.displayTextAt(0)
        assertTrue(fixed.blocks === body.projection.blocksAt(0))
        assertTrue(display != source.text)
        assertEquals(markdownLeafEnds(fixed.blocks), fixed.ends)
        assertEquals(fixed.blocks.size, fixed.slots.size)
        fixed.slots.forEachIndexed { i, (block, start, length) ->
            assertTrue(block === fixed.blocks[i])
            assertEquals(markdownBlockLength(block), length)
            assertEquals(fixed.ends[i], start + length)
        }
        val first = fixed.bind(11L)
        val second = fixed.bind(12L)
        val id = source.id
        assertEquals(display.length, first.limit(id))
        assertTrue(first.ready(id, source.text))
        assertFalse(first.ready(id, source.text + "!"))
        val equalCopy = String(source.text.toCharArray())
        assertFalse(first.ready(id, equalCopy))
        assertNull(first.existingInk(id))
        assertEquals(0, first.limit("other"))
        first.presented("other")
        assertFalse(first.settled)
        val ink = first.inkFor(id)
        assertTrue(ink === first.existingInk(id))
        assertTrue(ink.staticBaseline(display.length, null))
        assertTrue(first.bodyInkComplete())
        assertFalse(ink.hasPaintedGlyph)
        assertFalse(second.bodyInkComplete())
        first.presented(id)
        assertTrue(first.settled)
        assertFalse(first.wasDrawn(id, source.text, null))
        first.applied(id, display.length - 1)
        ink.baselineDraw(0, fixed.ends.first()) // not installed yet
        first.applied(id, display.length)
        for ((_, offset, length) in fixed.slots.drop(1).asReversed()) {
            ink.baselineDraw(offset, length)
            ink.baselineDraw(offset, length)
        }
        assertTrue(ink.hasPaintedGlyph)
        assertNull(ink.onGlyphDrawn)
        assertFalse(first.wasDrawn(id, source.text, null))
        ink.baselineDraw(1, fixed.ends.first() - 1)
        ink.baselineDraw(0, display.length)
        first.paintedLeaf(second.inkFor(id), 0, fixed.ends.first())
        assertFalse(first.wasDrawn(id, source.text, null))
        ink.baselineDraw(0, fixed.ends.first())
        assertTrue(first.wasDrawn(id, source.text, null))
        assertFalse(first.wasDrawn(id, equalCopy, null))
        assertFalse(second.settled)
        assertFalse(second.wasDrawn(id, source.text, null))
        assertFalse(second.inkFor(id).hasPaintedGlyph)
        assertTrue(ink !== second.inkFor(id))
    }

    @Test fun fixedArchiveSingleLeafAndSixteenLeavesRequireNativeReceiptsForEachVisit() {
        for (n in listOf(1, 16)) {
            val turn = ChatTurnUi.Assistant("arch-$n", finalText = (1..n).joinToString("\n\n") { "para **$it**" })
            val body = checkNotNull(singleBody(turn))
            val fixed = checkNotNull(body.prose)
            assertEquals(n, fixed.ends.size)
            val source = body.inputs.single()
            val id = source.id
            repeat(2) { visit ->
                val mount = fixed.bind(visit.toLong())
                val ink = mount.inkFor(id)
                mount.applied(id, fixed.ends.last())
                ink.baselineDraw(0, fixed.ends.first())
                mount.presented(id)
                assertTrue(mount.settledAtVisibleFrontier())
                for (index in fixed.ends.indices.reversed()) {
                    assertFalse(mount.wasDrawn(id, source.text, null))
                    val start = if (index == 0) 0 else fixed.ends[index - 1]
                    ink.baselineDraw(start, fixed.ends[index] - start)
                }
                assertTrue(mount.wasDrawn(id, source.text, null))
                assertNull(ink.onGlyphDrawn)
            }
        }
    }

    @Test fun firstLayoutUsesOnlyItsPhysicalRowAndAlreadyResolvedOrdinaryBlocks() {
        val turn = ChatTurnUi.Assistant("cold", finalText = "**same**\n\nbody")
        val content = IndexedChatHistory.Content(listOf(turn), emptyList(), emptyMap(), emptyList(), 2048L)
        val owner = PreparedHistoryMarkdown(content.turns) {}
        val row = checkNotNull(UnplannedArchiveRow.at(content, owner, 7))
        val section = turn.workflowContent()
        val inputs = section.bodyTypingSources()
        val projection = checkNotNull(owner.projection(inputs.map { it.text }, emptyList()))
        val fixed = checkNotNull(row.prose(owner, turn, section, inputs, projection))
        assertTrue(fixed.blocks === projection.blocksAt(0))
        assertEquals(listOf(4, 8), fixed.ends)
        val a = fixed.bind(52L)
        val b = fixed.bind(53L)
        val id = inputs.single().id
        assertTrue(a.visibility(id).value == 8 && b.visibility(id).value == 8)
        assertTrue(a.inkFor(id) !== b.inkFor(id))
        assertNull(a.inkFor(id).onGlyphDrawn)
        assertFalse(b.inkFor(id).hasPaintedGlyph)
        assertNull(row.prose(owner, turn.copy(), section, inputs, projection))
        assertNull(row.prose(PreparedHistoryMarkdown(content.turns) {}, turn, section, inputs, projection))
        assertNull(row.prose(owner, turn, section.copy(pending = section.body), inputs, projection))
        assertNull(row.prose(owner, turn, section, listOf(inputs.single().copy(id = "different")), projection))
        val equalCopy = MarkdownProjection(projection.sources, mapOf(turn.finalText to fixed.blocks.toList()), defaultMarkdownParser)
        assertNull(row.prose(owner, turn, section, inputs, equalCopy))
        assertNull(UnplannedArchiveRow.at(content, null, 7))
        assertNull(UnplannedArchiveRow.at(content.copy(turns = listOf(turn, turn.copy())), owner, 7))
        assertNull(UnplannedArchiveRow.at(content.copy(turns = listOf(turn.copy(isStreaming = true))), owner, 7))
        assertNull(UnplannedArchiveRow.at(content.copy(turns = listOf(turn.copy(stopRequested = true))), owner, 7))
    }

    @Test fun fixedArchiveDeclinesLiveInterruptedStructuredAndAmbiguousBodies() {
        val row = ChatTurnUi.Assistant("old", finalText = "static")
        assertTrue(singleBody(row)?.prose != null)
        assertNull(singleBody(row.copy(isStreaming = true))?.prose)
        assertNull(singleBody(row.copy(stopRequested = true))?.prose)
        assertNull(singleBody(row.copy(status = app.daiyu.android.domain.RunStatus.INTERRUPTED))?.prose)
        assertNull(singleBody(row.copy(finalText = "> quoted"))?.prose)
        assertNull(singleBody(row.copy(finalText = "```\ncode\n```"))?.prose)
        val many = checkNotNull(singleBody(row.copy(finalText = (1..17).joinToString("\n\n"))))
        assertNull(many.prose)
        assertEquals(17, many.projection.blocksAt(0)?.size)
        val body = checkNotNull(singleBody(row))
        val source = body.inputs.single()
        assertNull(ArchiveProse.prepare(listOf(source, source), body.projection))
        assertNull(ArchiveProse.prepare(listOf(source.copy(text = String(source.text.toCharArray()))), body.projection))
        assertNull(ArchiveProse.prepare(body.inputs, MarkdownProjection(body.projection.sources,
            body.projection.blocks, { emptyList() })))
    }

    @Test fun preparedBodyBindsTypingIdsToExactSectionEvenWithEqualProse() {
        val turn = ChatTurnUi.Assistant("reply", content = listOf(
            MessageContentUi.Tool(WorkStepUi("t1", "t1", "")), MessageContentUi.Text("a", "same"),
            MessageContentUi.Tool(WorkStepUi("t2", "t2", "")), MessageContentUi.Text("b", "same")))
        val row = IndexedChatHistory.Content(listOf(turn), emptyList(), emptyMap(), emptyList(), 8192L)
        val prepared = PreparedHistoryMarkdown(row.turns) {}
        val plan = ArchiveRenderPlan(row, prepared)
        val sections = checkNotNull(plan.sections(turn, checkNotNull(plan.workflow(turn))))
        assertEquals(2, sections.size)
        sections.forEachIndexed { index, section ->
            val body = checkNotNull(plan.body(prepared, turn, index, section))
            assertEquals(listOf(if (index == 0) "a" else "b"), body.inputs.map { it.id })
            assertEquals(listOf("same"), body.projection.sources)
            assertNull(body.prose)
            assertTrue(body === plan.body(prepared, turn, index, section))
            assertNull(plan.body(prepared, turn, 1 - index, section))
            assertNull(plan.body(prepared, turn, index, section.copy()))
            assertNull(plan.body(prepared, turn.copy(), index, section))
            assertNull(plan.body(PreparedHistoryMarkdown(row.turns) {}, turn, index, section))
        }
    }

    @Test fun sectionPlansMatchPresentationBoundariesAndNeverAdoptAnEqualOwner() {
        fun tool(id: String) = MessageContentUi.Tool(WorkStepUi(id, id, ""))
        val turn = ChatTurnUi.Assistant("reply", content = listOf(
            MessageContentUi.Text("a", "lead"), tool("t1"), MessageContentUi.Text("b", "**first**"),
            tool("t2"), MessageContentUi.Text("c", "second")))
        val running = turn.copy(id = "running", listKey = "running", status = app.daiyu.android.domain.RunStatus.RUNNING)
        val row = IndexedChatHistory.Content(listOf(turn, running), emptyList(), emptyMap(), emptyList(), 16384L)
        val prepared = PreparedHistoryMarkdown(row.turns) {}
        val plan = ArchiveRenderPlan(row, prepared)
        val sections = listOf(listOf("lead", "**first**"), listOf("second"))
        for (sources in sections) {
            val expected = checkNotNull(prepared.projection(sources, emptyList()))
            val actual = checkNotNull(plan.projection(prepared, sources, emptyList()))
            assertEquals(expected.blocks, actual.blocks)
            assertEquals(expected.displayText, actual.displayText)
            assertTrue(actual === plan.projection(prepared, sources, emptyList()))
        }
        assertNull(plan.projection(prepared, sections.flatten(), emptyList()))
        assertNull(plan.projection(PreparedHistoryMarkdown(row.turns) {}, sections.first(), emptyList()))
        assertEquals(listOf("a", "b", "c"), plan.footer(turn)?.map { it.id })
        assertNull(plan.footer(turn.copy()))
        assertNull(plan.footer(running))
        assertNull(plan.workflow(running))
    }

    private inner class Probe {
        val scheduled = mutableListOf<Int>()
        val cancelled = mutableListOf<Int>()
        private val scope = stub<LazyListPrefetchScope> { name, args ->
            check(name == "schedulePrefetch") { name }
            val index = args.first() as Int
            scheduled += index
            stub<LazyLayoutPrefetchState.PrefetchHandle> { method, _ ->
                when (method) {
                    "cancel" -> cancelled.add(index)
                    "markAsUrgent" -> Unit
                    else -> error(method)
                }
                null
            }
        }
        val strategy = ChatRowPrefetchStrategy()
        fun scroll(delta: Float, layout: LazyListLayoutInfo) = with(strategy) { scope.onScroll(delta, layout) }
        fun changed(layout: LazyListLayoutInfo) = with(strategy) { scope.onVisibleItemsUpdated(layout) }
    }

    @Test fun liveReplyCancelsPendingWorkAndKeepsBothScrollDirectionsFreeOfPrefetch() {
        val p = Probe()
        p.scroll(-10f, layout(3))
        p.strategy.setLiveReply(true)
        p.scroll(-10f, layout(3)); p.scroll(10f, layout(3)); p.changed(layout(2))
        assertEquals(listOf(5), p.scheduled)
        assertEquals(listOf(5), p.cancelled)
        p.strategy.setLiveReply(false)
        p.scroll(10f, layout(3))
        assertEquals(listOf(5, 2), p.scheduled)
    }

    @Test fun idlePrefetchRetainsOneAdjacentRequestAndCancelsWhenItIsNoLongerAdjacent() {
        val p = Probe()
        p.scroll(-10f, layout(3)); p.scroll(-10f, layout(3))
        p.scroll(10f, layout(3))
        p.changed(layout(0)); p.scroll(10f, layout(0))
        assertEquals(listOf(5, 2), p.scheduled)
        assertEquals(listOf(5, 2), p.cancelled)
    }
}
