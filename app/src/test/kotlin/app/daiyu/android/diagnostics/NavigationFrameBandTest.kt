package app.daiyu.android.diagnostics

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NavigationFrameBandTest {
    @Test fun longFramesCrossingUpAreNotLostOrCountedAsDrag() {
        fun band(start: Long, duration: Long) = NavigationFrameBand.of(start, duration, 500L, 1000L, 2000L)
        assertEquals(NavigationFrameBand.OUTSIDE, band(499, 400))
        assertEquals(NavigationFrameBand.DRAG, band(500, 499))
        assertEquals(NavigationFrameBand.ACTION, band(500, 500))
        assertEquals(NavigationFrameBand.ACTION, band(400, 750))
        assertEquals(NavigationFrameBand.ACTION, band(950, 300))
        assertEquals(NavigationFrameBand.ACTION, band(1000, 1))
        assertEquals(NavigationFrameBand.ACTION, band(1999, 50))
        assertEquals(NavigationFrameBand.OUTSIDE, band(2000, 1))
        assertEquals(NavigationFrameBand.OUTSIDE, band(-1, 2000))
        assertEquals(NavigationFrameBand.OUTSIDE, band(1100, -1))
    }

    @Test fun entryHasNoDragAndIncludesStraddlingFrames() {
        fun band(duration: Long) = NavigationFrameBand.of(120, duration, 500, 500, 1500)
        assertEquals(NavigationFrameBand.OUTSIDE, band(379))
        assertEquals(NavigationFrameBand.ACTION, band(380))
        assertEquals(NavigationFrameBand.ACTION, band(Long.MAX_VALUE))
    }

    @Test fun uiClockUsesOnlyThePairedFrameAndRejectsUnusableMetrics() {
        val ui = checkNotNull(FrameUiRange.fromMetrics(1000, 200, 80, 0, 20, 30, 25))
        assertEquals(1000L, ui.intended)
        assertEquals(1080L, ui.input)
        assertEquals(1155L, ui.drawEnd)
        assertNull(FrameUiRange.fromMetrics(1000, 200, 80, 0, -1, 30, 25))
        assertNull(FrameUiRange.fromMetrics(1000, 100, 80, 0, 20, 0, 1))
        assertNull(FrameUiRange.fromMetrics(1000, 100, 80, 0, 0, 0, 0))
        assertNull(FrameUiRange.fromMetrics(Long.MAX_VALUE - 1, 2, 0, 1, 0, 0, 0))
    }

    @Test fun workIsClippedWithoutCountingCrossBoundaryStartsTwice() {
        val work = FrameWorkHistory(kinds = 2, capacity = 4)
        work.add(0, 90, 120)
        work.add(1, 100, 130)
        work.add(0, 120, 160)
        assertArrayEquals(longArrayOf(0, 20, 1, 20), checkNotNull(work.sample(100, 120)))
        assertArrayEquals(longArrayOf(1, 20, 0, 10), checkNotNull(work.sample(120, 140)))
        assertArrayEquals(longArrayOf(0, 0, 0, 0), checkNotNull(work.sample(120, 120)))
    }

    @Test fun omittedNestedWorkCannotBeReportedAsZero() {
        val work = FrameWorkHistory(kinds = 1, capacity = 2)
        work.add(0, 120, 129)
        work.add(0, 150, 161)
        work.add(0, 170, 195)
        assertArrayEquals(longArrayOf(1, 9), checkNotNull(work.sample(110, 130)))
        work.add(0, 100, 200)
        assertEquals(2, work.count)
        assertEquals(2L, work.skipped)
        assertNull(work.sample(110, 130))
        assertNull(work.sample(195, 210))
        assertArrayEquals(longArrayOf(0, 0), checkNotNull(work.sample(90, 100)))
    }
}
