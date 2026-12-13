package app.daiyu.android.model

import app.daiyu.android.diagnostics.ModelStreamProgress
import app.daiyu.android.diagnostics.ModelStreamProgress.Outcome
import app.daiyu.android.diagnostics.ModelStreamProgress.Point
import org.junit.Assert.*
import org.junit.Test

class ModelStreamProgressTest {
    @Test fun exportSeparatesMissingTextFromDecodedButNotDeliveredText() {
        var ms = 0L
        val log = ModelStreamProgress({ ms * 1_000_000 }, { 123L }).apply { setEnabled(true) }
        val request = requireNotNull(log.begin())
        request.mark(Point.SENT)
        ms = 200; request.mark(Point.HEADERS)
        val wire = "data: PRIVATE_REASONING\n\ndata: PRIVATE_ANSWER\n\n"
        val trace = ProviderRequestTrace(progress = request)
        trace.reader(wire.byteInputStream()).use { reader ->
            SseReader.read(reader) { payload ->
                if (payload == "PRIVATE_REASONING") {
                    request.mark(Point.FIRST_REASONING)
                    request.mark(Point.LAST_REASONING)
                    ms = 10_200
                    val active = log.export().getJSONObject(0)
                    assertEquals("ACTIVE", active.getString("outcome"))
                    assertEquals(1L, active.getLong("sse_frames"))
                    assertEquals(10_000L, active.getLong("elapsed_ms") - active.getLong("last_frame_ms"))
                    assertTrue(active.has("first_reasoning_ms"))
                    assertFalse(active.has("first_text_decoded_ms"))
                    assertFalse(active.has("terminal_ms"))
                    true
                } else {
                    request.mark(Point.FIRST_TEXT_DECODED)
                    assertFalse(log.export().getJSONObject(0).has("first_text_delivered_ms"))
                    ms = 10_400; request.mark(Point.FIRST_TEXT_DELIVERED)
                    false
                }
            }
        }
        ms = 10_600; request.mark(Point.TERMINAL); request.end(Outcome.COMPLETED)
        ms = 32_000; request.mark(Point.FIRST_TEXT_DELIVERED)
        val completed = log.export().getJSONObject(0)
        assertEquals("COMPLETED", completed.getString("outcome"))
        assertEquals(10_600L, completed.getLong("elapsed_ms"))
        assertEquals(10_200L, completed.getLong("first_text_decoded_ms"))
        assertEquals(10_400L, completed.getLong("first_text_delivered_ms"))
        assertEquals(10_600L, completed.getLong("terminal_ms"))
        assertFalse(completed.toString().contains("PRIVATE"))
    }

    @Test fun disablingFreezesExistingEvidenceAndClearDropsItWithoutRevivingOldRequests() {
        var ms = 0L
        val log = ModelStreamProgress({ ms * 1_000_000 }, { ms })
        assertNull(log.begin())
        log.setEnabled(true)
        val request = requireNotNull(log.begin())
        ms = 10; log.setEnabled(false)
        assertNull(log.begin())
        ms = 25; request.frame(); request.end(Outcome.COMPLETED)
        val stopped = log.export().getJSONObject(0)
        assertEquals("RECORDING_STOPPED", stopped.getString("outcome"))
        assertEquals(10L, stopped.getLong("elapsed_ms"))
        assertEquals(0L, stopped.getLong("sse_frames"))
        log.clear()
        log.setEnabled(true)
        repeat(ModelStreamProgress.MAX_REQUESTS + 1) { ms++; assertNotNull(log.begin()) }
        request.frame()
        val recent = log.export()
        assertEquals(ModelStreamProgress.MAX_REQUESTS, recent.length())
        assertEquals(27L, recent.getJSONObject(0).getLong("started_at_ms"))
    }
}
