package app.daiyu.android.diagnostics

import org.junit.Assert.assertEquals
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
}
