package app.daiyu.android.diagnostics

import app.daiyu.android.ui.screens.chat.conversation.keepWaitingChatLayer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NavigationFrameBandTest {
    @Test fun retainedVisitAndBandAreNotEvidenceOfAnUnchangedBindingOrSkippedRow() {
        val p = ReplayFrameProbe
        assertEquals(ReplayFrameProbe.Work.VISIT_OTHER, p.binding(false, true))
        assertEquals(ReplayFrameProbe.Work.CONTENT_REBOUND, p.binding(true, false))
        assertEquals(ReplayFrameProbe.Work.CONTENT_KEPT, p.binding(true, true))
        assertEquals(ReplayFrameProbe.Work.BAND_ADDED, p.band(false, false))
        assertEquals(ReplayFrameProbe.Work.BAND_EDITED, p.band(false, true))
        assertEquals(ReplayFrameProbe.Work.BAND_KEPT, p.band(true, true))
        assertEquals(137, 111 + ReplayFrameProbe.Event.SLOT_EXECUTED.ordinal)
        assertEquals(3, ReplayFrameProbe.Work.BAND_UNSEEN.ordinal - ReplayFrameProbe.Work.BAND_KEPT.ordinal)
        assertTrue(49 + ReplayFrameProbe.Work.entries.lastIndex <= Byte.MAX_VALUE)
        assertTrue(ReplayFrameProbe.Source.entries.size <= 32)
    }

    @Test fun reboundUsesActualBoundPairAndFirstExactReadInHalfOpenUiSlice() {
        val p = ReplayFrameProbe
        assertEquals(108, 49 + ReplayFrameProbe.Work.CONTENT_REBOUND.ordinal)
        val trail = ReplayRebindTrail(Thread.currentThread())
        // Fail if any payload is read through value equality, hashing or printing.
        class Opaque {
            override fun equals(other: Any?): Boolean = error("value comparison")
            override fun hashCode(): Int = error("hash")
            override fun toString(): String = error("string")
        }
        val hold = Array(13) { Opaque() }
        val visit = hold[0]
        val a = hold[1]; val skipped = hold[2]; val b = hold[3]; val c = hold[4]
        trail.created(a, false, hold[5], hold[6], hold[7], hold[8])
        trail.created(skipped, true, hold[9], hold[10], hold[7], hold[11])
        trail.publish(5, visit, null, a, p.binding(false, false))
        trail.publish(6, visit, a, a, p.binding(true, true))
        trail.created(b, true, hold[9], hold[10], hold[7], hold[11])
        trail.publish(10, visit, a, b, p.binding(true, false))
        trail.read(11, hold[12], b, true, true)
        trail.read(12, visit, b, true, false)
        trail.read(13, visit, b, true, true)
        trail.created(c, true, hold[9], hold[10], hold[7], hold[11])
        trail.publish(20, visit, b, c, p.binding(true, false))
        trail.read(30, visit, c, true, true)
        fun slice(from: Long, until: Long, n: Int) = StringBuilder().also { trail.appendTo(it, from, until, n) }.toString()
        assertEquals("", slice(1, 10, 0))
        val changed = 4 + 16 + 32 + 64 + 128
        assertEquals(" rb0=$changed", slice(10, 12, 1))
        assertEquals(" rb0=${changed + 256 + 512}", slice(10, 20, 1))
        val continuous = 1 + 2 + 4 + 8 + 16
        assertEquals(" rb0=$continuous", slice(20, 30, 1))
        assertEquals(" rb0=${changed + 256 + 512} rb1=${continuous + 256 + 512 + 1024}", slice(10, 31, 2))
        java.lang.ref.Reference.reachabilityFence(hold)
    }

    @Test fun selectedRendererKeysDistinguishNullEvictionAndCreationInAnotherSlice() {
        class Opaque {
            override fun equals(other: Any?): Boolean = error("key equality")
            override fun hashCode(): Int = error("key hash")
            override fun toString(): String = error("key text")
        }
        val h = Array(14) { Opaque() }
        val trail = ReplayRebindTrail(Thread.currentThread())
        val before = ReplayRebindTrail.Inputs(h[5], h[6], null, h[7], null, h[8], h[9], h[10], h[11], false, 7L, false)
        val after = ReplayRebindTrail.Inputs(h[5], h[7], h[8], h[7], null, null, h[9], h[10], h[12], true, 8L, true)
        val v = h[0]; val a = h[1]; val unused = h[2]; val b = h[3]; val c = h[4]
        val work = ReplayFrameProbe.Work.CONTENT_REBOUND
        trail.created(a, false, v, v, h[9], h[10], before, 1L)
        trail.created(unused, true, v, v, h[13], h[10], after, 5L)
        trail.created(b, true, v, v, h[13], h[10], after, 10L)
        trail.publish(12L, v, a, b, work)
        trail.created(c, true, v, v, h[13], h[10], after, 13L)
        trail.publish(20L, v, b, c, work)
        fun slice(start: Long, end: Long) = StringBuilder().also {
            trail.appendTo(it, start, end, 1, includeKeys = true)
        }.toString()
        val full = (1 shl 28) or (0x3fff shl 14)
        val changed = 2 + 4 + 32 + 256 + 512 + 2048 + 4096 + 8192
        assertEquals(" rb0=148 rk0=${full + changed + (1 shl 29)}", slice(10, 20))
        assertEquals(" rb0=148 rk0=${full + changed}", slice(11, 20))
        assertEquals(" rb0=31 rk0=$full", slice(20, 21))
        repeat(16) { trail.created(Any(), true, v, v, v, v, before, 25L) }
        trail.publish(26L, v, c, a, work)
        assertEquals(" rb0=3 rk0=0", slice(25, 27))
        java.lang.ref.Reference.reachabilityFence(h)
    }

    @Test fun reboundRejectsOverwritesAndNeverInventsAReaderAfterEviction() {
        val p = ReplayFrameProbe
        val trail = ReplayRebindTrail(Thread.currentThread(), 3)
        val visit = Any(); val other = Any(); val a = Any(); val b = Any(); val c = Any()
        trail.created(a, false, visit, visit, visit, visit)
        repeat(16) { trail.created(Any(), true, visit, visit, visit, visit) }
        trail.created(b, true, visit, visit, visit, visit)
        trail.publish(5, visit, a, b, p.binding(true, false))
        trail.publish(6, visit, b, c, p.binding(true, false))
        trail.read(7, visit, b, true, true)
        trail.read(8, visit, c, true, true)
        trail.publish(9, other, c, b, p.binding(true, false))
        trail.read(10, visit, b, true, true)
        val out = StringBuilder()
        trail.appendTo(out, 5, 11, 3)
        assertEquals(" rb0=0 rb1=3 rb2=1", out.toString())
        assertEquals(0, trail.lost)
        trail.publish(12, other, b, a, p.binding(true, false))
        assertEquals(1, trail.lost)
        assertTrue(runCatching { trail.appendTo(StringBuilder(), 5, 11, 2) }.isFailure)
    }

    @Test fun anInterveningPublishBreaksAdjacencyAndInvalidatesTheReadWitness() {
        val p = ReplayFrameProbe
        val trail = ReplayRebindTrail(Thread.currentThread())
        val v = Any(); val a = Any(); val b = Any()
        trail.publish(1, v, a, b, p.binding(true, false))
        trail.publish(2, v, b, b, p.binding(true, true))
        trail.read(3, v, b, true, true)
        trail.publish(4, v, b, a, p.binding(true, false))
        trail.read(5, v, a, false, false)
        trail.publish(6, v, a, b, p.binding(true, false))
        trail.publish(7, Any(), null, a, p.binding(false, false))
        trail.read(8, v, b, true, true)
        val line = StringBuilder()
        trail.appendTo(line, 1, 9, 3)
        assertEquals(" rb0=0 rb1=257 rb2=3", line.toString())
    }

    @Test fun coverageCountsEachNanosecondOnceAndExcludesPreInputAndNextFrame() {
        val s = ReplayFrameProbe.Source.VISIT_CONTENT.ordinal
        val t = ReplayFrameProbe.Source.ROW.ordinal
        val path = ReplayPathCoverage(110L, 190L)
        path.add(t, 20L, 110L)
        path.add(s, 100L, 130L)
        assertEquals(0, path.nested)
        assertEquals(20L, path.total)
        path.add(t, 118L, 124L)
        path.add(t, 120L, 155L)
        path.add(s, 165L, 202L)
        path.add(t, 190L, 210L)
        assertEquals(45L, path.occupied[s])
        assertEquals(25L, path.occupied[t])
        assertEquals(70L, path.total)
        assertEquals(2, path.nested)
    }

    @Test fun sameBandCanSkipOrExecuteRowsAndDoesNotLeakIntoNextSlice() {
        val rows = ReplayBandRows()
        val kept = ReplayFrameProbe.Work.BAND_KEPT.ordinal
        fun open(work: ReplayFrameProbe.Work, start: Long, end: Long) =
            rows.open(work.ordinal - kept, start, end)
        open(ReplayFrameProbe.band(true, true), 10L, 20L)
        assertEquals(0, rows.counts.sum())
        open(ReplayFrameProbe.band(true, true), 20L, 30L)
        rows.executed(21L)
        rows.executed(29L)
        rows.executed(30L)
        open(ReplayFrameProbe.band(false, true), 31L, 41L)
        rows.executed(32L)
        open(ReplayFrameProbe.band(false, false), 42L, 65L)
        rows.executed(43L)
        open(ReplayFrameProbe.band(true, true), 44L, 48L)
        rows.executed(46L)
        assertArrayEquals(intArrayOf(2, 1, 1, 1), rows.counts)
        assertEquals(1, rows.outside)
        rows.reset()
        rows.executed(50L)
        assertEquals(1, rows.outside)
        assertEquals(0, rows.counts.sum())
    }

    @Test fun onlyAnAlreadyPresentedUnchangedVisitMayBridgeResume() {
        assertTrue(keepWaitingChatLayer(true, true, false, true, true))
        assertTrue(!keepWaitingChatLayer(false, true, false, true, true))
        assertTrue(!keepWaitingChatLayer(true, false, false, true, true))
        assertTrue(!keepWaitingChatLayer(true, true, true, true, true))
        assertTrue(!keepWaitingChatLayer(true, true, false, false, true))
        assertTrue(!keepWaitingChatLayer(true, true, false, true, false))
    }

    @Test fun layerBucketsDistinguishAnExistingLayerFromAnAuthorizedFirstDraw() {
        val timing = NavigationFrameWork
        val kind = NavigationFrameWork.Phase.CHAT_REPEAT_VISIBLE
        assertEquals(NavigationFrameWork.Phase.CHAT_FIRST_VISIBLE, timing.layerKind(true, true, false))
        assertEquals(kind, timing.layerKind(true, true, true))
        for (recorded in listOf(false, true)) {
            assertEquals(NavigationFrameWork.Phase.CHAT_WAITING, timing.layerKind(true, false, recorded))
            assertEquals(NavigationFrameWork.Phase.CHAT_RETAINED, timing.layerKind(false, false, recorded))
        }
        val records = mutableListOf<Triple<NavigationFrameWork.Phase, Long, Long>>()
        val listener = NavigationFrameWork.Capture { phase, a, b -> records.add(Triple(phase, a, b)) }
        timing.attach(listener)
        try {
            val result = timing.timed(NavigationFrameWork.Phase.CHAT_LAYER_RECORD, kind) {
                val before = System.nanoTime()
                while (System.nanoTime() == before) Unit
                123
            }
            assertEquals(123, result)
            assertEquals(2, records.size)
            assertEquals(NavigationFrameWork.Phase.CHAT_LAYER_RECORD, records[0].first)
            assertEquals(records[0].copy(first = kind), records[1])
        } finally { timing.detach(listener) }
    }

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
        val work = FrameWorkSpans(kinds = 2, capacity = 4)
        work.add(0, 90, 120)
        work.add(1, 100, 130)
        work.add(0, 120, 160)
        assertArrayEquals(longArrayOf(0, 20, 1, 20), checkNotNull(work.sample(100, 120)))
        assertArrayEquals(longArrayOf(1, 20, 0, 10), checkNotNull(work.sample(120, 140)))
        assertArrayEquals(longArrayOf(0, 0, 0, 0), checkNotNull(work.sample(120, 120)))
    }

    @Test fun packedWorkKeepsExactLongNestedSpansAndSparseAnchors() {
        val work = FrameWorkSpans(kinds = 256, capacity = 5)
        val start = 70_000_000_000L
        val later = start + 3_000_000_000L
        work.add(255, start, start + 53)
        work.add(255, later + 40, later + 61)
        // This enclosing span finishes last but starts before the current anchor.
        work.add(0, start + 90, later + 71)
        // A short span whose start is before the current base uses a signed offset.
        work.add(1, later - 20, later + 75)
        val totals = checkNotNull(work.sample(later + 45, later + 63))
        assertEquals(4, work.count)
        assertEquals(0L, work.skipped)
        assertEquals(18L, totals[1])
        assertEquals(18L, totals[3])
        assertEquals(0L, totals[510])
        assertEquals(16L, totals[511])
        assertEquals(53L, checkNotNull(work.sample(start, start + 60))[511])
    }

    @Test fun packedAndWideDurationsStayExactAtTheEncodingBoundary() {
        val work = FrameWorkSpans(kinds = 256, capacity = 4)
        val at = 70_000_000_000L
        val longestPacked = 16_777_215L
        work.add(254, at, at + longestPacked)
        work.add(255, at, at + longestPacked + 1)
        val until = at + longestPacked
        val totals = checkNotNull(work.sample(until - 1, until + 1))
        assertEquals(0L, totals[508])
        assertEquals(1L, totals[509])
        assertEquals(0L, totals[510])
        assertEquals(2L, totals[511])
        val full = checkNotNull(work.sample(at, until + 1))
        assertEquals(longestPacked, full[509])
        assertEquals(longestPacked + 1, full[511])
    }

    @Test fun wideOverflowDoesNotMasqueradeAsCapturedWork() {
        val work = FrameWorkSpans(kinds = 2)
        val base = 70_000_000_000L
        repeat(4096) { work.add(0, base + it, base + 20_000_000L + it) }
        // A later completion can reveal that even an earlier slice has missing work.
        work.add(0, base - 200, base + 30_000_000L)
        work.add(1, base + 30_000_001L, base + 30_000_002L)
        assertEquals(4097, work.count)
        assertEquals(1L, work.skipped)
        assertArrayEquals(longArrayOf(0, 0, 0, 0), checkNotNull(work.sample(base - 300, base - 200)))
        assertNull(work.sample(base - 201, base - 199))
    }

    @Test fun workCapacityCoversTheObservedGeneratedTraceVolume() {
        val work = FrameWorkSpans(kinds = 2)
        val start = 70_000_000_000L
        val events = 810_986 // first generated five-lane report, retained plus omitted
        repeat(events) { index ->
            val at = start + index * 150_000L
            work.add(0, at, at + 701)
        }
        assertEquals(events, work.count)
        assertEquals(0L, work.skipped)
        val last = start + (events - 1) * 150_000L
        assertArrayEquals(longArrayOf(1, 701, 0, 0), checkNotNull(work.sample(last, last + 701)))
        assertTrue(work.bufferBytes < 9 * 1024 * 1024L)
    }

    @Test fun workflowGapCannotConsumeCapacityOrTurnOverlapIntoZero() {
        val work = FrameWorkSpans(kinds = 1, capacity = 3, gapCapacity = 2)
        work.add(0, 90, 100)
        work.pause(110)
        // Keep the known pre-gap portion of a span that finishes after the boundary.
        work.add(0, 105, 115)
        repeat(200) { work.add(0, 118, 180) }
        work.resume(200)
        work.pause(205)
        work.add(0, 205, 210)
        work.resume(220)
        work.add(0, 220, 250)
        assertEquals(3, work.count)
        assertEquals(0L, work.skipped)
        assertArrayEquals(longArrayOf(110, 200, 205, 220), work.captureGaps())
        assertArrayEquals(longArrayOf(2, 15), checkNotNull(work.sample(90, 110)))
        assertNull(work.sample(109, 111))
        assertNull(work.sample(120, 199))
        assertArrayEquals(longArrayOf(0, 0), checkNotNull(work.sample(150, 150)))
        assertArrayEquals(longArrayOf(0, 0), checkNotNull(work.sample(200, 205)))
        assertNull(work.sample(210, 240))
        assertArrayEquals(longArrayOf(1, 30), checkNotNull(work.sample(220, 250)))
    }

    @Test fun omittedNestedWorkCannotBeReportedAsZero() {
        val work = FrameWorkSpans(kinds = 1, capacity = 2)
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
