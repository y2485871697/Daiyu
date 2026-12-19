package app.daiyu.android.context

import app.daiyu.android.domain.*
import org.junit.Assert.*
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class SummaryRequestDeadlineScopeTest {
    private fun checkpoint() = SummaryCheckpoint.sections.joinToString("\n") { "## $it\n- preserved fact" }
    private fun input(text: String) = CompressionInput(listOf(Message(MessageId("m"), ConversationId("c"),
        RunId("r"), "user", listOf(MessageBlock.Text("body", text)), RunStatus.COMPLETED)), "revision")

    private class ClockedModel(private val elapsedMillis: (Int) -> Long,
        private val silent: Boolean = false, private val reply: (Int) -> String) {
        @Volatile var now = 0L
        private val lock = Any()
        val bindings = AtomicInteger()
        val starts = AtomicInteger()
        val cancellations = AtomicInteger()
        val deadlines = Collections.synchronizedList(mutableListOf<SummaryRequestDeadline>())
        val prompts = Collections.synchronizedList(mutableListOf<String>())
        private val entered = CountDownLatch(2)
        fun model(): BoundSummaryModel {
            bindings.incrementAndGet()
            return BoundSummaryModel(SummaryModelBinding("provider", "summary"), SummaryModelTransport { history, deadline ->
                deadline.check()
                val index = synchronized(lock) {
                    deadlines += deadline
                    prompts += (history.last().blocks.single() as MessageBlock.Text).text
                    deadlines.size
                }
                object : ModelSession {
                    private val cancelled = AtomicBoolean()
                    override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                        assertTrue(outputs.isEmpty())
                        if (silent) {
                            entered.countDown()
                            assertTrue(entered.await(5, TimeUnit.SECONDS))
                            synchronized(lock) { now = 120_000_000_000L }
                            deadline.check()
                        }
                        synchronized(lock) {
                            now += elapsedMillis(index) * 1_000_000
                            // Production TerminalSession records genuinely new output before forwarding events.
                            deadline.recordProgress()
                            sink(ModelEvent.TextFinal("answer", reply(index)))
                        }
                    }
                    override fun cancel() {
                        if (cancelled.compareAndSet(false, true)) cancellations.incrementAndGet()
                    }
                }
            }, 4000, 2500, { starts.incrementAndGet(); SummaryRequestDeadline(120_000) { now } }, requireCheckpointFormat = true, inputLimitBytes = 9600)
        }
    }

    @Test fun sourceChunksAndMergeShareOneSlidingWindowAcrossMoreThanTwoMinutes() {
        val f = ClockedModel({ 70_000 }) { checkpoint() }
        val original = input("start:" + "facts 😀 中 ".repeat(1800) + ":end")
        val result = HarnessContextSummarizer(f.model(), ContextPreparationCancellation(), nextModel = f::model).summarize(original)
        assertEquals(checkpoint(), SummaryCheckpoint.validate(result))
        assertTrue("Must exercise source chunks and a merge", f.deadlines.size > 2)
        assertTrue(f.now > 120_000_000_000L)
        assertEquals(2, f.starts.get()) // One planning window, one shared batch window.
        assertEquals(f.deadlines.size, f.bindings.get())
        assertEquals(f.deadlines.size, f.cancellations.get())
        assertTrue(f.deadlines.all { it === f.deadlines.first() })
        assertTrue(f.prompts.last().contains("中间摘要顺序"))
        assertTrue((original.originals.single().blocks.single() as MessageBlock.Text).text.endsWith(":end"))
    }

    @Test fun silentBatchExpiresWithoutRetryingOrStartingMergeAndDrainsEveryOpenedSession() {
        val f = ClockedModel({ 0 }, silent = true) { error("no summary when the batch is idle") }
        val failure = assertThrows(ModelRequestException::class.java) {
            ModelContextSummarizer(f.model(), ContextPreparationCancellation(), f::model)
                .summarize(input("facts 😀 中 ".repeat(1800)))
        }
        assertEquals(ModelFailure.TIMEOUT, failure.failure)
        assertEquals(2, f.starts.get())
        assertTrue("At least two partitions must have started concurrently", f.deadlines.size >= 2)
        assertEquals(f.deadlines.size, f.cancellations.get())
        assertTrue(f.deadlines.all { it === f.deadlines.first() })
        assertTrue(f.prompts.none { it.contains("中间摘要顺序") })
        assertEquals(f.prompts.size, f.prompts.distinct().size)
    }

    @Test fun completedCandidateAndItsIndependentFormatRepairHaveSeparateBudgets() {
        val f = ClockedModel({ 70_000 }) { if (it == 1) "incomplete candidate" else checkpoint() }
        assertEquals(checkpoint(), ModelContextSummarizer(f.model(), ContextPreparationCancellation(), f::model)
            .summarize(input("facts")))
        assertEquals(2, f.starts.get())
        assertEquals(2, f.bindings.get())
        assertEquals(2, f.cancellations.get())
        assertNotSame(f.deadlines[0], f.deadlines[1])
    }
}
