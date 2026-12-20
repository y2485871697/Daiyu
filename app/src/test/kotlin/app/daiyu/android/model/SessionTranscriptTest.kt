package app.daiyu.android.model

import app.daiyu.android.model.reconnect.ModelRequestRetry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SessionTranscriptTest {
    @Test fun detachedRequestsAndRepeatedRetryKeepTheOriginalBoundary() {
        val history = SessionTranscript(JSONArray("""[{"nested":[{"value":"initial"}]}]"""))
        val retry = ModelRequestRetry()
        history.requestRows().getJSONObject(0).getJSONArray("nested").getJSONObject(0).put("value", "wire")
        assertEquals("initial", history.sourceRows.getJSONObject(0).getJSONArray("nested").getJSONObject(0).getString("value"))
        history.append(JSONObject().put("id", "committed"))
        val original = history.protocolItems()
        var restores = 0
        history.capture(retry, emptyList()) { restores++ }
        repeat(2) {
            history.append(JSONObject().put("id", "partial"))
            retry.failed(Exception(), authenticationRetry = true)
            retry.replay { outputs ->
                assertEquals(2, history.sourceRows.length())
                assertEquals(original, history.protocolItems())
                history.capture(retry, outputs) { error("must not replace the original mark") }
            }
        }
        assertEquals(2, restores)
        assertEquals(1, original.size)
    }
}
