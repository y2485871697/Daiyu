package app.daiyu.android.diagnostics

import app.daiyu.android.ui.screens.chat.conversation.clearedTablePrefix
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ScrollTextTimingTest {
    @Test fun tableReentryRequiresAnOmittedPassAndMeasuredFirstLayoutIsIndependent() {
        val visits = ScrollTextTiming.RowVisits(3)
        val clock = ScrollTextTiming.RowClock()
        val times = ScrollTextTiming().also { it.rowClock = clock }
        ScrollTextTiming.beginReplay(times)
        try {
            fun leaf() = times.add(ScrollTextTiming.Part.MEASURE, 10L, 16L,
                ScrollTextTiming.MeasurePath.CLEARANCE, inputChange = ScrollTextTiming.InputChange.FIRST_LAYOUT)
            visits.next()
            clock.begin(visits.admit(0)); leaf(); clock.end(11)
            clock.begin(visits.admit(2)); clock.end(13)
            visits.next()
            clock.begin(visits.admit(2)); clock.end(17)
            visits.next()
            clock.begin(visits.admit(0)); leaf(); leaf(); clock.end(24)
            clock.begin(visits.admit(1)); clock.end(19)
            leaf() // Not a table row.
            assertArrayEquals(longArrayOf(3, 43, 1, 6, 1, 17, 0, 0, 1, 24, 2, 12), clock.snapshot())
            visits.next(); visits.next()
            clock.begin(visits.admit(0)); clock.end(10)
            assertArrayEquals(longArrayOf(2, 34, 2, 12), clock.snapshot().copyOfRange(8, 12))
            visits.reset(); visits.next()
            assertEquals(ScrollTextTiming.Admission.INITIAL, visits.admit(0))
        } finally { ScrollTextTiming.endReplay(times) }
    }

    @Test fun guardedPrefixKeepsOriginalCutsAndPinnedLastRow() {
        val edges = intArrayOf(0, 30, 89, 112, 195)
        for (pin in listOf(false, true)) for (height in listOf(0, 210)) {
            for (top in listOf(Float.NaN, Float.NEGATIVE_INFINITY, 0f, -999f) +
                edges.flatMap { edge -> listOf(-.25f, 0f, .25f).map { it - 19f - edge } }) {
                for (safeBottom in listOf(-1, 30, 89, 195)) {
                    var calls = 0
                    val first = clearedTablePrefix(edges, top, height, 19, pin) { calls++; it <= safeBottom }
                    fun keep(i: Int): Boolean {
                        val y = top + edges[i]
                        val h = edges[i + 1] - edges[i]
                        return pin && i == edges.lastIndex - 1 || height <= 0 || !y.isFinite() ||
                            y + h > -19f || edges[i + 1] > safeBottom
                    }
                    val all = (0 until edges.lastIndex).filter(::keep)
                    assertEquals(all, (first until edges.lastIndex).filter(::keep))
                    assertEquals(true, calls <= 1)
                }
            }
        }
        assertEquals(3, clearedTablePrefix(edges, -999f, 210, 19, true) { it == 112 })
        assertEquals(0, clearedTablePrefix(edges, -999f, 210, 19, false) { it < 195 })
    }

    @Test fun initialLayoutsSplitByPhysicalBandWithoutCountingRemounts() {
        val clock = ScrollTextTiming.RowClock()
        val areas = listOf(-30f, -29.5f, -10f, -9.5f, 99.5f, 100f, 119.5f, 120f, Float.NaN)
        for (y in areas) {
            clock.begin(ScrollTextTiming.Admission.INITIAL, ScrollTextTiming.rowBand(y, 10, 100, 20))
            clock.first(3L); clock.end(7L)
        }
        clock.begin(ScrollTextTiming.Admission.RETURNED, ScrollTextTiming.RowBand.VISIBLE)
        clock.first(100L); clock.end(101L)
        assertArrayEquals(longArrayOf(2, 6, 4, 12, 1, 3, 1, 3, 1, 3), clock.initialBands())
        assertArrayEquals(longArrayOf(9, 63, 9, 27), clock.snapshot().copyOfRange(0, 4))
    }

    @Test fun detachedSuffixNeverCountsAsNativeRowOrPaint() {
        val clock = ScrollTextTiming.RowClock()
        for (kind in ScrollTextTiming.Admission.entries) {
            clock.begin(kind, ScrollTextTiming.RowBand.BELOW)
            clock.first(4L); clock.end(5L)
        }
        clock.begin(ScrollTextTiming.Admission.CONTINUED, ScrollTextTiming.RowBand.VISIBLE)
        clock.end(6L)
        val native = clock.snapshot()
        val before = clock.belowWindow()
        clock.detachedSuffix(5); clock.detachedSuffix(3)
        assertArrayEquals(longArrayOf(1, 0, 0), before)
        assertArrayEquals(longArrayOf(1, 2, 8), clock.belowWindow())
        assertArrayEquals(native, clock.snapshot())
    }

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

    @Test fun longestMeasureAssociatesTextShapeWithTheSelectedCall() {
        val timing = ScrollTextTiming()
        val ms = 1_000_000L
        val path = ScrollTextTiming.MeasurePath.CLEARANCE
        val first = ScrollTextTiming.InputChange.FIRST_LAYOUT
        val same = ScrollTextTiming.InputChange.SAME_TEXT
        timing.add(ScrollTextTiming.Part.MEASURE, 0, 12 * ms, path, 9 * ms, first, 1024, 982)
        timing.add(ScrollTextTiming.Part.MEASURE, 12 * ms, 18 * ms, path, 3 * ms, same, 240, 980)
        assertEquals(ScrollTextTiming.Measure(path, 0, 12 * ms, 9 * ms, first, 1024, 982),
            timing.sample(0, 18 * ms).longestMeasure)
        assertEquals(ScrollTextTiming.Measure(path, 0, 6 * ms, 3 * ms, same, 240, 980),
            timing.sample(12 * ms, 18 * ms).longestMeasure)
        assertNull(timing.sample(12 * ms, 18 * ms).measureCounts)
        assertArrayEquals(intArrayOf(0, 0, 1), timing.sample(12 * ms, 18 * ms, countMeasureInputs = true).measureCounts)
        assertArrayEquals(intArrayOf(1, 0, 1), timing.sample(11 * ms, 18 * ms, countMeasureInputs = true).measureCounts)
    }

    @Test fun inputCostIsClippedToFrameAndNotConfusedWithCallCounts() {
        val t = ScrollTextTiming()
        t.add(ScrollTextTiming.Part.MEASURE, 0, 100, inputChange = ScrollTextTiming.InputChange.FIRST_LAYOUT)
        t.add(ScrollTextTiming.Part.MEASURE, 100, 110, inputChange = ScrollTextTiming.InputChange.CHANGED_TEXT)
        t.add(ScrollTextTiming.Part.WORD_WRAP, 110, 120)
        t.add(ScrollTextTiming.Part.MEASURE, 120, 123, inputChange = ScrollTextTiming.InputChange.SAME_TEXT)
        t.add(ScrollTextTiming.Part.MEASURE, 123, 128, inputChange = ScrollTextTiming.InputChange.SAME_TEXT)
        assertNull(t.sample(30, 125).measureNsByInput)
        val frame = t.sample(30, 125, countMeasureInputs = true)
        assertArrayEquals(intArrayOf(1, 1, 2), frame.measureCounts)
        assertArrayEquals(longArrayOf(70, 10, 5), frame.measureNsByInput)
        assertEquals(frame.totals[ScrollTextTiming.Part.MEASURE.ordinal], checkNotNull(frame.measureNsByInput).sum())
    }

    @Test fun groupsChangedMeasurementsByLeafOnlyInRequestedProbe() {
        val t = ScrollTextTiming()
        val changed = ScrollTextTiming.InputChange.CHANGED_TEXT
        val same = ScrollTextTiming.InputChange.SAME_TEXT
        val path = ScrollTextTiming.MeasurePath.CLEARANCE
        t.add(ScrollTextTiming.Part.MEASURE, 10, 20, path, inputChange = changed, leafOffset = 480)
        t.add(ScrollTextTiming.Part.MEASURE, 20, 30, path, inputChange = changed, leafOffset = 480)
        t.add(ScrollTextTiming.Part.MEASURE, 30, 40, path, inputChange = same, leafOffset = 90)
        t.add(ScrollTextTiming.Part.MEASURE, 40, 50, path, inputChange = changed, leafOffset = 720)
        assertNull(t.sample(0, 60).changedMeasureOffsets)
        assertEquals(mapOf(480 to 2, 720 to 1), t.sample(0, 60, countMeasureInputs = true).changedMeasureOffsets)
        assertEquals(mapOf(480 to 1), t.sample(20, 40, countMeasureInputs = true).changedMeasureOffsets)
    }

    @Test fun largestFirstGroupSeparatesBodiesAndExcludesOtherFrameWork() {
        val t = ScrollTextTiming()
        val first = ScrollTextTiming.InputChange.FIRST_LAYOUT
        val earlier = ScrollTextTiming.Origin(ScrollTextTiming.RowKind.EARLIER, 10, 105)
        val sibling = ScrollTextTiming.Origin(ScrollTextTiming.RowKind.EARLIER, 10, 105)
        val tail = ScrollTextTiming.Origin(ScrollTextTiming.RowKind.TAIL, 5, 15)
        fun add(at: Long, source: ScrollTextTiming.Origin, change: ScrollTextTiming.InputChange = first,
            path: ScrollTextTiming.MeasurePath = ScrollTextTiming.MeasurePath.INK_ONLY) =
            t.add(ScrollTextTiming.Part.MEASURE, at, at + 2, path, inputChange = change, origin = source)
        repeat(5) { add(90L + 2 * it, tail) }
        add(106, earlier); add(108, sibling); add(110, earlier); add(112, sibling)
        add(114, earlier, path = ScrollTextTiming.MeasurePath.CLEARANCE)
        add(116, earlier, ScrollTextTiming.InputChange.SAME_TEXT)
        add(118, tail, ScrollTextTiming.InputChange.CHANGED_TEXT)
        add(120, tail)
        assertNull(t.sample(100, 120).firstGroup)
        assertEquals(ScrollTextTiming.FirstGroup(ScrollTextTiming.RowKind.EARLIER, -90L, 5L, 2, 1, 0, 1),
            t.sample(100, 120, true).firstGroup)
        assertNull(t.sample(116, 120, true).firstGroup)
        assertEquals(ScrollTextTiming.FirstGroup(ScrollTextTiming.RowKind.TAIL, -115L, -105L, 1, 0, 0, 0),
            t.sample(120, 122, true).firstGroup)
        repeat(512) { t.add(ScrollTextTiming.Part.MEASURE, 122L + it, 123L + it,
            ScrollTextTiming.MeasurePath.CLEARANCE, inputChange = first) }
        assertNull(t.sample(100, 650, true).firstGroup)
    }

    @Test fun drawCostsAreInclusiveClippedAndSeparateFromLayoutHistory() {
        val t = ScrollTextTiming()
        val kinds = ScrollDrawTiming.Kind.entries
        t.add(ScrollTextTiming.Part.MEASURE, 10, 12)
        t.draws.add(kinds[3], 2, 10)
        t.draws.add(kinds[0], 8, 15)
        t.draws.add(kinds[1], 15, 21)
        t.draws.add(kinds[2], 4, 22)
        t.draws.add(kinds[3], 24, 28)
        assertArrayEquals(longArrayOf(1, 5, 1, 5, 1, 10, 0, 0, 0), t.sample(10, 20).drawStats)
        assertNull(t.sample(28, 50).drawStats)
        repeat(1024) { t.draws.add(kinds[0], 100L + it, 101L + it) }
        val lost = t.sample(10, 20)
        assertEquals(1L, lost.drawStats!!.last())
        assertEquals(2L, lost.totals[ScrollTextTiming.Part.MEASURE.ordinal])
        assertEquals(0L, lost.totals.last())
        assertNull(t.sample(28, 100).drawStats)
    }

    @Test fun workflowCardCostsUseTheFullListBoundsAndKeepInkTotalsSeparate() {
        val timing = ScrollTextTiming()
        assertNull(ScrollDrawTiming.cardKind(Float.NaN, 10f, 200))
        assertNull(ScrollDrawTiming.cardKind(50f, 10f, 0))
        assertEquals(ScrollDrawTiming.Kind.CARD_OUTSIDE, ScrollDrawTiming.cardKind(-10f, 10f, 200))
        assertEquals(ScrollDrawTiming.Kind.CARD_OUTSIDE, ScrollDrawTiming.cardKind(200f, 10f, 200))
        assertEquals(ScrollDrawTiming.Kind.CARD_INSIDE, ScrollDrawTiming.cardKind(-9.9f, 10f, 200))
        assertEquals(ScrollDrawTiming.Kind.CARD_INSIDE, ScrollDrawTiming.cardKind(199.9f, 10f, 200))
        timing.draws.add(ScrollDrawTiming.Kind.WORKFLOW_INK, 9, 11)
        timing.draws.add(ScrollDrawTiming.Kind.CARD_INSIDE, 7, 12)
        timing.draws.add(ScrollDrawTiming.Kind.CARD_OUTSIDE, 13, 26)
        val sample = timing.sample(10, 20)
        assertArrayEquals(longArrayOf(1, 2, 1, 7, 0), sample.cardDrawStats)
        assertArrayEquals(longArrayOf(0, 0, 0, 0, 1, 1, 0, 0, 0), sample.drawStats)
    }

    @Test fun reconnectPhasesClipIndependentlyWithoutInflatingDrawCosts() {
        val t = ScrollTextTiming()
        t.draws.add(ScrollDrawTiming.Kind.PLAIN_COMPOSE, 6, 11)
        t.draws.add(ScrollDrawTiming.Kind.WORKFLOW_COMPOSE, 12, 14)
        t.draws.add(ScrollDrawTiming.Kind.WORKFLOW_COMPOSE, 14, 17)
        t.draws.add(ScrollDrawTiming.Kind.RECONNECT_COMPOSE, 11, 18)
        t.draws.add(ScrollDrawTiming.Kind.RECONNECT_MEASURE, 18, 21)
        t.draws.add(ScrollDrawTiming.Kind.RECONNECT_PLACE, 21, 28)
        val sample = t.sample(10, 24)
        assertArrayEquals(longArrayOf(1, 1, 1, 7, 1, 3, 1, 3, 2, 5, 0), sample.rowPhaseStats)
        assertNull(sample.drawStats)
        assertNull(sample.cardDrawStats)
        assertNull(t.sample(28, 50).rowPhaseStats)
        repeat(1024) { t.draws.add(ScrollDrawTiming.Kind.GEOMETRY, 30L + it, 31L + it) }
        assertEquals(1L, t.sample(10, 24).rowPhaseStats!!.last())
    }

    @Test fun uiRowsExcludeAdjacentDispatchesAndClipNestedWorkflow() {
        val t = ScrollTextTiming()
        val k = ScrollDrawTiming.Kind.WORKFLOW_COMPOSE
        t.draws.add(k, 10, 15)
        t.draws.add(k, 14, 18)
        t.draws.add(ScrollDrawTiming.Kind.PLAIN_COMPOSE, 12, 21)
        t.draws.add(k, 19, 23)
        t.draws.add(k, 20, 25)
        // Input through draw is [15, 20); no neighboring frame's call counts.
        val sample = t.sample(10, 30, true, longArrayOf(5, 1, 2, 1, 1))
        assertArrayEquals(longArrayOf(1, 9, 0, 0, 0, 0, 0, 0, 4, 18, 0), sample.rowPhaseStats)
        assertArrayEquals(longArrayOf(1, 5, 0, 0, 0, 0, 0, 0, 2, 4, 0), sample.uiRowPhaseStats)
        assertArrayEquals(LongArray(11), t.sample(10, 30, true, longArrayOf(15, 0, 1, 1, 1)).uiRowPhaseStats)
        assertNull(t.sample(10, 30, true, longArrayOf(5, -1, 1, 1, 1)).uiRowPhaseStats)
        assertNull(t.sample(10, 30, true, longArrayOf(5, 10, 10, 1, 1)).uiRowPhaseStats)
        assertNull(t.sample(10, 30).uiRowPhaseStats)
        repeat(1024) { t.draws.add(ScrollDrawTiming.Kind.GEOMETRY, 31L + it, 32L + it) }
        assertEquals(1L, t.sample(10, 30, true, longArrayOf(5, 1, 2, 1, 1)).uiRowPhaseStats!!.last())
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
