package app.daiyu.android.context

import app.daiyu.android.domain.*
import app.daiyu.android.model.*
import app.daiyu.android.storage.ModelSettings
import java.io.ByteArrayOutputStream
import java.net.URL
import java.security.cert.Certificate
import javax.net.ssl.HttpsURLConnection
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Offline HTTP fixtures exercise the actual error parser and summary request serialization. */
class SummaryGatewayEffortTest {
    private fun notice(value: String) =
        "模型 deepseek-v4.1-flash 声明支持的推理强度为 low、high、max，收到 reasoning_effort: $value。请换档或不传该参数。"

    private class Wire(private val response: String, private val status: Int = 400) :
        HttpsURLConnection(URL("https://example.invalid/fixture")) {
        private val sent = ByteArrayOutputStream()
        override fun connect() = Unit
        override fun disconnect() = Unit
        override fun usingProxy() = false
        override fun getCipherSuite() = "fixture"
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate> = emptyArray()
        override fun getOutputStream() = sent
        override fun getResponseCode() = status
        override fun getContentType() = if (status == 200) "text/event-stream" else "application/json"
        override fun getErrorStream() = if (status == 200) null else response.byteInputStream()
        override fun getInputStream() = response.byteInputStream()
        fun effort() = JSONObject(sent.toString("UTF-8")).getString("reasoning_effort")
    }

    @Test fun chineseMessageOnlyAscendsOneLevelAtATimeOnBothSummaryPaths() {
        val checkpoint = SummaryCheckpoint.sections.joinToString("\n") { "## $it\n- fact" }
        val stream = """data: {"id":"c","choices":[{"index":0,"delta":{"role":"assistant","content":${JSONObject.quote(checkpoint)}},"finish_reason":null}]}

data: {"id":"c","choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}

data: [DONE]

"""
        val binding = SummaryModelBinding("relay", "independent-model")
        val provider = ProviderSnapshot.capture(ModelSettings("https://example.invalid/v1", binding.modelId,
            "fixture-not-a-credential", true, protocol = ProviderProtocol.CHAT_COMPLETIONS))
        val config = SummaryProviderConfiguration(binding, provider, binding.modelId, 24000, 23104, 256, 128, 512, 60000)
        val input = CompressionInput(listOf(Message(MessageId("m"), ConversationId("owner"), RunId("r"),
            Message.USER_ROLE, listOf(MessageBlock.Text("id", "frozen evidence")), RunStatus.COMPLETED)), "revision")
        for (replay in listOf(false, true)) {
            val wires = listOf(Wire(JSONObject().put("error", JSONObject().put("message", notice("none"))).toString()),
                Wire(JSONObject().put("error", notice("minimal")).toString()), Wire(stream, 200))
            var claims = 0
            var index = 0
            fun port() = BoundSummaryUsagePort("owner", { claims++ }) {}
            val cancellation = ContextPreparationCancellation()
            val routes = mutableListOf<String>()
            fun model(route: String, usage: BoundSummaryUsagePort): BoundSummaryModel {
                routes += route
                return ProviderSummaryModelResolver({ config }, { wires[index++] },
                    SummaryDeadlineScheduler { _, _ -> AutoCloseable {} }, usage).resolve(binding)!!
            }
            val first = if (replay) resolveSummaryQueue(listOf("first", "backup"), port(), cancellation::check) { route, usage ->
                model(route, checkNotNull(usage))
            } else model("manual", port())
            val result = OrderedSummary(first, cancellation::check, ::port) { bound, next ->
                if (replay) HarnessContextSummarizer(bound, cancellation, nextModel = next)
                else ModelContextSummarizer(bound, cancellation, nextModel = next)
            }.summarize(input)
            assertEquals(checkpoint, result)
            assertEquals(listOf(if (replay) "first" else "manual"), routes)
            assertEquals(listOf("none", "minimal", "low"), wires.map { it.effort() })
            assertEquals(3, claims)
        }
    }

    @Test fun sameRedactedDetailsForChatAndCompressionWithoutInferringValueFromErrorText() {
        val request = JSONObject().put("reasoning_effort", "minimal")
        for (key in listOf("msg", "message", "error_description", "error")) {
            val body = JSONObject().put(key, notice("private-echo")).toString()
            val failure = ProviderHttpFailure.from(Wire(body), 400, { false }, request = request,
                extraRedactions = listOf("private-echo"))
            assertTrue(failure.diagnostic!!.reasoningLevelRejected)
            assertEquals(RequestReasoningEffort.MINIMAL, failure.diagnostic!!.unsupportedReasoningEffort)
            val detail = compressionFailureMessage(failure)
            assertEquals(failure.detailedMessage, detail)
            assertTrue(detail.contains("low、high、max"))
            assertTrue(detail.contains("[REDACTED]"))
            assertFalse(detail.contains("private-echo"))
        }
    }

    @Test fun unrelatedOrConflictingFailuresNeverTriggerEffortRetry() {
        val notice = notice("none")
        for (error in listOf(JSONObject().put("message", "模型支持的推理强度为 low、high、max"),
            JSONObject().put("message", notice).put("param", "temperature"),
            JSONObject().put("message", notice).put("status", "PERMISSION_DENIED"),
            JSONObject().put("message", notice).put("code", "unsupported_parameter"),
            JSONObject().put("message", notice).put("code", "invalid_api_key"),
            JSONObject().put("message", notice).put("type", "rate_limit_error"),
            JSONObject().put("message", notice.replace("reasoning_effort", "reasoning.summary")))) {
            val failure = ProviderHttpFailure.from(Wire(error.toString()), 400, { false })
            assertFalse(failure.diagnostic!!.reasoningLevelRejected)
            assertEquals(failure.detailedMessage, compressionFailureMessage(failure))
        }
        val body = JSONObject().put("message", notice).toString()
        for (status in listOf(401, 403, 404, 429, 503)) {
            val failure = ProviderHttpFailure.from(Wire(body, status), status, { false })
            assertFalse(failure.diagnostic!!.reasoningLevelRejected)
        }
    }
}
