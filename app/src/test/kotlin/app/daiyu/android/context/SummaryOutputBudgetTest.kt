package app.daiyu.android.context

import app.daiyu.android.domain.ModelEvent
import org.junit.Assert.*
import org.junit.Test

class SummaryOutputBudgetTest {
    private fun reject(action: () -> Unit) { try { action(); fail("must reject") } catch (_: IllegalArgumentException) {} }
    @Test fun cumulativeFinalAndTerminalAreReplacementsNotDoubleCounting() {
        val budget = SummaryOutputBudget(6, textLimit = 6)
        budget.observe(ModelEvent.TextFinal("one", "abc"))
        budget.observe(ModelEvent.TextFinal("one", "abcdef"))
        budget.observe(ModelEvent.TextFinal("one", "abcdef"))
        budget.validateTerminal(listOf("abcdef"))
        reject { budget.observe(ModelEvent.TextDelta("one", "g")) }
    }
    @Test fun unicodeAndAllItemIdsConsumeTheSameBudget() {
        val budget = SummaryOutputBudget(7, textLimit = 7)
        budget.observe(ModelEvent.TextFinal("one", "中"))
        budget.observe(ModelEvent.TextFinal("two", "😀"))
        reject { budget.observe(ModelEvent.TextFinal("three", "x")) }
    }
    @Test fun visibleReasoningIsSeparateFromProseButNotFromOutputLimit() {
        val budget = SummaryOutputBudget(6, textLimit = 6)
        budget.observe(ModelEvent.ReasoningFinal("same", "abc"))
        budget.observe(ModelEvent.TextFinal("same", "def"))
        reject { budget.observe(ModelEvent.ReasoningDelta("same", "g")) }
    }
    @Test fun terminalOnlyBodyAndSeparatorsCannotBypassTheLimit() {
        reject { SummaryOutputBudget(5, textLimit = 5).validateTerminal(listOf("abcdef")) }
        reject { SummaryOutputBudget(6, textLimit = 6).validateTerminal(listOf("abc", "def")) }
    }
    @Test fun reportedTotalOutputIncludesHiddenReasoningAndIsNotAccumulated() {
        val budget = SummaryOutputBudget(6, textLimit = 6)
        budget.observe(ModelEvent.Usage(1, null))
        budget.observe(ModelEvent.Usage(1, 6)); budget.observe(ModelEvent.Usage(1, 6))
        reject { budget.observe(ModelEvent.Usage(1, 7)) }
    }

    @Test fun ongoingCumulativeReasoningReplacesWithoutDoubleCounting() {
        val budget = SummaryOutputBudget(6, textLimit = 6)
        budget.observe(ModelEvent.ReasoningDelta("r", "abc", cumulative = true))
        budget.observe(ModelEvent.ReasoningDelta("r", "abcdef", cumulative = true))
        budget.observe(ModelEvent.ReasoningDelta("r", "abcdef", cumulative = true))
        budget.observe(ModelEvent.ReasoningFinal("r", "abcdef"))
        reject { budget.observe(ModelEvent.ReasoningDelta("r", "g")) }
    }

    @Test fun longDeltaStreamMatchesJoinedUtf8AtTheExactLimit() {
        val parts = listOf("a中", "\uD83D", "", "\uDE00", "\uDC00", "\uD800")
        val expected = parts.joinToString("").repeat(1024).toByteArray(Charsets.UTF_8).size
        val budget = SummaryOutputBudget(8192, textLimit = expected)
        repeat(1024) {
            parts.forEach { budget.observe(ModelEvent.TextDelta("one", it)) }
        }
        reject { budget.observe(ModelEvent.TextDelta("one", "x")) }
    }

    @Test fun surrogatePairsCannotCrossItemsChannelsOrReplacements() {
        val budget = SummaryOutputBudget(3, textLimit = 3)
        budget.observe(ModelEvent.TextDelta("one", "\uD83D"))
        budget.observe(ModelEvent.TextDelta("two", "\uDE00"))
        budget.observe(ModelEvent.ReasoningDelta("one", "\uDE00"))
        budget.observe(ModelEvent.TextFinal("one", "\uDE00"))
        budget.observe(ModelEvent.ReasoningFinal("one", "\uD83D"))
        budget.observe(ModelEvent.ReasoningDelta("one", "", cumulative = true))
        budget.observe(ModelEvent.ReasoningDelta("one", "\uDE00"))
        reject { budget.observe(ModelEvent.TextDelta("two", "x")) }
    }

    @Test fun terminalReplacesOnlyProseAndKeepsSplitReasoningAndSeparators() {
        val budget = SummaryOutputBudget(8, textLimit = 8)
        budget.observe(ModelEvent.TextFinal("one", "abcd"))
        budget.observe(ModelEvent.ReasoningDelta("one", "old"))
        budget.observe(ModelEvent.ReasoningDelta("one", "\uD83D", cumulative = true))
        budget.observe(ModelEvent.ReasoningDelta("one", "\uDE00"))
        budget.validateTerminal(listOf("中", ""))
        reject { budget.validateTerminal(listOf("中", "a")) }
    }
}
