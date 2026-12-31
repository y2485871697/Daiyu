package app.daiyu.android.context

import app.daiyu.android.domain.*
import org.junit.Assert.*
import org.junit.Test
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

class ModelContextSummarizerContractTest {
    private val binding = SummaryModelBinding("provider", "summary")
    private fun checkpoint() = SummaryCheckpoint.sections.joinToString("\n") { "## $it\n- preserved fact" }
    private fun input(text: String) = CompressionInput(listOf(Message(MessageId("m"), ConversationId("c"),
        RunId("r"), "user", listOf(MessageBlock.Text("body", text)), RunStatus.COMPLETED)), "revision")
    private class Fixture(val replies: (Int) -> String) {
        val prompts = Collections.synchronizedList(mutableListOf<String>())
        private val count = AtomicInteger()
        val bindings get() = count.get()
        fun model(): BoundSummaryModel {
            count.incrementAndGet()
            return BoundSummaryModel(SummaryModelBinding("provider", "summary"), SummaryModelTransport { history, deadline ->
                deadline.check()
                val text = (history.single().blocks.single() as MessageBlock.Text).text
                assertTrue(text.toByteArray(Charsets.UTF_8).size <= 9600)
                val index = synchronized(prompts) { prompts.add(text); prompts.size }
                object : ModelSession {
                    override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                        assertTrue(outputs.isEmpty())
                        sink(ModelEvent.TextFinal("answer", replies(index)))
                    }
                    override fun cancel() {}
                }
            }, 4000, 2500, { SummaryRequestDeadline(120000) }, requireCheckpointFormat = true, inputLimitBytes = 9600)
        }
    }
    @Test fun cancellationDuringOpenCancelsReturnedSessionWithoutStartingNext() {
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val cancellation = ContextPreparationCancellation()
        val cancels = java.util.concurrent.atomic.AtomicInteger()
        val next = java.util.concurrent.atomic.AtomicInteger()
        val failure = java.util.concurrent.atomic.AtomicReference<Throwable?>()
        val model = BoundSummaryModel(binding, SummaryModelTransport { _, _ ->
            entered.countDown()
            check(release.await(5, java.util.concurrent.TimeUnit.SECONDS))
            object : ModelSession {
                override fun cancel() { cancels.incrementAndGet() }
                override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) { next.incrementAndGet() }
            }
        }, 4000, 2500, { SummaryRequestDeadline(120000) })
        val worker = Thread {
            try { ModelContextSummarizer(model, cancellation).summarize(input("facts")) }
            catch (caught: Throwable) { failure.set(caught) }
        }
        worker.start()
        try {
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            cancellation.cancel(); release.countDown(); worker.join(5000)
            assertFalse(worker.isAlive)
            assertTrue(failure.get() is java.util.concurrent.CancellationException)
            assertEquals(0, next.get()); assertEquals(1, cancels.get())
        } finally { cancellation.cancel(); release.countDown(); worker.join(5000) }
    }

    @Test fun strictEvidenceRepairAndMultiPartMergeRespectTheCheckpointTarget() {
        for (body in listOf("facts", "facts ".repeat(3800))) {
            val f = Fixture { if (it == 1) "invalid" else checkpoint() }
            val source = input(body).copy(checkpointTargetBytes = 375L)
            assertEquals(checkpoint(), ModelContextSummarizer(f.model(), ContextPreparationCancellation(), f::model)
                .summarize(source))
            assertTrue(f.prompts.all { it.contains("375 UTF-8 字节") })
            assertEquals(1, f.prompts.count { it.contains("只修复") })
            if (body.length > 100) assertTrue(f.prompts.last().contains("中间摘要顺序"))
        }
    }

    @Test fun shardRepairUsesItsOwnFailedLineAndDoesNotLeakIntoMerge() {
        val invalid = checkpoint().replace("\n## ", "\n\n## ").replace("## Files and Code", "## unknown")
        val f = Fixture { if (it == 1) invalid else checkpoint() }
        val result = ModelContextSummarizer(f.model(), ContextPreparationCancellation(), f::model)
            .summarize(input("facts ".repeat(3800)))
        assertEquals(checkpoint(), result)
        val repair = f.prompts.single { it.contains("校验失败：") }
        assertTrue(repair.contains("第7行标题无法识别"))
        assertTrue(repair.contains("第3节的标题行必须逐字写成「## Files and Code」"))
        assertTrue(f.prompts.last().contains("中间摘要顺序"))
        assertFalse(f.prompts.last().contains("校验失败："))
        assertEquals(f.prompts.size, f.bindings)
    }

    @Test fun validCheckpointUsesOneRequestAndNoTools() {
        val f = Fixture { checkpoint() }
        assertEquals(checkpoint(), ModelContextSummarizer(f.model(), ContextPreparationCancellation(), f::model).summarize(input("facts")))
        assertEquals(1, f.prompts.size); assertEquals(1, f.bindings)
    }
    @Test fun legacyCheckpointIsNormalizedWithoutARepairRequest() {
        val f = Fixture { SummaryCheckpoint.marker + "\n" + checkpoint() }
        assertEquals(checkpoint(), ModelContextSummarizer(f.model(), ContextPreparationCancellation(), f::model).summarize(input("facts")))
        assertEquals(1, f.prompts.size); assertEquals(1, f.bindings)
    }
    @Test fun invalidCheckpointGetsExactlyOneIndependentlyBoundRepair() {
        val f = Fixture { if (it == 1) "incomplete candidate" else checkpoint() }
        assertEquals(checkpoint(), ModelContextSummarizer(f.model(), ContextPreparationCancellation(), f::model).summarize(input("facts")))
        assertEquals(2, f.bindings); assertEquals(2, f.prompts.size)
        assertTrue(f.prompts.last().contains("只修复"))
    }
    @Test fun orderedRoutesRepairOnceBeforeFallbackWithFreshAdmissions() {
        for (replay in listOf(true, false)) for (repairWorks in listOf(true, false)) {
            val calls = mutableListOf<String>()
            val cancellation = ContextPreparationCancellation()
            var claims = 0
            fun port() = BoundSummaryUsagePort("c", { claims++ }) {}
            fun bind(route: String, usage: BoundSummaryUsagePort): BoundSummaryModel {
                val transport = SummaryModelTransport { history, _ ->
                    usage.claim()
                    val prompt = (history.last().blocks.single() as MessageBlock.Text).text
                    val repair = "校验失败：" in prompt
                    if (repair) {
                        assertEquals(1, history.size)
                        assertFalse(prompt.contains("source-only"))
                    } else assertEquals(replay, history.size > 1)
                    calls += "$route:$repair"
                    object : ModelSession {
                        override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) {
                            val ok = route == "B" || (repair && repairWorks)
                            sink(ModelEvent.TextFinal("answer", if (ok) checkpoint() else "## 未识别的标题"))
                        }
                        override fun cancel() = Unit
                    }
                }
                return BoundSummaryModel(SummaryModelBinding("provider", route), transport, 4000, 2500,
                    { SummaryRequestDeadline(10000) }, requireCheckpointFormat = true).also { model ->
                    model.rebind = { fresh -> bind(route, fresh) }
                }
            }
            val first = resolveSummaryQueue(listOf("A", "B"), port(), cancellation::check) { route, usage ->
                bind(route, checkNotNull(usage))
            }
            val result = OrderedSummary(first, cancellation::check, ::port, automatic = true) { current, next ->
                if (replay) HarnessContextSummarizer(current, cancellation, nextModel = next)
                else ModelContextSummarizer(current, cancellation, next)
            }.summarize(input("source-only"))
            assertEquals(checkpoint(), result)
            assertEquals(if (repairWorks) listOf("A:false", "A:true") else listOf("A:false", "A:true", "B:false"), calls)
            assertEquals(calls.size, claims)
        }
    }

    @Test fun orderedShardsRepairOnlyTheInvalidCheckpointBeforeMerging() {
        val f = Fixture { if (it == 1) "## unexpected" else checkpoint() }
        val first = f.model().also { it.fallback = SummaryFallback { error("unexpected fallback") } }
        val result = ModelContextSummarizer(first, ContextPreparationCancellation(), f::model)
            .summarize(input("facts ".repeat(3800)))
        assertEquals(checkpoint(), result)
        assertEquals(1, f.prompts.count { "校验失败：" in it })
        assertTrue("中间摘要顺序" in f.prompts.last())
        assertEquals(f.prompts.size, f.bindings)
    }

    @Test fun oversizedUnicodeEvidenceActuallyChunksAndMergesWithinEveryFullPromptBudget() {
        val f = Fixture { checkpoint() }
        val result = ModelContextSummarizer(f.model(), ContextPreparationCancellation(), f::model)
            .summarize(input("start:" + "facts 😀 中 ".repeat(1800) + ":end"))
        assertEquals(checkpoint(), result)
        assertTrue(f.prompts.size > 2); assertEquals(f.prompts.size, f.bindings)
        assertTrue(f.prompts.any { it.contains("start:") && it.contains("分片 1/") })
        assertTrue(f.prompts.any { it.contains(":end") })
        assertTrue(f.prompts.last().contains("中间摘要"))
        assertTrue(f.prompts.all { !it.contains('\uFFFD') })
    }
    @Test fun invalidRepairAndFailedSecondChunkDoNotReturnPartialSummary() {
        val f = Fixture { "still invalid" }
        try {
            ModelContextSummarizer(f.model(), ContextPreparationCancellation(), f::model).summarize(input("facts"))
            fail("invalid checkpoint accepted")
        } catch (_: IllegalArgumentException) {}
        assertEquals(2, f.prompts.size)
        val broken = Fixture { if (it == 2) error("second chunk failed") else checkpoint() }
        try {
            ModelContextSummarizer(broken.model(), ContextPreparationCancellation(), broken::model)
                .summarize(input("x".repeat(30000)))
            fail("partial summary accepted")
        } catch (failure: IllegalStateException) { assertEquals("second chunk failed", failure.message) }
        assertTrue(broken.prompts.size >= 2)
        assertTrue(broken.prompts.none { it.contains("中间摘要顺序") })
        assertEquals(broken.prompts.size, broken.prompts.distinct().size)
    }
    @Test fun tooManySourceChunksFailsBeforeAnyPostAndCancellationNeverOpens() {
        val f = Fixture { checkpoint() }
        // Exceed 32 full windows even at the Harness density of four UTF-16 units per token.
        try {
            ModelContextSummarizer(f.model(), ContextPreparationCancellation(), f::model).summarize(input("中".repeat(32 * 2500 * 4 + 1)))
            fail("too many chunks accepted")
        } catch (_: IllegalArgumentException) {}
        assertTrue(f.prompts.isEmpty())
        val cancellation = ContextPreparationCancellation().also { it.cancel() }
        try { ModelContextSummarizer(f.model(), cancellation, f::model).summarize(input("facts")); fail("cancelled") }
        catch (_: java.util.concurrent.CancellationException) {}
        assertTrue(f.prompts.isEmpty())
    }
}
