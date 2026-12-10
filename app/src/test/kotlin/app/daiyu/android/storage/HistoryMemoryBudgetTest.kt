package app.daiyu.android.storage

import org.junit.Assert.*
import org.junit.Test

class HistoryMemoryBudgetTest {
    private val mib = 1024L * 1024

    @Test fun chatAndCheckpointWorkingSetsScaleDownTogether() {
        val budget = HistoryMemoryBudget(128 * mib, 40 * mib)
        assertEquals(8 * mib, budget.pageBytes)
        assertEquals(16 * mib, budget.retainedWindowBytes)
        assertEquals(budget.pageBytes, budget.retainedRowBytes)
        assertEquals(budget.pageBytes, budget.legacyCheckpointBytes)
        assertEquals(budget.pageBytes, budget.usageBytes)
        assertEquals(2 * mib, budget.usageCheckpointBytes)
        assertEquals(16 * mib, budget.actionRowBytes)
        assertTrue(budget.mutationBytes > budget.pageBytes)
    }

    @Test fun writeAdmissionAccountsForLiveHeapWithoutRaisingPageOrRowCeilings() {
        val healthy = HistoryMemoryBudget(512 * mib, 128 * mib)
        val pressured = HistoryMemoryBudget(512 * mib, 432 * mib)
        assertTrue(healthy.mutationBytes > 70 * mib)
        assertEquals(16 * mib / 3, pressured.mutationBytes)
        assertEquals(0L, HistoryMemoryBudget(512 * mib, 480 * mib).mutationBytes)
        assertEquals(16 * mib, healthy.pageBytes)
        assertEquals(healthy.pageBytes, pressured.pageBytes)
        assertEquals(64 * mib, healthy.actionRowBytes)
    }
}
