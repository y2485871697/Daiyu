package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.runtime.AbstractApplier
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composition
import androidx.compose.runtime.CompositionLocalProvider
import app.daiyu.android.MarkdownBlock
import app.daiyu.android.MarkdownInline
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import app.daiyu.android.domain.ReportedReasoning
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
class WorkflowNarrationCompositionTest {
    @Test fun foldedReconnectBaselineConsumesHiddenEdgesButNotLaterLiveSteps() {
        val first = MessageContentUi.Tool(WorkStepUi("a", "A", "", WorkStepState.OK))
        val failed = MessageContentUi.Tool(WorkStepUi("b", "B", "", WorkStepState.FAILED))
        val thought = MessageContentUi.Reasoning(ReportedReasoning("c", "done"))
        val hidden = listOf(first, MessageContentUi.Text("n", "between"), failed, thought)
        val motions = WorkflowNodeMotions(hidden)
        repeat(2) { motions.suppress(hidden) }
        assertFalse(motions.appear("tool:a"))
        assertFalse(motions.complete("tool:a"))
        assertFalse(motions.fail("tool:b"))
        assertFalse(motions.complete("reasoning:c"))
        assertFalse(motions.connect(WorkflowEdge("tool:a", "tool:b")))
        assertFalse(motions.connect(WorkflowEdge("tool:a", "reasoning:c")))
        assertFalse(motions.reachedInBackground("tool:b"))
        motions.suppressBackground(hidden.take(3))
        assertTrue(motions.reachedInBackground("tool:b"))
        assertFalse(motions.reachedInBackground("reasoning:c"))
        assertFalse(motions.reachedInBackground("text:n"))
        val next = WorkflowEdge("reasoning:c", "tool:live")
        assertTrue(motions.connect(next))
        assertFalse(motions.connect(next))
        assertTrue(motions.appear("tool:live"))
    }

    @Test fun backgroundAdmissionRetainsOnlyReachedEntriesAcrossOtherRunningConversations() {
        val retention = ChatReplyPresentationRetention()
        val control = ReplyPresentationControl("reply", true)
        val steps = listOf(
            MessageContentUi.Tool(WorkStepUi("one", "One", "", WorkStepState.OK)),
            MessageContentUi.Text("narration", "Not yet presented"),
            MessageContentUi.Tool(WorkStepUi("two", "Two", "", WorkStepState.PENDING)),
        )
        retention.retain("conversation", "reply", control)
        val scope = control.workflowScope
        scope.advanceBackgroundEntry("reply", steps, through = 2)
        // Both pages had running replies, so their owning SideEffects would overwrite a global slot.
        val other = ReplyPresentationControl("reply", true)
        retention.retain("other-conversation", "reply", other)
        retention.retain("third-conversation", "third-reply", ReplyPresentationControl("third-reply", true))
        val rebuilt = WorkflowVisualAdmissions(setOf("reply"))
        rebuilt.attach("reply", requireNotNull(retention.find("conversation", "reply")).workflowScope)
        val restored = rebuilt.scope("reply", baseline = true)
        assertSame(scope, restored)
        val entries = restored.owner("reply", steps, running = true)
        assertEquals(2, entries.admittedCount(steps))
        assertTrue(entries.contains("tool:one"))
        assertFalse(entries.contains("tool:two"))
        assertFalse(restored.motions("reply", steps, running = true).appear("tool:one"))
        assertFalse(restored.motions("reply", steps, running = true).complete("tool:one"))
        assertFalse(restored.awaitsToolPaint("one"))
        assertTrue(restored.awaitsToolPaint("two"))
        assertFalse(restored.backgroundClosed("reply", steps))
        restored.closeInBackground("reply", steps)
        assertTrue(restored.backgroundClosed("reply", steps))
        assertFalse(restored.backgroundClosed("reply", steps.dropLast(1)))
        assertSame(other, retention.find("other-conversation", "reply"))
        assertNotSame(scope, other.workflowScope)
        assertNull(retention.find("conversation", "other-reply"))
    }

    @Test fun onlyMatchingCompletedBackgroundBoundariesAdmitTheNextRunningCard() {
        fun tool(id: String) = MessageContentUi.Tool(WorkStepUi(id, id, "", WorkStepState.OK))
        val row = "background"
        val turn = ChatTurnUi.Assistant(row, status = app.daiyu.android.domain.RunStatus.RUNNING,
            content = listOf(tool("one"), MessageContentUi.Text("a", "first"), tool("two"),
                MessageContentUi.Text("b", "second"), tool("three")))
        val sections = turn.workflowContent().presentationSections()
        val scope = WorkflowVisualScope(false)
        scope.closeInBackground(row, sections.first().steps)
        assertEquals(1, scope.backgroundSectionCount(row, sections))
        scope.finishBackgroundSection(row, sections.first())
        assertEquals(2, scope.backgroundSectionCount(row, sections))
        scope.finishBackgroundSection(workflowSectionKey(row, 1), sections[1])
        assertEquals(3, scope.backgroundSectionCount(row, sections))
        assertFalse(scope.backgroundClosed(workflowSectionKey(row, 2), sections.last().steps))
        assertEquals(1, scope.backgroundSectionCount("other", sections))
        val changed = sections.first().copy(body = listOf(MessageContentUi.Text("a", "changed")))
        assertEquals(1, scope.backgroundSectionCount(row, listOf(changed) + sections.drop(1)))
    }

    @Test fun reopenedWorkflowAdmitsOnlyTheReceivedSnapshotAcrossSections() {
        fun tool(id: String, state: WorkStepState) = MessageContentUi.Tool(WorkStepUi(id, id, "", state))
        val first = tool("first", WorkStepState.OK)
        val active = tool("active", WorkStepState.PENDING)
        val later = tool("later", WorkStepState.OK)
        val thought = ReportedReasoning("thought", "Ended before the first body")
        val earlierSteps = listOf(MessageContentUi.Reasoning(thought), first)
        val body = MessageContentUi.Text("between", "Separates the existing workflow sections")
        val pending = MessageContentUi.Text("pending", "Still waiting for the live tail boundary")
        val turn = ChatTurnUi.Assistant("reopen", status = app.daiyu.android.domain.RunStatus.RUNNING,
            content = earlierSteps + listOf(body, active, pending))
        val snapshot = turn.workflowContent()
        assertEquals(2, snapshot.presentationSections().size)
        val scope = ReplyPresentationControl(turn.listKey, true).workflowScope
        scope.restoreWorkflowSnapshot(turn.listKey, snapshot)
        val last = workflowSectionKey(turn.listKey, 1)
        assertTrue(scope.owner(turn.listKey, earlierSteps, running = true).contains("tool:first"))
        assertTrue(scope.handoff(turn.listKey, emptyList()).ready(thought))
        assertTrue(scope.backgroundClosed(turn.listKey, earlierSteps))
        assertTrue(scope.bodyWasReleased(turn.listKey))
        assertEquals(listOf(body.itemId), scope.reopenedBody(turn.listKey).map { it.id })
        assertTrue(scope.reopenedBody(last).isEmpty())
        assertEquals(listOf(pending), snapshot.presentationSections().last().admitAnswerTail(true).body)
        assertFalse(scope.bodyWasReleased(last))
        val live = scope.owner(last, listOf(active, later), running = true)
        assertTrue(live.contains("tool:active"))
        assertFalse(live.contains("tool:later"))
        val motion = scope.motions(last, listOf(active, later), running = true)
        assertFalse(motion.appear("tool:active"))
        assertTrue(motion.complete("tool:active"))
        assertTrue(motion.appear("tool:later"))
        assertFalse(scope.backgroundClosed(last, listOf(active)))
    }

    @Test fun reopeningBeforeTheRequestBoundaryDoesNotSpendUnseenAnswerInk() {
        val row = "reopened"
        val intro = MessageContentUi.Text("intro", "已显示的开场")
        val tool = MessageContentUi.Tool(WorkStepUi("tool", "Tool", "", WorkStepState.OK))
        val pending = MessageContentUi.Text("answer", "未显示的正文".repeat(180))
        val snapshot = ChatTurnUi.Assistant(row, status = app.daiyu.android.domain.RunStatus.RUNNING,
            content = listOf(intro, tool, pending)).workflowContent()
        val scope = ReplyPresentationControl(row, true).workflowScope
        val admissions = WorkflowVisualAdmissions(setOf(row))
        admissions.attach(row, scope)
        scope.restoreWorkflowSnapshot(row, snapshot)
        // The boundary arrives before the first body composition on a cache miss.
        admissions.attach(row, scope)
        val admitted = snapshot.admitAnswerTail(true)
        val sources = (admitted.leading + admitted.body).filterIsInstance<MessageContentUi.Text>()
            .map { MarkdownTypingSource(it.itemId, it.text) }
        val parts = sources.map { MarkdownTypingPart(it, it.text.length) }
        val restored = reopenedMarkdownInk(scope.reopenedBody(row), null, parts)
        assertEquals(mapOf(intro.itemId to intro.text.length), restored)
        val baseline = scope.bodyBaseline(row, sources).associate { it.id to it.text.length }
        val target = MarkdownTypingTarget(parts, 0, streaming = false, terminal = true, paceTerminal = true)
        val reveal = MarkdownReveal(target, mutableStateOf(MarkdownTypingFrame(target, target.total)),
            exact = true, inkEnabled = true, inkBaseline = baseline, reopenedInk = restored)
        assertEquals(intro.text.length.toDouble(), reveal.inkFor(intro.itemId, false).position, 0.0)
        val ink = reveal.inkFor(pending.itemId, false)
        assertEquals(0.0, ink.position, 0.0)
        ink.acknowledgeDraw(0, pending.text.length)
        ink.advance(pending.text, MarkdownTextBoundaries(pending.text), pending.text.length, 0.016)
        assertTrue(ink.position > 0 && ink.position < pending.text.length)
        assertSame(ink, reveal.inkFor(pending.itemId, false))
    }

    @Test fun retentionIsBoundedAndOnlyAnActivePageRefreshesRecency() {
        val retention = ChatReplyPresentationRetention(capacity = 2)
        val first = ReplyPresentationControl("reply-a", true)
        val second = ReplyPresentationControl("reply-b", true)
        val third = ReplyPresentationControl("reply-c", true)
        retention.retain("one", "reply-a", first)
        retention.retain("two", "reply-b", second)
        assertSame(first, retention.find("one", "reply-a"))
        retention.retain("three", "reply-c", third)
        assertNull(retention.find("one", "reply-a"))
        retention.retain("two", "reply-b", second)
        retention.retain("one", "reply-a", first)
        assertSame(first, retention.find("one", "reply-a"))
        assertSame(second, retention.find("two", "reply-b"))
        assertNull(retention.find("three", "reply-c"))
    }

    @Test fun retentionTraceLinksOnlySameConversationReplacementAndHidesKeys() {
        val trace = app.daiyu.android.diagnostics.ChatGeometryTrace
        val writes = mutableListOf<org.json.JSONObject>()
        val retention = ChatReplyPresentationRetention()
        val first = ReplyPresentationControl("first-private-row", true)
        val second = ReplyPresentationControl("second-private-row", true)
        val other = ReplyPresentationControl("other-private-row", true)
        trace.observe { if (it.optString("event") == "reply_retention_write") writes.add(it) }.use {
            retention.retain("first-private-conversation", "first-private-row", first)
            retention.retain("first-private-conversation", "first-private-row", first)
            retention.retain("second-private-conversation", "other-private-row", other)
            retention.retain("first-private-conversation", "second-private-row", second)
            assertNull(retention.find("first-private-conversation", "first-private-row"))
            assertSame(second, retention.find("first-private-conversation", "second-private-row"))
            assertSame(other, retention.find("second-private-conversation", "other-private-row"))
        }
        assertEquals(3, writes.size)
        assertTrue(writes[1].isNull("previous_reply"))
        assertEquals(writes[0].getLong("conversation"), writes[2].getLong("previous_conversation"))
        assertEquals(writes[0].getLong("row"), writes[2].getLong("previous_row"))
        assertEquals(first.diagnosticId, writes[2].getLong("previous_reply"))
        assertEquals(second.diagnosticId, writes[2].getLong("reply"))
        assertFalse(writes.toString().contains("private"))
    }

    @Test fun retentionLookupReportsHitAfterSwitchingToAnotherRunningChat() {
        val trace = app.daiyu.android.diagnostics.ChatGeometryTrace
        val events = mutableListOf<org.json.JSONObject>()
        val retention = ChatReplyPresentationRetention()
        val first = ReplyPresentationControl("private-row-a", true)
        val second = ReplyPresentationControl("private-row-b", true)
        trace.observe { if (it.optString("event").startsWith("reply_retention_")) events.add(it) }.use {
            assertNull(retention.find("private-conversation-a", "private-row-a"))
            retention.retain("private-conversation-a", "private-row-a", first)
            assertNull(retention.find("private-conversation-a", null))
            assertNull(retention.find("private-conversation-a", "private-row-other"))
            assertNull(retention.find("private-conversation-b", "private-row-b"))
            retention.retain("private-conversation-b", "private-row-b", second)
            assertSame(first, retention.find("private-conversation-a", "private-row-a"))
        }
        val lookups = events.filter { it.getString("event") == "reply_retention_lookup" }
        assertEquals(listOf("empty", "missing_key", "other_row", "other_conversation", "hit"),
            lookups.map { it.getString("result") })
        assertTrue(events.all { it.getLong("retention") == retention.diagnosticId })
        assertTrue(lookups.first().isNull("stored_reply"))
        assertTrue(lookups[1].isNull("row"))
        assertEquals(first.diagnosticId, lookups[1].getLong("stored_reply"))
        assertTrue(lookups[3].isNull("stored_reply"))
        val returned = lookups.last()
        assertEquals(returned.getLong("conversation"), returned.getLong("stored_conversation"))
        assertEquals(returned.getLong("row"), returned.getLong("stored_row"))
        assertEquals(first.diagnosticId, returned.getLong("stored_reply"))
        assertFalse(events.toString().contains("private"))
    }

    private class NoNodes : AbstractApplier<Unit>(Unit) {
        override fun insertBottomUp(index: Int, instance: Unit) = Unit
        override fun insertTopDown(index: Int, instance: Unit) = Unit
        override fun move(from: Int, to: Int, count: Int) = Unit
        override fun remove(index: Int, count: Int) = Unit
        override fun onClear() = Unit
    }

    @Test fun legacyNarrationOnlyAdvancesAfterVisibleAdmissionAndReopenIsSilent() = verifyNarration(true)
    @Test fun mixedNarrationOnlyAdvancesAfterVisibleAdmissionAndReopenIsSilent() = verifyNarration(false)

    private fun verifyNarration(plainText: Boolean) = runBlocking {
        val clock = BroadcastFrameClock()
        val recomposer = Recomposer(coroutineContext + clock)
        val runner = launch(clock, start = CoroutineStart.UNDISPATCHED) { recomposer.runRecomposeAndApplyChanges() }
        val composition = Composition(NoNodes(), recomposer)
        val thought = MessageContentUi.Reasoning(ReportedReasoning("thought", "thinking", 0L, 1L))
        val tool = MessageContentUi.Tool(WorkStepUi("tool", "lookup", "done", WorkStepState.OK))
        val steps = mutableStateOf<List<MessageContentUi>>(listOf(thought, tool))
        val admitted = mutableStateOf(false)
        val expanded = mutableStateOf(true)
        val paused = mutableStateOf(false)
        val running = mutableStateOf(true)
        val epoch = mutableStateOf(0L)
        var narration: WorkflowNarration? = null
        var advances = 0
        var time = 1_000_000_000L
        suspend fun frame() {
            Snapshot.sendApplyNotifications()
            repeat(12) { yield() }
            time += 16_000_000L
            if (clock.hasAwaiters) clock.sendFrame(time)
            repeat(12) { yield() }
        }
        suspend fun until(ready: () -> Boolean) = withTimeout(10_000) {
            while (!ready()) frame()
        }
        fun setText(text: String) {
            steps.value = listOf(thought, MessageContentUi.Text("narration", text), tool)
        }
        try {
            composition.setContent {
                // Keep receipt timestamps and the synthetic frame clock in the same time domain.
                CompositionLocalProvider(LocalMarkdownReceiptClock provides { time }) {
                    val sources = steps.value.filterIsInstance<MessageContentUi.Text>().map { MarkdownTypingSource(it.itemId, it.text) }
                    WorkflowNarrationContent(steps.value, plainText, sources, running.value,
                        paused.value, expanded.value, stopped = false, revealResetEpoch = epoch.value,
                        reasoningReady = { admitted.value }, onVisibleAdvance = { advances++ }) { narration = it }
                }
            }
            until { narration?.reveal?.settled == true }
            val text = "字".repeat(500)
            setText(text)
            repeat(40) { frame() }
            until { narration?.projection?.sources == listOf(text) }
            assertEquals(0, narration!!.reveal.limit("narration"))
            assertEquals(0, advances)
            admitted.value = true
            repeat(5) { frame() }
            assertTrue(narration!!.reveal.limit("narration") in 1 until text.length)
            assertTrue(advances > 0)
            until { narration!!.reveal.settled }
            assertEquals(text.length, narration!!.reveal.limit("narration"))

            expanded.value = false
            repeat(5) { frame() }
            val closedAdvances = advances
            setText(text + "旧".repeat(100))
            repeat(40) { frame() }
            assertEquals(closedAdvances, advances)
            expanded.value = true
            until { narration!!.reveal.settled }
            assertEquals(600, narration!!.reveal.limit("narration"))
            assertEquals(closedAdvances, advances)

            paused.value = true
            val resumedText = text + "旧".repeat(100) + "新".repeat(500)
            setText(resumedText)
            until { narration?.projection?.sources == listOf(resumedText) }
            repeat(40) { frame() }
            assertEquals(600, narration!!.reveal.limit("narration"))
            assertEquals(closedAdvances, advances)
            paused.value = false
            repeat(5) { frame() }
            val resumedLimit = narration!!.reveal.limit("narration")
            assertTrue("Resume must continue typing without paying paused time", resumedLimit in 601 until resumedText.length)
            assertTrue(advances > closedAdvances)
            running.value = false
            repeat(25) { frame() }
            until { narration!!.reveal.settled }
            assertEquals(1100, narration!!.reveal.limit("narration"))
            val completeAdvances = advances
            epoch.value++
            repeat(30) { frame() }
            assertEquals(completeAdvances, advances)
            assertEquals(1100, narration!!.reveal.limit("narration"))
        } finally { composition.dispose(); recomposer.close(); runner.cancelAndJoin() }
    }

    @Test fun closingNarrationRetainsItsPrefixAndReversalResumesTheSameOwner() = runBlocking {
        val clock = BroadcastFrameClock()
        val recomposer = Recomposer(coroutineContext + clock)
        val runner = launch(clock, start = CoroutineStart.UNDISPATCHED) { recomposer.runRecomposeAndApplyChanges() }
        val composition = Composition(NoNodes(), recomposer)
        val text = mutableStateOf("seed")
        val expanded = mutableStateOf(true)
        val exiting = mutableStateOf(false)
        val mounted = mutableStateOf(true)
        val running = mutableStateOf(true)
        var narration: WorkflowNarration? = null
        var advances = 0
        var time = 1_000_000_000L
        suspend fun frame() {
            Snapshot.sendApplyNotifications()
            repeat(12) { yield() }
            time += 16_000_000L
            if (clock.hasAwaiters) clock.sendFrame(time)
            repeat(12) { yield() }
        }
        suspend fun until(ready: () -> Boolean) = withTimeout(10_000) { while (!ready()) frame() }
        try {
            composition.setContent {
                if (mounted.value) {
                    val steps = listOf(MessageContentUi.Text("n", text.value))
                    WorkflowNarrationContent(steps, false, listOf(MarkdownTypingSource("n", text.value)),
                        running.value, paused = false, expanded = expanded.value, stopped = false,
                        revealResetEpoch = 0L, reasoningReady = { true }, onVisibleAdvance = { advances++ },
                        exiting = exiting.value) { narration = it }
                }
            }
            until { narration?.reveal?.settled == true }
            text.value += "字".repeat(500)
            until { advances > 0 }
            assertTrue(narration!!.reveal.limit("n") in 5 until text.value.length)
            val publication = narration!!.reveal.publication
            expanded.value = false; exiting.value = true
            frame()
            val visibleAtExit = narration!!.reveal.limit("n")
            val feedbackAtExit = advances
            assertSame("Exit must not replace the reveal with a full-text baseline", publication, narration!!.reveal.publication)
            assertTrue(visibleAtExit < text.value.length)
            text.value += "终".repeat(100)
            running.value = false
            until { narration!!.projection?.sources == listOf(text.value) }
            repeat(20) { frame() }
            assertEquals("A final snapshot cannot pay the unshown suffix during exit", visibleAtExit, narration!!.reveal.limit("n"))
            assertEquals(feedbackAtExit, advances)
            assertFalse(narration!!.reveal.settled)

            expanded.value = true; exiting.value = false
            until { advances > feedbackAtExit }
            assertSame(publication, narration!!.reveal.publication)
            assertTrue(narration!!.reveal.limit("n") in visibleAtExit + 1 until text.value.length)
            until { narration!!.reveal.settled }
            assertEquals(text.value.length, narration!!.reveal.limit("n"))

            expanded.value = false; exiting.value = true
            frame()
            mounted.value = false
            repeat(3) { frame() }
            text.value += "旧".repeat(100)
            val silent = advances
            val retiredPublication = narration!!.reveal.publication
            expanded.value = true; exiting.value = false; mounted.value = true
            until { narration!!.reveal.publication !== retiredPublication &&
                narration!!.projection?.sources == listOf(text.value) && narration!!.reveal.settled }
            assertEquals("A completed close still reopens as a silent baseline", text.value.length, narration!!.reveal.limit("n"))
            assertEquals(silent, advances)
        } finally { composition.dispose(); recomposer.close(); runner.cancelAndJoin() }
    }

    @Test fun terminalBeforeTheFullProjectionDoesNotSilentlyConsumeItsSuffix() = runBlocking {
        val clock = BroadcastFrameClock()
        val recomposer = Recomposer(coroutineContext + clock)
        val runner = launch(clock, start = CoroutineStart.UNDISPATCHED) { recomposer.runRecomposeAndApplyChanges() }
        val composition = Composition(NoNodes(), recomposer)
        val release = CountDownLatch(1)
        val parsing = AtomicBoolean()
        val full = "A" + "字".repeat(500)
        val text = mutableStateOf("A")
        val running = mutableStateOf(true)
        var narration: WorkflowNarration? = null
        var advances = 0
        var time = 1_000_000_000L
        val parser: (String) -> List<MarkdownBlock> = { source ->
            if (source == full) {
                parsing.set(true)
                check(release.await(10, TimeUnit.SECONDS))
            }
            listOf(MarkdownBlock.Paragraph(listOf(MarkdownInline.Text(source))))
        }
        suspend fun frame() {
            Snapshot.sendApplyNotifications()
            repeat(12) { yield() }
            time += 16_000_000L
            if (clock.hasAwaiters) clock.sendFrame(time)
            repeat(12) { yield() }
        }
        suspend fun until(ready: () -> Boolean) = withTimeout(10_000) { while (!ready()) frame() }
        try {
            composition.setContent {
                CompositionLocalProvider(LocalMarkdownParser provides parser) {
                    val steps = listOf(MessageContentUi.Text("n", text.value))
                    WorkflowNarrationContent(steps, false, listOf(MarkdownTypingSource("n", text.value)),
                        running.value, paused = false, expanded = true, stopped = false, revealResetEpoch = 0L,
                        reasoningReady = { true }, onVisibleAdvance = { advances++ }) { narration = it }
                }
            }
            until { narration?.reveal?.settled == true }
            text.value = full
            until { parsing.get() }
            running.value = false
            repeat(15) { frame() }
            assertEquals(1, narration!!.reveal.limit("n"))
            assertEquals(0, advances)
            assertFalse(narration!!.reveal.settled)
            release.countDown()
            until { narration!!.projection?.sources == listOf(full) }
            repeat(4) { frame() }
            assertTrue(narration!!.reveal.limit("n") in 2 until full.length)
            assertTrue(advances > 0)
            until { narration!!.reveal.settled }
            assertEquals(full.length, narration!!.reveal.limit("n"))
        } finally { release.countDown(); composition.dispose(); recomposer.close(); runner.cancelAndJoin() }
    }

    @Test fun replacementPausesTheObsoleteProjectionAndLaterAppendStillTypes() = runBlocking {
        val clock = BroadcastFrameClock()
        val recomposer = Recomposer(coroutineContext + clock)
        val runner = launch(clock, start = CoroutineStart.UNDISPATCHED) { recomposer.runRecomposeAndApplyChanges() }
        val composition = Composition(NoNodes(), recomposer)
        val parser: (String) -> List<MarkdownBlock> = { source ->
            listOf(MarkdownBlock.Paragraph(listOf(MarkdownInline.Text(source))))
        }
        fun projection(source: String) = MarkdownProjection(listOf(source), mapOf(source to parser(source)), parser)
        val first = "initial"
        val pending = first + "a".repeat(500)
        val replacement = "replacement"
        val next = replacement + "b".repeat(500)
        val text = mutableStateOf(first)
        val parsed = mutableStateOf<MarkdownProjection?>(projection(first))
        var reveal: MarkdownReveal? = null
        var advances = 0
        var time = 1_000_000_000L
        suspend fun frame() {
            Snapshot.sendApplyNotifications()
            repeat(12) { yield() }
            time += 16_000_000L
            if (clock.hasAwaiters) clock.sendFrame(time)
            repeat(12) { yield() }
        }
        suspend fun until(ready: () -> Boolean) = withTimeout(10_000) { while (!ready()) frame() }
        try {
            projectMarkdown(listOf(first), parser)
            composition.setContent {
                CompositionLocalProvider(LocalMarkdownParser provides parser) {
                    reveal = rememberMarkdownReveal(listOf(MarkdownTypingSource("r", text.value)), parsed.value,
                        streaming = true, terminal = false, allowBaselinePrefix = false,
                        onVisibleAdvance = { advances++ })
                }
            }
            until { reveal?.settled == true }
            text.value = pending
            parsed.value = projection(pending)
            until { advances > 0 }
            assertTrue(reveal!!.limit("r") in first.length + 1 until pending.length)

            text.value = replacement
            frame()
            val paused = advances
            val obsoleteVisible = reveal!!.limit("r")
            repeat(30) { frame() }
            assertEquals("Obsolete projection must not advance while replacement is pending", obsoleteVisible, reveal!!.limit("r"))
            assertEquals("Replacement must not leave the previous typing loop running", paused, advances)
            assertFalse(reveal!!.settled)

            parsed.value = projection(replacement)
            until { reveal!!.settled }
            assertEquals(replacement.length, reveal!!.limit("r"))
            assertEquals(paused, advances)
            text.value = next
            parsed.value = projection(next)
            until { advances > paused }
            assertTrue(reveal!!.limit("r") in replacement.length + 1 until next.length)
            until { reveal!!.settled }
            assertEquals(next.length, reveal!!.limit("r"))
        } finally { composition.dispose(); recomposer.close(); runner.cancelAndJoin() }
    }

    @Test fun newPlainWorkflowAdmitsReceivedToolsAndStopsNewAdmissionWhilePaused() = verifyVisualAdmission(true)
    @Test fun newMarkdownWorkflowAdmitsReceivedToolsAndStopsNewAdmissionWhilePaused() = verifyVisualAdmission(false)

    private fun verifyVisualAdmission(plainText: Boolean) = runBlocking {
        val clock = BroadcastFrameClock()
        val recomposer = Recomposer(coroutineContext + clock)
        val runner = launch(clock, start = CoroutineStart.UNDISPATCHED) { recomposer.runRecomposeAndApplyChanges() }
        val composition = Composition(NoNodes(), recomposer)
        val before = MessageContentUi.Text("before", "前".repeat(500))
        val firstTool = MessageContentUi.Tool(WorkStepUi("first", "lookup", "done", WorkStepState.OK))
        val after = MessageContentUi.Text("after", "后".repeat(500))
        val lastTool = MessageContentUi.Tool(WorkStepUi("last", "lookup", "done", WorkStepState.OK))
        val later = MessageContentUi.Tool(WorkStepUi("later", "lookup", "done", WorkStepState.OK))
        val steps = mutableStateOf<List<MessageContentUi>>(listOf(before, firstTool, after, lastTool))
        val admission = WorkflowVisualAdmissions(emptySet()).scope("turn", false).owner("owner", steps.value, true)
        val paused = mutableStateOf(true)
        val expanded = mutableStateOf(true)
        val mounted = mutableStateOf(true)
        var narration: WorkflowNarration? = null
        var advances = 0
        var time = 1_000_000_000L
        suspend fun frame() {
            Snapshot.sendApplyNotifications()
            repeat(12) { yield() }
            time += 16_000_000L
            if (clock.hasAwaiters) clock.sendFrame(time)
            repeat(12) { yield() }
        }
        suspend fun until(ready: () -> Boolean) = withTimeout(10_000) { while (!ready()) frame() }
        fun visible(item: MessageContentUi, index: Int) = narration!!.entryVisible(item.workflowKey(index))
        try {
            composition.setContent {
                if (mounted.value) {
                    val sources = steps.value.filterIsInstance<MessageContentUi.Text>().map { MarkdownTypingSource(it.itemId, it.text) }
                    WorkflowNarrationContent(steps.value, plainText, sources, running = true, paused = paused.value,
                        expanded = expanded.value, stopped = false, revealResetEpoch = 0L,
                        reasoningReady = { true }, onVisibleAdvance = { advances++ }, admission = admission) { value ->
                        narration = value
                        // The node-free fixture observes reveal state as a text leaf would,
                        // then acknowledges installation and draw only for admitted text.
                        val readySources = steps.value.mapIndexedNotNull { index, item ->
                            (item as? MessageContentUi.Text)?.takeIf {
                                value.entryVisible(it.workflowKey(index)) &&
                                    value.reveal.ready(it.itemId, it.text, it.markdownWindow)
                            }
                        }
                        androidx.compose.runtime.SideEffect {
                            readySources.forEach { source ->
                                value.reveal.presented(source.itemId)
                                value.reveal.drawn(source.itemId)
                            }
                        }
                    }
                }
            }
            until { narration != null }
            repeat(15) { frame() }
            assertFalse(visible(firstTool, 1))
            assertFalse(visible(lastTool, 3))
            assertEquals(0, narration!!.reveal.limit(before.itemId))
            assertEquals(0, advances)
            paused.value = false
            until { visible(firstTool, 1) && visible(lastTool, 3) }
            until { narration!!.reveal.ready(after.itemId, after.text) }
            assertEquals(before.text.length, narration!!.reveal.limit(before.itemId))
            assertEquals(after.text.length, narration!!.reveal.limit(after.itemId))
            assertTrue(advances > 0)

            paused.value = true
            frame()
            val frozen = advances
            val extended = after.copy(text = after.text + "新".repeat(100))
            steps.value = listOf(before, firstTool, extended, lastTool, later)
            until { narration!!.projection?.sources == listOf(before.text, extended.text) }
            repeat(15) { frame() }
            assertTrue("Already admitted cards remain visible while paused", visible(firstTool, 1))
            assertTrue(visible(lastTool, 3))
            assertFalse("A newly received tool must wait for resume", visible(later, 4))
            assertEquals(after.text.length, narration!!.reveal.limit(after.itemId))
            assertEquals(frozen, advances)
            paused.value = false
            until { visible(later, 4) && narration!!.reveal.ready(after.itemId, extended.text) }
            assertEquals(extended.text.length, narration!!.reveal.limit(after.itemId))

            expanded.value = false
            repeat(5) { frame() }
            val silent = advances
            expanded.value = true
            until { narration!!.reveal.settled }
            assertEquals(extended.text.length, narration!!.reveal.limit(after.itemId))
            assertEquals(silent, advances)
            mounted.value = false
            repeat(3) { frame() }
            mounted.value = true
            until { narration!!.reveal.settled }
            assertTrue(visible(later, 4))
            assertEquals(silent, advances)
        } finally { composition.dispose(); recomposer.close(); runner.cancelAndJoin() }
    }

    @Test fun receivedToolsWaitForActualNarrationDrawAfterProjection() = runBlocking {
        val clock = BroadcastFrameClock()
        val recomposer = Recomposer(coroutineContext + clock)
        val runner = launch(clock, start = CoroutineStart.UNDISPATCHED) { recomposer.runRecomposeAndApplyChanges() }
        val composition = Composition(NoNodes(), recomposer)
        val release = CountDownLatch(1)
        val parsing = AtomicBoolean()
        val before = MessageContentUi.Text("before", "pending narration")
        val tools = (1..3).map { MessageContentUi.Tool(WorkStepUi("tool-$it", "lookup", "done", WorkStepState.OK)) }
        val steps = listOf(before) + tools
        val admission = WorkflowVisualAdmission(emptyList(), animateFirstNarration = true)
        var narration: WorkflowNarration? = null
        val parser: (String) -> List<MarkdownBlock> = { source ->
            parsing.set(true)
            check(release.await(10, TimeUnit.SECONDS))
            listOf(MarkdownBlock.Paragraph(listOf(MarkdownInline.Text(source))))
        }
        var now = 1_000_000_000L
        suspend fun frame() {
            Snapshot.sendApplyNotifications(); repeat(24) { yield() }
            now += 16_000_000L
            if (clock.hasAwaiters) clock.sendFrame(now)
            repeat(24) { yield() }
        }
        suspend fun until(ready: () -> Boolean) = withTimeout(10_000) { while (!ready()) frame() }
        fun toolVisible() = admission.contains(tools.first().workflowKey(1))
        try {
            composition.setContent {
                CompositionLocalProvider(LocalMarkdownParser provides parser) {
                    WorkflowNarrationContent(steps, false, listOf(MarkdownTypingSource(before.itemId, before.text)),
                        running = true, paused = false, expanded = true, stopped = false, revealResetEpoch = 0L,
                        reasoningReady = { true }, onVisibleAdvance = {}, admission = admission) { narration = it }
                }
            }
            until { parsing.get() && narration != null }
            assertFalse(toolVisible())
            release.countDown()
            until { narration!!.reveal.ready(before.itemId, before.text) }
            narration!!.reveal.drawn(before.itemId)
            repeat(3) { frame() }
            assertFalse("A draw before source installation cannot admit a tool", toolVisible())
            narration!!.reveal.presented(before.itemId)
            repeat(3) { frame() }
            assertFalse("Composition without drawing cannot admit a tool", toolVisible())
            narration!!.reveal.drawn(before.itemId)
            until { toolVisible() }
            tools.forEachIndexed { index, tool -> assertTrue(narration!!.entryVisible(tool.workflowKey(index + 1))) }
        } finally { release.countDown(); composition.dispose(); recomposer.close(); runner.cancelAndJoin() }
    }

    @Test fun admittedToolsReleaseFollowingTextWithoutWaitingForLaterTools() {
        val before = MessageContentUi.Text("before", "visible")
        val first = MessageContentUi.Tool(WorkStepUi("first", "lookup", "done", WorkStepState.OK))
        val after = MessageContentUi.Text("after", "waiting")
        val last = MessageContentUi.Tool(WorkStepUi("last", "lookup", "done", WorkStepState.OK))
        val steps = listOf(before, first, after, last)
        val gate = WorkflowVisualAdmission(emptyList(), animateFirstNarration = true)
        assertEquals(setOf(after.itemId), gate.blockedText(steps))
        gate.admit(listOf(before.workflowKey(0), first.workflowKey(1)))
        assertTrue("An admitted tool must not remain a text barrier", gate.blockedText(steps).isEmpty())
        assertFalse(gate.contains(last.workflowKey(3)))
        val textAfterLast = MessageContentUi.Text("tail", "last barrier")
        assertEquals(setOf(textAfterLast.itemId), gate.blockedText(steps + textAfterLast))
        gate.admit(listOf(after.workflowKey(2), last.workflowKey(3)))
        assertTrue(gate.blockedText(steps + textAfterLast).isEmpty())
    }

    @Test fun newLiveBodyHasAnEmptyFirstBaselineButRemountAndHistoryStaySilent() {
        val sources = listOf(MarkdownTypingSource("answer", "first live chunk"))
        val owners = WorkflowVisualAdmissions(setOf("history"))
        assertEquals(sources, owners.scope("history", false).bodyBaseline("body", sources))
        val live = owners.scope("live", false)
        assertTrue(live.bodyBaseline("body", emptyList()).isEmpty())
        assertTrue("An empty mount before answer admission must not claim the baseline", live.bodyBaseline("body", sources).isEmpty())
        assertTrue("Reading a baseline again before paint must not promote the received answer", live.bodyBaseline("body", sources).isEmpty())
        live.bodyPresented("body", sources)
        assertEquals("A lazy remount must not replay a fully presented chunk", sources, live.bodyBaseline("body", sources))
        val appended = listOf(sources.single().copy(text = sources.single().text + " then more"))
        assertEquals("A remount must not baseline a suffix it has not presented", sources, live.bodyBaseline("body", appended))
        val terminal = owners.scope("terminal", false)
        assertTrue("A first hot terminal snapshot must still begin with no displayed body", terminal.bodyBaseline("body", sources).isEmpty())
        terminal.bodyPresented("body", sources)
        assertEquals("Remounting a presented terminal body is silent", sources, terminal.bodyBaseline("body", sources))
        assertEquals(sources, owners.scope("paged-terminal", false, live = false).bodyBaseline("body", sources))
        assertEquals(sources, owners.scope("restoring", true).bodyBaseline("body", sources))
    }

    @Test fun acceptedSendInFirstLayoutIsNotRestoredHistory() {
        val entries = WorkflowVisualAdmissions(setOf("old", "new"), sentReplyKey = "new")
        val text = listOf(MarkdownTypingSource("body", "首段"))
        val live = entries.scope("new", baseline = true)
        assertTrue(live.bodyBaseline("body", text).isEmpty())
        live.bodyPresented("body", text)
        assertEquals(text, live.bodyBaseline("body", text))
        assertEquals(text, entries.scope("old", baseline = true).bodyBaseline("body", text))
    }

    @Test fun restoredAndTerminalOwnersHaveSilentBaselinesAndSurviveLazyRemount() {
        val text = MessageContentUi.Text("text", "already visible")
        val tool = MessageContentUi.Tool(WorkStepUi("tool", "lookup", "done", WorkStepState.OK))
        val steps = listOf(text, tool)
        val sources = listOf(MarkdownTypingSource(text.itemId, text.text))
        val owners = WorkflowVisualAdmissions(setOf("restored"))
        val restored = owners.scope("restored", false).owner("owner", steps, true)
        assertTrue(restored.contains(tool.workflowKey(1)))
        assertEquals(sources, restored.initialBaseline(sources, false))
        val liveScope = owners.scope("live", false)
        val live = liveScope.owner("owner", steps, true)
        assertFalse(live.contains(tool.workflowKey(1)))
        assertTrue(live.initialBaseline(sources, false).isEmpty())
        live.admit(steps.mapIndexed { index, item -> item.workflowKey(index) })
        assertSame(live, liveScope.owner("owner", steps, true))
        assertEquals(sources, live.initialBaseline(sources, false))
        val terminal = owners.scope("terminal", false).owner("owner", steps, false)
        assertTrue(terminal.contains(tool.workflowKey(1)))
        assertEquals(sources, terminal.initialBaseline(sources, false))
        val collapsed = owners.scope("collapsed", false).owner("owner", steps, true)
        assertEquals(sources, collapsed.initialBaseline(sources, true))
    }

    @Test fun onlyTextAfterTheFirstUnreleasedThoughtIsBlocked() {
        val thought = ReportedReasoning("r", "thought")
        val before = MessageContentUi.Text("before", "visible")
        val after = MessageContentUi.Text("after", "waiting")
        val steps = listOf(before, MessageContentUi.Reasoning(thought), after)
        assertEquals(setOf("after"), workflowBlockedTextSources(steps) { false })
        assertTrue(workflowBlockedTextSources(steps) { true }.isEmpty())
    }

    @Test fun pauseAtApplyTimeAndCollapseCannotAdmitNewLiveTools() = runBlocking {
        val clock = BroadcastFrameClock()
        val recomposer = Recomposer(coroutineContext + clock)
        val runner = launch(clock, start = CoroutineStart.UNDISPATCHED) { recomposer.runRecomposeAndApplyChanges() }
        val composition = Composition(NoNodes(), recomposer)
        val control = ReplyPresentationControl(null, initiallyLive = true)
        val playback = ReplyPlayback(control, runtimePaused = false)
        val oldTool = MessageContentUi.Tool(WorkStepUi("old", "lookup", "done", WorkStepState.OK))
        val newTool = MessageContentUi.Tool(WorkStepUi("new", "lookup", "done", WorkStepState.OK))
        val steps = mutableStateOf<List<MessageContentUi>>(listOf(oldTool))
        val pauseDuringApply = mutableStateOf(false)
        val expanded = mutableStateOf(true)
        val admission = WorkflowVisualAdmission(emptyList(), animateFirstNarration = false)
        var time = 1_000_000_000L
        suspend fun frame() {
            Snapshot.sendApplyNotifications(); repeat(24) { yield() }
            time += 16_000_000L
            if (clock.hasAwaiters) clock.sendFrame(time)
            repeat(24) { yield() }
        }
        suspend fun until(ready: () -> Boolean) = withTimeout(10_000) { while (!ready()) frame() }
        try {
            composition.setContent {
                CompositionLocalProvider(LocalReplyPlayback provides playback) {
                    val shouldPause = pauseDuringApply.value
                    androidx.compose.runtime.SideEffect { if (shouldPause) control.pause(true) }
                    WorkflowNarrationContent(steps.value, false, emptyList(), running = true, paused = false,
                        expanded = expanded.value, stopped = false, revealResetEpoch = 0L,
                        reasoningReady = { true }, onVisibleAdvance = {}, admission = admission) { }
                }
            }
            until { admission.contains(oldTool.workflowKey(0)) }
            steps.value = listOf(oldTool, newTool)
            pauseDuringApply.value = true
            repeat(5) { frame() }
            assertTrue(control.pauseRequested)
            assertTrue(admission.contains(oldTool.workflowKey(0)))
            assertFalse("Admission must recheck pause at apply time", admission.contains(newTool.workflowKey(1)))
            expanded.value = false
            repeat(5) { frame() }
            assertFalse("Collapsing does not admit new live tools during pause", admission.contains(newTool.workflowKey(1)))
            expanded.value = true
            repeat(5) { frame() }
            assertTrue(admission.contains(oldTool.workflowKey(0)))
            assertFalse(admission.contains(newTool.workflowKey(1)))
            pauseDuringApply.value = false
            control.pause(false)
            until { admission.contains(newTool.workflowKey(1)) }
            assertTrue(admission.contains(oldTool.workflowKey(0)))
        } finally { composition.dispose(); recomposer.close(); runner.cancelAndJoin() }
    }
}
