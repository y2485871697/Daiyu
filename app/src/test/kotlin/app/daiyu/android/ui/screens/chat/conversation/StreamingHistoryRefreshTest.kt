package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.domain.*
import app.daiyu.android.storage.ChatHistoryIndex
import org.junit.Assert.*
import org.junit.Test

class StreamingHistoryRefreshTest {
    @Test fun blockedArchiveCommitsAreNotReplayedAfterPlacementOrRetentionEnds() {
        val placement = ArchivePrefixPlacement(1)
        val motion = HistoryMeasure()
        val turns = listOf(ChatTurnUi.User("live", ""))
        fun publish(count: Int, pending: Boolean = false, retaining: Boolean = false, consumed: Long? = 9L) {
            placement.attach(motion, count, null, turns, pending, retaining, 9L, consumed, 64,
                { false }, { 1 }, { historyLayout(1, "live") }, { 17 }) { first, target ->
                motion.events += "attach:$first:$target"
            }
        }
        publish(2, pending = true)
        publish(2)
        publish(3, retaining = true)
        publish(3)
        publish(4, consumed = 8L)
        publish(4)
        publish(1)
        assertTrue(motion.events.isEmpty())
        publish(4)
        assertEquals(listOf("attach:1:4", "measure:4:17"), motion.events)
    }

    @Test fun archiveFlingDefersOnlyAnExactLiveKeyWithinTheLocalLookupStep() {
        val turns = listOf(ChatTurnUi.User("same", "", listKey = "other"), ChatTurnUi.User("same", "", listKey = "live"))
        fun move(count: Int, moving: Boolean, key: String = "live", measured: Int = 3): List<String> {
            val motion = HistoryMeasure()
            ArchivePrefixPlacement(2).attach(motion, count, null, turns, false, false, null, null, 64,
                { moving }, { 3 }, { historyLayout(measured, key) }, { 23 }) { first, target ->
                motion.events += "attach:$first:$target"
            }
            return motion.events
        }
        assertTrue(move(66, true).isEmpty())
        assertEquals(listOf("attach:3:68", "measure:68:23"), move(67, true))
        assertEquals(listOf("attach:3:67", "measure:67:23"), move(66, false))
        assertTrue(move(67, false, key = "same").isEmpty())
        assertTrue(move(67, false, measured = 2).isEmpty())
        assertTrue(move(3, false, key = "other").isEmpty())
    }

    @Test fun measuredArchiveSuffixWinsOverADuplicateLiveKey() {
        val rows = (1..3).map { n -> ChatHistoryIndex.Row(n.toLong(), "r$n", "run$n", Message.USER_ROLE,
            1L, emptyList(), "k$n") }
        val history = IndexedChatHistory.prepare(ChatHistoryIndex(ConversationId("prefix"), rows), 3, {}, load = {
            IndexedChatHistory.Content(emptyList(), emptyList(), emptyMap(), emptyList(), it.seq)
        }, detail = { _, _ -> null })
        val key = requireNotNull(history.slotKey(2))
        val motion = HistoryMeasure()
        ArchivePrefixPlacement(1).attach(motion, 3, history, listOf(ChatTurnUi.User(key, "")),
            false, false, null, null, 64, { false }, { 0 }, { historyLayout(0, key) }, { 9 }) { _, _ -> }
        assertEquals(listOf("measure:2:9"), motion.events)
    }

    @Test fun recentWindowNeedsTheSamePhysicalTailExactlyFlushIncludingPadding() {
        val turns = listOf(ChatTurnUi.User("older", ""), ChatTurnUi.User("tail", ""))
        fun expand(key: String = "tail", total: Int = 3, end: Int = 100, current: String = "tail"): List<String> {
            val motion = HistoryMeasure()
            RecentWindowPlacement(1).expand(motion, turns, 7, current, 5L, 5L, false, { true }, { false },
                { historyLayout(2, key, total, end) }) { motion.events += "expand" }
            return motion.events
        }
        assertTrue(expand(end = 99).isEmpty())
        assertTrue(expand(end = 101).isEmpty())
        assertTrue(expand(total = 4).isEmpty())
        assertTrue(expand(key = "previous").isEmpty())
        assertTrue(expand(key = "notice", current = "notice").isEmpty())
        assertEquals(listOf("expand", "measure:7:${Int.MAX_VALUE / 4}"), expand())
    }

    @Test fun recentWindowNeverReclaimsABlockedExpansionOnTheNextCommit() {
        val placement = RecentWindowPlacement(1)
        val motion = HistoryMeasure()
        fun publish(count: Int, gesture: Long = 7L, exact: Boolean = false, follow: Boolean = true, moving: Boolean = false) {
            val turns = List(count - 1) { ChatTurnUi.User("older$it", "") } + ChatTurnUi.User("tail", "")
            placement.expand(motion, turns, count - 1, "tail", gesture, 7L, exact, { follow }, { moving },
                { error("blocked expansion must not inspect layout") }) { error("unexpected trace") }
        }
        publish(2, gesture = 8L)
        publish(2)
        publish(3, exact = true)
        publish(3)
        publish(4, follow = false)
        publish(4)
        publish(5, moving = true)
        publish(5)
        publish(1)
        assertTrue(motion.events.isEmpty())
    }

    @Test fun sidebarPromotionFollowsOnlyTheSameFlushPhysicalEnd() {
        fun attach(enabled: Boolean, key: String = "end", end: Int = 100): List<String> {
            val motion = HistoryMeasure()
            ArchivePrefixPlacement(25).attach(motion, 340, null,
                List(4) { ChatTurnUi.User("r$it", "") } + ChatTurnUi.User("end", ""),
                false, false, null, null, 64, { false }, { 29 }, { historyLayout(29, key, 30, end) },
                { 478 }, { enabled }) { _, _ -> }
            return motion.events
        }
        assertEquals(listOf("measure:344:${Int.MAX_VALUE / 4}"), attach(true))
        assertEquals(listOf("measure:344:478"), attach(false))
        assertEquals(listOf("measure:344:478"), attach(true, end = 101))
        assertTrue(attach(true, key = "other").isEmpty())
    }

    @Test fun bubbleAppendUsesOnlyTheAlreadyAlignedPriorRowOnce() {
        fun append(allowed: Boolean, index: Int = 8, key: String = "prior", end: Int = 100): List<String> {
            val motion = HistoryMeasure()
            val placement = AppendedBubblePlacement()
            placement.place(motion, index, "prior", { allowed }) { historyLayout(7, key, 8, end) }
            placement.place(motion, 8, "prior", { true }) { error("spent append") }
            return motion.events
        }
        assertEquals(listOf("measure:8:${Int.MAX_VALUE / 4}"), append(true))
        assertTrue(append(false).isEmpty())
        assertTrue(append(true, index = 9).isEmpty())
        assertTrue(append(true, key = "different").isEmpty())
        assertTrue(append(true, end = 101).isEmpty())
    }

    private class HistoryMeasure : MeasureTrack {
        val events = mutableListOf<String>()
        override fun requestScrollToItem(index: Int, offset: Int) { events += "measure:$index:$offset" }
    }

    private fun historyLayout(row: Int, rowKey: String, total: Int = row + 1, end: Int = 100) =
        object : androidx.compose.foundation.lazy.LazyListLayoutInfo {
            override val totalItemsCount = total
            override val viewportStartOffset = 0
            override val viewportEndOffset = end
            override val afterContentPadding = 10
            override val visibleItemsInfo = listOf(object : androidx.compose.foundation.lazy.LazyListItemInfo {
                override val index = row
                override val key = rowKey
                override val offset = 20
                override val size = 70
            })
        }

    @Test fun outerDragKeepsPaintedOriginAndPaysOnlyTheHiddenExtentOnce() {
        val f = TailHandoffFixture()
        f.pointer.begin(f.touch, 1L)
        f.isScrollInProgress = true
        f.measuredOffset = -4534
        f.view.viewportOffset = 4534
        f.view.scrollOffset = 149.5846f
        val origin = f.measuredOffset + f.view.viewportOffset - 150
        assertFalse(f.driver.takeOuterDrag(true))
        f.follows = true
        assertFalse(f.driver.takeOuterDrag(false))
        f.follows = false
        f.disclosure = true
        assertFalse(f.driver.takeOuterDrag(false))
        f.disclosure = false
        f.measuredOffset = -100
        assertFalse(f.driver.takeOuterDrag(false))
        assertTrue(f.events.isEmpty())
        f.measuredOffset = -4534
        assertTrue(f.driver.takeOuterDrag(false))
        assertFalse(f.driver.takeOuterDrag(false))
        assertEquals(listOf("outer_drag_before", "raw:-4384.0", "measure", "outer_drag_after"), f.events)
        assertEquals(origin, f.measuredOffset + 4384)
        assertFalse(f.view.bounded || f.view.relayToList || f.view.migrating)
        assertEquals(0f, f.view.scrollOffset, 0f)
        assertEquals(0, f.view.viewportOffset)
        assertTrue(f.pointer.pressed && f.isScrollInProgress)
    }

    @Test fun topRelayPaysOnlyTheHiddenOriginWithoutStoppingEitherFling() {
        val f = TailHandoffFixture()
        f.view.viewportOffset = 37
        f.isScrollInProgress = true
        assertFalse(f.driver.relayTopEdge("r", f.view, 5.25f))
        f.isScrollInProgress = false
        assertFalse(f.driver.relayTopEdge("r", ChatTailTransfer(true), 5.25f))
        assertTrue(f.driver.relayTopEdge("r", f.view, 5.25f))
        assertEquals(listOf("edge_relay_before", "raw:-37.0", "measure", "relay:5.25:-37:100"), f.events)
        assertTrue(f.view.relayToList)
        assertFalse(f.view.bounded)
        assertEquals(0f, f.view.boundaryDelta, 0f)
    }

    @Test fun stoppedEdgeSamplesBothLiveAnchorsAndDebtThenArmsOnlyTheOriginalFinger() = kotlinx.coroutines.runBlocking {
        val f = TailHandoffFixture()
        f.view.offerBoundary(-2f)
        f.pointer.begin(f.touch, 10L)
        f.onResume = { step ->
            assertTrue(f.view.migrating)
            if (step == "outer") {
                f.view.scrollOffset = 70.6f
                f.view.viewportOffset = 21
                f.view.offerBoundary(-3.9f)
                f.firstVisibleItemIndex = 9
                f.firstVisibleItemScrollOffset = 3
            }
            if (step == "scroll") {
                assertFalse(f.view.bounded)
                assertEquals(-5.9f, f.view.boundaryDelta, .001f)
                f.pointer.observe(7f, 11L, true)
            }
        }
        f.driver.transferEdges(listOf("r" to -2f), f.launchEpoch)
        assertEquals(listOf("edge_stop", "inner", "outer", "scroll", "edge:5:-6:56:50:9:3"), f.events)
        assertEquals(9 to 59, f.landing)
        assertFalse(f.view.migrating)
        assertFalse(f.view.bounded)
        assertEquals(0f, f.view.boundaryDelta, 0f)
        f.pointer.observe(2f, 12L, true)
        assertEquals(7f, f.pointer.takeReplay(f.touch, 9f), 0f)
    }

    @Test fun edgeRejectsStaleLaunchStopsAndPlacementWithoutPayingOrArming() = kotlinx.coroutines.runBlocking {
        for (race in listOf("launch", "inner", "outer", "scroll", "cancel", "replace")) {
            val f = TailHandoffFixture()
            val original = f.view
            original.offerBoundary(4f)
            f.pointer.begin(f.touch, 0L)
            if (race == "launch") f.touch++
            f.onResume = { step ->
                when {
                    race == "inner" && step == race -> f.touch++
                    race == "outer" && step == race -> f.view = ChatTailTransfer(true)
                    race == "scroll" && step == race -> f.visitNow++
                    race == "cancel" && step == "scroll" -> throw java.util.concurrent.CancellationException()
                    race == "replace" && step == "scroll" -> original.resetPosition()
                }
            }
            try {
                f.driver.transferEdges(listOf("r" to 4f), f.launchEpoch)
                assertNotEquals("cancel", race)
            } catch (cancelled: java.util.concurrent.CancellationException) {
                assertEquals("cancel", race)
            }
            assertEquals(race, when (race) { "launch" -> 0; "inner" -> 2; "outer" -> 3; else -> 4 }, f.events.size)
            assertFalse(original.migrating)
            assertEquals(race != "replace", original.bounded)
            assertEquals(if (race == "replace") 0f else 4f, original.boundaryDelta, 0f)
            assertEquals(0f, f.pointer.takeReplay(f.launchEpoch.gesture, 4f), 0f)
        }
    }

    @Test fun terminalWaitsForReplacementReceiptsDisclosureAndOriginWithoutAnExtraFrame() = kotlinx.coroutines.runBlocking {
        val f = TailHandoffFixture()
        f.follows = true
        f.view.offerBoundary(12f)
        var frame = 0
        f.onResume = { step ->
            if (step == "inner") {
                f.row = f.row.copy(finalText = "same key, new publication")
            }
            if (step == "frame") when (++frame) {
                1 -> f.receipt.ready = f.row // the old reveal cannot release this row
                2 -> {
                    f.receipt.revealed = f.row
                    f.disclosure = true
                }
                3 -> {
                    f.disclosure = false
                    f.view.viewportOffset = 30
                }
                4 -> {
                    f.view.scrollOffset = 30.8f
                    f.firstVisibleItemIndex = 8
                    f.firstVisibleItemScrollOffset = 11
                }
                else -> fail("unexpected wait")
            }
            assertEquals(step == "scroll", f.view.migrating)
            assertEquals(step != "scroll", f.view.bounded)
        }
        f.driver.settleTerminal("r", f.view, f.launchEpoch)
        assertEquals(listOf("settled_stop", "inner", "outer", "frame", "frame", "frame", "frame",
            "scroll", "settled_placed"), f.events)
        assertEquals(8 to 12, f.landing)
        assertEquals(12f, f.view.boundaryDelta, 0f)
        assertFalse(f.view.bounded)
        assertFalse(f.view.migrating)
    }

    @Test fun terminalRechecksAuthorityAndSameKeyReceiptEvenAfterScrollReturns() = kotlinx.coroutines.runBlocking {
        for (race in listOf("exact", "inner", "outer", "frame", "scroll")) {
            val f = TailHandoffFixture()
            f.exact = race == "exact"
            f.onResume = { step ->
                if (step == race) when (step) {
                    "inner" -> f.row = f.row.copy(status = RunStatus.RUNNING)
                    "outer" -> f.request++ // already consumed, but not the request that launched this work
                    "frame" -> f.visitNow++
                    "scroll" -> f.row = f.row.copy(finalText = "not yet revealed")
                }
            }
            f.driver.settleTerminal("r", f.view, f.launchEpoch)
            val steps = listOf("settled_stop", "inner", "outer", "frame", "scroll")
            assertEquals(race, steps.take(steps.indexOf(race) + 1), f.events)
            assertTrue(f.view.bounded)
            assertFalse(f.view.migrating)
        }
    }

    private class TailHandoffFixture : TailHandoffTrack {
        var view = ChatTailTransfer(true)
        val pointer = ChatHandoffPointer()
        var row = ChatTurnUi.Assistant("r")
        val receipt = ReplyRowReceipt().apply { ready = row; revealed = row }
        var touch = 5L
        var visitNow = 8L
        var request = 3L
        val launchEpoch = TailHandoffEpoch(touch, visitNow, request)
        var follows = false
        var disclosure = false
        var exact = false
        val events = mutableListOf<String>()
        var onResume: (String) -> Unit = {}
        var landing: Pair<Int, Int>? = null
        override var firstVisibleItemIndex = 0
        override var firstVisibleItemScrollOffset = 0
        override var isScrollInProgress = false
        private suspend fun pause(step: String) {
            events += step
            if (events.size > 12) fail("handoff did not finish: $events")
            kotlinx.coroutines.yield()
            onResume(step)
        }
        override fun dispatchRawDelta(delta: Float): Float {
            events += "raw:$delta"
            return delta
        }
        override suspend fun stopScroll(priority: androidx.compose.foundation.MutatePriority) {
            assertEquals(androidx.compose.foundation.MutatePriority.PreventUserInput, priority)
            pause("outer")
        }
        override suspend fun scrollToItem(index: Int, offset: Int) {
            landing = index to offset
            pause("scroll")
        }
        var measuredOffset = 100
        val driver = object : ChatTailHandoff<ChatTailTransfer>(this@TailHandoffFixture, pointer) {
            override val active = true
            override val resumed = true
            override val presented = true
            override val retaining = false
            override val following get() = follows
            override val gesture get() = touch
            override val visit get() = visitNow
            override val serial get() = request
            override val consumed get() = request
            override val exactNavigation get() = exact
            override val anchored get() = disclosure
            override val physicalKey = "r"
            override val assistantKey = "r"
            override val tail get() = view
            override fun viewportFor(key: String) = view.takeIf { key == "r" }
            override fun assistantFor(key: String) = row.takeIf { it.listKey == key }
            override fun receiptFor(viewport: ChatTailTransfer) = receipt
            override val remeasurement = object : androidx.compose.ui.layout.Remeasurement {
                override fun forceRemeasure() { events += "measure" }
            }
            override fun rowOffset(key: String) = measuredOffset
            override suspend fun stopInner(viewport: ChatTailTransfer, priority: androidx.compose.foundation.MutatePriority) {
                assertEquals(androidx.compose.foundation.MutatePriority.PreventUserInput, priority)
                pause("inner")
            }
            override suspend fun nextFrame() = pause("frame")
            override val tracing = true
            override fun traceTransfer(stage: String, viewport: ChatTailTransfer, key: String) { events += stage }
            override fun traceRelay(viewport: ChatTailTransfer, key: String, remainder: Float, anchorCorrection: Int, rowBefore: Int) {
                events += "relay:$remainder:$anchorCorrection:$rowBefore"
            }
            override fun traceEdge(viewport: ChatTailTransfer, key: String, epoch: Long, remainder: Int,
                delta: Int, originBefore: Int?, index: Int, offset: Int) {
                events += "edge:$epoch:$remainder:$delta:$originBefore:$index:$offset"
            }
        }
    }

    private class SubmissionWindow : SendWindow {
        override var interactive = true
        override var retaining = false
        override var exiting = false
        override var dragging = false
        override var serial: Long? = 4L
        override var tailIndex = 8
        override var tailKey = "failed"
    }

    @Test fun previewAndAcceptedCutEachRequestTheirOwnMeasureWithoutClaimingALanding() {
        val window = SubmissionWindow()
        val intent = ChatScrollIntent()
        intent.detach()
        val cut = ChatRevisionPlacement(intent.origin(window.serial))
        val motion = HistoryMeasure()
        fun issue(accepted: Boolean) = cut.request(motion, intent, window, true, accepted,
            report = { motion.events += "gate:$it" }) { motion.events += "clear" }
        window.exiting = true
        assertFalse(issue(false))
        assertNull(cut.requested.value)
        assertFalse(intent.following.value)
        window.exiting = false
        assertTrue(issue(false))
        assertEquals(false, cut.requested.value)
        assertFalse(issue(false))
        window.tailIndex++
        assertTrue(issue(true))
        assertFalse(issue(true))
        assertEquals(true, cut.requested.value)
        assertTrue(intent.following.value)
        assertEquals(listOf("gate:false", "gate:true", "clear", "measure:8:${Int.MAX_VALUE / 4}",
            "gate:false", "gate:true", "clear", "measure:9:${Int.MAX_VALUE / 4}", "gate:false"), motion.events)
        val user = ChatTurnUi.User("user", "", listKey = "removed")
        assertFalse(editAtTail(user, "preview", "user", "removed"))
        assertTrue(editAtTail(user.copy(listKey = "new"), "preview", "user", "removed"))
        assertTrue(editAtTail(user.copy(listKey = "preview"), "preview", null, "removed"))
    }

    @Test fun interruptedRevisionAndFailureNoticeNeverScheduleTheNextReadersMeasure() {
        for (race in listOf("press", "navigation", "return", "drag", "retain", "exit", "hidden", "empty")) {
            val window = SubmissionWindow()
            val intent = ChatScrollIntent()
            val cut = ChatRevisionPlacement(intent.origin(window.serial))
            val motion = HistoryMeasure()
            when (race) {
                "press" -> { intent.press(); intent.resumeFollow() }
                "navigation" -> window.serial = null
                "return" -> { intent.paused(); intent.resumed(true) }
                "drag" -> window.dragging = true
                "retain" -> window.retaining = true
                "exit" -> window.exiting = true
                "hidden" -> window.interactive = false
                "empty" -> window.tailIndex = -1
            }
            assertFalse(race, cut.request(motion, intent, window, true, true) { fail(race) })
            window.followFailure(motion, intent, cut.origin, "failed") { fail(race) }
            assertNull(cut.requested.value)
            assertTrue(motion.events.isEmpty())
        }
        val window = SubmissionWindow()
        val intent = ChatScrollIntent()
        val motion = HistoryMeasure()
        val origin = intent.origin(window.serial)
        window.followFailure(motion, intent, origin, "old") { fail() }
        window.followFailure(motion, intent, origin, "failed") { motion.events += "failure" }
        intent.detach()
        window.followFailure(motion, intent, origin, "failed") { fail() }
        assertEquals(listOf("failure", "measure:8:${Int.MAX_VALUE / 4}"), motion.events)
    }

    @Test fun supplementUsesTheOldMeasuredEndAndConsumesEvenABlockedOpportunity() {
        assertTrue(supplementNearEnd(20, 160, 20, 100))
        assertFalse(supplementNearEnd(20, 161, 20, 100))
        assertFalse(supplementNearEnd(100, 1, 20, 100))
        assertFalse(supplementNearEnd(10, 10, 20, 100))
        assertFalse(supplementNearEnd(90, Int.MAX_VALUE, 20, 100))
        for (race in listOf("occupied", "far", "missing", "claimed", "eligible")) {
            val intent = ChatScrollIntent()
            intent.detach()
            val window = SubmissionWindow()
            val request = UserMessageEntrance("new").apply { supplementAnchor = "old" }
            if (race == "claimed") request.claim()
            val resumed = window.resumeSupplement(request, intent, { race == "occupied" },
                { it == "old" && race != "far" }, { it == "new" && race != "missing" })
            assertEquals(race, race == "eligible", resumed)
            assertEquals(resumed, intent.following.value)
            assertNull(request.supplementAnchor)
            intent.detach()
            assertFalse(window.resumeSupplement(request, intent, { false }, { true }, { true }))
        }
    }

    @Test fun editReserveReleasesOnlyForTheStillMeasuredOccurrenceBeforeRequestingItsIndex() {
        val window = SubmissionWindow()
        val intent = ChatScrollIntent()
        val origin = intent.origin(window.serial)
        val motion = HistoryMeasure()
        fun release(current: Boolean, owns: Boolean) = window.releaseEdit(motion, intent, origin, 3,
            { current }, { motion.events += "release"; owns }, { motion.events += "cancel" })
        assertFalse(release(false, true))
        assertFalse(release(true, false))
        assertTrue(release(true, true))
        intent.press()
        assertFalse(release(true, true))
        assertEquals(listOf("release", "release", "cancel", "measure:3:0"), motion.events)
    }

    private inner class TestTrack : AnchorTrack, NavigationTrack, FollowTrack {
        val events = mutableListOf<String>()
        override var layoutInfo: androidx.compose.foundation.lazy.LazyListLayoutInfo = historyLayout(1, "row")
        override val firstVisibleItemIndex = 1
        override val firstVisibleItemScrollOffset = 12
        override val canScrollBackward = true
        override val canScrollForward = true
        override fun dispatchRawDelta(delta: Float): Float {
            events += "raw:$delta"
            return delta
        }
        override fun requestScrollToItem(index: Int, offset: Int) { events += "measure:$index:$offset" }
        override suspend fun animateScrollToItem(index: Int) { events += "animate:$index"; kotlinx.coroutines.yield() }
        override suspend fun scrollToItem(index: Int, offset: Int) { events += "seek:$index:$offset" }
        override suspend fun scrollBy(delta: Float) = error("unexpected follow")
    }

    @Test fun readingAnchorRestoresOnlyMissingRetainedRowsAndKeepsTheSignedPixelOffset() = kotlinx.coroutines.runBlocking {
        val track = TestTrack()
        val intent = ChatScrollIntent()
        val origin = intent.origin(4L)
        val rows = listOf(ChatTurnUi.User("a", ""), ChatTurnUi.User("keep", ""))
        suspend fun restore(retained: String = "keep", scrolling: Boolean = false) =
            restoreReadingAnchor(track, intent, origin, 4L, true, scrolling, "keep" to -17, retained, rows, 6)
        restore("removed")
        restore(scrolling = true)
        track.layoutInfo = historyLayout(7, "keep")
        restore()
        track.layoutInfo = historyLayout(2, "other")
        restore()
        intent.press()
        restore()
        correctReadingAnchor(track, 14, 15)
        correctReadingAnchor(track, null, 15)
        correctReadingAnchor(track, 9, 15)
        assertEquals(listOf("seek:7:17", "raw:-6.0"), track.events)
    }

    @Test fun disclosureMeasuresBeforeSamplingAndAlwaysReleasesItsSynchronousFence() {
        val track = TestTrack()
        val layout = FollowClearanceLayout()
        layout.remeasurement = object : androidx.compose.ui.layout.Remeasurement {
            override fun forceRemeasure() { assertTrue(layout.correcting); track.events += "measure" }
        }
        fun correct(owned: Boolean, sample: () -> Float) =
            correctDisclosureAnchor(track, layout, null, "row", sample, false, 0L, 0L) { owned }
        assertEquals(8f, correct(true) { track.events += "sample"; 8f }, 0f)
        assertFalse(layout.correcting)
        assertEquals(0f, correct(false) { 8f }, 0f)
        try {
            correct(true) { error("lost bounds") }
            fail("missing failure")
        } catch (e: IllegalStateException) { assertEquals("lost bounds", e.message) }
        assertFalse(layout.correcting)
        assertEquals(listOf("measure", "sample", "raw:8.0", "measure", "measure", "measure"), track.events)
    }

    @Test fun navigationSeparatesExactMessagesFromThePhysicalEndIncludingNotices() = kotlinx.coroutines.runBlocking {
        val scope = this
        val steps = ChatNavigationSteps()
        val intent = ChatScrollIntent()
        val track = TestTrack()
        val position = ChatPosition(androidx.compose.runtime.mutableStateOf<Long?>(null), null, false)
        val targets = MessageNavigationTargets(3, 1, true, true)
        fun move(action: MessageNavigationAction, enabled: Boolean = true) {
            steps.move(action, targets, 5, track, scope, position, intent, { 6L }, { enabled },
                { if (it in 0..3) ScrollSlot(it, "k$it", "owner", it > 0, true, 0) else null },
                { track.events += "cancel" }, { track.events += "bottom" }, { track.events += "reset:$it" }, {})
        }
        move(MessageNavigationAction.NEXT, false)
        assertNull(position.consumed.value)
        move(MessageNavigationAction.NEXT)
        assertEquals(2, steps.anchor?.index)
        assertFalse(intent.following.value)
        kotlinx.coroutines.withTimeout(5_000) { while (steps.running) kotlinx.coroutines.yield() }
        move(MessageNavigationAction.TOP)
        assertEquals(0, steps.anchor?.index)
        move(MessageNavigationAction.BOTTOM)
        assertEquals(3, steps.anchor?.index)
        assertEquals(6L, position.consumed.value)
        assertTrue(intent.following.value)
        assertTrue(intent.returnPending.value)
        assertEquals(listOf("cancel", "reset:k2", "animate:2", "cancel", "measure:0:0", "cancel", "bottom",
            "measure:5:${Int.MAX_VALUE / 4}"), track.events)
    }

    @Test fun queuedNavigationCannotStartInANewerVisitWithTheSameSlotAndSerial() = kotlinx.coroutines.runBlocking {
        val steps = ChatNavigationSteps()
        val intent = ChatScrollIntent()
        val track = TestTrack()
        val position = ChatPosition(androidx.compose.runtime.mutableStateOf<Long?>(null), null, false)
        steps.move(MessageNavigationAction.PREVIOUS, MessageNavigationTargets(2, 2, true, true), 2,
            track, this, position, intent, { 6L }, { true }, { ScrollSlot(it, "key", "owner", false, false, 0) },
            {}, { fail() }, { fail() }, {})
        assertEquals(1, steps.anchor?.index)
        intent.paused()
        intent.resumed(true)
        kotlinx.coroutines.withTimeout(5_000) { while (steps.running) kotlinx.coroutines.yield() }
        assertNull(steps.anchor)
        assertTrue(track.events.isEmpty())
    }

    @Test fun onlyAnExactUnconsumedArchiveOccurrenceCanAcknowledgePlacement() {
        val serial = androidx.compose.runtime.mutableStateOf<Long?>(null)
        val request = ChatScrollRequest(41, listKey = "reply:3", followBottom = false)
        val position = ChatPosition(serial, request, following = true)
        val target = ScrollSlot(4, "reply:3", "reply", live = false, assistant = false, offset = 9)
        assertFalse(position.archivePlaced(40, 41, target, target))
        assertFalse(position.archivePlaced(41, 41, null, null))
        assertFalse(position.archivePlaced(41, 41, target, target.copy(offset = 12)))
        assertFalse(position.archivePlaced(41, 41, target, target.copy(owner = "other")))
        assertFalse(position.archivePlaced(41, 41, target.copy(live = true), target.copy(live = true)))
        assertNull(position.consumed.value)
        assertTrue(position.archivePlaced(41, 41, target, target.copy()))
        assertFalse(position.archivePlaced(41, 41, target, target))
        assertEquals(41L, serial.value)
    }

    @Test fun interruptedAndEmptyRequestsAreNotMeasuredLandings() {
        val serial = androidx.compose.runtime.mutableStateOf<Long?>(null)
        val position = ChatPosition(serial, null, true)
        position.begin(true)
        assertTrue(position.initial.value)
        position.interrupt(2)
        assertTrue(position.initial.value)
        position.aligned(true)
        assertFalse(position.initial.value)
        val passive = ChatScrollRequest(3, viewportOffsetPx = 12)
        val next = ChatPosition(serial, passive, false)
        assertTrue(next.initial.value)
        next.placed(passive)
        assertFalse(next.initial.value)
        assertFalse(ChatPosition(serial, passive, true).initial.value)
    }

    @Test fun placementBindsTheRequestedOccurrenceOrPhysicalEndButNeverJustTheIndex() {
        val slot = ScrollSlot(3, "key", "owner", live = true, assistant = true, offset = 17)
        val exact = PlacementTarget(2, 7, 3, slot, 11, null, null, 4)
        val token = Any()
        assertTrue(exact.matches(7, 2, 1, slot, 12, "other", token, 4))
        for (other in listOf(slot.copy(offset = 18), slot.copy(index = 5), slot.copy(assistant = false),
                slot.copy(live = false), slot.copy(key = "next"), slot.copy(owner = "new"), null)) {
            assertFalse(exact.matches(7, 2, 1, other, 11, null, token, 4))
        }
        val end = PlacementTarget(2, 7, -1, null, 11, "tail", token, 4)
        assertFalse(end.matches(7, 2, null, null, 11, "tail", token, 5))
        assertTrue(end.matches(7, 2, null, null, 11, "tail", token, 4))
        assertFalse(end.matches(8, 2, null, null, 11, "tail", token, 4))
        assertFalse(end.matches(7, 3, null, null, 11, "tail", token, 4))
        assertFalse(end.matches(7, 2, 2, null, 11, "tail", token, 4))
        assertFalse(end.matches(7, 2, null, null, 12, "tail", token, 4))
        assertFalse(end.matches(7, 2, null, null, 11, "notice", token, 4))
        assertFalse(end.matches(7, 2, null, null, 11, "tail", Any(), 4))
    }

    @Test fun relayPassesFlingRemainderButStoppedTransferPaysItExactlyOnce() {
        val state = ChatTailTransfer(true)
        state.viewportOffset = 37
        state.startRelay()
        assertTrue(state.relayToList)
        assertFalse(state.bounded)
        assertEquals(0, state.viewportOffset)
        assertEquals(0f, state.boundaryDelta, 0f)
        state.endRelay()
        assertFalse(state.relayToList)
        state.pinRunning()
        state.offerBoundary(-12f)
        state.offerBoundary(-3f)
        val move = checkNotNull(state.beginTransfer())
        assertNull(state.beginTransfer())
        assertEquals(58, tailTransferDelta(80, 37, state.boundaryDelta.toInt()))
        assertEquals(28, tailTransferDelta(80, 37, 15))
        assertEquals(43, tailTransferDelta(80, 37))
        assertFalse(move.placed(true))
        assertTrue(move.unwrap())
        assertEquals(-15f, state.boundaryDelta, 0f)
        assertTrue(move.placed(true))
        assertFalse(move.placed(true))
        move.close()
        assertFalse(state.migrating)
        assertFalse(state.bounded)
        assertEquals(0f, state.boundaryDelta, 0f)
    }

    @Test fun cancelledUnwrapRollsBackOnlyItsOwnViewportTransaction() {
        val state = ChatTailTransfer(true)
        state.offerBoundary(5f)
        val cancelled = checkNotNull(state.beginTransfer())
        assertTrue(cancelled.unwrap())
        cancelled.close()
        assertTrue(state.bounded)
        assertEquals(5f, state.boundaryDelta, 0f)
        val old = checkNotNull(state.beginTransfer())
        assertTrue(old.unwrap())
        state.resetPosition()
        old.close()
        assertFalse(state.bounded)
        state.pinRunning()
        val current = checkNotNull(state.beginTransfer())
        assertTrue(current.unwrap())
        assertFalse(old.placed(true))
        old.close()
        assertTrue(current.owns)
        assertFalse(state.bounded)
        assertTrue(current.placed(false))
        current.close()
        assertFalse(state.migrating)
    }

    @Test fun alignmentAcknowledgesBothThePhysicalPaddingAndTheMeasuredComposerCut() {
        assertTrue(returnEndPlaced(-100, 500, 500, 100, 92, 8))
        assertFalse(returnEndPlaced(-99, 500, 500, 100, 70, 8))
        assertFalse(returnEndPlaced(-99, 500, 500, 80, 92, 8))
        assertFalse(returnEndPlaced(Int.MAX_VALUE, 50, 500, 20, 8, 8))
    }

    @Test fun oldNavigationFinallyCannotClearTheNextAnimatedStep() = kotlinx.coroutines.runBlocking {
        val steps = ChatNavigationSteps()
        val first = ScrollSlot(1, "one", "a", true, false, 0)
        val second = first.copy(index = 2, key = "two")
        val firstEntered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val secondEntered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val finishSecond = kotlinx.coroutines.CompletableDeferred<Unit>()
        val settled = mutableListOf<Int>()
        val track = MessageStepTrack { index ->
            if (index == 1) {
                firstEntered.complete(Unit)
                kotlinx.coroutines.awaitCancellation()
            } else {
                secondEntered.complete(Unit)
                finishSecond.await()
            }
        }
        fun go(destination: ScrollSlot) {
            steps.select(destination)
            steps.animate(this, track, destination, { true }, { destination }) { settled += destination.index }
        }
        kotlinx.coroutines.withTimeout(5_000) {
            go(first)
            firstEntered.await()
            go(second)
            secondEntered.await()
            assertTrue(steps.active)
            assertEquals(second, steps.anchor)
            assertTrue(settled.isEmpty())
            finishSecond.complete(Unit)
            while (steps.running) kotlinx.coroutines.yield()
        }
        assertEquals(listOf(2), settled)
        steps.revalidate { second.copy() }
        assertEquals(second, steps.anchor)
        steps.revalidate { second.copy(owner = "different") }
        assertNull(steps.anchor)
    }

    @Test fun authorityStopsReadingAtTheFirstClosedGateAndRejectsAnEquivalentVisit() {
        var tailReads = 0
        val gate = object : FollowAuthority {
            override val exiting = false
            override val retaining = false
            override val replacing = false
            override val initial = false
            override var active = false
            override val resumed = true
            override val following = true
            override val dragging = false
            override val hasTail get(): Boolean { tailReads++; return true }
            override var requestPending = false
            override val migrating = false
            override var anchored = false
        }
        val visit = FollowVisit(4, 6, FollowHandoff())
        assertFalse(gate.canFollowBottom())
        gate.active = true
        assertFalse(gate.owns(visit, FollowVisit(4, 6, FollowHandoff()), 4, 6))
        assertFalse(gate.owns(visit, visit, 4, 7))
        assertEquals(0, tailReads)
        assertTrue(gate.owns(visit, visit, 4, 6))
        gate.requestPending = true
        assertFalse(gate.canFollowBottom())
        gate.requestPending = false
        gate.anchored = true
        assertFalse(gate.canFollowBottom())
    }

    @Test fun viewportLossCanOnlyBePaidByItsActualVisitAndOwner() {
        val first = FollowVisit(3, 1, FollowHandoff())
        val next = FollowVisit(4, 1, FollowHandoff())
        val layout = FollowClearanceLayout()
        val viewport = Triple(androidx.compose.ui.unit.IntSize(320, 500), 20, 80)
        layout.observe(first, viewport, "reply", 400, true)
        layout.observe(first, viewport, "reply", 360, true)
        assertEquals(40f, layout.pendingPx, 0f)
        layout.observe(next, viewport, "reply", 320, true)
        assertEquals(0f, layout.pendingPx, 0f)
        layout.observe(next, viewport, "reply", 270, true)
        layout.consume(first, "reply", 40f)
        layout.consume(next, "other", 30f)
        assertEquals(50f, layout.pendingPx, 0f)
        assertEquals(24f, layout.correction(24f), 0f)
        layout.consume(next, "reply", 4f)
        assertEquals(20f, layout.pendingPx, 0f)
        layout.clearViewport()
        assertNull(layout.followViewport)
        assertEquals(0f, layout.pendingPx, 0f)
    }

    @Test fun onlyTheReceivedAndPlacedRunningTailCanOverridePacedReturn() {
        val row = ChatTurnUi.Assistant("r", status = RunStatus.RUNNING, isStreaming = true)
        val handoff = FollowHandoff()
        val visit = FollowVisit(4, 8, handoff)
        val receipt = object : FollowLayout { override var placementPending = true }
        handoff.install(4, receipt)
        val readiness = object : ChatReturnReadiness() {
            public override var waiting = true
            override val workflowOwner = row.listKey
            public override var physicalTail = row.listKey
            override val pending = true
            public override var playbackActive = true
            var layout: FollowLayout? = receipt
            override fun placed(turn: ChatTurnUi.Assistant) = true
            override fun projectionReady(turn: ChatTurnUi.Assistant) = false
            override fun reopened(turn: ChatTurnUi.Assistant) = layout
        }
        val pacing = object : FollowPacing {
            override val typingPending = true
            override val pacedFollowing = true
            override fun finishPacedFollow() = error("readiness cannot alter typing")
        }
        fun align() = readiness.align(visit, row, false, pacing)
        assertFalse(align())
        receipt.placementPending = false
        assertFalse(readiness.resumePlacementReady(row))
        readiness.waiting = false
        assertTrue(readiness.resumePlacementReady(row))
        assertTrue(align())
        readiness.physicalTail = "notice"
        assertFalse(align())
        readiness.physicalTail = row.listKey
        readiness.playbackActive = false
        assertFalse(align())
        readiness.playbackActive = true
        readiness.layout = object : FollowLayout { override val placementPending = false }
        assertFalse(align())
        assertTrue(shouldAlignFollow(true, false, { error("unneeded") }) { error("unneeded") })
        assertTrue(shouldAlignFollow(false, true, { false }) { error("unneeded") })
    }

    @Test fun appliedTailMatchesFullMappingAndUnpublishedDeltasCannotDisplaceTheBasis() {
        val intro = MessageContentUi.Text("start", "intro")
        val one = ReportedReasoning("one", "first")
        val two = ReportedReasoning("two", "thinking", 0L, 99L, 2)
        fun packet(thought: ReportedReasoning, text: String? = null) = ChatTurnUi.Assistant("r",
            isStreaming = true, status = RunStatus.RUNNING,
            workProcess = WorkProcessUi(listOf(WorkSegmentUi(reasoning = one), WorkSegmentUi(reasoning = thought)), "run", true),
            reportedReasoning = listOf(one, thought), content = buildList {
                add(intro); add(MessageContentUi.Reasoning(one)); add(MessageContentUi.Text("middle", "answer"))
                add(MessageContentUi.Reasoning(thought))
                if (text != null) add(MessageContentUi.Text("last", text))
            })
        val start = packet(two)
        val longer = two.copy(text = "thinking again")
        val next = packet(longer)
        val applied = AppliedWorkflow()
        val before = applied.project(start)
        applied.commit(start, before)
        val delta = applied.project(next)
        assertEquals(next.workflowContent(), delta)
        assertSame(before.sections.first(), delta.sections.first())
        assertSame(before, applied.project(start))
        assertSame(before.sections.first(), applied.project(packet(two.copy(text = "thinking more"))).sections.first())
        assertNull(appendWorkflow(start, before, packet(longer.copy(activeSinceNanos = null))))
        assertNull(appendWorkflow(start, before, packet(longer.copy(blockOffset = 3))))
        assertNull(appendWorkflow(start, before, packet(longer.copy(itemId = "other"))))
        assertNull(appendWorkflow(start, before, packet(longer.copy(text = "rewritten"))))
        assertNull(appendWorkflow(start, before, next.copy(sourceSegmentIndices = listOf(1))))
        assertNull(appendWorkflow(start, before, next.copy(stopRequested = true)))
        val body = packet(longer, "abc")
        val prior = body.workflowContent()
        val growing = packet(longer, "abcd")
        val result = checkNotNull(appendWorkflow(body, prior, growing))
        assertEquals(growing.workflowContent(), result)
        assertSame(prior.sections.first(), result.sections.first())
        assertSame(prior.steps, result.steps)
        assertNull(appendWorkflow(body, prior, packet(longer, "ab")))
        assertNull(appendWorkflow(body, prior, growing.copy(content = growing.content + intro)))
        assertNull(appendWorkflow(body, prior, growing.copy(content = listOf(intro.copy(text = "change")) + growing.content.drop(1))))
        val plain = body.copy(content = emptyList(), finalContent = listOf(intro))
        val updated = plain.copy(finalContent = listOf(intro.copy(text = "intro more")))
        assertEquals(updated.workflowContent(), appendWorkflow(plain, plain.workflowContent(), updated))
    }

    @Test fun abandonedRowPreparationCannotReplaceTheAppliedViewportOrCommitNewOwners() {
        val first = ChatTurnUi.Assistant("first")
        val candidate = ChatTurnUi.Assistant("candidate")
        val applied = AppliedChatRows()
        val committed = ChatWindowRows(listOf(first))
        val scopes = WorkflowVisualAdmissions(setOf(first.listKey))
        val original = applied.prepareViewports(committed) { StreamingTailViewport(false) }
        assertNull(applied.basis)
        applied.commit(committed.basis, original, scopes)
        val dropped = ChatWindowRows(listOf(candidate), applied.basis)
        val provisional = applied.prepareViewports(dropped) { StreamingTailViewport(false) }
        assertSame(committed.basis, applied.basis)
        assertSame(scopes, applied.admissions)
        val both = ChatWindowRows(listOf(candidate, first.copy(finalText = "now")), applied.basis)
        val next = applied.prepareViewports(both) { StreamingTailViewport(false) }
        assertNotSame(provisional.getValue(candidate.listKey), next.getValue(candidate.listKey))
        assertSame(original.getValue(first.listKey), next.getValue(first.listKey))
        val live = checkNotNull(scrollSlot(0, null, 0, listOf(first), offset = 3))
        assertNotEquals(live, scrollSlot(0, null, 0, listOf(first.copy(ownerMessageId = "other")), offset = 3))
        assertNotEquals(live, scrollSlot(0, null, 0, listOf(first), offset = 4))
        assertNull(scrollSlot(0, null, 1, listOf(first)))
    }

    @Test fun listAndLifecycleResumeOnceInEitherOrderWithoutTakingTheReadersAnchor() {
        for (pageFirst in listOf(true, false)) {
            val intent = ChatScrollIntent()
            intent.resumed(true)
            intent.pageChanged(true, true)
            assertEquals(0L, intent.epoch.value)
            intent.press()
            intent.dragSample(true, true, true) { error("still dragging") }
            assertTrue(intent.dragPending.value)
            if (pageFirst) intent.pageChanged(false, true)
            intent.paused()
            intent.pageChanged(false, false)
            assertFalse(intent.dragPending.value)
            assertTrue(intent.returnPending.value)
            if (pageFirst) intent.pageChanged(true, false) else intent.resumed(false)
            assertEquals(0L, intent.epoch.value)
            if (pageFirst) intent.resumed(true) else intent.pageChanged(true, true)
            intent.pageChanged(true, true)
            assertEquals(1L, intent.epoch.value)
            assertEquals(1L, intent.gesture.value)
            assertFalse(intent.following.value)
            intent.paused()
            intent.resumed(true)
            assertEquals(2L, intent.epoch.value)
            assertTrue(intent.returnPending.value)
            assertFalse(intent.following.value)
        }
    }

    private class LandingGate : FollowAuthority {
        override val exiting = false
        override val retaining = false
        override val replacing = false
        override val initial = false
        override val active = true
        override val resumed = true
        override val following = true
        override val dragging = false
        override val hasTail = true
        override val requestPending = false
        override var migrating = false
        override val anchored = false
    }

    @Test fun returnLayoutBindsTheCommitEpochNotTheEpochThatComposedTheRetainedChild() {
        val intent = ChatScrollIntent()
        val source = FollowHandoff()
        val before = FollowVisit(0, 0, source)
        intent.bindVisit(before)
        intent.paused()
        intent.resumed(true)
        val layout = object : FollowLayout { override val placementPending = false }
        intent.armReturn(source, layout, true, false, false)
        assertNull(before.receivedLayout)
        assertFalse(intent.finishReturn(before, LandingGate(), FollowLanding.PHYSICAL_END) { fail() })
        val after = FollowVisit(1, 0, source)
        intent.bindVisit(after)
        assertSame(layout, after.receivedLayout)
        assertTrue(intent.finishReturn(after, LandingGate(), FollowLanding.PHYSICAL_END) {
            assertEquals("physical_end", it.diagnostic)
        })
        assertNull(after.receivedLayout)
    }

    @Test fun staleHandoffDragAndUnmeasuredEntranceCannotArmAReader() {
        val intent = ChatScrollIntent()
        val original = FollowHandoff()
        val replacement = FollowHandoff()
        val receipt = object : FollowLayout { override val placementPending = false }
        intent.bindVisit(FollowVisit(0, 0, replacement))
        intent.armReturn(original, receipt, true, false, false)
        intent.armReturn(replacement, receipt, false, false, false)
        intent.armReturn(replacement, receipt, true, true, false)
        intent.armReturn(replacement, receipt, true, false, true)
        intent.detach()
        intent.armReturn(replacement, receipt, true, false, false)
        assertFalse(intent.following.value)
        intent.press()
        intent.resumeFollow()
        intent.armReturn(replacement, receipt, true, false, false)
        assertNull(original.receivedFor(0))
        assertNull(replacement.receivedFor(0))
        assertFalse(intent.returnPending.value)
        val current = FollowVisit(0, 1, replacement)
        intent.bindVisit(current)
        intent.armReturn(replacement, receipt, true, false, false)
        assertSame(receipt, current.receivedLayout)
        assertTrue(intent.finishReturn(current, LandingGate(), FollowLanding.ALIGNED) {
            assertEquals("aligned", it.diagnostic)
        })
    }

    @Test fun idleReleaseCannotResumeAcrossANewGestureRequestTailOrPageActivation() {
        for (race in listOf("down", "request", "tail", "page", "hidden", "drag", "fling", "same")) {
            val intent = ChatScrollIntent()
            intent.press()
            val origin = intent.origin(7L)
            if (race == "down") intent.press()
            if (race == "page") { intent.paused(); intent.resumed(true) }
            assertEquals(race, race == "same", intent.resumeIdleTap(origin, if (race == "request") 8L else 7L,
                "row", if (race == "tail") "notice" else "row", race != "hidden", race == "drag", race == "fling"))
            assertEquals(race == "same", intent.following.value)
        }
    }

    @Test fun staleGestureOrReturnCannotFinishTheNewFollowersAlignment() {
        val intent = ChatScrollIntent()
        val handoff = FollowHandoff()
        val layout = object : FollowLayout { override val placementPending = false }
        intent.paused()
        intent.resumed(true)
        intent.navigate(toBottom = true)
        val current = FollowVisit(1, 1, handoff)
        intent.bindVisit(current)
        intent.armReturn(handoff, layout, align = true, dragging = false, initial = false)
        val gate = LandingGate()
        val seen = mutableListOf<FollowLanding>()
        fun land(owner: FollowVisit) = intent.finishReturn(owner, gate, FollowLanding.ALIGNMENT_SCROLL) {
            assertSame(layout, owner.receivedLayout)
            seen += it
        }
        assertFalse(land(FollowVisit(0, 1, handoff)))
        assertFalse(land(FollowVisit(1, 0, handoff)))
        assertFalse(land(FollowVisit(1, 1, handoff)))
        gate.migrating = true
        assertFalse(land(current))
        gate.migrating = false
        assertTrue(seen.isEmpty())
        assertTrue(intent.returnPending.value)
        assertSame(layout, current.receivedLayout)
        assertTrue(land(current))
        assertFalse(land(current))
        assertEquals(listOf(FollowLanding.ALIGNMENT_SCROLL), seen)
        assertFalse(intent.returnPending.value)
        assertNull(current.receivedLayout)
        assertTrue(intent.following.value)
        intent.navigate(toBottom = false)
        assertFalse(intent.following.value)
        assertFalse(intent.returnPending.value)
        assertEquals(2L, intent.gesture.value)
    }

    @Test fun dragSettlesOnlyOnceAndGeometryAloneNeverTakesFollowOwnership() {
        val intent = ChatScrollIntent()
        var samples = 0
        fun sample(dragged: Boolean, scrolling: Boolean, end: Boolean, resumed: Boolean = true) =
            intent.dragSample(resumed, dragged, scrolling) { samples++; end }
        intent.press()
        assertFalse(sample(false, false, true))
        assertFalse(sample(true, true, true))
        assertFalse(sample(false, true, true))
        assertEquals(0, samples)
        assertTrue(sample(false, false, false))
        assertFalse(sample(false, false, true))
        assertFalse(intent.following.value)
        assertEquals(1, samples)
        assertFalse(sample(true, true, false))
        assertTrue(sample(false, false, true))
        assertTrue(intent.following.value)
        assertFalse(sample(true, true, false))
        assertFalse(sample(false, false, true, resumed = false))
        assertFalse(sample(false, false, true))
        assertFalse(intent.following.value)
        assertEquals(2, samples)
    }

    @Test fun explicitTargetsAndPassiveAnchorsNeverInheritAnEarlierBottomChoice() {
        val intent = ChatScrollIntent()
        intent.beginPlacement(ChatScrollRequest(1, messageId = "message"))
        assertFalse(intent.following.value)
        intent.acceptSend()
        assertTrue(intent.following.value)
        intent.beginPlacement(ChatScrollRequest(2, listKey = "part"))
        assertFalse(intent.following.value)
        intent.beginPlacement(ChatScrollRequest(3))
        assertTrue(intent.following.value)
        intent.restoreAnchor()
        intent.beginPlacement(null)
        assertFalse(intent.following.value)
        intent.resumeFollow()
        assertTrue(intent.following.value)
        intent.detach()
        assertFalse(intent.following.value)
        assertEquals(0L, intent.gesture.value)
        assertEquals(0L, intent.epoch.value)
    }

    @Test fun followVisitRejectsPriorGesturesAndCannotReleaseAnotherEpochsLayout() {
        val gate = FollowResumeGate()
        assertFalse(gate.open(true))
        assertFalse(gate.open(false))
        assertFalse(gate.open(false))
        assertTrue(gate.open(true))
        assertFalse(gate.open(true))
        val handoff = FollowHandoff()
        val first = FollowVisit(1, 10, handoff)
        val next = FollowVisit(2, 10, handoff)
        val layout = object : FollowLayout { override val placementPending = true }
        assertTrue(first.matches(1, 10))
        assertFalse(first.matches(1, 11))
        assertFalse(first.matches(2, 10))
        handoff.install(2, layout)
        assertNull(first.receivedLayout)
        first.finish()
        assertSame(layout, next.receivedLayout)
        assertNull(FollowVisit(2, 11, FollowHandoff()).receivedLayout)
        next.finish()
        assertNull(next.receivedLayout)
    }

    @Test fun workflowRestoreInstallsOnlyOnceAndOnlyTheRowCanConfirmPlacement() {
        val reply = ChatTurnUi.Assistant("r", status = RunStatus.RUNNING, isStreaming = true,
            content = listOf(MessageContentUi.Tool(WorkStepUi("t", "run", "ok"))))
        val control = ReplyPresentationControl(reply.listKey, initiallyLive = true)
        val restore = WorkflowRestore()
        assertFalse(restore.applied)
        val receipt = checkNotNull(restore.install(control, reply, emptyList()))
        val layout = receipt.layout
        assertTrue(restore.applied)
        assertTrue(layout.placementPending)
        assertNull(restore.install(control, reply, emptyList()))
        val writer = checkNotNull(control.workflowScope.reopenedLayout(reply.listKey))
        assertSame(layout, writer)
        val reader: FollowLayouts = control.workflowScope
        val next = checkNotNull(WorkflowRestore().install(control, reply, emptyList()))
        assertNotSame(layout, next.layout)
        assertSame(layout, receipt.layout)
        assertSame(next.layout, reader.reopenedLayout(reply.listKey))
        writer.confirmPlacement()
        assertFalse(layout.placementPending)
        assertTrue(next.layout.placementPending)
        checkNotNull(control.workflowScope.reopenedLayout(reply.listKey)).confirmPlacement()
        assertFalse(next.layout.placementPending)
        assertFalse(control.hasTerminalDrawReceipt(reply))
    }

    @Test fun returnPlanningDoesNotConsumeAnUncommittedCoverOrReplaceTheAppliedBaseline() {
        val tool = MessageContentUi.Tool(WorkStepUi("t", "run", "ok"))
        val initial = ChatTurnUi.Assistant("r", status = RunStatus.RUNNING, isStreaming = true, content = listOf(tool))
        val newer = initial.copy(content = initial.content + MessageContentUi.Text("body", "next"))
        val visit = ReplyRouteVisit(initial)
        val control = ReplyPresentationControl("r", initiallyLive = true)
        fun plan(ready: Boolean = true, bound: Boolean = true, ticket: ReplyReturn? = null) =
            visit.plan(ready, bound, ComposerPhase.RUNNING, newer, control, ticket)
        visit.applied(initial)
        assertNull(plan())
        visit.cover()
        assertNull(plan(ready = false))
        assertNull(checkNotNull(plan(bound = false)).restore)
        assertSame(newer, checkNotNull(plan()).restore)
        assertSame(initial, visit.snapshot)
        val matched = checkNotNull(plan(ticket = ReplyReturn(7, initial)))
        assertTrue(matched.route)
        assertTrue(matched.alignAfterRestore)
        assertSame(initial, matched.restore)
        val committed = checkNotNull(plan())
        assertFalse(committed.alignAfterRestore)
        visit.commit(committed)
        assertSame(newer, visit.snapshot)
        assertNull(plan())
        visit.applied(newer)
        visit.cover()
        assertNull(checkNotNull(plan()).restore)
        assertSame(initial, checkNotNull(plan(ticket = ReplyReturn(8, initial))).restore)
        control.finish()
        assertNull(checkNotNull(plan(ticket = ReplyReturn(9, initial))).restore)
    }

    @Test fun aFailureOnlyRestoresAfterAnAuthorizedActivityStop() {
        val failed = ChatTurnUi.Assistant("r", status = RunStatus.FAILED, isStreaming = false,
            content = listOf(MessageContentUi.Tool(WorkStepUi("t", "run", "failed"))))
        val visit = ReplyRouteVisit(null)
        val control = ReplyPresentationControl("r", initiallyLive = true)
        visit.cover()
        assertNull(visit.plan(true, true, ComposerPhase.IDLE, failed, control, null)?.restore)
        val ticket = ReplyReturn(4, failed)
        assertNull(visit.plan(false, true, ComposerPhase.IDLE, failed, control, ticket))
        assertSame(failed, visit.plan(true, true, ComposerPhase.IDLE, failed, control, ticket)?.restore)
        assertNull(visit.plan(true, true, ComposerPhase.IDLE, failed.copy(stopRequested = true), control, ticket)?.restore)
    }

    @Test fun onlyTheSameCoveredPublicationMayResumeWithoutRestoringReceivedText() {
        val reply = ChatTurnUi.Assistant("r", status = RunStatus.RUNNING, isStreaming = true)
        val visit = ReplyRouteVisit(null)
        visit.applied(reply)
        assertFalse(visit.resumeInPlace(reply, false))
        visit.cover()
        assertTrue(visit.resumeInPlace(reply, false))
        assertFalse(visit.resumeInPlace(reply, true))
        assertFalse(visit.resumeInPlace(reply.copy(), false))
        assertFalse(visit.resumeInPlace(reply.copy(ownerMessageId = "new"), false))
        for (invalid in listOf(reply.copy(status = RunStatus.COMPLETED), reply.copy(stopRequested = true),
            reply.copy(isStreaming = false), reply.copy(workflowPrefixSealed = true), reply.copy(cleanupUnconfirmed = true))) {
            visit.applied(invalid)
            assertFalse(visit.resumeInPlace(invalid, false))
        }
        visit.applied(null)
        assertFalse(visit.resumeInPlace(null, false))
        assertFalse(visit.resumeInPlace(reply, false))
    }

    @Test fun motionCoalescesOnlyMirroredLastTextAndNeverRewindsAnUnpublishedAppend() {
        val id = MessageId("answer")
        val tool = MessageBlock.Tool(ToolInvocation(ToolCallId("t"), "progress", "{}"), "ok")
        val head = MessageHistorySegment(id, Message.ASSISTANT_ROLE, listOf(tool))
        fun live(body: String): Message {
            val text = MessageBlock.Text("last", body)
            return Message(id, ConversationId("chat"), RunId("run"), Message.ASSISTANT_ROLE,
                listOf(tool, text), RunStatus.RUNNING, historySegments = listOf(head, head.copy(blocks = listOf(text))))
        }
        val a = live("a")
        val ab = live("ab")
        assertTrue(historyTailProgress(a, ab))
        assertTrue(historyTailProgress(a.copy(historySegments = emptyList()), ab.copy(historySegments = emptyList())))
        assertFalse(historyTailProgress(ab, live("ac")))
        assertFalse(historyTailProgress(a, a))
        val plain = a.copy(historySegments = emptyList())
        assertFalse(historyTailProgress(plain, plain.copy(blocks = plain.blocks + MessageBlock.Text("new", "added"))))
        assertFalse(historyTailProgress(plain, plain.copy(blocks = listOf(tool, MessageBlock.Text("other", "ab")))))
        assertFalse(historyTailProgress(a, ab.copy(id = MessageId("another"))))
        assertFalse(historyTailProgress(a, ab.copy(historySegments = a.historySegments)))
        assertFalse(historyTailProgress(a, ab.copy(historySegments = ab.historySegments + head)))
        assertFalse(historyTailProgress(a, ab.copy(historySegments = listOf(head.copy(protocolItems = listOf("new")), ab.historySegments.last()))))
        assertFalse(historyTailProgress(a, ab.copy(blocks = listOf(tool.copy(result = "changed"), ab.blocks.last()))))
        assertFalse(historyTailProgress(a, ab.copy(status = RunStatus.STOPPED)))
        assertFalse(historyTailProgress(a, ab.copy(reportedReasoning = listOf(ReportedReasoning("r", "step")))))
        assertFalse(historyTailProgress(a, ab.copy(runId = RunId("other"))))
        assertFalse(historyTailProgress(a, ab.copy(protocolItems = listOf("receipt"))))
    }

    @Test fun onlyAnAlreadyRunningFinalThoughtCanAppendAtTheSameClockAndBoundary() {
        val answer = MessageId("reply")
        val blocks = listOf(MessageBlock.Text("opening", "前面的表格"))
        val step = ReportedReasoning("r", "核对", 5L, 100L, 1)
        val longer = step.copy(text = "核对进度")
        fun packet(vararg thought: ReportedReasoning) = Message(answer, ConversationId("c"), RunId("r"),
            Message.ASSISTANT_ROLE, blocks, RunStatus.RUNNING, historySegments = listOf(
                MessageHistorySegment(answer, Message.ASSISTANT_ROLE, blocks, reportedReasoning = thought.toList())))
        val a = packet(step)
        val b = packet(longer)
        assertTrue(historyTailProgress(a, b))
        assertFalse(historyTailProgress(packet(), a))
        assertFalse(historyTailProgress(a, packet(step, longer.copy(itemId = "new"))))
        assertFalse(historyTailProgress(a, b.copy(blocks = blocks + MessageBlock.Text("new", "text"))))
        for (changed in listOf(longer.copy(itemId = "new"), longer.copy(activeSinceNanos = null),
            longer.copy(activeSinceNanos = 101L), longer.copy(elapsedMillis = 6L), longer.copy(blockOffset = 0),
            longer.copy(text = "修订进度"))) assertFalse(historyTailProgress(a, packet(changed)))
        assertFalse(historyTailProgress(packet(step.copy(blockOffset = 0)), packet(longer.copy(blockOffset = 0))))
        assertFalse(historyTailProgress(packet(step.copy(activeSinceNanos = null)), packet(longer.copy(activeSinceNanos = null))))
        val shown = checkNotNull(ChatTurnMapper.BackgroundTail().project(a))
        val slot = HistoryMotionStream.Reading(shown) { true }
        val stream = HistoryMotionStream("c", 5L) { _, _ -> }
        stream.start(slot)
        assertTrue(stream.offer("c", 5L, shown, a, b))
        assertEquals(step, shown.reportedReasoning.single())
        val mapper = ChatTurnMapper.BackgroundTail()
        val original = checkNotNull(mapper.project(a))
        val next = checkNotNull(mapper.project(b, a, original))
        assertEquals(ChatTurnMapper.BackgroundTail().project(b), next)
        assertSame(original.leadingContent, next.leadingContent)
        assertEquals(step, original.workProcess?.segments?.last()?.reasoning)
        assertNull(continuedThought(a, packet(longer.frozen(500L)), original))
        val changed = packet(longer.copy(text = "不同的后文"))
        assertEquals(ChatTurnMapper.BackgroundTail().project(changed), mapper.project(changed, b, next))
        assertNull(continuedThought(a, b, original.copy(stopRequested = true)))
        assertEquals(longer, slot.latest?.reportedReasoning?.single())
        assertFalse(stream.offer("c", 5L, shown, a, packet(step.copy(text = "核对状态"))))
        assertFalse(stream.offer("c", 5L, shown, a, packet(longer.frozen(500L))))
        val c = packet(longer.copy(text = "核对进度完成"))
        val prior = checkNotNull(slot.latest)
        assertTrue(stream.offer("c", 5L, shown, a, c))
        assertSame(prior.leadingContent, slot.latest?.leadingContent)
        assertEquals(mapper.project(c), slot.latest)
        stream.reset()
        assertNull(slot.latest)
        assertNull(slot.accepted)
        assertTrue(stream.offer("c", 5L, shown, a, b))
        assertEquals(next, slot.latest)
        stream.end(slot)
    }

    @Test fun thoughtProjectionKeepsJoinedCoordinatesAndAllOrderedAliases() {
        val id = MessageId("reply")
        val intro = MessageBlock.Text("a", "start")
        val tool = MessageBlock.Tool(ToolInvocation(ToolCallId("t"), "progress", "{}"), "ok")
        val middle = MessageBlock.Text("b", "middle")
        val first = MessageHistorySegment(id, Message.ASSISTANT_ROLE, listOf(intro, tool))
        fun packet(text: String) = Message(id, ConversationId("c"), RunId("r"), Message.ASSISTANT_ROLE,
            listOf(intro, tool, middle), RunStatus.RUNNING, historySegments = listOf(first,
                MessageHistorySegment(id, Message.ASSISTANT_ROLE, listOf(middle),
                    reportedReasoning = listOf(ReportedReasoning("r", text, 0L, 88L, 1)))))
        val mapper = ChatTurnMapper.BackgroundTail()
        var before = packet("A")
        var prior = checkNotNull(mapper.project(before))
        for (n in 2..12) {
            val next = packet("A".repeat(n))
            val expected = ChatTurnMapper.BackgroundTail().project(next)
            val delta = checkNotNull(continuedThought(before, next, prior))
            assertEquals(expected, delta)
            assertEquals(expected, mapper.project(next, before, prior))
            assertEquals(3, delta.reportedReasoning.last().blockOffset)
            assertSame(prior.content.first(), delta.content.first())
            assertSame(prior.workProcess!!.segments.first(), delta.workProcess!!.segments.first())
            assertEquals(n - 1, prior.reportedReasoning.last().text.length)
            prior = delta
            before = next
        }
    }

    @Test fun historyMotionBindsOneExactTailAndOnlyTheDetachedCursorGetsTheNewVersion() {
        fun packet(body: String) = Message(MessageId("a"), ConversationId("c"), RunId("r"),
            Message.ASSISTANT_ROLE, listOf(MessageBlock.Text("body", body)), RunStatus.RUNNING)
        val a = packet("a")
        val ab = packet("ab")
        val shown = checkNotNull(ChatTurnMapper.BackgroundTail().project(a))
        val events = mutableListOf<Boolean>()
        var moving = true
        val stream = HistoryMotionStream("c", 8L) { _, active -> events.add(active) }
        val first = HistoryMotionStream.Reading(shown) { moving }
        val other = HistoryMotionStream.Reading(shown) { moving }
        assertFalse(stream.offer("c", 8L, shown, a, ab))
        stream.start(first)
        assertFalse(stream.offer("other", 8L, shown, a, ab))
        assertFalse(stream.offer("c", 9L, shown, a, ab))
        assertFalse(stream.offer("c", 8L, shown.copy(), a, ab))
        assertTrue(stream.offer("c", 8L, shown, a, ab))
        assertEquals("a", shown.finalText)
        assertEquals("ab", first.latest?.finalText)
        assertFalse(stream.offer("c", 8L, shown, a, packet("ac")))
        assertTrue(stream.offer("c", 8L, shown, a, packet("abc")))
        assertEquals("abc", first.latest?.finalText)
        stream.end(first)
        assertEquals("abc", first.latest?.finalText)
        stream.start(other)
        assertTrue(stream.offer("c", 8L, shown, a, ab))
        stream.reset()
        assertNull(other.latest)
        stream.end(first)
        moving = false
        assertFalse(stream.offer("c", 8L, shown, a, ab))
        stream.end(other)
        assertEquals(listOf(true, false, true, false), events)
    }

    @Test fun onlyCompleteCurrentArchiveCanOwnTheLiveTailPrefix() {
        val owner = ConversationId("active")
        val run = RunId("current")
        val live = Message(MessageId("answer"), owner, run, Message.ASSISTANT_ROLE, emptyList(), RunStatus.RUNNING)
        val meta = listOf(ChatHistoryIndex.Row(5L, "old", "prior", Message.USER_ROLE, 1L, emptyList(), "k0"),
            ChatHistoryIndex.Row(7L, "input", run.value, Message.USER_ROLE, 1L, emptyList(), "k1"),
            ChatHistoryIndex.Row(9L, "answer", run.value, Message.ASSISTANT_ROLE, 2L, emptyList(), "k2"))
        val window = app.daiyu.android.storage.MessageDisplayWindow(meta.drop(1).map { row ->
            row.seq to app.daiyu.android.storage.MessageDisplayRow(MessageId(row.id), owner, run, row.role,
                emptyList(), if (row.role == Message.USER_ROLE) RunStatus.COMPLETED else RunStatus.RUNNING,
                null, null, emptyList())
        }, deferredRows = 1)
        fun archive(count: Int = 1, preview: Boolean = false, rows: List<ChatHistoryIndex.Row> = meta) =
            IndexedChatHistory.prepare(ChatHistoryIndex(owner, rows), count, {}, load = {
                IndexedChatHistory.Content(emptyList(), emptyList(), emptyMap(), emptyList(), 0L)
            }, previewOnly = preview, detail = { _, _ -> null })
        val user = Message(MessageId("input"), owner, run, Message.USER_ROLE, emptyList(), RunStatus.COMPLETED)
        val stored = listOf(7L to user, 9L to live.copy())
        assertTrue(window.matchesRunningTail(live, stored))
        val misplaced = window.rows.first().second.copy(conversationId = ConversationId("elsewhere"))
        assertFalse(window.copy(rows = listOf(7L to misplaced, window.rows.last())).matchesRunningTail(live))
        assertFalse(window.matchesRunningTail(live, stored.drop(1)))
        assertFalse(window.matchesRunningTail(live, listOf(6L to user, stored.last())))
        assertFalse(window.matchesRunningTail(live, listOf(7L to user.copy(conversationId = ConversationId("old")), stored.last())))
        assertFalse(window.matchesRunningTail(live, listOf(stored.first(), 9L to live.copy(status = RunStatus.COMPLETED))))
        assertFalse(window.matchesRunningTail(live, listOf(stored.first(), 9L to live.copy(id = MessageId("another")))))
        assertFalse(window.matchesRunningTail(live, listOf(stored.first(), 9L to live.copy(runId = RunId("other")))))
        val full = archive()
        assertTrue(full.coversStreamingTail(window, live))
        assertFalse(archive(preview = true).coversStreamingTail(window, live))
        assertFalse(archive(count = 0).coversStreamingTail(window, live))
        assertFalse(full.coversStreamingTail(window.copy(deferredRows = 2), live))
        assertFalse(full.coversStreamingTail(window.copy(rows = window.rows.takeLast(1)), live))
        assertFalse(full.coversStreamingTail(window, live.copy(status = RunStatus.COMPLETED)))
        assertFalse(full.coversStreamingTail(window, live.copy(runId = RunId("another"))))
        assertFalse(full.coversStreamingTail(window, null))
        for (different in listOf(meta[1].copy(id = "x"), meta[1].copy(seq = 6L), meta[1].copy(run = "x"),
            meta[1].copy(role = Message.ASSISTANT_ROLE))) {
            assertFalse(archive(rows = listOf(meta[0], different, meta[2])).coversStreamingTail(window, live))
        }
        assertFalse(archive(rows = listOf(meta[0].copy(run = run.value)) + meta.drop(1)).coversStreamingTail(window, live))
    }

    @Test fun nearPreviewsKeepPhysicalRowsAndRejectStaleOrPartialOwners() {
        val id = ConversationId("archive")
        fun row(n: Int) = ChatHistoryIndex.Row(n.toLong(), "r$n", "run$n", Message.USER_ROLE,
            1L, emptyList(), "k$n", 2L)
        val all = (1..5).map(::row)
        fun page(rows: List<ChatHistoryIndex.Row>) = IndexedChatHistory.prepare(
            ChatHistoryIndex(id, rows), rows.size, {}, load = { r ->
                IndexedChatHistory.Content(emptyList(), emptyList(), emptyMap(), emptyList(), r.seq)
            }, previewOnly = true, detail = { _, _ -> error("stale callback") })
        val recent = page(all.takeLast(2))
        val middle = page(all.subList(1, 3))
        val oldest = page(all.take(1))
        val parts = arrayListOf(recent, middle, oldest)
        fun join(rows: List<ChatHistoryIndex.Row>) = IndexedChatHistory.joinNear(ChatHistoryIndex(id, rows), parts, {}) { _, _ -> null }
        val result = join(all)
        assertTrue(result.preview)
        assertEquals((1L..5L).toList(), all.indices.map { result.content(it)?.bytes })
        assertSame(recent.content(1), result.content(4))
        assertSame(middle.content(0), result.content(1))
        assertTrue(runCatching { join(all.map { it.copy() }) }.isFailure)
        assertTrue(runCatching { join(all.reversed()) }.isFailure)
        parts.removeAt(1)
        assertTrue(runCatching { join(all) }.isFailure)
        assertSame(recent.content(1), result.content(4))
    }

    @Test fun nearOffersStayEagerAtTheTailAndBoundCumulativeWork() {
        var published = 0
        var visits = 0
        var units = 0
        for (n in 4..252 step 4) {
            val due = IndexedChatHistory.offerNear(published, n, n == 252)
            if (n <= 16) assertTrue(due)
            if (due) { published = n; visits++; units += n }
            assertTrue(n - published < 24)
        }
        assertEquals(252, published)
        assertTrue(visits <= 17 && units < 2400)
        assertTrue(IndexedChatHistory.offerNear(144, 145, true))
    }

    private val owner = Message(MessageId("answer"), ConversationId("chat"), RunId("run"),
        Message.ASSISTANT_ROLE, emptyList(), RunStatus.RUNNING)

    @Test fun thousandsOfDeltasRequireOnlyTheInitialHistoryRead() {
        val refresh = StreamingHistoryRefresh()
        assertTrue(refresh.needsRead(owner, true, 1, 1, false))
        repeat(2_000) { index ->
            val updated = owner.copy(blocks = listOf(MessageBlock.Text("body", "answer $index")),
                reportedReasoning = listOf(ReportedReasoning("thought", "thinking $index")))
            assertFalse(refresh.needsRead(updated, true, 1, 1, false))
        }
    }

    @Test fun terminalStopFailureAndLeavingTheLiveOwnerAlwaysReconcile() {
        for (status in RunStatus.entries.filter { it != RunStatus.RUNNING }) {
            val refresh = StreamingHistoryRefresh()
            refresh.needsRead(owner, true, 1, 1, false)
            assertTrue(refresh.needsRead(owner.copy(status = status), true, 1, 1, false))
        }
        val refresh = StreamingHistoryRefresh()
        refresh.needsRead(owner, true, 1, 1, false)
        assertTrue(refresh.needsRead(null, true, 1, 1, false))
        assertTrue(refresh.needsRead(owner, true, 1, 1, false))
    }

    @Test fun failedHistoryReadCanRetryOnTheNextUpdate() {
        val refresh = StreamingHistoryRefresh()
        assertTrue(refresh.needsRead(owner, true, 1, 1, false))
        refresh.invalidate()
        assertTrue(refresh.needsRead(owner, true, 1, 1, false))
        assertFalse(refresh.needsRead(owner, true, 1, 1, false))
    }

    @Test fun missingOwnerAndExplicitTailRefreshNeverSkip() {
        val refresh = StreamingHistoryRefresh()
        refresh.needsRead(owner, true, 1, 1, false)
        repeat(3) { assertTrue(refresh.needsRead(owner, false, 1, 1, false)) }
        assertTrue(refresh.needsRead(owner, true, 1, 1, true))
        assertFalse(refresh.needsRead(owner, true, 1, 1, false))
    }

    @Test fun editorDataAndExactOwnerChangesReconcile() {
        val refresh = StreamingHistoryRefresh()
        refresh.needsRead(owner, true, 1, 1, false)
        assertTrue(refresh.needsRead(owner, true, 2, 1, false))
        assertTrue(refresh.needsRead(owner, true, 2, 2, false))
        assertTrue(refresh.needsRead(owner.copy(runId = RunId("next")), true, 2, 2, false))
        assertTrue(refresh.needsRead(owner.copy(conversationId = ConversationId("other")), true, 2, 2, false))
        assertTrue(refresh.needsRead(owner.copy(id = MessageId("other")), true, 2, 2, false))
    }

    @Test fun supplementalUsersReconcileButAssistantProtocolSnapshotsDoNot() {
        val refresh = StreamingHistoryRefresh()
        refresh.needsRead(owner, true, 1, 1, false)
        val assistant = MessageHistorySegment(owner.id, Message.ASSISTANT_ROLE, emptyList())
        val reasoning = owner.copy(historySegments = listOf(assistant))
        assertFalse(refresh.needsRead(reasoning, true, 1, 1, false))
        val user = MessageHistorySegment(MessageId("supplement"), Message.USER_ROLE,
            listOf(MessageBlock.Text("body", "extra instruction")))
        val appended = owner.copy(historySegments = listOf(assistant, user))
        assertTrue(refresh.needsRead(appended, true, 1, 1, false))
        assertFalse(refresh.needsRead(appended.copy(blocks = listOf(MessageBlock.Text("body", "new text"))), true, 1, 1, false))
        assertTrue(refresh.needsRead(reasoning, true, 1, 1, false))
    }
    @Test fun inFlightReadAcceptsOnlyTheExactLiveRowChanging() {
        val historical = owner.copy(id = MessageId("old"), status = RunStatus.COMPLETED)
        val before = listOf(1L to historical, 2L to owner)
        val active = owner.copy(blocks = listOf(MessageBlock.Text("body", "latest")))
        val after = listOf(1L to historical, 2L to active)
        assertTrue(canOverlayLiveHistory(before, after, active))
        assertFalse(canOverlayLiveHistory(before, after, null))
        assertFalse(canOverlayLiveHistory(before, after + (3L to owner), active))
        assertFalse(canOverlayLiveHistory(before, listOf(1L to historical.copy(error = "changed"), 2L to active), active))
        assertFalse(canOverlayLiveHistory(before, listOf(1L to historical, 3L to active), active))
        assertFalse(canOverlayLiveHistory(before, after.reversed(), active))
        assertFalse(canOverlayLiveHistory(before, listOf(1L to historical, 2L to active.copy(runId = RunId("other"))), active))
    }

    @Test fun idleWindowIsReadOncePerDataOrEditorRevisionAndRetriesAfterFailure() {
        val refresh = StreamingHistoryRefresh()
        assertTrue(refresh.needsRead(null, false, 1, 1, false))
        repeat(10) { assertFalse(refresh.needsRead(null, false, 1, 1, false)) }
        assertTrue(refresh.needsRead(null, true, 2, 1, false))
        assertFalse(refresh.needsRead(null, true, 2, 1, false))
        assertTrue(refresh.needsRead(null, true, 2, 2, false))
        assertTrue(refresh.needsRead(null, true, 2, 2, true))
        refresh.invalidate()
        assertTrue(refresh.needsRead(null, true, 2, 2, false))
    }

}
