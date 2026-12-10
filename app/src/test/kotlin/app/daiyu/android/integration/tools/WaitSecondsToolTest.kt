package app.daiyu.android.integration.tools

import app.daiyu.android.domain.runtime.WaitTiming
import app.daiyu.android.domain.tools.ExecutionReceipt
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class WaitSecondsToolTest {
    @Test fun schemaRejectsNonIntegerAndOutOfRangeDurations() {
        val schema = WaitSecondsTool.definition.schema
        for (invalid in listOf("{}", """{"seconds":0}""", """{"seconds":301}""", """{"seconds":1.5}""", """{"seconds":"2"}""")) {
            assertTrue(runCatching { schema.parse(invalid) }.isFailure)
        }
        assertEquals(300L, schema.parse("""{"seconds":300}""").integer("seconds"))
    }

    @Test fun reportsMonotonicStartAndActualElapsedTime() {
        var now = 70L
        val timings = mutableListOf<WaitTiming>()
        val receipt = WaitSecondsTool.wait(2, { false }, { timings += it }, { now },
            sleepNanos = { now += it + 5_000_000 }) as ExecutionReceipt.Confirmed
        val payload = JSONObject(receipt.payload)
        assertEquals(listOf(WaitTiming(70L), WaitTiming(70L, 2005L)), timings)
        assertFalse(receipt.isError)
        assertEquals(2L, payload.getLong("seconds"))
        assertEquals(2_005L, payload.getLong("elapsed_ms"))
    }

    @Test fun stopBeforeOrDuringWaitDoesNotReportSuccess() {
        val rejected = WaitSecondsTool.wait(1, { true }, { error("must not start") })
        assertEquals(ExecutionReceipt.NotExecuted("cancelled_before_execution"), rejected)
        var now = 0L
        val receipt = WaitSecondsTool.wait(10, { now > 0 }, {}, { now }) { now += it } as ExecutionReceipt.Confirmed
        assertTrue(receipt.isError)
        val payload = JSONObject(receipt.payload)
        assertEquals("wait_cancelled", payload.getString("error"))
        assertEquals(100L, payload.getLong("elapsed_ms"))
    }
}
