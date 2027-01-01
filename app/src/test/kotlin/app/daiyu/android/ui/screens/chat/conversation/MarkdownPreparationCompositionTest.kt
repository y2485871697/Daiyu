package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.runtime.AbstractApplier
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composition
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.snapshots.SnapshotStateObserver
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import app.daiyu.android.MarkdownBlock
import app.daiyu.android.MarkdownParser
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [30])
class MarkdownPreparationCompositionTest {
    private class NoNodes : AbstractApplier<Unit>(Unit) {
        override fun insertBottomUp(index: Int, instance: Unit) = Unit
        override fun insertTopDown(index: Int, instance: Unit) = Unit
        override fun move(from: Int, to: Int, count: Int) = Unit
        override fun remove(index: Int, count: Int) = Unit
        override fun onClear() = Unit
    }

    @Test fun movingFenceRechecksFitWithoutPreparingTheSameCandidateAgain() {
        val height = mutableStateOf<Int?>(null)
        val available = mutableStateOf(0f)
        var measures = 0
        val candidate = MarkdownCandidateFit { measures++; height.value }
        val fits = derivedStateOf { candidate.fits(available.value, attached = true) }
        assertFalse(candidate.fits(120f, attached = false))
        assertTrue(candidate.fits(Float.POSITIVE_INFINITY, attached = false))
        assertEquals(0, measures)
        assertFalse(fits.value)
        height.value = 48
        for (pixels in listOf(0f, 19f, 47.98f, 47.995f, 48f, 96f, 35f, 48f)) {
            available.value = pixels
            assertEquals(pixels >= 47.99f, fits.value)
        }
        assertEquals("One unknown size and one measured height, not one measure per move", 2, measures)
        height.value = 72
        assertFalse(fits.value)
        available.value = 72f
        assertTrue(fits.value)
        assertEquals(3, measures)
    }

    @Test fun layoutAndWrapCannotAcknowledgeTheScheduledEndpoint() {
        val text = "abcdef"
        val bounds = MarkdownTextBoundaries(text)
        val ink = MarkdownInk(0)
        val wrap: MarkdownWrapInput = ink
        val leaf: MarkdownLeafInk = ink
        val cursor = MarkdownInkDrawCursor(ink, 0)
        ink.layoutLeaves(listOf(2, text.length))
        wrap.measuredLines(0, text.length, listOf(2))
        assertEquals(1, ink.layoutEnd(text.length, false))
        assertEquals(0.0, cursor.read(2, 0), 0.0)
        assertFalse(ink.canStep(text, text.length))
        cursor.drawingFor(leaf, 0).confirmPosition(0, 2, 0.0)
        ink.advance(text, bounds, text.length, .05)
        val scheduled = cursor.read(2, 0)
        assertEquals(1.8, scheduled, .000001)
        assertEquals(scheduled, ink.drawing.visiblePosition(0, 2, false, scheduled), 0.0)
        assertEquals(0.0, ink.drawing.visiblePosition(0, 2, true, scheduled), 0.0)
        assertEquals(0, leaf.paintedLength(0))
        assertEquals(0.0, wrap.paintPositionForWrap(0), 0.0)
        assertEquals(0, ink.layoutEnd(text.length, true))
        ink.advance(text, bounds, text.length, .05)
        assertEquals(scheduled, leaf.position, 0.0)
        assertFalse(ink.hasPaintedGlyph)
        cursor.drawingFor(leaf, 0).confirmPosition(0, 2, scheduled)
        assertEquals(scheduled, wrap.paintPositionForWrap(0), 0.0)
        assertTrue(ink.canStep(text, text.length))
        assertEquals(0, leaf.feedbackFrontier)
        assertFalse(ink.hasPaintedGlyph)
        ink.drawing.reportDraw(0, 1, bounds)
        assertEquals(1, leaf.feedbackFrontier)
        assertTrue(ink.hasPaintedGlyph)
        assertEquals(scheduled, leaf.position, 0.0)
        assertEquals(scheduled, ink.layoutPosition, 0.0)
    }

    @Test fun sweepPrefixIsNotAnEndpointAndOldDrawsStayWithTheirOwnSource() {
        val text = "abcdef"
        val ink = MarkdownInk(0, MarkdownTypingSource("p", text))
        val cursor = MarkdownInkDrawCursor(ink, 0)
        val draw = cursor.drawingFor(ink, 0)
        ink.restorePrefix(4)
        draw.paintedPrefix(0, 2)
        assertEquals(2.0, draw.visiblePosition(0, 4, true, 4.0), 0.0)
        assertEquals(-1.0, ink.diagnosticDrawCursor, 0.0)
        assertFalse(ink.canStep(text, text.length))
        val next = ink.forSource(MarkdownTypingSource("p", "uvwxyz"), 0, false)
        assertNotSame(ink, next)
        assertThrows(IllegalStateException::class.java) { cursor.drawingFor(next, 0) }
        assertThrows(IllegalStateException::class.java) { cursor.drawingFor(ink, 1) }
        draw.confirmPosition(0, 4, 4.0)
        draw.reportDraw(0, 4, MarkdownTextBoundaries(text))
        assertTrue(ink.canStep(text, text.length))
        assertEquals(4, ink.paintedLength(0))
        assertEquals(0, next.paintedLength(0))
        assertFalse(next.hasPaintedGlyph)
        assertEquals(-1.0, next.diagnosticDrawCursor, 0.0)
        assertEquals(0, next.feedbackFrontier)
    }

    @Test fun selectionRecoveryConsumesOnlyItsOwnLatestHoldAndUsesNativeOffsets() {
        val requests = RichSelectionRequests()
        val other = RichSelectionRequests()
        val target = AnnotatedString("word")
        val duplicate = AnnotatedString("word")
        requests.request(duplicate, TextRange(0, 1), 11L)
        val old = requests.epoch
        requests.request(target, TextRange(1, 4), 12L)
        other.request(target, TextRange(0, 1), 13L)
        assertNull(requests.take(old))
        val request = checkNotNull(requests.take(requests.epoch))
        assertEquals(12L, request.started)
        assertEquals(TextRange(7, 10), request.rangeIn(listOf(AnnotatedString("• "), duplicate, target)))
        assertEquals(TextRange(1, 4), request.rangeIn(listOf(duplicate)))
        assertNull(request.rangeIn(listOf(duplicate, AnnotatedString("word"))))
        assertNull(requests.take(requests.epoch))
        other.cancel()
        assertEquals(1, other.epoch)
        assertNull(other.take(other.epoch))
    }

    @Test fun onlySelectionRebindObservesHoldAndOnlyPaintReaderObservesReceipt() {
        val ink = MarkdownInk(4)
        val requests = RichSelectionRequests()
        val observer = SnapshotStateObserver { it() }
        val invalidations = mutableListOf<String>()
        val invalidate: (String) -> Unit = { invalidations.add(it) }
        Snapshot.sendApplyNotifications()
        observer.start()
        try {
            observer.observeReads("selection", invalidate) { requests.epoch }
            observer.observeReads("layout", invalidate) { ink.layoutEnd(4, stopped = false) }
            observer.observeReads("receipt", invalidate) { ink.diagnosticDrawCursor }
            requests.request(AnnotatedString("word"), TextRange(0, 4), 1L)
            Snapshot.sendApplyNotifications()
            assertEquals(listOf("selection"), invalidations)
            invalidations.clear()
            observer.observeReads("selection", invalidate) { requests.epoch }
            ink.drawing.baselineDraw(0, 4)
            Snapshot.sendApplyNotifications()
            assertEquals(listOf("receipt"), invalidations)
            assertNotNull(requests.take(1))
        } finally { observer.stop(); observer.clear() }
    }

    @Test fun firstNativeReceiptWakesReadersButNotTheDrawThatReportedIt() {
        val ink = MarkdownInk(4)
        val observer = SnapshotStateObserver { it() }
        val invalidations = mutableListOf<String>()
        val invalidate: (String) -> Unit = { invalidations.add(it) }
        Snapshot.sendApplyNotifications()
        observer.start()
        try {
            observer.observeReads("reader", invalidate) { assertFalse(ink.hasPaintedGlyph) }
            observer.observeReads("draw", invalidate) { ink.baselineDraw(0, 4) }
            Snapshot.sendApplyNotifications()
            assertEquals(listOf("reader"), invalidations)
            assertTrue(ink.hasPaintedGlyph)
            assertEquals(4, ink.paintedLength(0))
            assertEquals(4.0, ink.diagnosticDrawCursor, 0.0)
        } finally { observer.stop(); observer.clear() }
    }

    @Test fun spentDrawDropsTheSuffixSubscriptionButKeepsExactEndpointsAndAppends() {
        val ink = MarkdownInk(0)
        val draw = MarkdownInkDrawCursor(ink, 0)
        ink.restorePrefix(4)
        var reads = 0
        Snapshot.observe({ reads++ }, null) {
            assertEquals(Double.POSITIVE_INFINITY, draw.read(3, 0), 0.0)
        }
        assertEquals(0, reads)
        assertEquals("Hidden LF still owns the exact endpoint", 4.0, draw.read(3, 1), 0.0)
        val text = "字".repeat(100)
        ink.detached = true
        ink.bodyBelowViewport(true)
        ink.advanceDetachedGraphemes(text, MarkdownTextBoundaries(text), .01, viewportBody = true)
        assertTrue(ink.feedbackFrontier > 4)
        assertEquals("Feedback cannot outrun visible ink", 4.0, draw.read(4, 0), 0.0)
        ink.bodyBelowViewport(false)
        assertEquals(Double.POSITIVE_INFINITY, draw.read(4, 0), 0.0)
        assertEquals(ink.position, draw.read(text.length, 0), 0.0)
        assertFalse(ink.hasPaintedGlyph)
        assertEquals(-1.0, ink.diagnosticDrawCursor, 0.0)
    }

    @Test fun nextLineSpacePreparesOnlyAShortFollowingTail() {
        val clearance = StreamingTextClearance()
        val owner = Any()
        assertEquals(0, clearance.reservedHeight(57, 120, true))
        clearance.prepareLine(owner, 26)
        assertEquals(26, clearance.reservedHeight(57, 120, true))
        assertEquals(26, clearance.reservedHeight(94, 120, true))
        assertEquals(0, clearance.reservedHeight(95, 120, true))
        assertEquals(0, clearance.reservedHeight(121, 120, true))
        assertEquals(0, clearance.reservedHeight(57, 120, false))
        assertFalse("Preparing blank space is not a pending character", clearance.typingPending)
        assertFalse("Preparing blank space cannot arm paced follow", clearance.pacedFollowing)
        assertTrue("Prediction cannot bypass real placement", clearance.held)
        assertEquals(0f, clearance.availableHeight(null), 0f)
        clearance.prepareLine(owner, 0)
        assertEquals(0, clearance.reservedHeight(57, 120, true))
    }

    @Test fun nextLineSpaceIsOneTrailingLineNotASumOfLeafHeights() {
        val clearance = StreamingTextClearance()
        val first = Any()
        val second = Any()
        clearance.prepareLine(first, 26)
        clearance.prepareLine(second, 18)
        assertEquals(26, clearance.reservedHeight(57, 120, true))
        clearance.prepareLine(first, 26)
        assertEquals(26, clearance.reservedHeight(57, 120, true))
        clearance.prepareLine(first, 0)
        assertEquals(18, clearance.reservedHeight(57, 120, true))
        clearance.prepareLine(second, -1)
        assertEquals(0, clearance.reservedHeight(57, 120, true))
        clearance.prepareLine(second, 26)
        clearance.prepareLine(second, 0)
        assertEquals("A consumed or disposed next line leaves no tail gap", 0,
            clearance.reservedHeight(83, 120, true))
    }

    @Test fun deferredSuffixCannotClearAnotherTableOrLoseARolledBackBlocker() {
        val publication = MarkdownPaintPublication().apply { active = true }
        val above = DeferredTableRows(publication)
        val below = DeferredTableRows(publication)
        below.pending(true)
        repeat(10) { above.pending(false) }
        assertFalse(publication.ready)
        val abandoned = Snapshot.takeMutableSnapshot()
        try {
            abandoned.enter {
                below.pending(false)
                assertTrue(publication.ready)
            }
        } finally { abandoned.dispose() }
        assertFalse(publication.ready)
        below.pending(false)
        assertTrue(publication.ready)
        above.pending(true)
        below.pending(false)
        assertFalse(publication.ready)
        above.pending(false)
        assertTrue(publication.ready)
    }

    @Test fun leafReservationRetiresOnlyItsOwnSpaceEvenAfterAnAbandonedUpdate() {
        val clearance = StreamingTextClearance()
        val completed = StreamingTextClearance.LineReservation(clearance)
        val streaming = StreamingTextClearance.LineReservation(clearance)
        streaming.update(18)
        repeat(10) { completed.update(0) }
        assertEquals(18, clearance.reservedHeight(57, 120, true))
        completed.update(26)
        val abandoned = Snapshot.takeMutableSnapshot()
        try {
            abandoned.enter {
                completed.update(0)
                assertEquals(18, clearance.reservedHeight(57, 120, true))
            }
        } finally { abandoned.dispose() }
        assertEquals(26, clearance.reservedHeight(57, 120, true))
        completed.update(0)
        assertEquals(18, clearance.reservedHeight(57, 120, true))
        streaming.update(0)
        assertEquals(0, clearance.reservedHeight(57, 120, true))
        streaming.update(26)
        assertEquals(26, clearance.reservedHeight(57, 120, true))
    }

    @Test fun nextLineSpaceConsumesBodyGrowthAndExistingTrailingSpace() {
        val clearance = StreamingTextClearance()
        val owner = Any()
        clearance.prepareLine(owner, markdownLineSpace(26, 31f, 19f))
        assertEquals("Space below the leaf moves down with the next line; it cannot pay for it", 26,
            clearance.reservedHeight(193, 400, true))
        clearance.prepareLine(owner, 0)
        assertEquals("The pending candidate consumes the already prepared line", 0,
            clearance.reservedHeight(219, 400, true))
        clearance.prepareLine(owner, markdownLineSpace(26, 57f, 45f))
        assertEquals("Drawn candidate prepares a whole following line", 26,
            clearance.reservedHeight(219, 400, true))
        clearance.prepareLine(owner, markdownLineSpace(0, 57f, 45f))
        assertEquals("No imminent wrap leaves no next-line reserve", 0,
            clearance.reservedHeight(219, 400, true))
        assertTrue(clearance.held)
        assertEquals(0f, clearance.availableHeight(null), 0f)
    }

    @Test fun nextLineReserveDoesNotSpendNativeBottomPaddingAsTrailingSpace() {
        val clearance = StreamingTextClearance()
        val owner = Any()
        assertEquals("The next native line needs its whole advance", 26,
            markdownLineSpace(26, 31f, 19f))
        clearance.prepareLine(owner, markdownLineSpace(26, 31f, 21f))
        assertEquals(26, clearance.reservedHeight(193, 400, true))
        clearance.prepareLine(owner, 0)
        assertEquals("Body growth consumes the prepared next line", 0,
            clearance.reservedHeight(219, 400, true))
    }

    @Test fun nextLineSpaceNeedsCurrentGeometryAndACompatibleDrawnBaseline() {
        assertEquals(0, markdownLineSpace(26, 19f, null))
        assertEquals(0, markdownLineSpace(26, null, 19f))
        for (bodyEnd in listOf(19f, 19.25f, 20f, 31.25f, 37f, 71f))
            assertEquals("Trailing card space is pushed down, not consumed: $bodyEnd", 26, markdownLineSpace(26, bodyEnd, 19f))
        assertEquals(26, markdownLineSpace(26, 19f, 45f))
    }

    @Test fun pendingAppendsDoNotPrepareTheSameDisplayedAstAgain() = verifyPendingAppends(false)
    @Test fun turnEntryAlsoReusesTheDisplayedAstWhileAppendsArePending() = verifyPendingAppends(true)

    private fun verifyPendingAppends(useTurn: Boolean) = runBlocking {
        val clock = BroadcastFrameClock()
        val recomposer = Recomposer(coroutineContext + clock)
        val runner = launch(clock, start = CoroutineStart.UNDISPATCHED) { recomposer.runRecomposeAndApplyChanges() }
        val composition = Composition(NoNodes(), recomposer)
        var reads = 0
        val source = "baseline"
        val ast = MarkdownParser.parse(source)
        val map = object : Map<String, List<MarkdownBlock>> by mapOf(source to ast) {
            override fun get(key: String): List<MarkdownBlock>? { reads++; return if (key == source) ast else null }
        }
        val parser: (String) -> List<MarkdownBlock> = MarkdownParser::parse
        val initial = MarkdownProjection(listOf(source), map, parser)
        markdownProjectionCache.put(initial)
        val requested = mutableStateOf(listOf(MarkdownTypingSource("part", source)))
        val projected = mutableStateOf(initial)
        var reveal: MarkdownReveal? = null
        var commits = 0
        suspend fun settle() = withTimeout(5_000) {
            Snapshot.sendApplyNotifications()
            do {
                yield()
                if (clock.hasAwaiters) clock.sendFrame(System.nanoTime())
                yield()
            } while (recomposer.hasPendingWork || clock.hasAwaiters)
        }
        try {
            composition.setContent {
                CompositionLocalProvider(LocalMarkdownParser provides parser) {
                    reveal = if (useTurn) {
                        val source = requested.value.single()
                        rememberMarkdownReveal(ChatTurnUi.Assistant("turn", finalText = source.text,
                            status = app.daiyu.android.domain.RunStatus.RUNNING, isStreaming = true,
                            content = listOf(MessageContentUi.Text(source.id, source.text))), projected.value, enabled = false)
                    } else rememberMarkdownReveal(requested.value, projected.value, streaming = true,
                        terminal = false, enabled = false)
                    SideEffect { commits++ }
                }
            }
            settle()
            requested.value = listOf(MarkdownTypingSource("part", source + "x"))
            settle()
            val before = reads
            val beforeCommits = commits
            repeat(100) { index ->
                requested.value = listOf(MarkdownTypingSource("part", source + "x".repeat(index + 2)))
                settle()
                assertFalse("An old projection cannot settle the current request", reveal!!.settled)
            }
            assertEquals(100, commits - beforeCommits)
            assertEquals("The displayed AST is unchanged while requested text appends", before, reads)
            val latest = requested.value.single().text
            projected.value = MarkdownProjection(listOf(latest), mapOf(latest to MarkdownParser.parse(latest)), parser)
            settle()
            assertFalse("Disabled reveal must not skip its new visible tail", reveal!!.settled)
            assertFalse(reveal!!.ready("part", latest))
        } finally {
            composition.dispose()
            recomposer.close()
            runner.cancelAndJoin()
        }
    }

    @Test fun publishingFallbackDoesNotScheduleAnotherComposition() = runBlocking {
        val clock = BroadcastFrameClock()
        val recomposer = Recomposer(coroutineContext + clock)
        val runner = launch(clock, start = CoroutineStart.UNDISPATCHED) { recomposer.runRecomposeAndApplyChanges() }
        val composition = Composition(NoNodes(), recomposer)
        val parser: (String) -> List<MarkdownBlock> = MarkdownParser::parse
        val text = mutableStateOf("first")
        val blocks = mutableStateOf<List<MarkdownBlock>?>(MarkdownParser.parse("first"))
        var body: MarkdownBodySnapshot? = null
        var commits = 0
        suspend fun settle() = withTimeout(5_000) {
            Snapshot.sendApplyNotifications()
            do {
                yield()
                if (clock.hasAwaiters) clock.sendFrame(System.nanoTime())
                yield()
                Snapshot.sendApplyNotifications()
            } while (recomposer.hasPendingWork || clock.hasAwaiters)
        }
        try {
            composition.setContent {
                CompositionLocalProvider(LocalMarkdownParser provides parser) {
                    body = rememberMarkdownBodySnapshot(text.value, blocks.value)
                    SideEffect { commits++ }
                }
            }
            settle()
            assertEquals("Publishing a body is not new input", 1, commits)
            val first = body
            text.value = "first pending"; blocks.value = null
            settle()
            assertSame(first, body)
            assertEquals(2, commits)
            blocks.value = MarkdownParser.parse(text.value)
            settle()
            assertEquals("first pending", body!!.text)
            assertEquals(3, commits)
            text.value = "replacement"; blocks.value = null
            settle()
            assertNull(body)
            assertEquals(4, commits)
        } finally {
            composition.dispose()
            recomposer.close()
            runner.cancelAndJoin()
        }
    }
}
