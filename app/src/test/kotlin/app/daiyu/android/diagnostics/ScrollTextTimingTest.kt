package app.daiyu.android.diagnostics

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ScrollTextTimingTest {
    @Test fun clipsTimedWorkToFrameAndReportsLostPrefix() {
        val times = ScrollTextTiming()
        times.add(ScrollTextTiming.Part.CANDIDATE, 10, 30)
        times.add(ScrollTextTiming.Part.MEASURE, 32, 50)
        assertArrayEquals(longArrayOf(0, 10, 0, 8, 0, 0), times.sample(20, 40).totals)
        repeat(520) { times.add(ScrollTextTiming.Part.MEASURE, 100L + it, 101L + it) }
        assertArrayEquals(longArrayOf(0, 0, 0, 0, 0, 1), times.sample(20, 40).totals)
    }

    @Test fun longestMeasureKeepsWholeCallCpuAndSignedStartOffset() {
        val t = ScrollTextTiming()
        val ms = 1_000_000L
        val ink = ScrollTextTiming.MeasurePath.INK_ONLY
        val clearance = ScrollTextTiming.MeasurePath.CLEARANCE
        t.add(ScrollTextTiming.Part.MEASURE, 10 * ms, 30 * ms, ink, 2 * ms)
        t.add(ScrollTextTiming.Part.MEASURE, 32 * ms, 38 * ms, clearance, 5 * ms)
        val both = t.sample(20 * ms, 40 * ms)
        assertEquals(16 * ms, both.totals[ScrollTextTiming.Part.MEASURE.ordinal])
        assertEquals(ScrollTextTiming.Measure(ink, -10 * ms, 20 * ms, 2 * ms), both.longestMeasure)
        assertEquals(ScrollTextTiming.Measure(clearance, 7 * ms, 6 * ms, 5 * ms), t.sample(25 * ms, 39 * ms).longestMeasure)
        assertNull(t.sample(29 * ms, 34 * ms).longestMeasure)
    }

    @Test fun overwrittenMeasureIsNotResurrectedByUnrelatedWork() {
        val t = ScrollTextTiming()
        val ms = 1_000_000L
        t.add(ScrollTextTiming.Part.MEASURE, 0, 8 * ms, ScrollTextTiming.MeasurePath.INK_ONLY, ms)
        repeat(512) { t.add(ScrollTextTiming.Part.CANDIDATE, (10 + it) * ms, (11 + it) * ms) }
        val window = t.sample(0, 23 * ms)
        assertEquals(1L, window.totals.last())
        assertNull(window.longestMeasure)
    }
}
