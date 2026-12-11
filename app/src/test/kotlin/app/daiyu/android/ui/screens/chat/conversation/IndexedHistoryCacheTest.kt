package app.daiyu.android.ui.screens.chat.conversation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class IndexedHistoryCacheTest {
    private fun plan(entries: Map<Int, Long>, position: Int, cost: Long,
        visible: Set<Int>, near: Set<Int>) = historyCacheEvictions(entries, entries.values.sum(),
        position, cost, visible, near, prefetchBudget = 16, visibleBudget = 32)

    @Test fun prefetchRejectsAnOversizedRowWithoutEvictingCachedNeighbors() {
        val cached = linkedMapOf(0 to 3L, 1 to 11L)
        assertNull(plan(cached, 2, 14, visible = setOf(1), near = setOf(0, 2)))
        assertEquals(mapOf(0 to 3L, 1 to 11L), cached)
        assertEquals(listOf(0), plan(cached, 2, 4, visible = setOf(1), near = setOf(2)))
    }

    @Test fun aHeavyVisibleWorkflowAndItsNeighborsStayReadyInBothDirections() {
        val cached = linkedMapOf(8 to 3L, 9 to 2L, 10 to 25L)
        val first = plan(cached, 11, 4, visible = setOf(10, 11), near = setOf(9, 12))
        assertEquals(listOf(8), first)
        cached.remove(8)
        cached[11] = 4
        assertEquals(emptyList<Int>(), plan(cached, 8, 1, visible = setOf(8, 9), near = setOf(10, 11)))
        assertNull(plan(cached, 12, 6, visible = setOf(10), near = setOf(9, 11, 12)))
    }

    @Test fun anObsoleteReadOrOneThatWouldEvictVisibleContentIsNotPublished() {
        val cached = linkedMapOf(4 to 26L, 5 to 2L)
        assertNull(plan(cached, 6, 2, visible = setOf(4), near = setOf(5)))
        assertNull(plan(cached, 6, 10, visible = setOf(4, 6), near = setOf(5)))
        assertEquals(listOf(4, 5), plan(cached, 6, 36, visible = setOf(6), near = setOf(5)))
    }
}
