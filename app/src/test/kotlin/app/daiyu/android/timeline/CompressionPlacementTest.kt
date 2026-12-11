package app.daiyu.android.timeline

import org.junit.Assert.*
import org.junit.Test

class CompressionPlacementTest {
    private val anchor = TimelineAnchor("conversation", "run", "message", 1)
    private fun activity(id: String = "one", at: TimelineAnchor? = anchor) =
        CompressionActivity(id, "conversation", 4, null, anchor = at)
    @Test fun runningStaysAtItsFrozenBoundaryRatherThanFollowingNewMessages() {
        val live = activity()
        val projection = compressionActivitiesByAnchor(listOf(live), emptyList())
        assertEquals(listOf(live), projection[anchor.listKey])
        assertNull(projection[null])
        assertNull(projection[anchor.copy(segment = 2).listKey])
        assertEquals(projection, compressionActivitiesByAnchor(listOf(live), emptyList()))
    }
    @Test fun waitingUpdatesInPlaceEvenWhenExecutionResolvesADifferentBoundary() {
        val actualBoundary = anchor.copy(segment = 2)
        for (initialPlacement in listOf(anchor, null)) {
            val waiting = activity(at = initialPlacement).copy(waiting = true)
            // Construct a new activity like the runner, with the real execution boundary.
            val running = activity(at = actualBoundary)
            val visible = running.withRetainedProgressPlacement(waiting)
            assertFalse(visible.waiting)
            assertTrue(visible.running)
            assertEquals(waiting.id, visible.id)
            assertEquals(initialPlacement, visible.anchor)
            assertEquals(actualBoundary, running.anchor)
            assertEquals(listOf(visible), compressionActivitiesByAnchor(listOf(visible), emptyList())[initialPlacement?.listKey])
            val receipt = ChatTimelineEntry.Compression(running.id, actualBoundary, 1, "summary", null, 4, null, null)
            assertTrue(compressionActivitiesByAnchor(listOf(visible), listOf(receipt)).isEmpty())
            assertEquals(actualBoundary, receipt.anchor)
        }
    }

    @Test fun anUnrelatedOrFinishedNoticeDoesNotOwnTheNewPlacement() {
        val running = activity()
        val old = activity(at = null)
        for (unrelated in listOf(null, old.copy(id = "other"), old.copy(conversationId = "other"),
            old.copy(runId = "other"), old.copy(taskId = "other"), old.copy(running = false))) {
            assertSame(running, running.withRetainedProgressPlacement(unrelated))
        }
    }

    @Test fun acceptedNoticeReplacesTheSameActivityWithoutDuplicateSpinner() {
        val live = activity()
        val completed = ChatTimelineEntry.Compression(live.id, anchor, 1, "summary", null, 4, null, null)
        assertTrue(compressionActivitiesByAnchor(listOf(live), listOf(completed)).isEmpty())
        assertEquals(anchor, ChatTimelineStore.decode(completed.id, completed.created,
            ChatTimelineStore.encode(completed)).anchor)
    }
    @Test fun differentCompactionsAndExactSegmentsRemainIndependent() {
        val first = activity(); val second = activity("two", anchor.copy(segment = 2))
        val projection = compressionActivitiesByAnchor(listOf(first, first, second), emptyList())
        assertEquals(listOf(first), projection[anchor.listKey])
        assertEquals(listOf(second), projection[second.anchor!!.listKey])
        assertEquals(listOf(anchor.listKey, second.anchor.listKey), projection.keys.toList())
    }
    @Test fun absentAnchorAloneUsesTailFallbackButUnloadedAnchorDoesNot() {
        val anchored = activity(); val legacy = activity("legacy", null)
        val projection = compressionActivitiesByAnchor(listOf(anchored, legacy), emptyList())
        assertEquals(listOf(legacy), projection[null])
        assertEquals(listOf(anchored), projection[anchor.listKey])
    }
    @Test fun stoppedActivitiesAreHiddenAndUnrelatedEventsDoNotHideRunningCompression() {
        val live = activity()
        val reconnect = ChatTimelineEntry.Reconnect(live.id, anchor, 0, "running", 0, "NETWORK", 0, "main")
        assertEquals(listOf(live), compressionActivitiesByAnchor(listOf(live, activity("stopped").copy(running = false)),
            listOf(reconnect))[anchor.listKey])
    }
}
