package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.domain.ConversationId
import app.daiyu.android.storage.ChatHistoryIndex
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ChatInitialPositionPolicyTest {
    @Test fun firstSwipePairsLateArchiveWithItsImmediatePredecessorAndRebound() {
        val window = app.daiyu.android.diagnostics.SidebarSwipeWindow()
        val base = app.daiyu.android.diagnostics.SidebarSwipeDraw(0L, 29, true, 36, 35, 3589,
            35, -3589, 5262, 7L, true, true, false, 685f, 3589, -301f, 184f, false, false, 0f, 0f, null, null)
        val events = mutableListOf<String>()
        fun feed(draw: app.daiyu.android.diagnostics.SidebarSwipeDraw) {
            window.accept(draw) { reason, a, b -> events.add("$reason:${a.paintY}:${b.paintY}") }
        }
        repeat(160) { feed(base.copy(ns = it * 8_333_333L)) }
        assertTrue(events.isEmpty())
        val splice = base.copy(ns = 1_385_000_000L, prefix = 344, preview = false, total = 351,
            first = 350, tailIndex = 350, paintY = 32f)
        feed(splice)
        repeat(4) { feed(splice.copy(ns = splice.ns + (it + 1) * 8_333_333L, paintY = -301f)) }
        assertEquals(listOf("history:-301.0:32.0", "after:32.0:-301.0", "after:-301.0:-301.0",
            "after:-301.0:-301.0"), events)
        repeat(500) { feed(splice.copy(ns = 1_500_000_000L + it * 40_000_000L)) }
        assertEquals(2, events.count { it.startsWith("gap:") })
        assertFalse(window.open)
    }

    @Test fun firstMeasureStartsAtTailIncludingTrailingNotices() {
        assertEquals(12, initialChatListIndex(ChatScrollRequest(1), -1, 12))
        assertEquals(12, initialChatListIndex(null, -1, 12))
        assertEquals(0, initialChatListIndex(null, -1, -1))
    }

    @Test fun exactNavigationWinsAndMissingExactTargetNeverFallsBackToTail() {
        val exact = ChatScrollRequest(1, messageId = "message", segmentIndex = 3)
        assertEquals(4, initialChatListIndex(exact, 4, 20))
        assertEquals(0, initialChatListIndex(exact, -1, 20))
        assertEquals(0, initialChatListIndex(ChatScrollRequest(2, listKey = "exact"), -1, 20))
        assertEquals(0, initialChatListIndex(ChatScrollRequest(3, followBottom = false), -1, 20))
    }

    @Test fun firstVisitWithoutRequestStillNeedsMeasuredAlignment() {
        assertTrue(initialChatPositionPending(null, null, true))
        assertTrue(initialChatPositionPending(ChatScrollRequest(1), null, true))
        assertTrue(initialChatPositionPending(ChatScrollRequest(2), 1, false))
    }

    @Test fun consumedNavigationAndRestoredHistoryAreNotRepositioned() {
        assertFalse(initialChatPositionPending(ChatScrollRequest(1), 1, false))
        assertFalse(initialChatPositionPending(null, null, false))
        assertFalse(initialChatPositionPending(ChatScrollRequest(2, messageId = "history"), 1, true))
        assertFalse(initialChatPositionPending(ChatScrollRequest(2, listKey = "segment"), 1, true))
        assertFalse(initialChatPositionPending(ChatScrollRequest(2, followBottom = false), 1, true))
    }

    @Test fun emptySnapshotsAndColdContentDoNotConsumeFirstPlacement() {
        var pending = initialChatPositionPending(ChatScrollRequest(1), null, true)
        // No measured tail yet: empty snapshots and in-flight formatting cannot finish it.
        repeat(3) { pending = retainInitialChatPosition(pending, followBottom = true) }
        assertTrue(pending)
        pending = retainInitialChatPosition(pending, followBottom = true, aligned = true)
        assertFalse(pending)
        // Later output or prepending older history must never reopen the first placement.
        assertFalse(retainInitialChatPosition(pending, followBottom = true))
    }

    @Test fun navigationAwayCancelsPendingPlacementWithoutLockingTheReader() {
        assertFalse(retainInitialChatPosition(true, followBottom = false))
        assertFalse(retainInitialChatPosition(false, followBottom = true))
    }

    @Test fun onlyExpansionWaitsForPresentedFrameAndAnEarlierDrawIsNotLost() {
        runBlocking {
            val visit = SidebarHistoryLanding("owner")
            val events = mutableListOf<() -> Unit>()
            val expansion = async(start = CoroutineStart.UNDISPATCHED) { visit.beforeExpansion() }
            visit.onDraw { events += it }
            visit.onDraw { fail("posted twice") }
            assertFalse(expansion.isCompleted)
            events.single().invoke()
            expansion.await()
            val early = SidebarHistoryLanding("another")
            early.onDraw { it() }
            val immediate = async(start = CoroutineStart.UNDISPATCHED) { early.beforeExpansion() }
            assertTrue(immediate.isCompleted)
        }
    }

    @Test fun filledWindowPublishesProgressivePagesOnlyAfterDrawUnlessFullAlreadyWon() {
        for (early in listOf(true, false)) {
            val visit = SidebarHistoryLanding("owner")
            var attached = 0
            val posted = mutableListOf<() -> Unit>()
            visit.measure(false)
            if (early) visit.offer { attached++ }
            visit.onDraw { posted += it }
            assertEquals(0, attached)
            posted.single().invoke()
            if (!early) visit.offer { attached++ }
            visit.measure(true)
            visit.offer { attached++ }
            assertEquals(2, attached)
            visit.finish()
            visit.offer { fail("full history was replaced") }
        }
        val full = SidebarHistoryLanding("owner")
        full.offer { fail("full history was replaced") }
        full.onDraw { resume -> full.finish(); resume() }
    }

    @Test fun measuredGapPublishesPagesInEitherOrderAndNeverAfterTheFullHistory() {
        for (readyFirst in listOf(false, true)) {
            val visit = SidebarHistoryLanding("owner")
            var attached = 0
            visit.measure(false)
            if (readyFirst) visit.offer { attached++ } else visit.measure(true)
            assertEquals(0, attached)
            if (readyFirst) visit.measure(true) else visit.offer { attached++ }
            visit.measure(true)
            visit.offer { attached++ }
            assertEquals(2, attached)
        }
        val filled = SidebarHistoryLanding("owner")
        filled.measure(true)
        filled.measure(false)
        filled.offer { fail("no remaining gap") }
        filled.finish()
        filled.measure(true)
        filled.offer { fail("late preview replaced final rows") }
    }

    @Test fun nearbyRowsAreReadyBeforeOlderReadsAndRetainTheirKeysAndDetailPositions() {
        val index = ChatHistoryIndex(ConversationId("chat"), List(102) {
            ChatHistoryIndex.Row(it + 1L, "$it", "run", "user", 0, emptyList(), "row-$it")
        })
        val loads = mutableListOf<Int>()
        val details = mutableListOf<Int>()
        lateinit var near: IndexedChatHistory
        val full = IndexedChatHistory.prepare(index, 100, {}, load = { row ->
            loads += row.id.toInt()
            IndexedChatHistory.Content(listOf(ChatTurnUi.User(row.id, row.id)), emptyList(),
                mapOf(row.key to row.id), emptyList(), 32)
        }, prepareMarkdown = { PreparedHistoryMarkdown(it.turns) {} }, onPreview = { preview ->
            near = preview
            assertTrue(preview.preview)
            assertEquals(listOf(96, 97, 98, 99), loads)
            assertEquals(4, preview.prefixSize(101L))
            assertEquals("96", preview.copyText("row-96"))
            assertNull(preview.content(4))
            assertEquals(2, preview.target(ChatScrollRequest(1, listKey = "row-98", viewportOffsetPx = 0), 4))
            runBlocking { preview.loadToolDetail(2, "step") }
        }, detail = { position, _ -> details += position; null })
        assertFalse(full.preview)
        assertEquals((0..99).toList(), loads.sorted())
        assertEquals(100, full.prefixSize(101L))
        for (i in 0..3) {
            assertSame(near.content(i), full.content(i + 96))
            assertSame(near.markdown(i), full.markdown(i + 96))
            assertEquals(96 + i, relocatedArchiveIndex(4, 100, i, near.index.rows[i].key, full))
        }
        assertEquals(-1, relocatedArchiveIndex(4, 100, 0, "wrong", full))
        assertEquals(-1, relocatedArchiveIndex(4, 100, 4, "row-100", full))
        runBlocking { full.loadToolDetail(98, "step") }
        assertSame(full, full.visibleSuffix(0))
        val moving = full.visibleSuffix(36)
        assertEquals(64, moving.prefixSize(101L))
        assertEquals(66, moving.index.rows.size)
        assertSame(full.content(98), moving.content(62))
        assertSame(full.markdown(98), moving.markdown(62))
        assertEquals(98, relocatedArchiveIndex(64, 100, 62, moving.index.rows[62].key, full))
        runBlocking { moving.loadToolDetail(62, "step") }
        assertEquals(listOf(98, 98, 98), details)
    }

    @Test fun noDuplicateSmallPreviewAndCancellationStopsBeforeOlderRows() {
        val index = ChatHistoryIndex(ConversationId("chat"), List(10) {
            ChatHistoryIndex.Row(it + 1L, "$it", "run", "user", 0, emptyList(), "row-$it")
        })
        var cancelled = false
        val loaded = mutableListOf<String>()
        fun read(count: Int) = IndexedChatHistory.prepare(index, count, checkActive = {
            if (cancelled) throw java.util.concurrent.CancellationException()
        }, load = { row ->
            loaded += row.id
            IndexedChatHistory.Content(emptyList(), emptyList(), emptyMap(), emptyList(), 0)
        }, onPreview = { cancelled = true }, detail = { _, _ -> null })
        assertFalse(read(4).preview)
        assertFalse(cancelled)
        loaded.clear()
        try { read(9); fail("read continued after cancellation") }
        catch (_: java.util.concurrent.CancellationException) { assertEquals(listOf("5", "6", "7", "8"), loaded) }
    }
}
