package app.daiyu.android.context

import app.daiyu.android.domain.context.DaiyuContextEstimate
import app.daiyu.android.domain.context.HarnessTokenEstimate
import org.junit.Assert.*
import org.junit.Test

class SummaryChunkPlannerTest {
    private fun prefix(task: String) = "摘要🙂\n$task\n证据：\n"

    @Test fun joinedPriceMatchesBothOriginalEstimators() {
        for (daiyu in listOf(false, true)) {
            val planner = SummaryChunkPlanner(daiyu, 300, ::prefix, 32)
            for (body in listOf("", "x", "🙂𠀀数ｘ\nword", "\uD800z\uDC00", "ab c!")) {
                val full = prefix("task") + body
                val expected = if (daiyu) DaiyuContextEstimate.text(full) else HarnessTokenEstimate.text(full)
                assertEquals(expected, planner.price(body, "task"))
            }
            assertEquals(listOf("first\n第二"), planner.source(sequenceOf("first", "第二"), "final", "shard") {})
        }
    }

    @Test fun rangesPreserveAllSourceUnitsAndStayInsideBudget() {
        val long = "𠀀🙂证据 abc\n".repeat(80)
        for (daiyu in listOf(false, true)) {
            val planner = SummaryChunkPlanner(daiyu, 140, ::prefix, 32)
            val chunks = planner.source(sequenceOf("before", long, "after"), "final", "shard") {}
            assertEquals("before", chunks.first())
            assertEquals("after", chunks.last())
            val fragments = chunks.drop(1).dropLast(1).map { chunk ->
                assertTrue(chunk.startsWith("[只读历史分片；源序号 1，"))
                assertTrue(planner.fits(chunk, "shard"))
                chunk.substringAfter('\n').substringAfter('\n').also {
                    assertFalse(it.first().isLowSurrogate()); assertFalse(it.last().isHighSurrogate())
                }
            }
            assertTrue(fragments.size > 1)
            assertEquals(long, fragments.joinToString(""))
        }
    }

    @Test fun exceededChunkLimitDoesNotProjectRemainingSourceRows() {
        val planner = SummaryChunkPlanner(true, 140, ::prefix, 2)
        var visited = 0
        val source = sequenceOf("第一条", "大".repeat(1000), "must not project").onEach { visited++ }
        assertTrue(runCatching { planner.source(source, "final", "shard") {} }.exceptionOrNull() is IllegalArgumentException)
        assertEquals(2, visited)
    }
}
