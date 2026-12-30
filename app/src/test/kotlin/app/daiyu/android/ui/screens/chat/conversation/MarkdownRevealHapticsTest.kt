package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.domain.haptics.*
import org.junit.Assert.*
import org.junit.Test

class MarkdownRevealHapticsTest {
    @Test fun measuredBacklogChangesModeAndOnlySpentDrawsPulse() {
        val text = "中😀".repeat(24)
        val bounds = MarkdownTextBoundaries(text)
        for (lines in listOf(1, 2, 3, 9, 10, 12)) {
            val ink = MarkdownInk(0).apply { dynamicPlayback = true }
            ink.linePacing.measured(0, text.length, (1 until lines).map { it * 6 })
            var ticks = 0
            ink.onGlyphDrawn = { ticks += it }
            ink.acknowledgeDraw(0, text.length)
            ink.advance(text, bounds, text.length, .016)
            val first = when (lines) { 1, 2 -> 1; 3, 9 -> 6; else -> 18 }
            assertEquals(first, ink.position.toInt())
            assertEquals(when (lines) { 1 -> "CHARACTER"; 2 -> "FAST"; 3, 9 -> "LINE"; else -> "BATCH" },
                ink.linePacing.mode.name)
            assertEquals(0, ticks)
            repeat(3) { ink.reportDraw(0, first, bounds) }
            assertEquals(1, ticks)
            ink.acknowledgeDraw(0, text.length)
            ink.advance(text, bounds, text.length, .016)
            assertEquals(first, ink.position.toInt())
        }
    }

    @Test fun slowFramesPayOneIntervalWithoutBankingLateBatches() {
        val text = "字\n".repeat(25)
        val bounds = MarkdownTextBoundaries(text)
        val ink = MarkdownInk(0).apply { dynamicPlayback = true; detached = true }
        for ((seconds, end) in listOf(.016 to 6, .09 to 12, 1.0 to 18, .001 to 18, .063 to 24)) {
            val before = ink.position
            val pulses = ink.advanceDetachedGraphemes(text, bounds, seconds)
            assertEquals(end, ink.position.toInt())
            assertEquals(if (end > before) 1 else 0, pulses)
        }
        ink.detached = false
        ink.advance(text, bounds, text.length, .2)
        assertEquals(24, ink.position.toInt())
        ink.acknowledgeDraw(0, text.length)
        ink.advance(text, bounds, text.length, .001)
        assertEquals(24, ink.position.toInt())
        ink.advance(text, bounds, text.length, .080)
        assertEquals(30, ink.position.toInt())
    }

    @Test fun handoffPaysOnlyTheOutstandingCooldownAndStillRequiresNativeDraw() {
        val text = "字\n".repeat(30)
        val bounds = MarkdownTextBoundaries(text)
        val ink = MarkdownInk(0).apply { dynamicPlayback = true; detached = true }
        fun frame(ms: Long) = ink.linePacing.interval(.016, ms * 1_000_000L)
        assertEquals(1, ink.advanceDetachedGraphemes(text, bounds, frame(100)))
        ink.detached = false
        var ticks = 0
        ink.onGlyphDrawn = { ticks += it }
        ink.acknowledgeDraw(0, text.length)
        ink.reportDraw(0, 6, bounds)
        ink.advance(text, bounds, text.length, frame(1100))
        assertEquals(12, ink.position.toInt())
        assertEquals(0, ticks)
        ink.advance(text, bounds, text.length, frame(1116))
        assertEquals(12, ink.position.toInt())
        ink.acknowledgeDraw(0, text.length)
        ink.reportDraw(0, 12, bounds)
        assertEquals(1, ticks)
        ink.advance(text, bounds, text.length, frame(1132))
        assertEquals(12, ink.position.toInt())
        ink.advance(text, bounds, text.length, frame(1180))
        assertEquals(18, ink.position.toInt())
        ink.reportDraw(0, 18, bounds)
        assertEquals(2, ticks)
    }

    @Test fun hardBreakBatchCrossesOnlyAcknowledgedLeavesAndTicksOnce() {
        val text = "字\n".repeat(12)
        val bounds = MarkdownTextBoundaries(text)
        val ink = MarkdownInk(0).apply { dynamicPlayback = true; layoutLeaves((1..12).map { it * 2 }) }
        var ticks = 0
        ink.onGlyphDrawn = { ticks += it }
        for (offset in listOf(0, 2, 4)) {
            ink.advance(text, bounds, text.length, .016)
            assertEquals(offset, ink.position.toInt())
            ink.acknowledgeDraw(offset, 2)
            ink.advance(text, bounds, text.length, .016)
            assertEquals(offset + 2, ink.position.toInt())
            ink.reportDraw(offset, 2, MarkdownTextBoundaries("字\n"))
            assertEquals(if (offset == 4) 1 else 0, ticks)
        }
    }

    @Test fun liveBodyAndThoughtSpendOneDeadlineAcrossDetachWithoutCreditingSkippedGlyphs() {
        val text = "测😀".repeat(500)
        val bounds = MarkdownTextBoundaries(text)
        val ink = MarkdownInk(0).apply { dynamicPlayback = true; detached = true }
        assertTrue(ink.advanceDetachedGraphemes(text, bounds, .016) > 0)
        assertTrue(ink.position > 12.0)
        assertFalse(ink.drain(true, 1_000_000L, text.length))
        ink.detached = false
        assertFalse(ink.drain(true, 200_999_999L, text.length))
        assertTrue(ink.position < text.length)
        val cursor = ink.diagnosticDrawCursor
        assertTrue(ink.drain(true, 201_000_000L, text.length))
        assertEquals(cursor, ink.diagnosticDrawCursor, 0.0)
        assertEquals(text.length, ink.feedbackFrontier)
        var ticks = 0
        ink.onGlyphDrawn = { ticks += it }
        ink.reportDraw(0, text.length, bounds)
        ink.reportDraw(0, text.length, bounds)
        assertEquals(0, ticks)
        ink.drain(false, 0L, 0)
        assertFalse(ink.drain(true, 1_000_000_000L, text.length + 1))
        ink.reportDraw(0, text.length + 1, MarkdownTextBoundaries(text + "新"))
        assertEquals(1, ticks)
    }

    @Test fun naturallyDrawingSummaryCanFinishButOpeningHistoryDoesNotRearm() {
        assertTrue(reasoningPaintFeedback(false, true, true, false))
        assertFalse(reasoningPaintFeedback(false, false, true, false))
        assertFalse(reasoningPaintFeedback(false, true, false, false))
        assertFalse(reasoningPaintFeedback(false, true, true, true))
    }
    @Test fun detachedProgressSilencesEndedReasoningTail() {
        val done = app.daiyu.android.domain.RunStatus.COMPLETED
        val live = app.daiyu.android.domain.RunStatus.RUNNING
        assertTrue(DetachedLane.BODY.pulses(done)); assertTrue(DetachedLane.BODY.pulses(live))
        assertTrue(DetachedLane.ACTIVE_REASON.pulses(live)); assertFalse(DetachedLane.ACTIVE_REASON.pulses(done))
        assertFalse(DetachedLane.ENDED_REASON.pulses(live)); assertFalse(DetachedLane.ENDED_REASON.pulses(done))
    }

    @Test fun viewportRetainsOnlyUnspentTicksOfAnAlreadyTypingThought() {
        val live = app.daiyu.android.domain.RunStatus.RUNNING
        val done = app.daiyu.android.domain.RunStatus.COMPLETED
        val lane = ReplyTypingLane(emptyList())
        val source = MarkdownTypingSource("thought", "思考".repeat(60))
        val active = backgroundInkPart(lane, source, source.text, DetachedLane.ACTIVE_REASON)
        active.ink.detached = true
        assertTrue(active.ink.advanceDetachedGraphemes(active.text, active.boundaries, 0.016) > 0)
        val end = source.copy(text = source.text + "尾段")
        val tail = backgroundInkPart(lane, end, end.text, DetachedLane.ENDED_REASON)
        assertSame(active.ink, tail.ink)
        assertTrue(tail.continuesLiveReason(true, live))
        assertFalse(tail.continuesLiveReason(false, live))
        assertFalse(tail.continuesLiveReason(true, done))
        var credits = 0
        repeat(300) { credits += tail.ink.advanceDetachedGraphemes(tail.text, tail.boundaries, 0.016) }
        assertTrue(credits > 0)
        assertFalse(tail.hasRemaining())
        assertEquals(0, tail.ink.advanceDetachedGraphemes(tail.text, tail.boundaries, 0.016))
        val archived = backgroundInkPart(ReplyTypingLane(emptyList()), end, end.text, DetachedLane.ENDED_REASON)
        assertFalse(archived.continuesLiveReason(true, live))
        assertFalse(archived.hasRemaining())
    }

    @Test fun documentFeedbackOnlyOnNewPaintedContent() {
        val parser = me.rerere.bettertext.markdown.MarkdownStreamParser()
        val receipt = AnswerPaint("已有")
        fun draw(text: String) = receipt.record(parser.parse(text, streaming = true))
        assertEquals(0, draw("已有"))
        assertEquals(2, draw("已有新字"))
        assertEquals(0, draw("已有新字"))
        assertEquals(0, draw("已有新字\n"))
        assertEquals(0, draw("更正后的段落"))
        assertEquals(1, draw("更正后的段落。"))
        assertEquals(2, AnswerPaint().record(parser.parse("首字", streaming = true)))
    }

    @Test fun spentNativeInkKeepsTheDrawReceiptWithoutOpeningGraphemeLookup() {
        val prefix = "已有"
        val appended = prefix + "🌱新"
        val ink = MarkdownInk(prefix.length)
        val bursts = mutableListOf<Int>()
        ink.onGlyphDrawn = { bursts.add(it) }
        repeat(2) {
            ink.reportDraw(0, prefix.length) { error("Restored ink must not allocate a boundary index") }
        }
        assertTrue(ink.hasPaintedGlyph)
        assertEquals(prefix.length.toDouble(), checkNotNull(ink.firstGlyphCursor), 0.0)
        assertEquals(prefix.length, ink.feedbackFrontier)
        assertTrue(bursts.isEmpty())

        var opened = 0
        ink.reportDraw(0, appended.length) { opened++; MarkdownTextBoundaries(appended) }
        assertEquals(1, opened)
        assertEquals(listOf(2), bursts)
        ink.reportDraw(0, appended.length) { error("Repeated draw must not reopen the boundary index") }
        assertEquals(appended.length, ink.feedbackFrontier)
        assertEquals(listOf(2), bursts)

        val silent = MarkdownInk(0)
        silent.reportDraw(0, appended.length) { error("No consumer for grapheme counts") }
        assertTrue(silent.hasPaintedGlyph)
        assertEquals(appended.length, silent.feedbackFrontier)
    }

    @Test fun batchedDrawCountsNewGraphemesOnlyAndNeverReplaysHistory() {
        val ink = MarkdownInk(2)
        val boundaries = MarkdownTextBoundaries("历史😀abc更多")
        val bursts = mutableListOf<Int>()
        ink.onGlyphDrawn = { bursts.add(it) }
        ink.reportDraw(0, 2, boundaries)
        ink.reportDraw(0, 5, boundaries)
        ink.reportDraw(0, 9, boundaries)
        ink.reportDraw(0, 9, boundaries)
        assertEquals(listOf(2, 3), bursts)
    }

    @Test fun parsedBodyIsNotPaintedAndShorterSourceCannotSettleFinalInk() {
        val first = MarkdownTypingSource("body", "甲")
        val final = first.copy(text = "甲乙")
        val ink = MarkdownInk(1, first)
        assertNull(ink.resumePainted(first))
        ink.reportDraw(0, 1, MarkdownTextBoundaries(first.text))
        assertTrue(ink.hasPaintedGlyph)
        assertFalse(ink.covers(final, 2))
        assertSame(ink, ink.resumePainted(final))
        assertNull(ink.resumePainted(first))
        assertFalse(ink.covers(final, 2))
        ink.detached = true
        repeat(5) { ink.advanceDetached(final.text, MarkdownTextBoundaries(final.text), .05) }
        assertTrue(ink.covers(final, 2))
    }

    @Test fun detachedFramesSpendTheSameInkAndReturningDrawDoesNotReplay() {
        val text = "甲😀乙".repeat(40)
        val bounds = MarkdownTextBoundaries(text)
        val ink = MarkdownInk(0)
        ink.detached = true
        assertFalse(ink.advanceDetached(text, bounds, 0.0))
        assertEquals(0.0, ink.position, 0.0)
        assertTrue(ink.advanceDetached(text, bounds, .016))
        assertTrue(ink.position < text.length)
        repeat(160) { ink.advanceDetached(text, bounds, .016) }
        assertEquals(text.length.toDouble(), ink.position, 0.0)
        assertFalse(ink.advanceDetached(text, bounds, .016))
        ink.detached = false
        val draws = mutableListOf<Int>()
        ink.onGlyphDrawn = { draws.add(it) }
        ink.reportDraw(0, text.length, bounds)
        assertTrue(draws.isEmpty())
        ink.reportDraw(0, text.length + 1, MarkdownTextBoundaries(text + "新"))
        assertEquals(listOf(1), draws)
    }

    @Test fun removingLazyRowDoesNotRetireControlsWithUnspentInk() {
        val turn = ChatTurnUi.Assistant(id = "reply")
        val control = ReplyPresentationControl(turn.listKey, true)
        val lane = control.lane("body:reply", MarkdownParserIdentity(defaultMarkdownParser), 0L) { emptyList() }
        val ink = MarkdownInk(0)
        lane.inks["answer"] = ink
        ink.targetLength(3)
        control.setSettled(turn, true)
        control.reportPending(ink, false)
        assertTrue(control.pending(turn))
        control.pause(true); assertTrue(control.pauseRequested && control.pending(turn))
        control.pause(false); ink.detached = true
        repeat(20) { ink.advanceDetached("甲乙丙", MarkdownTextBoundaries("甲乙丙"), .016) }
        assertFalse(control.pending(turn))
    }

    @Test fun terminalFeedbackFollowsTheOnceLiveReplyAndCannotBeRearmedByHistory() {
        val live = ChatTurnUi.Assistant("answer", status = app.daiyu.android.domain.RunStatus.RUNNING)
        val done = live.copy(status = app.daiyu.android.domain.RunStatus.COMPLETED, finalText = "正文")
        val control = ReplyPresentationControl(live.listKey, true)
        control.updateFeedback(live)
        control.updateFeedback(done)
        assertTrue(control.permitsTerminalFeedback(done))
        assertFalse(control.permitsTerminalFeedback(done.copy(listKey = "older")))
        control.pause(true); assertFalse(control.permitsTerminalFeedback(done)); control.pause(false)
        control.reportPending(Any(), true) // stale lane survives the final draw
        control.setSettled(done, true) // no parent recomposition between settlement and motor callback
        assertTrue("Workflow work can still keep the pause control active", control.pending(done))
        assertFalse(control.permitsTerminalFeedback(done))
        control.reportPending(Any(), true)
        assertFalse(control.permitsTerminalFeedback(done))
        val historical = ReplyPresentationControl(done.listKey, false)
        historical.reportPending(Any(), true); historical.updateFeedback(done)
        assertFalse(historical.permitsTerminalFeedback(done))
    }

    @Test fun slowCharactersPulseSeparatelyAndFastOutputCannotBuildUpDebt() {
        var time = 0L
        var next: Pair<Runnable, Long>? = null
        val pulses = mutableListOf<Long>()
        val pacer = ReplyCharacterTicks({ time }, { r, at -> assertNull(next); next = r to at }, { next = null }) { pulses += time }
        fun fire() { val (r, at) = checkNotNull(next); next = null; time = maxOf(time, at); r.run() }
        pacer.offer(1); fire(); time = 120; pacer.offer(1); fire()
        time = 250; repeat(300) { pacer.offer(10) }; fire(); assertNull(next)
        assertEquals(listOf(0L, 120L, 250L), pulses)
        pacer.offer(20); assertNull(next)
        time += 120; pacer.offer(1); time += 192; fire(); assertNull(next)
        assertEquals(3, pulses.size)
        pacer.offer(2); pacer.close(); assertNull(next)
    }

    @Test fun onlyAPaintedTerminalPrefixCanRetireThePreviousDeadlineForAnAppend() {
        val ink = MarkdownInk(0).apply { dynamicPlayback = true }
        val first = MarkdownTextBoundaries("搜")
        ink.acknowledgeDraw(0, 1)
        assertFalse(ink.drain(true, 0L, 1))
        ink.advance("搜", first, 1, .016)
        assertEquals(1.0, ink.position, 0.0)
        ink.paintPosition(0, 1, stopped = false)
        ink.reportDraw(0, 1, first)
        assertFalse(ink.drain(true, 4_000_000_000L, 944))
        assertEquals(1, ink.paintedLength(0))
        assertFalse(ink.drain(true, 4_199_999_999L, 945))
        assertTrue(ink.drain(true, 4_200_000_000L, 945))
        assertEquals(1, ink.paintedLength(0))
        // The fill isn't a draw: appending again can't buy another 200ms.
        assertTrue(ink.drain(true, 4_200_000_001L, 946))
        assertEquals(1.0, ink.diagnosticDrawCursor, 0.0)
    }

    @Test fun onlyDeadlineFillPreparesAnExactFinalLeafWithoutFakingItsPaint() {
        val ink = MarkdownInk(0).apply { dynamicPlayback = true }
        ink.restorePrefix(459)
        assertFalse(ink.atDrainedEnd(0, 459))
        assertFalse(ink.drain(true, 0L, 1328))
        assertFalse(ink.drain(true, 199_999_999L, 1328))
        assertFalse(ink.atDrainedEnd(0, 1328))
        val cursor = ink.diagnosticDrawCursor
        assertTrue(ink.drain(true, 200_000_000L, 1328))
        assertTrue(ink.atDrainedEnd(0, 1328))
        assertTrue(ink.atDrainedEnd(459, 869))
        assertFalse(ink.atDrainedEnd(459, 870))
        assertFalse(ink.atDrainedEnd(0, 1327))
        assertFalse(ink.pastTable(0, 1328))
        assertFalse(ink.pendingDrainBatch(1328))
        assertEquals(cursor, ink.diagnosticDrawCursor, 0.0)
        assertEquals(0, ink.paintedLength(0))
        assertFalse(ink.hasPaintedGlyph)
        ink.detached = true
        assertFalse(ink.atDrainedEnd(0, 1328))
        ink.detached = false
        ink.drain(false, 0L, 0)
        assertFalse(ink.atDrainedEnd(0, 1328))
    }

    @Test fun terminalNativeBatchMustMatchInkAndCannotCreditLayoutOrSilentFill() {
        val text = "正".repeat(806)
        val bounds = MarkdownTextBoundaries(text)
        val ink = MarkdownInk(0).apply { dynamicPlayback = true }
        ink.linePacing.measured(0, text.length, (17 until text.length step 17).toList())
        var ticks = 0
        ink.onGlyphDrawn = { ticks += it }
        ink.acknowledgeDraw(0, 1)
        assertFalse(ink.drain(true, 0L, text.length))
        ink.advance(text, bounds, text.length, .016)
        assertTrue(ink.pendingDrainBatch(51))
        assertFalse(ink.pendingDrainBatch(1))
        assertFalse(ink.pendingDrainBatch(102))
        assertEquals(51, ink.layoutEnd(text.length, false))
        assertEquals(0, ticks)
        ink.paintPosition(0, 1, false)
        ink.reportDraw(0, 1, bounds)
        assertFalse(ink.canStep(text, text.length))
        assertEquals(0, ticks)
        ink.paintPosition(0, 51, false)
        ink.reportDraw(0, 51, bounds)
        assertEquals(1, ticks)
        assertFalse(ink.pendingDrainBatch(51))
        ink.advance(text, bounds, text.length, .064)
        assertTrue(ink.pendingDrainBatch(102))
        ink.paintPosition(0, 102, false)
        ink.reportDraw(0, 102, bounds)
        assertEquals(2, ticks)
        assertTrue(ink.drain(true, 200_000_000L, text.length))
        assertFalse(ink.pendingDrainBatch(text.length))
        ink.reportDraw(0, text.length, bounds)
        assertEquals(2, ticks)
    }

    @Test fun drawnBatchFiresBeforeSlowTraversalAndNeverReplaysTheSilentFill() {
        var time = 0L
        val pulses = mutableListOf<Long>()
        val ticks = ReplyCharacterTicks({ time }, { _, _ -> fail("Already drawing on main") }, {},
            inMainDraw = { true }) { pulses += time }
        val text = "字\n".repeat(30)
        val bounds = MarkdownTextBoundaries(text)
        val ink = MarkdownInk(0).apply { dynamicPlayback = true; onGlyphDrawn = ticks::offer }
        ink.acknowledgeDraw(0, text.length)
        ink.advance(text, bounds, text.length, .016)
        assertTrue(pulses.isEmpty())
        ink.reportDraw(0, 6, bounds)
        assertEquals(listOf(0L), pulses)
        time = 40L
        ticks.offer(1)
        time = 162L
        ink.reportDraw(0, 6, bounds)
        assertEquals(listOf(0L), pulses)
        ink.acknowledgeDraw(0, text.length)
        ink.advance(text, bounds, text.length, .162)
        ink.reportDraw(0, 12, bounds)
        assertEquals(listOf(0L, 162L), pulses)
        ink.restorePrefix(text.length)
        time = 240L
        ink.reportDraw(0, text.length, bounds)
        ticks.close()
        ticks.offer(1)
        assertEquals(2, pulses.size)
    }

    @Test fun callbackWorkCannotShortenTheNextMotorInterval() {
        var time = 0L
        var next: Pair<Runnable, Long>? = null
        val pulses = mutableListOf<Long>()
        val pacer = ReplyCharacterTicks({ time }, { r, at -> assertNull(next); next = r to at }, { next = null }) {
            time += 12L
            pulses += time
        }
        fun fire() {
            val (r, at) = checkNotNull(next)
            next = null
            time = maxOf(time, at)
            r.run()
        }
        pacer.offer(3)
        fire(); assertNull(next)
        time = 61; pacer.offer(1); assertNull(next)
        time = 62; pacer.offer(1); fire()
        time = 124; pacer.offer(1); fire()
        assertEquals(listOf(12L, 74L, 136L), pulses)
        assertTrue(pulses.zipWithNext().all { (a, b) -> b - a >= ReplyCharacterTicks.PERIOD })
        assertNull(next)
        pacer.close()
    }

    private class Fixture {
        var now = 1000L
        val requests = mutableListOf<HapticRequest>()
        val engine = HapticEngine(HapticClock { now })
        val owner = engine.attach("c", object : HapticPort {
            override fun play(request: HapticRequest): HapticDelivery {
                requests += request
                return HapticDelivery.PLAYED
            }
            override fun cancel() = Unit
        }, resumed = true)
        val motion = MarkdownTypingState(listOf(MarkdownTypingSource("final", "")))
        var advances = 0
        fun target(text: String, streaming: Boolean = true, terminal: Boolean = false) =
            checkNotNull(motion.update(listOf(MarkdownTypingPart(MarkdownTypingSource("final", text), text.length)),
                0, streaming, terminal))
        fun frame(target: MarkdownTypingTarget, millis: Long, limit: Int = target.total): Int {
            now = millis
            return motion.advance(target, millis * 1_000_000L, limit) { advances++; engine.visibleAdvance(owner) }
        }
    }

    @Test fun frameGrowthUsesExistingGlobalThrottleWithoutNetworkDoubleTicks() {
        val f = Fixture()
        val target = f.target("x".repeat(200))
        f.engine.backgroundOutput(f.owner, 36)
        assertTrue(f.requests.isEmpty())
        assertEquals(0, f.frame(target, 1000, 0))
        assertTrue(f.requests.isEmpty())
        assertEquals(0, f.advances)
        f.frame(target, 1016); assertEquals(1, f.requests.size)
        f.frame(target, 1032); assertEquals(1, f.requests.size)
        f.frame(target, 1048); assertEquals(2, f.requests.size)
        assertEquals(3, f.advances)
        assertEquals(2, f.requests.size)
        assertTrue(f.requests.all { it.kind == HapticKind.TICK })
        f.engine.drain()
        assertEquals(2, f.requests.size)
    }

    @Test fun terminalArrivalTypesWithOneFeedbackPerVisibleFrame() {
        val f = Fixture()
        val streaming = f.target("x".repeat(200))
        assertEquals(1, f.frame(streaming, 1000))
        val terminal = f.target("x".repeat(220), streaming = false, terminal = true)
        var shown = f.motion.visible(terminal)
        var time = 1016L
        while (shown < terminal.total && time < 5000L) {
            val before = f.advances
            val next = f.frame(terminal, time)
            assertEquals(before + if (next > shown) 1 else 0, f.advances)
            assertTrue(next in shown..terminal.total)
            shown = next
            time += 16
        }
        assertEquals(terminal.total, shown)
        assertTrue(f.advances > 1)
        val done = f.requests.size
        val advances = f.advances
        assertEquals(terminal.total, f.frame(terminal, time + 1000))
        assertEquals(advances, f.advances)
        f.engine.drain()
        assertEquals(done, f.requests.size)
    }

    @Test fun terminalVisibleChunksUseTheSameGlobalThrottleAndSettings() {
        val f = Fixture()
        f.motion.update(emptyList(), 0, streaming = false, terminal = false, live = true)
        val target = f.motion.update(listOf(MarkdownTypingPart(MarkdownTypingSource("final", "字".repeat(500)), 500)),
            0, streaming = false, terminal = true, paceTerminal = true)!!
        f.frame(target, 1000, 0)
        var admitted = 0
        for (time in 1016L..1320L step 16L) f.frame(target, time, ++admitted)
        val before = f.requests.size
        assertTrue(f.motion.visible(target) in 1..admitted)
        for (time in 1336L..2000L step 16L) f.frame(target, time, ++admitted)
        assertTrue(f.requests.size > before + 10)
        assertTrue(f.motion.visible(target) in 1..admitted)
        assertTrue(f.requests.all { it.kind == HapticKind.TICK })
        f.engine.updateSettings(HapticSettings(generation = false))
        val muted = f.requests.size
        for (time in 2016L..2200L step 16L) f.frame(target, time, ++admitted)
        assertEquals(muted, f.requests.size)
    }

    @Test fun historyReplacementStaleTargetAndResumeCatchupDoNotNotify() {
        val f = Fixture()
        val first = f.target("x".repeat(200))
        f.frame(first, 1000); f.frame(first, 1050)
        val before = f.advances
        val replacement = f.target("replacement")
        f.frame(first, 1100); f.frame(replacement, 1150)
        assertEquals(before, f.advances)
        val history = MarkdownTypingState(listOf(MarkdownTypingSource("final", "already shown")))
        val target = history.update(listOf(MarkdownTypingPart(MarkdownTypingSource("final", "already shown"), 13)), 13, true, false)!!
        history.advance(target, 1_000_000_000) { fail("history/resume baseline must stay silent") }
    }

    @Test fun liveSettingsGateAndIntensityAreNotDuplicatedInTheRenderer() {
        val f = Fixture(); val target = f.target("x".repeat(500))
        f.frame(target, 1000, 0); f.frame(target, 1050)
        val before = f.requests.size
        f.engine.updateSettings(HapticSettings(generation = false))
        f.frame(target, 1100); assertEquals(before, f.requests.size)
        f.engine.updateSettings(HapticSettings(touch = false))
        f.frame(target, 1150); assertEquals(before, f.requests.size)
        f.engine.updateSettings(HapticSettings(intensity = HapticIntensity.HIGH))
        f.frame(target, 1200)
        assertEquals(HapticIntensity.HIGH, f.requests.last().intensity)
        assertEquals(before + 1, f.requests.size)
    }

    @Test fun hiddenPausedBackgroundAndDetachedCannotPlayVisibleTicks() {
        val f = Fixture(); val target = f.target("x".repeat(500))
        f.frame(target, 1000, 0)
        f.engine.lifecycle(f.owner, resumed = true, visible = false)
        f.frame(target, 1050, 1)
        f.engine.lifecycle(f.owner, resumed = false, visible = true)
        f.frame(target, 1100, 2)
        f.engine.lifecycle(f.owner, resumed = true, visible = true)
        f.engine.setForeground(false); f.frame(target, 1150, 3)
        f.engine.setForeground(true); f.engine.detach(f.owner); f.frame(target, 1200, 4)
        assertEquals(0, f.requests.size)
    }
    @Test fun settlementCannotSilenceRetainedInkBeforeItsLastCharacter() {
        val live = ChatTurnUi.Assistant("reply", status = app.daiyu.android.domain.RunStatus.RUNNING)
        val done = live.copy(status = app.daiyu.android.domain.RunStatus.COMPLETED, finalText = "正文".repeat(100))
        val control = ReplyPresentationControl(live.listKey, true)
        control.updateFeedback(live)
        val lane = control.lane("body:reply", MarkdownParserIdentity(defaultMarkdownParser), 0L) { emptyList() }
        val source = MarkdownTypingSource("final", done.finalText)
        val part = backgroundInkPart(lane, source, source.text, DetachedLane.BODY)
        control.updateFeedback(done)
        control.setSettled(done, true)
        assertTrue(control.permitsTerminalFeedback(done))
        part.ink.detached = true
        part.ink.advanceDetached(part.text, part.boundaries, .016)
        control.setSettled(done, true)
        assertTrue("A layout completion is not the retained ink frontier", control.permitsTerminalFeedback(done))
        val motion = Any()
        control.reportPending(motion, true)
        repeat(200) { part.ink.advanceDetached(part.text, part.boundaries, .016) }
        control.setSettled(done, true)
        assertTrue(control.pending(done))
        assertFalse(control.permitsTerminalFeedback(done))
        control.reportPending(motion, false)
        assertFalse(control.pending(done))
        control.reportPending(Any(), true)
        control.updateFeedback(done)
        assertFalse("A stale layout token cannot rearm settled history", control.permitsTerminalFeedback(done))
    }

    @Test fun unpaintedBackgroundCursorSurvivesAppendAndReturnWithoutDuplicateDrawFeedback() {
        val lane = ReplyTypingLane(emptyList())
        val source = MarkdownTypingSource("body", "后台😀正文".repeat(40))
        val part = backgroundInkPart(lane, source, source.text, DetachedLane.BODY)
        assertNull(part.ink.resumePainted(source))
        assertSame(part.ink, part.ink.resumeDetached(source))
        part.ink.detached = true
        repeat(10) { part.ink.advanceDetached(part.text, part.boundaries, .016) }
        val frontier = part.ink.position
        val appended = source.copy(text = source.text + "新增")
        val next = backgroundInkPart(lane, appended, appended.text, DetachedLane.BODY)
        assertSame(part.ink, next.ink)
        assertEquals(frontier, next.ink.position, 0.0)
        assertNull(next.ink.resumeDetached(source))
        next.ink.detached = false
        val counts = mutableListOf<Int>()
        next.ink.onGlyphDrawn = { counts.add(it) }
        next.ink.reportDraw(0, next.boundaries.floor(frontier.toInt()), next.boundaries)
        assertTrue(counts.isEmpty())
        val replacement = backgroundInkPart(lane, source.copy(text = "替换"), "替换", DetachedLane.BODY)
        assertNotSame(next.ink, replacement.ink)
        assertEquals("Unrecognized live source must not snap to its end", 0.0, replacement.ink.position, 0.0)
    }

    @Test fun aNewInkSourceDoesNotInheritTheAlreadyAdmittedLayoutFrontier() {
        val source = MarkdownTypingSource("body", "新正文".repeat(100))
        val target = MarkdownTypingTarget(listOf(MarkdownTypingPart(source, source.text.length)),
            source.text.length, streaming = true, terminal = false)
        val frame = androidx.compose.runtime.mutableStateOf(MarkdownTypingFrame(target, target.total))
        val lane = ReplyTypingLane(emptyList())
        val publication = MarkdownPaintPublication(lane.inks)
        val live = MarkdownReveal(target, frame, exact = true, publication = publication,
            inkEnabled = true, inkBaseline = emptyMap())
        val ink = live.inkFor(source.id, false)
        assertEquals(0.0, ink.position, 0.0)
        assertEquals(source.text.length, live.limit(source.id))
        ink.paintPosition(0, source.text.length, false)
        ink.advance(source.text, MarkdownTextBoundaries(source.text), target.total, .016)
        assertEquals(3.84, ink.position, .000000001)
        assertSame(ink, live.inkFor(source.id, false))
        val history = MarkdownReveal(target, frame, exact = true, inkEnabled = true,
            inkBaseline = mapOf(source.id to target.total))
        assertEquals(target.total.toDouble(), history.inkFor(source.id, false).position, 0.0)
    }

    @Test fun firstExactParseAfterAPlaceholderTypesAndProducesDrawFeedback() {
        val text = "新正文逐字出现".repeat(32)
        for (windowed in listOf(false, true)) {
            val window = if (windowed) app.daiyu.android.MarkdownSourceWindow(text, 0, text.length) else null
            val source = MarkdownTypingSource("body", text, window)
            val requested = mapOf(source.id to source)
            val publication = MarkdownPaintPublication()
            val noParse = MarkdownReveal(null, androidx.compose.runtime.mutableStateOf(MarkdownTypingFrame(null, 0)),
                exact = false, publication = publication, inkEnabled = true,
                requestedSources = requested, inkBaseline = emptyMap())
            val placeholder = noParse.inkFor(source.id, false)
            assertEquals(0.0, placeholder.position, 0.0)
            val target = MarkdownTypingTarget(listOf(MarkdownTypingPart(source, text.length)), 0, true, false)
            val parsed = MarkdownReveal(target, androidx.compose.runtime.mutableStateOf(MarkdownTypingFrame(target, target.total)),
                exact = true, publication = publication, inkEnabled = true,
                requestedSources = requested, inkBaseline = emptyMap())
            assertSame(placeholder, parsed.inkFor(source.id, true))
            val ink = parsed.inkFor(source.id, false)
            assertNotSame(placeholder, ink)
            assertEquals(0.0, ink.position, 0.0)
            val ticks = mutableListOf<Int>()
            ink.onGlyphDrawn = { ticks.add(it) }
            val boundaries = MarkdownTextBoundaries(text)
            ink.paintPosition(0, text.length, false)
            ink.advance(text, boundaries, target.total, .016)
            val shown = boundaries.floor(ink.position.toInt())
            assertTrue(shown in 1 until text.length)
            ink.reportDraw(0, shown, boundaries)
            assertTrue(ticks.isNotEmpty())
        }
    }

    @Test fun exactRewriteOfExistingInkIsSilentAndLaterAppendUsesTheSameCursor() {
        val first = MarkdownTypingSource("body", "旧文字")
        val replacement = first.copy(text = "整段替换后的文字")
        val next = replacement.copy(text = replacement.text + "继续追加")
        val publication = MarkdownPaintPublication()
        fun reveal(source: MarkdownTypingSource): MarkdownReveal {
            val target = MarkdownTypingTarget(listOf(MarkdownTypingPart(source, source.text.length)),
                source.text.length, streaming = true, terminal = false)
            return MarkdownReveal(target, androidx.compose.runtime.mutableStateOf(MarkdownTypingFrame(target, target.total)),
                exact = true, publication = publication, inkEnabled = true,
                requestedSources = mapOf(source.id to source), inkBaseline = emptyMap())
        }
        val old = reveal(first).inkFor(first.id, false)
        assertEquals(0.0, old.position, 0.0)
        val rewritten = reveal(replacement)
        assertSame(old, rewritten.inkFor(first.id, true))
        val ink = rewritten.inkFor(first.id, false)
        assertNotSame(old, ink)
        assertEquals(replacement.text.length.toDouble(), ink.position, 0.0)
        val ticks = mutableListOf<Int>()
        ink.onGlyphDrawn = { ticks.add(it) }
        ink.reportDraw(0, replacement.text.length, MarkdownTextBoundaries(replacement.text))
        assertTrue(ticks.isEmpty())
        assertSame(ink, reveal(next).inkFor(first.id, false))
        assertEquals(replacement.text.length.toDouble(), ink.position, 0.0)
        ink.paintPosition(0, next.text.length, false)
        val boundaries = MarkdownTextBoundaries(next.text)
        ink.advance(next.text, boundaries, next.text.length, .05)
        val shown = boundaries.floor(ink.position.toInt())
        assertTrue(shown in replacement.text.length + 1 until next.text.length)
        ink.reportDraw(0, shown, boundaries)
        assertTrue(ticks.isNotEmpty())
    }

    @Test fun foregroundStaleParseDoesNotReplaceNewerBackgroundInk() {
        val prefix = MarkdownTypingSource("body", "前台旧解析")
        val full = prefix.copy(text = prefix.text + "后台已接收的新文字".repeat(8))
        val lane = ReplyTypingLane(emptyList())
        val background = backgroundInkPart(lane, full, full.text, DetachedLane.BODY)
        background.ink.detached = true
        repeat(7) { background.ink.advanceDetached(background.text, background.boundaries, .016) }
        background.ink.detached = false
        val frontier = background.ink.position
        val old = MarkdownTypingTarget(listOf(MarkdownTypingPart(prefix, prefix.text.length)), 0, true, false)
        val frame = androidx.compose.runtime.mutableStateOf(MarkdownTypingFrame(old, prefix.text.length))
        val render = MarkdownReveal(old, frame, exact = false, publication = MarkdownPaintPublication(lane.inks),
            requestedSources = mapOf(full.id to full))
        assertTrue(render.renderIsBehindInk("body", background.ink))
        assertSame(background.ink, render.inkFor("body", stopped = false))
        assertEquals(frontier, background.ink.position, 0.0)
        assertTrue(background.ink.hasRemaining)
        val rewritten = full.copy(text = "不同正文")
        assertFalse(background.ink.aheadOf(prefix, rewritten))
    }

    @Test fun backgroundCompletionClearsPresentationPauseOnlyAfterLastGrapheme() {
        val live = ChatTurnUi.Assistant("reply", status = app.daiyu.android.domain.RunStatus.RUNNING)
        val done = live.copy(status = app.daiyu.android.domain.RunStatus.COMPLETED, finalText = "前后台😀继续".repeat(20))
        val control = ReplyPresentationControl(live.listKey, true)
        val lane = control.lane("body:reply", MarkdownParserIdentity(defaultMarkdownParser), 0L) { emptyList() }
        val source = MarkdownTypingSource("final", done.finalText)
        val part = backgroundInkPart(lane, source, source.text, DetachedLane.BODY)
        control.reportPending(lane.motion, true)
        control.reportPending(part.ink, true)
        val narration = Any()
        control.reportPending(narration, true)
        control.settleBackgroundBody(done, lane)
        assertTrue(control.pending(done))
        part.ink.detached = true
        assertTrue(part.ink.advanceDetachedGraphemes(part.text, part.boundaries, .05) in 1..ReplyCharacterTicks.BURST)
        assertTrue(part.ink.position < part.text.length)
        repeat(200) { part.ink.advanceDetached(part.text, part.boundaries, .016) }
        control.settleBackgroundBody(done, lane)
        assertTrue("Other presentation lanes remain independent", control.pending(done))
        control.reportPending(narration, false)
        assertFalse(control.pending(done))
        assertTrue(control.needsComposerControls(done))
        control.settleBackgroundBody(done, lane)
        assertFalse(control.needsComposerControls(done))
        assertFalse("Background completion must not invent a foreground draw", control.hasTerminalDrawReceipt(done))
        control.reportPending(narration, true)
        assertFalse(control.needsComposerControls(done))
    }

    @Test fun detachedTerminalPresentationReleasesPauseWithoutInventingDraw() {
        val live = ChatTurnUi.Assistant("reply", status = app.daiyu.android.domain.RunStatus.RUNNING)
        val done = live.copy(status = app.daiyu.android.domain.RunStatus.COMPLETED, finalText = "正文已完成")
        val control = ReplyPresentationControl(live.listKey, true)
        val narration = Any()
        control.releaseDetachedControls(done)
        assertTrue("An unsettled projection must keep Pause", control.needsComposerControls(done))
        control.setSettled(done, true)
        control.reportPending(narration, true)
        control.releaseDetachedControls(done)
        assertTrue("Pending workflow narration must keep Pause", control.needsComposerControls(done))
        control.reportPending(narration, false)
        val revised = done.copy(finalText = "另一份快照")
        control.releaseDetachedControls(revised)
        assertTrue("The receipt must match the settled projection", control.needsComposerControls(done))
        assertTrue(control.canReleaseDetachedControls(done))
        control.releaseDetachedControls(done)
        assertFalse(control.needsComposerControls(done))
        assertFalse(control.needsComposerControls(revised))
        assertFalse(control.hasTerminalDrawReceipt(done))
        assertFalse(control.finished)
    }

    @Test fun backgroundDoesNotReplayBaselineOrFinishedReasoning() {
        val source = MarkdownTypingSource("body", "历史正文")
        val historical = backgroundInkPart(ReplyTypingLane(listOf(source)), source, source.text, DetachedLane.BODY)
        assertEquals(source.text.length.toDouble(), historical.ink.position, 0.0)
        val reason = backgroundInkPart(ReplyTypingLane(emptyList()), source, source.text, DetachedLane.ENDED_REASON)
        assertEquals(source.text.length.toDouble(), reason.ink.position, 0.0)
        val active = backgroundInkPart(ReplyTypingLane(emptyList()), source, source.text, DetachedLane.ACTIVE_REASON)
        assertEquals(0.0, active.ink.position, 0.0)
    }

}
