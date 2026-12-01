package app.daiyu.android.model

import app.daiyu.android.diagnostics.RuntimeDiagnostics
import app.daiyu.android.domain.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

class PromptCacheRequestTraceTest {
    private inline fun capture(action: () -> Unit): List<JSONObject> {
        RuntimeDiagnostics.install(Files.createTempDirectory("prompt-cache-trace").toFile())
        RuntimeDiagnostics.awaitWrites(); RuntimeDiagnostics.clear(); RuntimeDiagnostics.enabled = true
        try {
            action()
            RuntimeDiagnostics.awaitWrites()
            val rows = RuntimeDiagnostics.export()
            return (0 until rows.length()).map(rows::getJSONObject).filter { it.optString("stage") == "PROMPT_CACHE_WIRE" }
        } finally { RuntimeDiagnostics.enabled = false; RuntimeDiagnostics.clear() }
    }
    private fun List<JSONObject>.count(code: String) = single { it.getString("code") == code }.getLong("revision_or_count")

    @Test fun everyPolicyRecordsTheActualWireTtlAndOneIndependentPostSpan() {
        for (retention in DaiyuPromptCacheRetention.entries) {
            val request = JSONObject().put("system", "PRIVATE_SYSTEM_CANARY").put("messages", JSONArray().put(
                JSONObject().put("role", "user").put("content", "PRIVATE_USER_CANARY")))
            val body = DaiyuPromptCaching.apply(request, retention)
            val rows = capture {
                val trace = PromptCacheRequestTrace(body, retention, 123)
                trace.sent(); trace.status(503); trace.close(IllegalStateException("PRIVATE_ERROR_CANARY"))
                trace.sent(); trace.close(null)
            }
            assertEquals(1, rows.map { it.getLong("span") }.distinct().size)
            assertEquals("BEGIN", rows.first().getString("code"))
            assertEquals("FAILURE", rows.last().getString("code"))
            assertEquals(123, rows.first().getInt("bytes_or_size"))
            assertEquals(503L, rows.count("CACHE_HTTP_STATUS"))
            assertEquals(1, rows.count { it.getString("code") == "CACHE_REQUEST_SENT" })
            val policy = when (retention) {
                DaiyuPromptCacheRetention.NONE -> "CACHE_POLICY_NONE"
                DaiyuPromptCacheRetention.FIVE_MINUTES -> "CACHE_POLICY_5M"
                DaiyuPromptCacheRetention.ONE_HOUR -> "CACHE_POLICY_1H"
            }
            assertEquals(1, rows.count { it.getString("code") == policy })
            assertEquals(if (retention == DaiyuPromptCacheRetention.FIVE_MINUTES) 2L else 0L, rows.count("CACHE_MARKERS_5M"))
            assertEquals(if (retention == DaiyuPromptCacheRetention.ONE_HOUR) 2L else 0L, rows.count("CACHE_MARKERS_1H"))
            assertEquals(0L, rows.count("CACHE_MARKERS_INVALID"))
            assertFalse(rows.toString().contains("PRIVATE_"))
            assertFalse(rows.toString().contains("cache_control"))
        }
    }

    @Test fun usageSurvivesRejectedTerminalAndMissingCountersAreDistinctFromReportedZero() {
        fun frame(value: JSONObject) = "data: $value\n\n"
        val wire = frame(JSONObject().put("type", "message_start").put("message", JSONObject()
            .put("id", "PRIVATE_MESSAGE_ID").put("role", "assistant").put("content", JSONArray())
            .put("usage", JSONObject().put("input_tokens", 100).put("cache_read_input_tokens", 0)))) +
            frame(JSONObject().put("type", "message_stop"))
        val events = mutableListOf<ModelEvent>()
        val rows = capture {
            val cache = PromptCacheRequestTrace(JSONObject(), DaiyuPromptCacheRetention.FIVE_MINUTES, 17)
            val trace = ProviderRequestTrace().also { it.promptCache = cache }
            cache.sent(); cache.status(200)
            val failure = trace.reader(wire.byteInputStream()).use { reader ->
                assertThrows(ModelRequestException::class.java) { MessagesStream.read(reader, { false }, events::add) }
            }
            cache.close(failure)
            assertEquals(ModelFailure.PROTOCOL, failure.failure)
            assertEquals(ModelStreamStage.MESSAGE_STOP, trace.streamStage)
            assertEquals(ModelStreamIssue.MISSING_STOP_REASON, trace.streamIssue)
        }
        assertEquals(3L, rows.count("CACHE_USAGE"))
        assertEquals(100L, rows.count("CACHE_INPUT_TOKENS"))
        assertEquals(0L, rows.count("CACHE_READ_TOKENS"))
        assertEquals(-1L, rows.count("CACHE_CREATION_TOKENS"))
        assertEquals(3L, rows.count("CACHE_MESSAGE_STOP"))
        assertEquals(0, rows.single { it.getString("code") == "CACHE_MESSAGE_STOP" }.getInt("bytes_or_size"))
        assertEquals("FAILURE", rows.last().getString("code"))
        assertTrue(events.none { it is ModelEvent.Usage || it is ModelEvent.ToolReady || it is ModelEvent.TextFinal })
        assertFalse(rows.toString().contains("PRIVATE_"))
    }
    @Test fun serviceReportedCreationBreakdownKeepsBothDurationsWithoutInventingMissingCounts() {
        for (fiveMinutes in listOf(0L, 70L)) {
            val oneHour = 70L - fiveMinutes
            val usage = JSONObject().put("input_tokens", 100).put("cache_creation_input_tokens", 70)
                .put("cache_creation", JSONObject().put("ephemeral_5m_input_tokens", fiveMinutes)
                    .put("ephemeral_1h_input_tokens", oneHour))
            val wire = "data: ${JSONObject().put("type", "message_start").put("message", JSONObject()
                .put("id", "PRIVATE_MESSAGE_ID").put("role", "assistant").put("content", JSONArray()).put("usage", usage))}\n\n" +
                "data: {\"type\":\"message_stop\"}\n\n"
            val rows = capture {
                val cache = PromptCacheRequestTrace(JSONObject(), DaiyuPromptCacheRetention.ONE_HOUR, 17)
                val trace = ProviderRequestTrace().also { it.promptCache = cache }
                val failure = trace.reader(wire.byteInputStream()).use { reader ->
                    assertThrows(ModelRequestException::class.java) { MessagesStream.read(reader, { false }, {}) }
                }
                cache.close(failure)
            }
            assertEquals(29L, rows.count("CACHE_USAGE"))
            assertEquals(-1L, rows.count("CACHE_READ_TOKENS"))
            assertEquals(70L, rows.count("CACHE_CREATION_TOKENS"))
            assertEquals(fiveMinutes, rows.count("CACHE_CREATION_5M_TOKENS"))
            assertEquals(oneHour, rows.count("CACHE_CREATION_1H_TOKENS"))
            assertFalse(rows.toString().contains("PRIVATE_"))
        }
    }

}
