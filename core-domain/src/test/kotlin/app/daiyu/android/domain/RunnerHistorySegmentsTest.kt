package app.daiyu.android.domain

import org.junit.Assert.*
import org.junit.Test

class RunnerHistorySegmentsTest {
    private fun initial() = Message(MessageId("a"),ConversationId("c"),RunId("r"),"assistant",emptyList(),RunStatus.RUNNING)
    private fun user(id: String) = initial().copy(id=MessageId(id),role="user",status=RunStatus.COMPLETED,
        blocks=listOf(MessageBlock.Text(id,id)))
    private val call = ToolInvocation(ToolCallId("call"),"lookup","{}")

    @Test fun cumulativeSnapshotReplacesAndPartialTailSurvivesUntilNextSnapshot() {
        val h=RunnerHistorySegments(initial())
        val first=initial().copy(blocks=listOf(MessageBlock.Tool(call)))
        h.replaceSessionProtocol(first,listOf("raw1"))
        val partial=first.copy(blocks=listOf(MessageBlock.Tool(call,"result"),MessageBlock.Text("t","partial")))
        val segments=h.project(partial).historySegments
        assertEquals(2,segments.size)
        assertEquals(listOf("raw1"),segments[0].protocolItems)
        assertEquals("result",(segments[0].blocks.single() as MessageBlock.Tool).result)
        assertEquals(listOf(MessageBlock.Text("t","partial")),segments[1].blocks)
        assertTrue(segments[1].protocolItems.isEmpty())
        h.replaceSessionProtocol(partial,listOf("raw1","result","raw2"))
        assertEquals(1,h.project(partial).historySegments.size)
        assertEquals(listOf("raw1","result","raw2"),h.project(partial).historySegments.single().protocolItems)
    }
    @Test fun reopenSealsRawAndUsersAndNewSessionCannotOverwriteOldRaw() {
        val h=RunnerHistorySegments(initial())
        val first=initial().copy(blocks=listOf(MessageBlock.Text("t","first")))
        h.replaceSessionProtocol(first,listOf("session1"))
        h.sealSession(first,listOf(user("u1"),user("u2")))
        val second=first.copy(blocks=first.blocks+MessageBlock.Text("t","second"))
        h.replaceSessionProtocol(second,listOf("session2"))
        val projected=h.project(second)
        assertEquals(listOf("assistant","user","user","assistant"),projected.historySegments.map { it.role })
        assertEquals(listOf(listOf("session1"),emptyList<String>(),emptyList<String>(),listOf("session2")),projected.historySegments.map { it.protocolItems })
        assertEquals(4,MessageHistory.expand(listOf(user("u1"),projected,user("u2"))).size)
    }
    @Test fun interruptedUnconfirmedToolIsNotReplayed() {
        val h=RunnerHistorySegments(initial())
        val partial=initial().copy(blocks=listOf(MessageBlock.Text("t","accepted"),MessageBlock.Tool(call)))
        val sealed=h.sealSession(partial,listOf(user("extra")))
        assertEquals(2,sealed.blocks.size)
        assertEquals(listOf(MessageBlock.Text("t","accepted")),sealed.historySegments.first().blocks)
    }
    @Test fun runnerPersistsSegmentsBeforeReopenAndDoesNotResubmitOutputs() {
        lateinit var runner:ChatRunner
        var saved:Message?=null;var opens=0;var batches=0
        val tool=BatteryTool { batches++;assertTrue(runner.supplement(user("extra")));"done" }
        val model=ModelPort { history ->
            opens++
            if(opens==2) {
                val expected=history.last()
                assertEquals(saved!!.historySegments,expected.historySegments)
                assertEquals(listOf("assistant","user"),MessageHistory.expand(history).map { it.role })
                assertEquals("done",(expected.historySegments.first().blocks.single() as MessageBlock.Tool).result)
            }
            object:ModelSession {
                override fun next(outputs:List<ToolOutput>,sink:(ModelEvent)->Unit) {
                    assertTrue(outputs.isEmpty())
                    if(opens==1) {sink(ModelEvent.ToolReady(call));sink(ModelEvent.ProtocolOutput(listOf("raw-call")))}
                    else sink(ModelEvent.TextFinal("t","answer"))
                }
                override fun cancel() {}
            }
        }
        runner=ChatRunner(model,object:ConversationStore {override fun save(message:Message) {saved=message}},tool,{})
        val result=runner.run(initial(),emptyList())
        assertEquals(RunStatus.COMPLETED,result.status);assertEquals(1,batches);assertEquals(2,opens)
        assertEquals(listOf("assistant","user","assistant"),result.historySegments.map { it.role })
        assertEquals(saved,result)
    }
    @Test fun boundarySaveFailureDoesNotOpenAnotherSession() {
        lateinit var runner:ChatRunner;var opens=0
        val store=object:ConversationStore {override fun save(message:Message) {
            if(message.historySegments.any { it.role=="user" }) error("disk")
        }}
        runner=ChatRunner(ModelPort { opens++;object:ModelSession {
            override fun next(outputs:List<ToolOutput>,sink:(ModelEvent)->Unit) {sink(ModelEvent.TextFinal("t","accepted"));runner.supplement(user("extra"))}
            override fun cancel() {}
        }},store,BatteryTool {"unused"},{})
        val result=runner.run(initial(),emptyList())
        assertEquals(1,opens);assertEquals(RunStatus.FAILED,result.status);assertTrue(result.error!!.startsWith("保存失败"))
    }
    @Test fun newStrictSegmentRulesRejectUserToolsEmptyIdsAndDuplicateTools() {
        val owner=initial()
        val invalid=listOf(
            MessageHistorySegment(MessageId("u"),"user",listOf(MessageBlock.Tool(call))),
            MessageHistorySegment(owner.id,"assistant",listOf(MessageBlock.Text("","text"))),
            MessageHistorySegment(owner.id,"assistant",listOf(MessageBlock.Tool(call),MessageBlock.Tool(call))),
            MessageHistorySegment(owner.id,"assistant",listOf(MessageBlock.Tool(call.copy(name=""))))
        )
        invalid.forEach { try {MessageHistory.validate(listOf(owner.copy(historySegments=listOf(it))));fail("accepted $it")} catch(_:IllegalArgumentException) {} }
        MessageHistory.validate(listOf(owner.copy(historySegments=listOf(
            MessageHistorySegment(owner.id,"assistant",listOf(MessageBlock.Tool(call))),
            MessageHistorySegment(owner.id,"assistant",listOf(MessageBlock.Tool(call)))))))
    }
    @Test fun interruptedConfirmedRawCannotReplayAnUnexecutedTool() {
        val h=RunnerHistorySegments(initial())
        val partial=initial().copy(blocks=listOf(MessageBlock.Text("t","accepted"),MessageBlock.Tool(call)))
        h.replaceSessionProtocol(partial,listOf("confirmed-raw-call"))
        val sealed=h.sealSession(partial,listOf(user("extra")))
        assertTrue(sealed.historySegments.first().protocolItems.isEmpty())
        assertEquals(listOf(MessageBlock.Text("t","accepted")),sealed.historySegments.first().blocks)
    }

    @Test fun runnerReopenDropsUnexecutedCallRawAndKeepsAcceptedText() {
        lateinit var runner:ChatRunner;var opens=0;var executions=0
        val model=ModelPort { history ->
            opens++
            if(opens==2) {
                val expanded=MessageHistory.expand(history)
                assertEquals(listOf("assistant","user"),expanded.map {it.role})
                assertEquals(listOf(MessageBlock.Text("t","accepted")),expanded.first().blocks)
                assertTrue(expanded.first().protocolItems.isEmpty())
                assertEquals(user("extra").blocks,expanded.last().blocks)
            }
            object:ModelSession {
                override fun next(outputs:List<ToolOutput>,sink:(ModelEvent)->Unit) {
                    assertTrue(outputs.isEmpty())
                    if(opens==1) {
                        sink(ModelEvent.TextFinal("t","accepted"));sink(ModelEvent.ToolReady(call))
                        sink(ModelEvent.ProtocolOutput(listOf("unexecuted-raw-call")))
                        assertTrue(runner.supplement(user("extra")))
                    } else sink(ModelEvent.TextFinal("last","answer"))
                }
                override fun cancel() {}
            }
        }
        runner=ChatRunner(model,object:ConversationStore {override fun save(message:Message) {}},BatteryTool {executions++;"must not execute"},{})
        val result=runner.run(initial(),emptyList())
        assertEquals(RunStatus.COMPLETED,result.status);assertEquals(2,opens);assertEquals(0,executions)
        assertTrue(result.historySegments.all {"unexecuted-raw-call" !in it.protocolItems})
    }

    @Test fun sharedReasoningBaseIsIdentityExactAndBatchForkCannotMutateEarlierSnapshots() {
        val history = RunnerHistorySegments(initial())
        val first = String(charArrayOf('a', 'b'))
        assertTrue(history.sameReasoningBase("r", null))
        history.acceptReasoning("r", first, final = false, blockOffset = 0, replace = true)
        val before = history.project(initial()).historySegments.single()
        assertTrue(history.sameReasoningBase("r", first))
        assertFalse(history.sameReasoningBase("r", String(first.toCharArray())))
        assertFalse(history.sameReasoningBase("r", null))
        val fork = history.fork()
        assertTrue(fork.sameReasoningBase("r", first))
        val joined = first + "c"
        fork.acceptReasoning("r", joined, final = false, blockOffset = 1, replace = true)
        assertTrue(fork.sameReasoningBase("r", joined))
        assertSame(first, before.reportedReasoning.single().text)
        assertTrue(history.sameReasoningBase("r", first))
        val next = fork.project(initial()).historySegments.single().reportedReasoning.single()
        assertSame(joined, next.text)
        assertEquals(0, next.blockOffset)
        assertEquals(before.reportedReasoning.single().activeSinceNanos, next.activeSinceNanos)
    }

    @Test fun checkpointKeepsEveryAnchorButInterruptedSealingExcludesPendingCallsBeforeIt() {
        val history = RunnerHistorySegments(initial())
        val message = initial().copy(blocks = listOf(MessageBlock.Text("t", "answer"), MessageBlock.Tool(call)))
        history.acceptReasoning("r", "step", final = false, blockOffset = 2)
        val checkpoint = history.project(message).historySegments.single()
        val sealed = history.sealSession(message, emptyList()).historySegments.single()
        assertEquals(2, checkpoint.blocks.size)
        assertEquals(2, checkpoint.reportedReasoning.single().blockOffset)
        assertEquals(1, sealed.blocks.size)
        assertEquals(1, sealed.reportedReasoning.single().blockOffset)
        assertNotNull(checkpoint.reportedReasoning.single().activeSinceNanos)
        assertNull(sealed.reportedReasoning.single().activeSinceNanos)
    }

    @Test fun timerAndLengthBelongToTheAcceptedBranchAcrossCorrectionsAndSeals() {
        var now = 0L
        val accepted = RunnerHistorySegments(initial()) { now }
        fun items(history: RunnerHistorySegments) = history.project(initial()).historySegments.last().reportedReasoning
        accepted.acceptReasoning("a", "x".repeat(1_999_999), false, 0)
        now = 3_000_000L
        val staged = accepted.fork()
        staged.acceptReasoning("b", "y", false, 0)
        assertEquals(3L, items(staged).first().elapsedMillis)
        assertNull(items(staged).first().activeSinceNanos)
        assertEquals(0L, items(accepted).single().activeSinceNanos)
        now = 6_000_000L
        try {
            staged.acceptReasoning("c", "z", false, 0)
            fail("fork must count all accepted characters")
        } catch (_: IllegalStateException) { }
        assertEquals(3_000_000L, items(staged).last().activeSinceNanos)
        staged.acceptReasoning("a", "short", false, 0, replace = true)
        assertEquals(3L, items(staged).last().elapsedMillis)
        assertEquals(6_000_000L, items(staged).first().activeSinceNanos)
        now = 8_000_000L
        staged.acceptReasoning("a", "final", true)
        assertEquals(5L, items(staged).first().elapsedMillis)
        assertTrue(items(staged).all { it.activeSinceNanos == null })
        accepted.finishReasoning()
        assertEquals(8L, items(accepted).single().elapsedMillis)
        accepted.sealSession(initial(), emptyList())
        accepted.acceptReasoning("new", "after", false, 0)
        assertEquals("after", items(accepted).single().text)
    }

    @Test fun discardedCallsRebaseAllAnchorsAndKeepProtocolBoundaryOwnership() {
        val history = RunnerHistorySegments(initial())
        val blocks = listOf(MessageBlock.Text("one", "a"), MessageBlock.Tool(call), MessageBlock.Text("two", "b"))
        for (offset in 0..3) history.acceptReasoning("r$offset", "text", false, offset)
        val projected = history.continueRequest(initial().copy(blocks = blocks), setOf(call.id), listOf("raw"), 2)
        val parts = projected.historySegments
        assertEquals(listOf(blocks.first(), blocks.last()), projected.blocks)
        assertEquals(listOf("r0"), parts.first().reportedReasoning.map { it.itemId })
        assertEquals(listOf("r1", "r2", "r3"), parts.last().reportedReasoning.map { it.itemId })
        assertEquals(listOf(0, 0, 1), parts.last().reportedReasoning.map { it.blockOffset })
        assertTrue(parts.all { part -> part.reportedReasoning.all { it.activeSinceNanos == null } })
    }
}
