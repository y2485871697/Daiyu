package app.daiyu.android.domain

import app.daiyu.android.domain.runtime.*
import org.junit.Assert.*
import org.junit.Test

/** Runs against the release runner on device, without a provider or real conversation data. */
class QueuedCompactionOrderTest {
    private val initial = Message(MessageId("answer"), ConversationId("c"), RunId("r"),
        Message.ASSISTANT_ROLE, emptyList(), RunStatus.RUNNING)
    private fun user(id: String) = initial.copy(id = MessageId(id), role = Message.USER_ROLE,
        blocks = listOf(MessageBlock.Text(id, id)), status = RunStatus.COMPLETED)
    private val events = mutableListOf<String>()
    private val histories = mutableListOf<List<String>>()
    private val receipts = mutableListOf<SupplementAdmission>()
    private lateinit var runner: ChatRunner
    private var duringSummary: () -> Unit = {}
    private val store = object : AtomicSupplementRuntimeStore {
        private var saved = false
        override fun commitCheckpoint(checkpoint: RunCheckpoint) {
            if (!saved && checkpoint.context?.compactions == 1) {
                assertTrue(checkpoint.supplements.isEmpty())
                assertEquals("summary", checkpoint.history.first().id.value)
                saved = true
                events += "saved"
            }
        }
        override fun commitSupplement(checkpoint: RunCheckpoint, supplement: Message) {
            assertFalse(runner.isCompacting())
            events += supplement.id.value
        }
        override fun reconcileCheckpoint(checkpoint: RunCheckpoint): RunCheckpoint = error("unexpected recovery")
    }

    private fun runQueue(automaticEnabled: Boolean = true, manual: Boolean = false, tool: Boolean = false): RunStatus {
        val runtime = object : RunContextRuntime {
            override val automatic = automaticEnabled
            override val windowTokens = 1000L
            override fun localTokens(history: List<Message>, tools: List<ToolDefinition>) = 100L
            override fun compact(history: List<Message>, billedTokens: Long?, localTokens: Long,
                request: RequestCheckpoint, observe: (ModelEvent.Usage) -> Unit,
                admit: () -> Unit, cancelled: () -> Boolean): List<Message> {
                assertTrue(runner.isCompacting())
                assertFalse(cancelled())
                assertTrue(receipts.isEmpty())
                assertEquals(listOf("old", "answer"), history.map { it.id.value })
                if (tool) assertEquals("result", history.last().blocks.filterIsInstance<MessageBlock.Tool>().single().result)
                admit()
                events += "summary"
                duringSummary()
                return listOf(user("summary")) + history.takeLast(1)
            }
            override fun finishedCompaction() { events += "finished" }
        }
        val model = ModelPort { history ->
            histories.add(MessageHistory.expand(history).map { it.id.value })
            val first = histories.size == 1
            object : ModelSession {
                override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                    if (!first) { sink(ModelEvent.TextFinal("end", "done")); return }
                    assertTrue(runner.admitSupplement(user("one"), receipts::add))
                    assertTrue(runner.admitSupplement(user("two"), receipts::add))
                    if (manual) assertTrue(runner.requestCompaction())
                    sink(ModelEvent.Usage(800, 1))
                    if (tool) sink(ModelEvent.ToolReady(ToolInvocation(ToolCallId("call"), "read", "{}")))
                    else sink(ModelEvent.TextFinal("start", "before"))
                }
                override fun cancel() = Unit
            }
        }
        runner = ChatRunner(model, object : ConversationStore { override fun save(message: Message) = Unit },
            BatteryTool { events += "tool"; "result" }, RunnerOptions(runtimeStore = store, contextRuntime = runtime)) {}
        return runner.run(initial, listOf(user("old"))).status
    }

    @Test fun appendDuringSummaryJoinsWaitingMessagesOnlyAfterSave() {
        duringSummary = {
            assertTrue(runner.admitSupplement(user("three"), receipts::add))
            assertTrue(receipts.isEmpty())
            assertTrue(runner.isCompacting())
        }
        assertEquals(RunStatus.COMPLETED, runQueue())
        assertEquals(listOf("summary", "saved", "finished", "one", "two", "three"), events)
        assertEquals(listOf("one", "two", "three").map { SupplementAdmission.Accepted(MessageId(it)) }, receipts)
        assertEquals(listOf("summary", "answer", "one", "two", "three"), histories.last())
    }

    @Test fun automaticSummaryIsSavedBeforeFifoAdmission() {
        assertEquals(RunStatus.COMPLETED, runQueue())
        assertEquals(listOf("summary", "saved", "finished", "one", "two"), events)
        assertEquals(listOf("one", "two").map { SupplementAdmission.Accepted(MessageId(it)) }, receipts)
        assertEquals(listOf(listOf("old"), listOf("summary", "answer", "one", "two")), histories)
    }

    @Test fun toolResultPrecedesManualSummaryEvenWithAutoDisabled() {
        assertEquals(RunStatus.COMPLETED, runQueue(automaticEnabled = false, manual = true, tool = true))
        assertEquals(listOf("tool", "summary", "saved", "finished", "one", "two"), events)
        assertEquals(2, histories.size)
    }

    @Test fun manualAndAutomaticTriggersShareOneSummary() {
        assertEquals(RunStatus.COMPLETED, runQueue(manual = true))
        assertEquals(listOf("summary", "saved", "finished", "one", "two"), events)
    }

    @Test fun withdrawalDuringCompressionDoesNotCancelSummaryOrSendWithdrawnMessage() {
        duringSummary = { assertTrue(runner.cancelSupplement(MessageId("one"))) }
        assertEquals(RunStatus.COMPLETED, runQueue(tool = true))
        assertEquals(listOf("tool", "summary", "saved", "finished", "two"), events)
        assertEquals(listOf(SupplementAdmission.Rejected(MessageId("one")), SupplementAdmission.Accepted(MessageId("two"))), receipts)
        assertEquals(listOf("summary", "answer", "two"), histories.last())
    }

    @Test fun withdrawingEntireQueueDoesNotOpenAnEmptyContinuation() {
        duringSummary = {
            assertTrue(runner.cancelSupplement(MessageId("one")))
            assertTrue(runner.cancelSupplement(MessageId("two")))
        }
        assertEquals(RunStatus.COMPLETED, runQueue())
        assertEquals(listOf("summary", "saved", "finished"), events)
        assertEquals(1, histories.size)
    }

    @Test fun stoppingDuringSummaryLeavesBothUsersUnsent() {
        duringSummary = { runner.stop() }
        assertEquals(RunStatus.STOPPED, runQueue())
        assertEquals(listOf("summary", "finished"), events)
        assertEquals(listOf("one", "two").map { SupplementAdmission.Rejected(MessageId(it)) }, receipts)
        assertEquals(1, histories.size)
    }

    @Test fun failedSummaryDoesNotCommitUsersOrStartAnotherRequest() {
        duringSummary = { error("summary failed") }
        assertEquals(RunStatus.FAILED, runQueue())
        assertEquals(listOf("summary", "finished"), events)
        assertEquals(listOf("one", "two").map { SupplementAdmission.Rejected(MessageId(it)) }, receipts)
        assertEquals(1, histories.size)
    }

    @Test fun noCompressionStillDrainsOnce() {
        assertEquals(RunStatus.COMPLETED, runQueue(automaticEnabled = false))
        assertEquals(listOf("one", "two"), events)
        assertEquals(listOf(listOf("old"), listOf("old", "answer", "one", "two")), histories)
    }
}
