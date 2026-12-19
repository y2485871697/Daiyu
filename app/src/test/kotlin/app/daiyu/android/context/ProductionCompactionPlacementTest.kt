package app.daiyu.android.context

import app.daiyu.android.domain.*
import app.daiyu.android.domain.context.CompressionPolicy
import app.daiyu.android.domain.runtime.*
import app.daiyu.android.timeline.*
import org.junit.Assert.*
import org.junit.Test

class ProductionCompactionPlacementTest {
    @Test fun waitingIsDeduplicatedAndClearedOnStopFailureAndEmptyBoundary() {
        val parent = Message(MessageId("assistant"), ConversationId("c"), RunId("r"),
            Message.ASSISTANT_ROLE, emptyList(), RunStatus.RUNNING)
        for (failure in listOf(false, true)) {
            val events = mutableListOf<CompressionActivity>()
            val runtime = ProductionRunContext(CompressionPolicy(true, 4096, reserveTokens = 64, tokenTail = true),
                parent, null, automatic = true, progress = { events += it })
            runtime.waitingForCompaction(parent)
            runtime.waitingForCompaction(parent)
            val waiting = events.single()
            assertTrue(waiting.running)
            assertTrue(waiting.waiting)
            assertFalse(waiting.succeeded)
            if (failure) runtime.failed("summary unavailable") else runtime.cancel()
            runtime.clearCompactionWaiting()
            runtime.finishedCompaction()
            runtime.clearCompactionWaiting()
            assertEquals(2, events.size)
            val terminal = events.last()
            assertEquals(waiting.id, terminal.id)
            assertEquals(waiting.anchor, terminal.anchor)
            assertFalse(terminal.running)
            assertFalse(terminal.waiting)
            assertFalse(terminal.succeeded)
            assertEquals(if (failure) "summary unavailable" else null, terminal.failure)
        }
    }

    @Test fun automaticWaitingHandsOffTheSameActivityAcrossTheConfigurationSnapshot() {
        val parent = Message(MessageId("assistant"), ConversationId("c"), RunId("r"),
            Message.ASSISTANT_ROLE, emptyList(), RunStatus.RUNNING)
        val history = (0..7).map { index -> parent.copy(id = MessageId("u$index"), runId = RunId("turn-$index"), role = Message.USER_ROLE,
            status = RunStatus.COMPLETED, blocks = listOf(MessageBlock.Text("body", "original evidence ".repeat(120)))) }
        val events = mutableListOf<CompressionActivity>()
        val reply = SummaryCheckpoint.sections.joinToString("\n") { "## $it\n- preserved" }
        val model = BoundSummaryModel(SummaryModelBinding("provider", "summary"), SummaryModelTransport { _, _ -> object : ModelSession {
            override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) { sink(ModelEvent.TextFinal("summary", reply)) }
            override fun cancel() {}
        } }, 20000, 15000, { SummaryRequestDeadline(10000) }, requireCheckpointFormat = true)
        val runtime = ProductionRunContext(CompressionPolicy(true, 4096, reserveTokens = 64, tokenTail = true),
            parent, null, automatic = true, progress = { events += it },
            runtimeSnapshot = { RuntimeCompressionConfiguration(true) { model } })
        runtime.waitingForCompaction(parent)
        val waiting = events.single()
        val selected = runtime.compressionSnapshot()
        selected.beginCompaction(parent)
        val request = RequestCheckpoint("summary", "attempt", "owner", RequestOperation.NEXT)
        val result = checkNotNull(selected.compact(history, null, selected.localTokens(history, emptyList()),
            request, {}, {}, { false }))
        assertTrue(result.isNotEmpty())
        assertEquals(2, events.size)
        val running = events.last()
        assertEquals(waiting.id, running.id)
        assertTrue(running.running)
        assertFalse(running.waiting)
        runtime.clearCompactionWaiting()
        assertEquals("Clearing the auto-wait must not remove a handed-off running activity", 2, events.size)
        selected.compactionApplied()
        selected.finishedCompaction()
        assertEquals(waiting.id, events.last().id)
        assertFalse(events.last().running)
        assertTrue(events.last().succeeded)
    }

    @Test fun manualWaitingUsesTheAdmittedIdentityThroughTheSameCompactionPath() {
        val parent = Message(MessageId("assistant"), ConversationId("c"), RunId("r"),
            Message.ASSISTANT_ROLE, emptyList(), RunStatus.RUNNING)
        val history = (0..7).map { index -> parent.copy(id = MessageId("u$index"), runId = RunId("turn-$index"), role = Message.USER_ROLE,
            status = RunStatus.COMPLETED, blocks = listOf(MessageBlock.Text("body", "original evidence ".repeat(120)))) }
        val waiting = CompressionActivity("manual-admitted", "c", 0, null, runId = "r", waiting = true)
        val events = mutableListOf(waiting)
        val reply = SummaryCheckpoint.sections.joinToString("\n") { "## $it\n- preserved" }
        val model = BoundSummaryModel(SummaryModelBinding("provider", "summary"), SummaryModelTransport { _, _ -> object : ModelSession {
            override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) { sink(ModelEvent.TextFinal("summary", reply)) }
            override fun cancel() {}
        } }, 20000, 15000, { SummaryRequestDeadline(10000) }, requireCheckpointFormat = true)
        val runtime = ProductionRunContext(CompressionPolicy(true, 4096, reserveTokens = 64, tokenTail = true),
            parent, { model }, automatic = false, progress = { events += it }, activityState = CompressionActivityState(waiting))
        runtime.beginCompaction(parent)
        val request = RequestCheckpoint("summary", "attempt", "owner", RequestOperation.NEXT)
        val result = checkNotNull(runtime.compact(history, null, runtime.localTokens(history, emptyList()),
            request, {}, {}, { false }))
        assertEquals(2, events.size)
        assertEquals(waiting.id, events.last().id)
        assertTrue(events.last().running)
        assertFalse(events.last().waiting)
        assertTrue(result.any { it.id.value == "summary-${waiting.id}" })
        runtime.compactionApplied()
        runtime.finishedCompaction()
        assertEquals(3, events.size)
        assertEquals(waiting.id, events.last().id)
        assertFalse(events.last().running)
        assertTrue(events.last().succeeded)
    }

    @Test fun videoEstimateSurvivesConfigurationSnapshotWithoutChangingCloudThreshold() {
        val owner = app.daiyu.android.media.video.MessageVideoOwner("c", "video-user")
        val reference = app.daiyu.android.media.video.MessageVideoReference(owner,
            "12345678-1234-1234-1234-123456789abc", "video/mp4", 987654, "ab".repeat(32), 1000, 32, 24)
        val inputs = listOf(app.daiyu.android.model.videos.MessageVideoInput(owner, listOf(reference)))
        val parent = Message(MessageId("assistant"), ConversationId("c"), RunId("r"),
            Message.ASSISTANT_ROLE, emptyList(), RunStatus.RUNNING)
        val user = parent.copy(id = MessageId(owner.messageId), role = Message.USER_ROLE, status = RunStatus.COMPLETED)
        val runtime = ProductionRunContext(CompressionPolicy(true, 4096, reserveTokens = 64, tokenTail = true),
            parent, null, automatic = true, videoInputs = inputs,
            runtimeSnapshot = { RuntimeCompressionConfiguration(true) { error("estimate never resolves summary model") } })
        val textOnly = DaiyuCompaction.request(listOf(user), emptyList(), "")
        assertEquals(textOnly + 1200, runtime.localTokens(listOf(user), emptyList()))
        val snapshot = runtime.compressionSnapshot()
        assertEquals(runtime.localTokens(listOf(user), emptyList()), snapshot.localTokens(listOf(user), emptyList()))
        assertEquals(runtime.pressureThresholdTokens, snapshot.pressureThresholdTokens)
        assertTrue(snapshot.canCompact)
        assertTrue(snapshot.automatic)
    }

    @Test fun videoSummaryUsesOpaqueProjectionAndLeavesOnlyTheRetainedOwnersInTheEstimate() {
        val owner = app.daiyu.android.media.video.MessageVideoOwner("c", "u0")
        val input = app.daiyu.android.model.videos.MessageVideoInput(owner, listOf(
            app.daiyu.android.media.video.MessageVideoReference(owner, "12345678-1234-1234-1234-123456789abc",
                "video/mp4", 987654, "ab".repeat(32), 1000, 32, 24)))
        val parent = Message(MessageId("assistant"), ConversationId("c"), RunId("r"),
            Message.ASSISTANT_ROLE, emptyList(), RunStatus.RUNNING)
        val history = (0..7).map { index -> parent.copy(id = MessageId("u$index"), runId = RunId("turn-$index"), role = Message.USER_ROLE,
            status = RunStatus.COMPLETED, blocks = listOf(MessageBlock.Text("body", "original evidence ".repeat(120)))) }
        val original = history.toList()
        var summaries = 0
        val reply = SummaryCheckpoint.sections.joinToString("\n") { "## $it\n- kept" }
        val runtime = ProductionRunContext(CompressionPolicy(true, 4096, reserveTokens = 64, tokenTail = true), parent, {
            BoundSummaryModel(SummaryModelBinding("provider", "summary"), SummaryModelTransport { inputHistory, _ ->
                assertTrue(inputHistory.flatMap { it.blocks }.filterIsInstance<MessageBlock.Text>().any {
                    it.text.contains("[embedded video; original retained, content not interpreted]") })
                object : ModelSession {
                    override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                        summaries++
                        sink(ModelEvent.TextFinal("summary", reply))
                    }
                    override fun cancel() {}
                }
            }, 20000, 15000, { SummaryRequestDeadline(10000) }, requireCheckpointFormat = true)
        }, automatic = true, videoInputs = listOf(input))
        val request = RequestCheckpoint("summary", "attempt", "owner", RequestOperation.NEXT)
        runtime.beginCompaction(parent)
        val result = checkNotNull(runtime.compact(history, null, runtime.localTokens(history, emptyList()), request, {}, {}, { false }))
        assertEquals(1, summaries)
        assertEquals(original, history)
        assertFalse(result.any { it.id.value == owner.messageId })
        assertEquals(DaiyuCompaction.request(result, emptyList(), ""), runtime.localTokens(result, emptyList()))
        runtime.compactionApplied()
        runtime.finishedCompaction()
    }

    @Test fun failureKeepsTheOriginalBoundaryAndPublishesOneTerminalActivity() {
        val parent = Message(MessageId("assistant"), ConversationId("c"), RunId("r"),
            Message.ASSISTANT_ROLE, emptyList(), RunStatus.RUNNING)
        val events = mutableListOf<CompressionActivity>()
        val runtime = ProductionRunContext(CompressionPolicy(true, 4096, reserveTokens = 64, tokenTail = true),
            parent, null, automatic = false, progress = { events += it })
        runtime.beginCompaction(parent)
        runtime.failed("连接网络失败")
        runtime.finishedCompaction()
        runtime.finishedCompaction()
        val failed = events.single()
        assertFalse(failed.running)
        assertEquals("连接网络失败", failed.failure)
        assertEquals(TimelineAnchor("c", "r", "assistant", 0), failed.anchor)
    }

    @Test fun startedCompressionFailureRetainsItsActivityIdAndDoesNotEmitAnotherTerminal() {
        val parent = Message(MessageId("assistant"), ConversationId("c"), RunId("r"),
            Message.ASSISTANT_ROLE, emptyList(), RunStatus.RUNNING)
        val history = (0..7).map { index -> parent.copy(id = MessageId("u$index"), runId = RunId("turn-$index"), role = Message.USER_ROLE,
            status = RunStatus.COMPLETED, blocks = listOf(MessageBlock.Text("body", "original evidence ".repeat(120)))) }
        val events = mutableListOf<CompressionActivity>()
        val failure = ModelRequestException(ModelFailure.NETWORK)
        val runtime = ProductionRunContext(CompressionPolicy(true, 4096, reserveTokens = 64, tokenTail = true), parent, {
            BoundSummaryModel(SummaryModelBinding("provider", "summary"), SummaryModelTransport { _, _ -> object : ModelSession {
                override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) { throw failure }
                override fun cancel() {}
            } }, 20000, 15000, { SummaryRequestDeadline(10000) })
        }, automatic = false, progress = { events += it })
        runtime.beginCompaction(parent)
        val request = RequestCheckpoint("summary", "attempt", "owner", RequestOperation.NEXT)
        assertSame(failure, assertThrows(ModelRequestException::class.java) {
            runtime.compact(history, null, runtime.localTokens(history, emptyList()), request, {}, {}, { false })
        })
        val started = events.single()
        runtime.failed(compressionFailureMessage(failure))
        runtime.finishedCompaction()
        assertEquals(listOf(started, started.copy(running = false, failure = failure.userMessage)), events)
    }

    @Test fun candidateKeepsFrozenOriginalSegmentAndActivityUntilRunnerAcceptsIt() {
        val parent = Message(MessageId("assistant"), ConversationId("c"), RunId("r"),
            Message.ASSISTANT_ROLE, emptyList(), RunStatus.RUNNING)
        val boundary = parent.copy(historySegments = listOf(
            MessageHistorySegment(parent.id, Message.ASSISTANT_ROLE, listOf(MessageBlock.Text("first", "first request"))),
            MessageHistorySegment(MessageId("supplement"), Message.USER_ROLE, listOf(MessageBlock.Text("user", "supplement"))),
            MessageHistorySegment(parent.id, Message.ASSISTANT_ROLE, listOf(MessageBlock.Text("second", "last request")))))
        val history = (0..7).map { index -> parent.copy(id = MessageId("u$index"), runId = RunId("turn-$index"), role = Message.USER_ROLE,
            status = RunStatus.COMPLETED, blocks = listOf(MessageBlock.Text("body", "original evidence ".repeat(120)))) }
        val events = mutableListOf<CompressionActivity>()
        val reply = SummaryCheckpoint.sections.joinToString("\n") { "## $it\n- kept" }
        val runtime = ProductionRunContext(CompressionPolicy(true, 4096, reserveTokens = 64, tokenTail = true), parent, {
            BoundSummaryModel(SummaryModelBinding("provider", "summary"), SummaryModelTransport { _, _ -> object : ModelSession {
                override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                    sink(ModelEvent.TextFinal("summary", reply))
                }
                override fun cancel() {}
            } }, 20000, 15000, { SummaryRequestDeadline(10000) }, requireCheckpointFormat = true)
        }, automatic = false, progress = { events += it })
        runtime.beginCompaction(boundary)
        val request = RequestCheckpoint("summary", "attempt", "owner", RequestOperation.NEXT)
        val result = checkNotNull(runtime.compact(history, null, runtime.localTokens(history, emptyList()), request, {}, {}, { false }))
        assertEquals(1, events.size)
        val started = events.single()
        assertTrue(started.running)
        assertEquals(TimelineAnchor("c", "r", "assistant", 1), started.anchor)
        assertEquals("summary-${started.id}", result.first().id.value)
        runtime.compactionApplied()
        runtime.finishedCompaction()
        assertEquals(listOf(started, started.copy(running = false, succeeded = true)), events)
        runtime.finishedCompaction()
        assertEquals(2, events.size)
    }
}
