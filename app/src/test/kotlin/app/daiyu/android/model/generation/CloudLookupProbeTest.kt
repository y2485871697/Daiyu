package app.daiyu.android.model.generation

import app.daiyu.android.delegation.ReasoningEffort
import app.daiyu.android.domain.*
import app.daiyu.android.model.ProviderRequestOptions
import app.daiyu.android.model.ResponsesModel
import app.daiyu.android.storage.ModelSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.URL
import java.security.cert.Certificate
import javax.net.ssl.HttpsURLConnection

/** JUnit is always offline. Only the isolated CLI can make the explicitly authorized POST. */
class CloudLookupProbeTest {
    @Test fun offlineResponsesPreflight() { CloudLookupProbe.preflight() }
}

internal object CloudLookupProbe {
    private const val BASE = "https://api.123336.xyz/v1"
    private const val AGENT = "deepseek-v4.1-flash"
    private const val TARGET = "grok-imagine-video-1.5"
    private const val HOST = "api.123336.xyz"
    private const val URL_PATH = "$BASE/responses"
    private const val FAKE = "offline-preflight-placeholder"

    private class Wire(text: String) : HttpsURLConnection(URL(URL_PATH)) {
        val sent = ByteArrayOutputStream()
        private val stream = text.byteInputStream()
        override fun connect() = Unit
        override fun disconnect() = Unit
        override fun usingProxy() = false
        override fun getCipherSuite() = "fixture"
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate> = emptyArray()
        override fun getInputStream() = stream
        override fun getOutputStream() = sent
        override fun getResponseCode() = 200
        override fun getContentType() = "text/event-stream"
    }

    // Preserve the production request, SSE decoder, inactivity timeout and evidence checks.
    // No Runner, local tools, media port, continuation, source acceptance or retry.
    private fun probe(key: String, mock: Wire?): JSONObject {
        val settings = ModelSettings(BASE, AGENT, key, false,
            requestOptions = ProviderRequestOptions(openAiWebSearchEnabled = true))
        val lookup = MediaCapabilityLookup
        val snapshot = lookup.textSnapshot(settings, ReasoningEffort.DEFAULT)
        check(snapshot.asModelSettings().requestEndpoint() == URL_PATH)
        val trace = requireNotNull(snapshot.requestOptions.lookupTrace)
        val input = lookup.lookupInput(settings, TARGET, HOST, true, false, "responses")
        val question = Message(MessageId("u"), ConversationId("c"), RunId("r"), Message.USER_ROLE,
            listOf(MessageBlock.Text("q", input)), RunStatus.COMPLETED)
        val prompt = lookup.instructions(true, false, TARGET)
        var gates = 0
        val connector: ((URL) -> HttpsURLConnection)? = if (mock == null) null else { url ->
            check(url.toString() == URL_PATH); mock
        }
        // ModelHttpTransport calls beforeConnect immediately before and after opening ONE
        // connection, before any body bytes. A later open fails at the first gate.
        val port = ResponsesModel(snapshot.asModelSettings(), connector, snapshot.imageInputSupported, prompt,
            beforeConnect = { check(++gates <= 2) })
        val session = port.open(listOf(question), emptyList<ToolDefinition>())
        val report = JSONObject().put("stage", "LOOKUP_REQUEST")
        var finalText = ""
        var estimates = 0
        val start = System.nanoTime()
        try {
            val evidence = runBlocking {
                MediaLookupIdleTimeout().run { tick -> withContext(Dispatchers.IO) {
                    lookup.readResult(session, snapshot, HOST, TARGET, true, settings, false, progress = { event ->
                        tick(event)
                        when (event) {
                            is ModelEvent.InputEstimate -> check(++estimates == 1)
                            is ModelEvent.TextFinal -> finalText = when (event.text.trim()) {
                                "" -> "BLANK"
                                "{}" -> "EMPTY_OBJECT"
                                else -> "NONEMPTY"
                            }
                            is ModelEvent.Usage -> report.put("output_tokens", event.outputTokens)
                            else -> Unit
                        }
                    }, protocol = "responses") { report.put("stage", it.name) }
                } }
            }
            report.put("result", if (evidence.verifiedOnly() == null) "REVIEW_REQUIRED" else "VERIFIED")
        } catch (e: MediaLookupFailure) {
            report.put("result", e.code?.name ?: "LOOKUP_REJECTED")
        } catch (e: ModelRequestException) {
            report.put("result", e.failure.name).put("status", e.diagnostic?.httpStatus)
                .put("rejection", e.diagnostic?.rejection?.name)
        } catch (_: Exception) {
            report.put("result", "LOCAL_FAILURE")
        }
        return report.put("elapsed_ms", (System.nanoTime() - start) / 1_000_000)
            .put("text_shape", finalText).put("input_events", estimates).put("connection_gates", gates)
            .put("search", trace.json())
    }

    fun preflight() {
        val call = """{"type":"web_search_call","id":"ws","status":"completed","action":{"type":"search","queries":["fixture"]}}"""
        val citation = """{"type":"url_citation","title":"Video","url":"https://docs.x.ai/developers/model-capabilities/video/generation"}"""
        for ((page, expected) in listOf("generation" to "REVIEW_REQUIRED", "missing" to "LOOKUP_SOURCE", "" to "LOOKUP_NO_EVENT")) {
            val json = if (page.isEmpty()) "{}" else """{"source":{"domain":"docs.x.ai","page":"$page"},"parameters":{"ratios":["16:9"]}}"""
            val part = """{"type":"output_text","text":${JSONObject.quote(json)},"annotations":[${if (page.isEmpty()) "" else citation}]}"""
            val msg = """{"type":"message","id":"msg","role":"assistant","status":"completed","content":[$part]}"""
            val rows = if (page.isEmpty()) msg else "$call,$msg"
            val wire = Wire("""data: {"type":"response.completed","response":{"status":"completed","output":[$rows]}}""" + "\n\n")
            val report = probe(FAKE, wire)
            check(report.getString("result") == expected) { "Offline fixture $expected: $report" }
            check(report.getInt("connection_gates") == 2 && report.getInt("input_events") == 1)
            val body = JSONObject(wire.sent.toString("UTF-8"))
            check(body.getString("model") == AGENT && body.getBoolean("stream") && !body.getBoolean("store"))
            check(body.getInt("max_output_tokens") == 8192 && !body.toString().contains(FAKE))
            check("site:docs.grok.com" in body.getString("instructions"))
            val tools = body.getJSONArray("tools")
            check(tools.length() == 1 && tools.getJSONObject(0).getString("type") == "web_search")
            check(report.getJSONObject("search").getBoolean("wire_sources_include"))
            val target = JSONObject(body.getJSONArray("input").getJSONObject(0).getString("content"))
            check(target.length() == 3 && target.getString("model") == TARGET && target.getBoolean("video") && !target.getBoolean("hasImage"))
        }
    }

    @JvmStatic fun main(args: Array<String>) {
        preflight()
        if (args.contentEquals(arrayOf("offline"))) { println("OFFLINE_OK"); return }
        check(args.contentEquals(arrayOf("once")) && System.getenv("GITHUB_RUN_ATTEMPT") == "1")
        val key = requireNotNull(System.`in`.bufferedReader().readLine())
        check(key.length in 8..8192 && key.all { it.code in 33..126 } && key != FAKE)
        println(probe(key, null))
    }
}
