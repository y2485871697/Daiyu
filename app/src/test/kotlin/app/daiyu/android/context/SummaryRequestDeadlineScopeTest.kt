package app.daiyu.android.context

import app.daiyu.android.domain.*
import org.junit.Assert.*
import org.junit.Test

class SummaryRequestDeadlineScopeTest {
    private fun checkpoint() = SummaryCheckpoint.sections.joinToString("\n") { "## $it\n- preserved fact" }
    private fun input(text: String) = CompressionInput(listOf(Message(MessageId("m"), ConversationId("c"),
        RunId("r"), "user", listOf(MessageBlock.Text("body", text)), RunStatus.COMPLETED)), "revision")

    private class ClockedModel(private val elapsedMillis: (Int) -> Long, private val reply: (Int) -> String) {
        var now = 0L
        var bindings = 0
        var starts = 0
        var cancellations = 0
        val deadlines = mutableListOf<SummaryRequestDeadline>()
        fun model(): BoundSummaryModel {
            bindings++
            return BoundSummaryModel(SummaryModelBinding("provider", "summary"), SummaryModelTransport { _, deadline ->
                deadline.check()
                assertEquals(120_000L, deadline.remainingMillis())
                deadlines += deadline
                val index = deadlines.size
                object : ModelSession {
                    override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                        assertTrue(outputs.isEmpty())
                        now += elapsedMillis(index) * 1_000_000
                        sink(ModelEvent.TextFinal("answer", reply(index)))
                    }
                    override fun cancel() { cancellations++ }
                }
            }, 4000, 2500, { starts++; SummaryRequestDeadline(120_000) { now } }, requireCheckpointFormat = true)
        }
    }

    @Test fun sourceChunksAndMergeDoNotShareTheFirstRequestsBudget() {
        val f = ClockedModel({ 70_000 }) { checkpoint() }
        val original = input("start:" + "facts 😀 中 ".repeat(1800) + ":end")
        val result = HarnessContextSummarizer(f.model(), ContextPreparationCancellation(), nextModel = f::model).summarize(original)
        assertEquals(checkpoint(), SummaryCheckpoint.validate(result))
        assertTrue("Must exercise source chunks and a merge", f.deadlines.size > 2)
        assertTrue(f.now > 120_000_000_000L)
        assertEquals(f.deadlines.size, f.starts)
        assertEquals(f.starts, f.bindings)
        assertEquals(f.starts, f.cancellations)
        f.deadlines.zipWithNext().forEach { (before, after) -> assertNotSame(before, after) }
        assertTrue((original.originals.single().blocks.single() as MessageBlock.Text).text.endsWith(":end"))
    }

    @Test fun oneExpiredChunkStopsWithoutRetryingItOrOpeningTheRemainingChunks() {
        val f = ClockedModel({ if (it == 2) 120_000 else 70_000 }) { checkpoint() }
        try {
            ModelContextSummarizer(f.model(), ContextPreparationCancellation(), f::model)
                .summarize(input("facts 😀 中 ".repeat(1800)))
            fail("A single request must not outlive its original 120 seconds")
        } catch (failure: ModelRequestException) { assertEquals(ModelFailure.TIMEOUT, failure.failure) }
        assertEquals(2, f.starts)
        assertEquals(2, f.bindings)
        assertEquals(2, f.deadlines.size)
        assertEquals(2, f.cancellations)
    }

    @Test fun completedCandidateAndItsIndependentFormatRepairHaveSeparateBudgets() {
        val f = ClockedModel({ 70_000 }) { if (it == 1) "incomplete candidate" else checkpoint() }
        assertEquals(checkpoint(), ModelContextSummarizer(f.model(), ContextPreparationCancellation(), f::model)
            .summarize(input("facts")))
        assertEquals(2, f.starts)
        assertEquals(2, f.bindings)
        assertEquals(2, f.cancellations)
        assertNotSame(f.deadlines[0], f.deadlines[1])
    }
}
