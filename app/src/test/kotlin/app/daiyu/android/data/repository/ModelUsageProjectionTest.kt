package app.daiyu.android.data.repository

import org.junit.Assert.*
import org.junit.Test

class ModelUsageProjectionTest {
    @Test fun requestIdentityIncludesOwnerAndFoldHappensBeforeDateSelection() {
        val events = listOf(
            ModelUsageEvent(1, 5, 1, conversationId = "one", requestId = "same"),
            ModelUsageEvent(2, 7, 2, conversationId = "two", requestId = "same"),
            ModelUsageEvent(3, 9, 3, conversationId = "one", requestId = "same"))
        assertEquals(listOf(9L, 7L), events.collapsedByRound().map { it.inputTokens })
        val model = ModelUsageModelUi("m", "Model", 16, 5, 2, 1, events)
        assertNull(model.filtered(1, 1))
        val filtered = model.filtered(2, 3)!!
        assertEquals(16L, filtered.inputTokens); assertEquals(2, filtered.conversationCount)
    }
    @Test fun filterPreservesUnknownFieldsRatherThanPromotingThemToReportedZero() {
        val event = ModelUsageEvent(100, 0, 2, requestId = "one", inputReported = false, cachedReported = false)
        val model = ModelUsageModelUi("m", "Model", 0, 2, 0, 1, listOf(event), inputComplete = false, cachedComplete = false)
        val filtered = model.filtered(100, 100)!!
        assertFalse(filtered.inputComplete); assertFalse(filtered.cachedComplete); assertTrue(filtered.outputComplete)
        assertEquals(2L, filtered.outputTokens)
    }
    @Test fun cacheSubtotalsSurviveMissingFieldsWithoutChangingTotalsOrCoverage() {
        val events = listOf(
            ModelUsageEvent(100, 200, 70, 40, 10),
            ModelUsageEvent(200, 20, 3, cachedReported = false, creationReported = false),
        )
        val source = ModelUsageModelUi("m", "Model", 0, 0, 0, 0, events)
        val stats = UsageStatsSnapshot(tokenAccountingAvailable = true)
        fun metrics(vararg models: ModelUsageModelUi) = stats.modelTokens(ModelUsageSnapshot(
            listOf(ModelUsageProviderUi("p", "Provider", models.toList()))))
        val both = source.filtered(100, 200)!!
        assertEquals(170L, both.metrics.freshInput)
        assertEquals(metrics(both), both.metrics)
        assertEquals(293L, both.dailyAverageTokens)
        assertEquals(0L, both.conversationAverageTokens)
        assertEquals(40L, both.reportedCachedTokens)
        assertEquals(10L, both.reportedCreationTokens)
        assertFalse(both.cachedComplete)
        assertFalse(both.creationComplete)
        val missing = source.filtered(200, 200)!!.copy(id = "missing")
        val known = source.filtered(100, 100)!!
        assertEquals(0L, missing.reportedCachedTokens)
        assertEquals(0L, missing.reportedCreationTokens)
        assertEquals(0L, metrics(missing).reportedCached)
        assertEquals(40L, metrics(known).cached)
        for (aggregate in listOf(metrics(both), metrics(known, missing))) {
            assertEquals(40L, aggregate.reportedCached)
            assertEquals(10L, aggregate.reportedCreation)
            assertEquals(293L, aggregate.total)
            assertEquals(170L, aggregate.freshInput)
            assertNull(aggregate.cached)
            assertNull(aggregate.creation)
        }
    }

    @Test fun filteredProviderTotalsUseReportedReadsWithoutPromotingMissingFields() {
        fun provider(id: String, event: ModelUsageEvent) = ModelUsageProviderUi(id, id, listOf(
            ModelUsageModelUi("same", "Same", 0, 0, 0, 0, listOf(event, ModelUsageEvent(1, 100, 3, 20)))))
        val snapshot = ModelUsageSnapshot(listOf(
            provider("a", ModelUsageEvent(2, 166_000_000, 580_000, 144_000_000, creationReported = false)),
            provider("b", ModelUsageEvent(3, 512_000, 4_200, cachedReported = false, creationReported = false))))
        val stats = UsageStatsSnapshot(tokenAccountingAvailable = true)
        val total = stats.modelTokens(snapshot.filtered(2, 3))
        assertEquals(167_096_200L, total.total)
        assertEquals(166_512_000L, total.input)
        assertEquals(144_000_000L, total.reportedCached)
        assertNull(total.cached)
        assertEquals(22_512_000L, total.freshInput)
        assertEquals(144_000_000L, stats.modelTokens(snapshot.filtered(2, 2)).cached)
        assertNull(total.copy(input = null).freshInput)
        assertNull(total.copy(reportedCached = null).freshInput)
        assertEquals(0L, total.copy(input = 1L).freshInput)
    }

    @Test fun overflowingCacheSubtotalIsNotDisplayedAsAnExactNumber() {
        val model = ModelUsageModelUi("m", "Model", 0, 0, 0, 0, listOf(
            ModelUsageEvent(1, 100, 1, Long.MAX_VALUE, Long.MAX_VALUE),
            ModelUsageEvent(2, 100, 1, 1, creationReported = false),
            ModelUsageEvent(3, 100, 1, cacheCreationTokens = 1, cachedReported = false),
        )).filtered(1, 3)!!
        assertNull(model.reportedCachedTokens)
        assertNull(model.reportedCreationTokens)
        val known = ModelUsageModelUi("known", "Known", 100, 1, 0, 1, cachedTokens = 40, cacheCreationTokens = 10)
        val full = known.copy(id = "large", cachedTokens = Long.MAX_VALUE, cacheCreationTokens = Long.MAX_VALUE)
        for (other in listOf(model, full)) {
            val tokens = UsageStatsSnapshot(tokenAccountingAvailable = true).modelTokens(ModelUsageSnapshot(
                listOf(ModelUsageProviderUi("p", "Provider", listOf(known, other)))))
            assertNull(tokens.freshInput)
            assertNull(tokens.reportedCached)
            assertNull(tokens.reportedCreation)
        }
    }

    @Test fun cachesAreSubsetsAndNeverCountedAgainInTotal() {
        val model = ModelUsageModelUi("m", "Model", 100, 20, 2, 4, cachedTokens = 40, cacheCreationTokens = 10)
        assertEquals(120L, model.totalTokens); assertEquals(50L, model.freshInputTokens)
        assertEquals(30L, model.dailyAverageTokens); assertEquals(60L, model.conversationAverageTokens)
    }
    @Test fun missingCacheCreationDoesNotHideFreshInputOrTotalAverages() {
        val events = (1..29).map { n ->
            ModelUsageEvent(n.toLong(), 5_000_000, 20_000, 4_100_000,
                conversationId = "c$n", creationReported = false)
        } + ModelUsageEvent(30, 22_844_900, 25_100, 21_450_000, conversationId = "c1", creationReported = false)
        val filtered = ModelUsageModelUi("m", "Model", 0, 0, 0, 0, events).filtered(1, 30)!!
        assertFalse(filtered.creationComplete)
        assertEquals(filtered.freshInputTokens, filtered.metrics.freshInput)
        assertEquals(27_494_900L, filtered.freshInputTokens)
        assertEquals(168_450_000L, filtered.dailyAverageTokens)
        assertEquals(5_808_620L, filtered.conversationAverageTokens)
        val metrics = UsageStatsSnapshot(tokenAccountingAvailable = true).modelTokens(ModelUsageSnapshot(
            listOf(ModelUsageProviderUi("p", "Provider", listOf(filtered)))))
        assertNull(metrics.creation)
        assertEquals(filtered.freshInputTokens, metrics.freshInput)
        val withWrites = metrics.copy(reportedCreation = 100)
        assertEquals(27_494_800L, withWrites.freshInput)
        assertNull(metrics.copy(reportedCreation = null).freshInput)
        assertEquals(0L, filtered.copy(outputComplete = false).dailyAverageTokens)
        assertEquals(0L, filtered.copy(inputTokens = Long.MAX_VALUE).conversationAverageTokens)
    }

    @Test fun dateFilterIncludesEveryRequestBeyondTheOldEventWindow() {
        val events = (0..4000).map { ModelUsageEvent(it.toLong(), 1, 0, requestId = "request:$it") }
        val model = ModelUsageModelUi("m", "Model", 4001, 0, 0, 1, events)
        assertEquals(4001L, model.filtered(0, 4000)!!.inputTokens)
        assertEquals(1L, model.filtered(0, 0)!!.inputTokens)
    }
    @Test fun overflowingMetricStaysIncompleteAndDoesNotWrapOrThrow() {
        val events = listOf(ModelUsageEvent(1, Long.MAX_VALUE, 0), ModelUsageEvent(2, 1, 0))
        val model = ModelUsageModelUi("m", "Model", 0, 0, 0, 1, events)
        val filtered = model.filtered(1, 2)!!
        assertEquals(Long.MAX_VALUE, filtered.inputTokens)
        assertFalse(filtered.inputComplete)
        assertEquals(0L, filtered.outputTokens)
        assertTrue(filtered.outputComplete)
        assertEquals(Long.MAX_VALUE, listOf(Long.MAX_VALUE, 1L).safeTokenSum { it })
        assertFalse(listOf(Long.MAX_VALUE, 1L).tokenSumAvailable { it })
    }

}
