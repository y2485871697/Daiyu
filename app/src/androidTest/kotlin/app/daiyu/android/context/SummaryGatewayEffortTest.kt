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

    private fun rejected(value: String) = Wire(JSONObject().put("error", JSONObject()
        .put("code", "effort_unsupported").put("message", notice(value))).toString())

    @Test fun gatewayCodeAscendsOneLevelAtATimeOnBothSummaryPaths() = exerciseRoutes(coded = true)
    @Test fun chineseMessageOnlyAscendsOneLevelAtATimeOnBothSummaryPaths() = exerciseRoutes(coded = false)
    @Test fun gatewayExhaustionStopsManualAndRestartsAutomaticAtOff() = exerciseRoutes(coded = true, exhaust = true)

    @Test fun selectedLevelAscendsAndEachBackupStartsAtItsOwnPreference() =
        exerciseRoutes(coded = true, exhaust = true, custom = true)

    @Test fun switchOnlyAndFullEffortLaddersSurviveUsageRebinding() {
        val binding = SummaryModelBinding("relay", "model")
        fun port() = BoundSummaryUsagePort("owner", {}) {}
        for (switchOnly in listOf(true, false)) {
            val endpoint = if (switchOnly) "https://ark.cn-beijing.volces.com/api/v3" else "https://example.invalid/v1"
            val provider = ProviderSnapshot.capture(ModelSettings(endpoint, binding.modelId, "fixture-key", true,
                protocol = ProviderProtocol.CHAT_COMPLETIONS))
            val config = SummaryProviderConfiguration(binding, provider, binding.modelId, 24000, 23104, 256, 128, 512, 60000)
            val base = ProviderSummaryModelResolver({ config }, port()).resolve(binding)!!
            val bound = base.startingAt(SummaryReasoningLevel.HIGH)
            val expected = if (switchOnly) listOf(SummaryReasoningLevel.HIGH) else
                listOf(SummaryReasoningLevel.HIGH, SummaryReasoningLevel.XHIGH, SummaryReasoningLevel.MAX)
            assertEquals(expected, bound.reasoningLevels)
            assertEquals(expected, bound.replacement { checkNotNull(bound.rebind)(port()) }.reasoningLevels)
            assertEquals(SummaryReasoningLevel.OFF, base.reasoningLevels.first())
            assertNull(base.copy().startingAt(SummaryReasoningLevel.LOW).rebind)
        }
    }

    private fun exerciseRoutes(coded: Boolean, exhaust: Boolean = false, custom: Boolean = false) {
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
            val levels = listOf("none", "minimal", "low", "medium", "high", "xhigh", "max").drop(if (custom) 4 else 0)
            val wires = when {
                exhaust -> levels.map(::rejected) + if (replay) listOf(Wire(stream, 200)) else emptyList()
                coded -> listOf(rejected("none"), rejected("minimal"), Wire(stream, 200))
                else -> listOf(Wire(JSONObject().put("error", JSONObject().put("message", notice("none"))).toString()),
                    Wire(JSONObject().put("error", notice("minimal")).toString()), Wire(stream, 200))
            }
            var claims = 0
            var index = 0
            fun port() = BoundSummaryUsagePort("owner", { claims++ }) {}
            val cancellation = ContextPreparationCancellation()
            val routes = mutableListOf<String>()
            fun model(route: String, usage: BoundSummaryUsagePort): BoundSummaryModel {
                routes += route
                return ProviderSummaryModelResolver({ config }, { wires[index++] },
                    SummaryDeadlineScheduler { _, _ -> AutoCloseable {} }, usage).resolve(binding)!!.startingAt(when {
                        !custom -> SummaryReasoningLevel.OFF
                        route == "backup" -> SummaryReasoningLevel.LOW
                        else -> SummaryReasoningLevel.HIGH
                    })
            }
            val first = if (replay) resolveSummaryQueue(listOf("first", "backup"), port(), cancellation::check) { route, usage ->
                model(route, checkNotNull(usage))
            } else model("manual", port())
            val summary = OrderedSummary(first, cancellation::check, ::port) { bound, next ->
                if (replay) HarnessContextSummarizer(bound, cancellation, nextModel = next)
                else ModelContextSummarizer(bound, cancellation, nextModel = next)
            }
            if (exhaust && !replay) {
                val failure = assertThrows(ModelRequestException::class.java) { summary.summarize(input) }
                assertEquals(RequestReasoningEffort.MAX, failure.diagnostic!!.unsupportedReasoningEffort)
                assertTrue(compressionFailureMessage(failure).contains("effort_unsupported"))
            } else assertEquals(checkpoint, summary.summarize(input))
            val expected = when {
                !exhaust -> levels.take(3)
                replay -> levels + if (custom) "low" else "none"
                else -> levels
            }
            assertEquals(if (replay && exhaust) listOf("first", "backup") else listOf(if (replay) "first" else "manual"), routes)
            assertEquals(expected, wires.map { it.effort() })
            assertEquals(expected.size, claims)
            println("gateway coded=$coded replay=$replay exhaust=$exhaust routes=$routes efforts=${wires.map { it.effort() }}")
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

    @Test fun explicitCodeAloneIsIndependentOfMessageAndRedaction() {
        val request = JSONObject().put("reasoning", JSONObject().put("effort", "none"))
        for (key in listOf("code", "type")) {
            val error = JSONObject().put(key, "effort_unsupported")
            val failure = ProviderHttpFailure.from(Wire(error.toString(), 422), 422, { false }, request = request)
            assertTrue(failure.diagnostic!!.reasoningLevelRejected)
            assertEquals(RequestReasoningEffort.OFF, failure.diagnostic!!.unsupportedReasoningEffort)
            val stream = ProviderHttpFailure.event(error).diagnostic!!
            assertTrue(stream.reasoningLevelRejected)
            assertNull(stream.unsupportedReasoningEffort)
        }
    }

    @Test fun unrelatedOrConflictingFailuresNeverTriggerEffortRetry() {
        val notice = notice("none")
        for (error in listOf(JSONObject().put("message", "模型支持的推理强度为 low、high、max"),
            JSONObject().put("code", "effort_unsupported").put("param", "temperature"),
            JSONObject().put("code", "effort_unsupported").put("type", "rate_limit_error"),
            JSONObject().put("code", "effort_unsupported").put("status", "PERMISSION_DENIED"),
            JSONObject().put("type", "effort_unsupported").put("code", "unsupported_parameter"),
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
        val body = JSONObject().put("code", "effort_unsupported").put("message", notice).toString()
        for (status in listOf(401, 403, 404, 429, 503)) {
            val failure = ProviderHttpFailure.from(Wire(body, status), status, { false })
            assertFalse(failure.diagnostic!!.reasoningLevelRejected)
        }
    }
}
