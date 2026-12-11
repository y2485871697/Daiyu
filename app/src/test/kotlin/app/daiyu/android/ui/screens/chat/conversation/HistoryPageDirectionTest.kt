package app.daiyu.android.ui.screens.chat.conversation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HistoryPageDirectionTest {
    @Test fun latestMessageDoesNotTriggerAnOlderReadWhileScrollingForward() {
        assertNull(historyPageDirection(first = 3, fromEnd = 0, forward = true, hasNewer = false))
        assertEquals(false, historyPageDirection(first = 3, fromEnd = 0, forward = false, hasNewer = false))
    }

    @Test fun simultaneousLookaheadUsesDirectionRatherThanNearestEdge() {
        assertEquals(true, historyPageDirection(first = 0, fromEnd = 28, forward = true, hasNewer = true))
        assertEquals(false, historyPageDirection(first = 28, fromEnd = 0, forward = false, hasNewer = true))
    }

    @Test fun preloadsBeforeTheFormerThirtySixRowBoundary() {
        assertEquals(true, historyPageDirection(first = 120, fromEnd = 63, forward = true, hasNewer = true))
        assertEquals(false, historyPageDirection(first = 63, fromEnd = 120, forward = false, hasNewer = true))
    }

    @Test fun leavingLookaheadWithdrawsDemandEvenNearTheOtherEdge() {
        assertNull(historyPageDirection(first = 0, fromEnd = 64, forward = true, hasNewer = true))
        assertNull(historyPageDirection(first = 64, fromEnd = 0, forward = false, hasNewer = true))
    }
}
