package app.daiyu.android.model

import app.daiyu.android.domain.*
import app.daiyu.android.domain.runtime.*
import app.daiyu.android.model.reconnect.*
import app.daiyu.android.model.oauth.*
import app.daiyu.android.storage.ModelSettings
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.URL
import java.security.cert.Certificate
import javax.net.ssl.HttpsURLConnection

class AllProtocolRequestRetryTest {
    private class Connection(url: URL, events: String, private val status: Int = 200) : HttpsURLConnection(url) {
        val sent = ByteArrayOutputStream()
        override fun connect() {}
        override fun disconnect() {}
        override fun usingProxy() = false
        override fun getCipherSuite() = "fixture"
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate> = emptyArray()
        override fun getOutputStream() = sent
        private val incoming = events.byteInputStream()
        override fun getInputStream() = incoming
        override fun getResponseCode() = status
        override fun getContentType() = "text/event-stream"
    }
    private fun frame(type: String, body: JSONObject = JSONObject()) = "data: ${body.put("type", type)}\n\n"
    private fun response(text: String, partial: Boolean): String {
        val delta = frame("response.output_text.delta", JSONObject().put("item_id", "m").put("content_index", 0).put("delta", text))
        if (partial) return delta + "data: {\"type\":"
        val message = JSONObject().put("id", "m").put("type", "message").put("role", "assistant")
            .put("content", JSONArray().put(JSONObject().put("type", "output_text").put("text", text)))
        return delta + frame("response.completed", JSONObject().put("response", JSONObject().put("status", "completed").put("output", JSONArray().put(message))))
    }
    private fun messages(text: String, partial: Boolean): String = buildString {
        append(frame("message_start", JSONObject().put("message", JSONObject().put("id", "m").put("role", "assistant").put("content", JSONArray()))))
        append(frame("content_block_start", JSONObject().put("index", 0).put("content_block", JSONObject().put("type", "text").put("text", text))))
        append(frame("content_block_stop", JSONObject().put("index", 0)))
        if (!partial) {
            append(frame("message_delta", JSONObject().put("delta", JSONObject().put("stop_reason", "end_turn"))))
            append(frame("message_stop"))
        }
    }
    private fun native(protocol: ProviderProtocol, text: String, partial: Boolean): String {
        val body = if (protocol == ProviderProtocol.GEMINI) JSONObject().put("candidates", JSONArray().put(JSONObject()
            .put("content", JSONObject().put("role", "model").put("parts", JSONArray().put(JSONObject().put("text", text))))
            .also { if (!partial) it.put("finishReason", "STOP") }))
        else JSONObject().put("choices", JSONArray().put(JSONObject().put("delta", JSONObject().put("content", text))
            .put("finish_reason", if (partial) JSONObject.NULL else "stop")))
        return "data: $body\n\n" + if (protocol == ProviderProtocol.CHAT_COMPLETIONS && !partial) "data: [DONE]\n\n" else ""
    }
    private fun stream(protocol: ProviderProtocol, text: String, partial: Boolean) = when (protocol) {
        ProviderProtocol.RESPONSES -> response(text, partial)
        ProviderProtocol.MESSAGES -> messages(text, partial)
        else -> native(protocol, text, partial)
    }
    private fun run(config: ModelSettings, raw: ModelPort, duration: ReconnectDurationPreset): Message {
        val frozen = FrozenReconnectAdapter.freeze(ReconnectSettings(duration), ProviderSnapshot.capture(config))
        val port = frozen.observeFailures(raw) { error("known production protocols must not report unsupported") }
        return ChatRunner(port, object : ConversationStore { override fun save(message: Message) {} },
            BatteryTool { error("no local tools") }, RunnerOptions(reconnect = frozen.runnerPolicy())) {}.run(
            Message(MessageId("a"), ConversationId("c"), RunId("r"), "assistant", emptyList(), RunStatus.RUNNING), emptyList())
    }
    @Test fun everyProtocolContinuesWithBackgroundOffAndRetainsAcceptedPrefix() {
        for (protocol in ProviderProtocol.entries.filter { it != ProviderProtocol.UNKNOWN }) {
            val config = ModelSettings("https://fixture.invalid/v1", "fixture", "synthetic", false, protocol = protocol)
            val connections = mutableListOf<Connection>()
            val connect: (URL) -> HttpsURLConnection = { url -> Connection(url, stream(protocol,
                if (connections.isEmpty()) "discard" else "fresh", connections.isEmpty())).also(connections::add) }
            val raw = when (protocol) {
                ProviderProtocol.RESPONSES -> ResponsesModel(config, connect)
                ProviderProtocol.MESSAGES -> MessagesModel(config, connect)
                else -> NativeCompletionModel(config, connect)
            }
            val result = run(config, raw, ReconnectDurationPreset.WINDOW_30S)
            assertEquals(protocol.name, RunStatus.COMPLETED, result.status)
            assertEquals(protocol.name, "discardfresh", result.blocks.filterIsInstance<MessageBlock.Text>().joinToString("") { it.text })
            assertEquals(2, connections.size)
            assertEquals(connections[0].url, connections[1].url)
            assertNotEquals(connections[0].sent.toString("UTF-8"), connections[1].sent.toString("UTF-8"))
            val continued = JSONObject(connections[1].sent.toString("UTF-8"))
            val rows = continued.getJSONArray(when (protocol) {
                ProviderProtocol.RESPONSES -> "input"
                ProviderProtocol.GEMINI -> "contents"
                else -> "messages"
            })
            assertEquals(2, rows.length())
            assertEquals(if (protocol == ProviderProtocol.GEMINI) "model" else "assistant", rows.getJSONObject(0).getString("role"))
            assertTrue(rows.getJSONObject(0).toString().contains("discard"))
            assertEquals("user", rows.getJSONObject(1).getString("role"))
            assertTrue(rows.getJSONObject(1).toString().contains("Do not repeat"))
            assertEquals(listOf("POST", "POST"), connections.map { it.requestMethod })
        }
    }
    @Test fun everyProtocolPauseAndFastResumeRetriesInsteadOfSilentlyLosingFinalText() {
        for (protocol in ProviderProtocol.entries.filter { it != ProviderProtocol.UNKNOWN }) {
            val config = ModelSettings("https://fixture.invalid/v1", "fixture", "synthetic", false, protocol = protocol)
            val connections = mutableListOf<Connection>()
            val connect: (URL) -> HttpsURLConnection = { url -> Connection(url,
                stream(protocol, if (connections.isEmpty()) "discard" else "fresh", false)).also(connections::add) }
            val raw = when (protocol) {
                ProviderProtocol.RESPONSES -> ResponsesModel(config, connect)
                ProviderProtocol.MESSAGES -> MessagesModel(config, connect)
                else -> NativeCompletionModel(config, connect)
            }
            lateinit var runner: ChatRunner
            var paused = false
            fun wrap(session: ModelSession): ModelSession {
                val retained = session as RequestRetryModelSession
                return object : RequestRetryModelSession {
                    override val canResume: Boolean get() = retained.canResume
                    override fun prepareContinuation(continuation: RequestContinuation) = retained.prepareContinuation(continuation)
                    override fun next(outputs: List<ToolOutput>, sink: (ModelEvent) -> Unit) = retained.next(outputs) { event ->
                        if (!paused && (event is ModelEvent.TextDelta || event is ModelEvent.TextFinal)) {
                            paused = true
                            assertTrue(runner.pause())
                            assertTrue(runner.resume())
                        }
                        sink(event)
                    }
                    override fun resume(sink: (ModelEvent) -> Unit) = retained.resume(sink)
                    override fun disconnectTransport() = retained.disconnectTransport()
                    override fun cancel() = retained.cancel()
                }
            }
            val port = object : ModelPort {
                override fun open(history: List<Message>) = wrap(raw.open(history))
                override fun open(history: List<Message>, tools: Set<ReadOnlyTool>) = wrap(raw.open(history, tools))
                override fun open(history: List<Message>, definitions: List<ToolDefinition>) = wrap(raw.open(history, definitions))
            }
            val frozen = FrozenReconnectAdapter.freeze(ReconnectSettings(ReconnectDurationPreset.WINDOW_30S), ProviderSnapshot.capture(config))
            runner = ChatRunner(port, object : ConversationStore { override fun save(message: Message) {} },
                BatteryTool { error("no tools") }, RunnerOptions(reconnect = frozen.runnerPolicy())) {}
            val result = runner.run(Message(MessageId("a"), ConversationId("c"), RunId("r"), "assistant", emptyList(), RunStatus.RUNNING), emptyList())
            assertTrue(protocol.name, paused)
            assertEquals(protocol.name, RunStatus.COMPLETED, result.status)
            assertEquals(protocol.name, listOf("fresh"), result.blocks.filterIsInstance<MessageBlock.Text>().map { it.text })
            assertEquals(protocol.name, 2, connections.size)
        }
    }
    @Test fun emptyPublicOutputRetriesIdenticalBodyForEveryProtocol() {
        for (protocol in ProviderProtocol.entries.filter { it != ProviderProtocol.UNKNOWN }) {
            val config = ModelSettings("https://fixture.invalid/v1", "fixture", "synthetic", false, protocol = protocol)
            val connections = mutableListOf<Connection>()
            val connect: (URL) -> HttpsURLConnection = { url -> Connection(url,
                stream(protocol, if (connections.isEmpty()) "" else "answer", connections.isEmpty())).also(connections::add) }
            val raw = when (protocol) {
                ProviderProtocol.RESPONSES -> ResponsesModel(config, connect)
                ProviderProtocol.MESSAGES -> MessagesModel(config, connect)
                else -> NativeCompletionModel(config, connect)
            }
            assertEquals(protocol.name, RunStatus.COMPLETED, run(config, raw, ReconnectDurationPreset.WINDOW_30S).status)
            assertEquals(2, connections.size)
            assertEquals(protocol.name, connections[0].sent.toString("UTF-8"), connections[1].sent.toString("UTF-8"))
        }
    }

    @Test fun twoDisconnectsRebuildOneCumulativePrefixAndReopenedHistoryDoesNotDuplicateIt() {
        for (protocol in ProviderProtocol.entries.filter { it != ProviderProtocol.UNKNOWN }) {
            val config = ModelSettings("https://fixture.invalid/v1", "fixture", "synthetic", false, protocol = protocol)
            val connections = mutableListOf<Connection>()
            val connect: (URL) -> HttpsURLConnection = { url ->
                val index = connections.size
                Connection(url, stream(protocol, when (index) { 0 -> "alpha "; 1 -> "beta "; else -> "gamma" }, index < 2)).also(connections::add)
            }
            val raw = when (protocol) {
                ProviderProtocol.RESPONSES -> ResponsesModel(config, connect)
                ProviderProtocol.MESSAGES -> MessagesModel(config, connect)
                else -> NativeCompletionModel(config, connect)
            }
            val result = run(config, raw, ReconnectDurationPreset.WINDOW_30S)
            assertEquals(protocol.name, RunStatus.COMPLETED, result.status)
            assertEquals("alpha beta gamma", result.blocks.filterIsInstance<MessageBlock.Text>().joinToString("") { it.text })
            val third = connections[2].sent.toString("UTF-8")
            assertEquals(1, Regex("alpha").findAll(third).count())
            assertEquals(1, Regex("beta").findAll(third).count())
            assertTrue(third.contains("alpha beta "))
            raw.open(listOf(result)).next(emptyList()) {}
            val reopened = connections[3].sent.toString("UTF-8")
            assertEquals(protocol.name, 1, Regex("alpha").findAll(reopened).count())
            assertEquals(protocol.name, 1, Regex("beta").findAll(reopened).count())
            assertEquals(protocol.name, 1, Regex("gamma").findAll(reopened).count())
        }
    }

    @Test fun responsesWithMissingTerminalToolConfirmationDoesNotPostAgainEvenWithReconnectEnabled() {
        val config = ModelSettings("https://fixture.invalid/v1", "fixture", "synthetic", false, protocol = ProviderProtocol.RESPONSES)
        val tool = JSONObject().put("type", "function_call").put("id", "fc_fixture").put("call_id", "call_fixture")
            .put("name", "get_battery_status").put("arguments", "{}")
        val wire = frame("response.output_text.delta", JSONObject().put("item_id", "m").put("content_index", 0).put("delta", "kept")) +
            frame("response.output_item.done", JSONObject().put("output_index", 2).put("item", tool)) +
            frame("response.completed", JSONObject().put("response", JSONObject().put("status", "completed").put("output",
                JSONArray().put(JSONObject().put("type", "message").put("id", "m").put("content", JSONArray())))))
        val connections = mutableListOf<Connection>()
        val raw = ResponsesModel(config, { url ->
            Connection(url, if (connections.isEmpty()) wire else response("must not be requested", false)).also(connections::add)
        })
        val result = run(config, raw, ReconnectDurationPreset.WINDOW_30S)
        assertEquals(RunStatus.FAILED, result.status)
        assertTrue(result.error.orEmpty().contains("缺少此前声明的工具调用"))
        assertEquals("kept", result.blocks.filterIsInstance<MessageBlock.Text>().joinToString("") { it.text })
        assertTrue(result.blocks.none { it is MessageBlock.Tool })
        assertEquals(listOf("POST"), connections.map { it.requestMethod })
    }

    @Test fun noneNeverRetriesEvenThoughProductionSessionSupportsIt() {
        for (protocol in ProviderProtocol.entries.filter { it != ProviderProtocol.UNKNOWN }) {
            val config = ModelSettings("https://fixture.invalid/v1", "fixture", "synthetic", false, protocol = protocol)
            var requests = 0
            val connect: (URL) -> HttpsURLConnection = { url -> requests++; Connection(url, stream(protocol, "partial", true)) }
            val raw = when (protocol) {
                ProviderProtocol.RESPONSES -> ResponsesModel(config, connect)
                ProviderProtocol.MESSAGES -> MessagesModel(config, connect)
                else -> NativeCompletionModel(config, connect)
            }
            val result = run(config, raw, ReconnectDurationPreset.NONE)
            assertEquals(protocol.name, RunStatus.FAILED, result.status)
            assertEquals(protocol.name, 1, requests)
        }
    }
    @Test fun noneNeverRefreshesOAuthAfterRejectedRequest() {
        val auth = CodexAuth("00000000-0000-0000-0000-000000000001")
        val config = ModelSettings(CodexOAuthProtocol.BASE_URL, "gpt-fixture", "", false, responsesPath = "/responses", oauth = auth)
        var requests = 0
        val raw = ResponsesModel(config, { url -> requests++; Connection(url, "", 401) }, null,
            oauthHeaders = { mapOf("Authorization" to "Bearer old") },
            oauthRefresh = { _, _ -> error("NONE must not refresh rejected credentials") })
        assertEquals(RunStatus.FAILED, run(config, raw, ReconnectDurationPreset.NONE).status)
        assertEquals(1, requests)
    }
    @Test fun failedForcedOAuthRefreshNeverReturnsToRejectedCredentialsOrPostsAgain() {
        val auth = CodexAuth("00000000-0000-0000-0000-000000000001")
        val config = ModelSettings(CodexOAuthProtocol.BASE_URL, "gpt-fixture", "", false, responsesPath = "/responses", oauth = auth)
        for (reason in listOf(CodexOAuthFailureReason.NETWORK, CodexOAuthFailureReason.TIMEOUT,
            CodexOAuthFailureReason.SERVER, CodexOAuthFailureReason.RATE_LIMITED, CodexOAuthFailureReason.AUTHORIZATION_EXPIRED)) {
            var requests = 0
            var refreshes = 0
            var ordinary = 0
            val raw = ResponsesModel(config, { url -> requests++; Connection(url, "", 401) }, null,
                oauthHeaders = { ordinary++; mapOf("Authorization" to "Bearer rejected") },
                oauthRefresh = { _, _ -> refreshes++; throw CodexOAuthFailure(reason, "refresh") })
            assertEquals(reason.name, RunStatus.FAILED, run(config, raw, ReconnectDurationPreset.WINDOW_30S).status)
            assertEquals(reason.name, 1, requests)
            assertEquals(reason.name, 1, ordinary)
            assertEquals(reason.name, 1, refreshes)
        }
    }
    @Test fun oauth401RefreshesOnceAndKeepsOriginalEndpointAndRequest() {
        val auth = CodexAuth("00000000-0000-0000-0000-000000000001")
        val config = ModelSettings(CodexOAuthProtocol.BASE_URL, "gpt-fixture", "", false, responsesPath = "/responses", oauth = auth)
        for (secondStatus in listOf(200, 401)) {
            val connections = mutableListOf<Connection>(); var refreshes = 0
            val raw = ResponsesModel(config, { url -> Connection(url, response("fresh", false),
                if (connections.isEmpty()) 401 else secondStatus).also(connections::add) }, null,
                oauthHeaders = { mapOf("Authorization" to "Bearer old") },
                oauthRefresh = { frozen, rejected -> assertEquals(auth, frozen); assertEquals("Bearer old", rejected)
                    refreshes++; mapOf("Authorization" to "Bearer rotated") })
            val result = run(config, raw, ReconnectDurationPreset.WINDOW_30S)
            assertEquals(if (secondStatus == 200) RunStatus.COMPLETED else RunStatus.FAILED, result.status)
            assertEquals(2, connections.size); assertEquals(1, refreshes)
            assertEquals("Bearer rotated", connections[1].getRequestProperty("Authorization"))
            assertEquals(connections[0].url, connections[1].url)
            assertEquals(connections[0].url, connections[1].url)
            assertEquals(connections[0].sent.toString("UTF-8"), connections[1].sent.toString("UTF-8"))
        }
    }
    @Test fun protocolFailureUsesExistingReconnectAndNoneStillStopsForEveryProtocol() =
        checkReconnectForEveryProtocol("data: {invalid}\n\n", 200)

    @Test fun http403UsesExistingReconnectAndNoneStillStopsForEveryProtocol() =
        checkReconnectForEveryProtocol("", 403)

    @Test fun http408RetriesOnlyWhenEnabledForEveryProtocol() =
        checkReconnectForEveryProtocol("", 408)

    @Test fun streamTimeoutRetriesOnlyWhenEnabledForEveryProtocol() =
        checkReconnectForEveryProtocol("data: {\"type\":\"error\",\"error\":{\"type\":\"error\",\"code\":\"request_timeout\"}}\n\n", 200)

    private fun checkReconnectForEveryProtocol(firstBody: String, firstStatus: Int) {
        for (protocol in ProviderProtocol.entries.filter { it != ProviderProtocol.UNKNOWN }) {
            for (duration in listOf(ReconnectDurationPreset.WINDOW_30S, ReconnectDurationPreset.NONE)) {
                val config = ModelSettings("https://fixture.invalid/v1", "fixture", "synthetic", false, protocol = protocol)
                val connections = mutableListOf<Connection>()
                val connect: (URL) -> HttpsURLConnection = { url -> Connection(url,
                    if (connections.isEmpty()) firstBody else stream(protocol, "answer", false),
                    if (connections.isEmpty()) firstStatus else 200).also(connections::add) }
                val raw = when (protocol) {
                    ProviderProtocol.RESPONSES -> ResponsesModel(config, connect)
                    ProviderProtocol.MESSAGES -> MessagesModel(config, connect)
                    else -> NativeCompletionModel(config, connect)
                }
                val result = run(config, raw, duration)
                assertEquals(protocol.name, if (duration == ReconnectDurationPreset.NONE) RunStatus.FAILED else RunStatus.COMPLETED, result.status)
                assertEquals(protocol.name, if (duration == ReconnectDurationPreset.NONE) 1 else 2, connections.size)
                if (connections.size == 2) assertEquals(connections[0].sent.toString("UTF-8"), connections[1].sent.toString("UTF-8"))
            }
        }
    }

    @Test fun rejectedCredentialsAndConfigurationNeverBlindlyRepost() {
        for (protocol in ProviderProtocol.entries.filter { it != ProviderProtocol.UNKNOWN }) {
            for (status in listOf(400, 401, 404, 409, 413, 422)) {
                val config = ModelSettings("https://fixture.invalid/v1", "fixture", "synthetic", false, protocol = protocol)
                var requests = 0
                val connect: (URL) -> HttpsURLConnection = { url -> requests++; Connection(url, "", status) }
                val raw = when (protocol) {
                    ProviderProtocol.RESPONSES -> ResponsesModel(config, connect)
                    ProviderProtocol.MESSAGES -> MessagesModel(config, connect)
                    else -> NativeCompletionModel(config, connect)
                }
                assertEquals(protocol.name, RunStatus.FAILED, run(config, raw, ReconnectDurationPreset.WINDOW_30S).status)
                assertEquals("$protocol HTTP $status", 1, requests)
            }
        }
    }

    @Test fun requestRetryKeepsUnsafeAndConfigurationFailuresOutOfRecovery() {
        val retry = ModelRequestRetry()
        for (failure in ModelFailure.entries) {
            retry.capture(emptyList()) {}
            retry.failed(ModelRequestException(failure))
            assertEquals(failure.name, failure in setOf(ModelFailure.NETWORK, ModelFailure.TIMEOUT,
                ModelFailure.SERVER, ModelFailure.RATE_LIMIT, ModelFailure.PROTOCOL), retry.available)
        }
    }

    @Test fun explicitRefusalAndOutputLimitDoNotResubmitMessagesRequest() {
        for (reason in listOf("refusal", "max_tokens")) {
            val config = ModelSettings("https://fixture.invalid/v1", "fixture", "synthetic", false, protocol = ProviderProtocol.MESSAGES)
            var requests = 0
            val raw = MessagesModel(config, { url ->
                requests++
                Connection(url, messages("partial", false).replace("end_turn", reason))
            })
            val result = run(config, raw, ReconnectDurationPreset.WINDOW_30S)
            assertEquals(reason, RunStatus.FAILED, result.status)
            assertEquals(reason, 1, requests)
            assertEquals("partial", result.blocks.filterIsInstance<MessageBlock.Text>().joinToString("") { it.text })
        }
    }

}
