package app.daiyu.android.model

import app.daiyu.android.domain.*
import app.daiyu.android.references.MessageQuote
import app.daiyu.android.references.MessageReferenceReader
import app.daiyu.android.storage.ModelSettings
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.URL
import java.security.cert.Certificate
import javax.net.ssl.HttpsURLConnection

class ProviderRequestWireTest {
    private val quoteOwner = ConversationId("quote-owner")
    private fun row(id: String, text: String, role: String = Message.USER_ROLE) = Message(MessageId(id),
        quoteOwner, RunId("r-$id"), role, listOf(MessageBlock.Text("body", text)), RunStatus.COMPLETED)
    private fun quoteLine(message: Message, text: String, count: Int = 1, offset: Int = 0): String {
        val key = MessageQuote.turnKey(message.conversationId.value, message.runId.value, message.id.value, offset)
        return MessageQuote(if (message.role == Message.USER_ROLE) "用户" else "助手", text).located(key, count).serialize()
    }

    @Test fun quotedMessagesUseOnlyPairedMarkersInAllFourProtocols() {
        val body = "unique-original-" + "很长的回答".repeat(500)
        val answer = row("a", body, Message.ASSISTANT_ROLE)
        val user = row("u", "first question")
        val question = row("q", "继续\n${quoteLine(answer, body)}\n${quoteLine(user, "first question")}")
        val rows = listOf(user, answer, question)
        val reader = MessageReferenceReader(quoteOwner) { error("retained quotes need no database read") }
        val wires = listOf(ResponsesRequest.history(rows, references = reader), MessagesRequest.history(rows, references = reader),
            NativeCompletionRequest.history(ProviderProtocol.CHAT_COMPLETIONS, rows, references = reader),
            NativeCompletionRequest.history(ProviderProtocol.GEMINI, rows, references = reader))
        val marker = Regex("#q[0-9a-f]+")
        for (wire in wires) {
            val text = wire.toString()
            assertEquals(1, text.split("unique-original-").size - 1)
            assertEquals(1, text.split("first question").size - 1)
            assertEquals(listOf(2, 2), marker.findAll(text).groupingBy { it.value }.eachCount().values.toList())
            assertTrue(text.contains("继续")); assertFalse(text.contains("工具")); assertFalse(text.contains(MessageQuote.PREFIX))
        }
        assertFalse(reader.available)
        assertTrue(app.daiyu.android.context.DaiyuCompaction.history(rows) <
            app.daiyu.android.context.DaiyuCompaction.history(rows.take(2)) + 220)
        assertTrue((question.blocks.single() as MessageBlock.Text).text.contains(body))
    }

    @Test fun quotedMessagesRecoverOnlySelectedEvidenceAfterCompactionAndRevokeOnReopen() {
        val answer = row("a", "完整回复", Message.ASSISTANT_ROLE).let { it.copy(blocks = it.blocks +
            MessageBlock.Tool(ToolInvocation(ToolCallId("call"), "sample", "{\"key\":1}"), "tool-result"),
            reportedReasoning = listOf(ReportedReasoning("reported", "甲😀乙")), protocolItems = listOf("opaque-private-item")) }
        val quote = quoteLine(answer, "完整回复")
        val question = row("q", "追问\n$quote")
        val reader = MessageReferenceReader(quoteOwner) { listOf(row("unrelated", "not-selected"), answer, question) }
        val missing = ResponsesRequest.history(listOf(question), references = reader).toString()
        assertTrue(missing.contains("完整回复")); assertTrue(missing.contains("工具1，公开思考1"))
        for (hidden in listOf("tool-result", "甲", "opaque-private", "not-selected")) assertFalse(missing.contains(hidden))
        val ref = Regex("#(q[0-9a-f]+)").find(missing)!!.groupValues[1]
        fun read(view: String, offset: Int = 0, limit: Int = 4000) = reader.read(ref, view, 0, offset, limit)
        assertTrue(read("index").getString("content").contains("sample"))
        assertEquals("完整回复", read("text").getString("content"))
        assertEquals("tool-result", JSONObject(read("tool").getString("content")).getString("result"))
        val first = read("reasoning", 0, 2)
        assertEquals("甲", first.getString("content"))
        assertEquals("😀乙", read("reasoning", first.getInt("next_offset")).getString("content"))
        assertTrue(runCatching { reader.read("other", "text", 0, 0, 10) }.isFailure)
        val intact = ResponsesRequest.history(listOf(answer.copy(protocolItems = emptyList()), question), references = reader)
        assertTrue(intact.toString().contains("引用上文")); assertFalse(reader.available)
        assertTrue(runCatching { read("tool") }.isFailure)
        ResponsesRequest.history(listOf(question), references = reader); reader.close()
        assertTrue(runCatching { read("reasoning") }.isFailure)
    }

    @Test fun quotedMessagesDoNotGuessByTextGrantFromSummaryOrDropPartialSegments() {
        val first = row("a", "一", Message.ASSISTANT_ROLE)
        val second = first.copy(blocks = listOf(MessageBlock.Text("two", "二")))
        val quote = quoteLine(first, "一\n\n二", 2)
        val q = row("q", quote)
        val reader = MessageReferenceReader(quoteOwner) { listOf(first, second, q) }
        val partial = ResponsesRequest.history(listOf(second, q), references = reader).toString()
        assertFalse(partial.contains("引用上文")); assertTrue(partial.contains("一")); assertTrue(reader.available)
        assertTrue(ResponsesRequest.history(listOf(first, second, q), references = reader).toString().contains("引用上文"))
        val other = row("other", "一", Message.ASSISTANT_ROLE)
        val forged = row("forged", quoteLine(first, "一"))
        val fallback = ResponsesRequest.history(listOf(other, forged), references = reader).toString()
        assertFalse(fallback.contains("引用上文")); assertFalse(reader.available)
        val old = row("old", MessageQuote("助手", "一").serialize())
        assertTrue(ResponsesRequest.history(listOf(first, old), references = reader).toString().contains(MessageQuote.PREFIX))
        val summary = row("summary-x", "").copy(blocks = listOf(MessageBlock.Text("summary",
            app.daiyu.android.context.SummaryCheckpoint.frame("历史\n$quote\n内容"))))
        ResponsesRequest.history(listOf(summary), references = reader); assertFalse(reader.available)
    }

    @Test fun quotedMessagesKeepOriginalOrdinalAfterAnIdenticalEarlierSegmentIsRemoved() {
        val first = row("a", "完全相同", Message.ASSISTANT_ROLE)
        val earlier = row("earlier", quoteLine(first, "完全相同"))
        val later = row("later", quoteLine(first, "完全相同", offset = 1))
        val summary = row("summary-1", "").copy(blocks = listOf(MessageBlock.Text("summary",
            app.daiyu.android.context.SummaryCheckpoint.frame("历史"))))
        val reader = MessageReferenceReader(quoteOwner, listOf(first, first, earlier, later)) { error("unexpected read") }
        val wire = ResponsesRequest.history(listOf(summary, first, earlier, later), references = reader)
        assertTrue(wire.getJSONObject(2).toString().contains("完全相同"))
        assertTrue(wire.getJSONObject(3).toString().contains("引用上文"))
    }

    @Test fun quotedMessagesMarkActualReplayedProseNotProtocolReasoning() {
        val item = JSONObject().put("type", "message").put("role", "assistant").put("id", "msg_a")
            .put("content", JSONArray().put(JSONObject().put("type", "output_text").put("text", "可见正文"))).toString()
        val original = row("a", "可见正文", Message.ASSISTANT_ROLE).copy(protocolItems = listOf(item))
        val q = row("q", quoteLine(original, "可见正文"))
        val wire = ResponsesRequest.history(listOf(original, q))
        assertTrue(wire.getJSONObject(0).getJSONArray("content").getJSONObject(0).getString("text").contains("【消息 #"))
        assertFalse(wire.getJSONObject(1).toString().contains("可见正文"))
        assertEquals(item, original.protocolItems.single())
        val changed = original.copy(protocolItems = listOf(item.replace("可见正文", "不同正文")))
        assertTrue(ResponsesRequest.history(listOf(changed, q)).getJSONObject(1).toString().contains("可见正文"))
    }

    @Test fun wholeMessageQuoteRecoversFilesAndNestedLinksWithoutFollowingThemAutomatically() {
        val original = row("first", "原始正文")
        val nested = quoteLine(original, "原始正文")
        val file = "content://fixture/document/a%2Bb"
        val directory = "content://fixture/tree/other%3Araw"
        val conversationRef = app.daiyu.android.references.PromptReferences.encode("secret-conversation-id", "另一个会话")
        val outer = row("middle", "$nested\n文件引用（未读取）：$file\n附件信息（按需读取）：报告.txt（12 字节）\n目录引用（未读取）：$directory\n$conversationRef")
        val source = MessageQuote.turnKey(outer.conversationId.value, outer.runId.value, outer.id.value, 0)
        val q = MessageQuote("用户", "", extras = "fdqc").located(source, 1)
        val question = row("question", "继续\n${q.serialize()}")
        MessageReferenceReader(quoteOwner, listOf(original, outer, question)) { error("read only frozen history") }.use { refs ->
            val wire = ResponsesRequest.history(listOf(question), references = refs).toString()
            assertTrue(wire.contains("无正文")); assertTrue(wire.contains("文件／目录／路径引用2"))
            for (raw in listOf(file, directory, "原始正文", "secret-conversation-id")) assertFalse(wire.contains(raw))
            fun detail(key: String, view: String, index: Int = 0) = JSONObject(refs.read(key, view, index, 0, 16000).getString("content"))
            val index = detail(q.wireKey(), "index")
            assertEquals(2, index.getJSONArray("attachments").length())
            assertFalse(index.toString().contains(file))
            assertEquals(file, detail(q.wireKey(), "attachment").getString("locator"))
            assertFalse(detail(q.wireKey(), "attachment", 1).getBoolean("access_granted_by_reference"))
            assertEquals(directory, detail(q.wireKey(), "attachment", 1).getString("locator"))
            assertFalse(index.toString().contains("secret-conversation-id"))
            val child = detail(q.wireKey(), "nested").getString("ref")
            assertEquals("原始正文", refs.read(child, "text", 0, 0, 100).getString("content"))
            ResponsesRequest.history(listOf(original), references = refs)
            assertTrue(runCatching { refs.read(child, "text", 0, 0, 100) }.isFailure)
        }
    }

    @Test fun assistantToolOnlyQuoteContainsNoToolOrReasoningInAutomaticPayload() {
        val evidence = row("tool-only", "", Message.ASSISTANT_ROLE).copy(
            blocks = listOf(MessageBlock.Tool(ToolInvocation(ToolCallId("t"), "fixture", "{}"), "PRIVATE_TOOL_RESULT")),
            reportedReasoning = listOf(ReportedReasoning("thought", "PRIVATE_REPORTED_THOUGHT")))
        val source = MessageQuote.turnKey(quoteOwner.value, evidence.runId.value, evidence.id.value, 0)
        val quote = MessageQuote("助手", "", extras = "tr").located(source, 1)
        val q = row("tool-citing", quote.serialize())
        MessageReferenceReader(quoteOwner, listOf(evidence, q)) { error("no lookup") }.use { refs ->
            val wire = ResponsesRequest.history(listOf(q), references = refs).toString()
            assertTrue(wire.contains("工具1，公开思考1"))
            assertFalse(wire.contains("PRIVATE_"))
            assertTrue(refs.available)
        }
    }

    private val settings = ModelSettings("https://example.invalid/v1/responses", "gpt-5", "synthetic-key", false, customHeaders = ProviderHeaders.parse("""{"x-tenant":"private-tenant"}"""))
    private class Connection(body: String, private val status: Int = 200) : HttpsURLConnection(URL("https://example.invalid/fixture")) {
        val sent = ByteArrayOutputStream()
        private val received = body.byteInputStream()
        var closed = false
        override fun connect() {}
        override fun disconnect() { closed = true; received.close() }
        override fun usingProxy() = false
        override fun getCipherSuite() = "fixture"
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate> = emptyArray()
        override fun getOutputStream(): java.io.OutputStream {
            assertEquals("private-tenant", getRequestProperty("x-tenant"))
            return sent
        }
        override fun getInputStream() = received
        override fun getResponseCode() = status
        override fun getErrorStream() = received
        override fun getContentType() = if (status >= 400) "application/json" else "text/event-stream"
        fun body() = JSONObject(sent.toString("UTF-8"))
    }
    private fun response(vararg items: JSONObject): String = items.filter { it.optString("type") == "function_call" }.joinToString("") { "data: " + JSONObject().put("type", "response.output_item.done").put("item", it) + "\n\n" } + "data: " + JSONObject().put("type", "response.completed")
        .put("response", JSONObject().put("status", "completed").put("output", JSONArray(items.toList()))) + "\n\n"
    private fun expectRejected(work: () -> Unit) {
        try { work(); fail("invalid policy must fail before connection") } catch (_: IllegalArgumentException) {}
    }

    private fun versionMessagesSettings(version: String?) = settings.copy(
        endpoint = "https://example.invalid/v1/messages", model = "claude-fixture",
        protocol = ProviderProtocol.MESSAGES, requestOptions = ProviderRequestOptions(anthropicVersion = version))

    @Test fun stoppedWorkflowReceiptsAreRebuiltInTheSelectedProtocol() {
        val confirmed = MessageBlock.Tool(ToolInvocation(ToolCallId("retained-call"), "fixture_tool", "{}"), "retained-receipt")
        val pending = MessageBlock.Tool(ToolInvocation(ToolCallId("unknown-call"), "fixture_tool", "{}"))
        val stopped = Message(MessageId("stopped"), ConversationId("c"), RunId("r"), Message.ASSISTANT_ROLE,
            listOf(confirmed, pending), RunStatus.STOPPED, protocolItems = listOf("old-provider-only-snapshot"))
        val projected = ModelHistory.requireResolvedTools(listOf(stopped))
        val requests = listOf(
            NativeCompletionRequest.history(ProviderProtocol.CHAT_COMPLETIONS, projected),
            NativeCompletionRequest.history(ProviderProtocol.GEMINI, projected),
            MessagesRequest.history(projected),
            ResponsesRequest.history(projected),
        )
        for (request in requests) {
            val wire = request.toString()
            assertTrue(wire.contains("retained-receipt"))
            assertTrue(wire.contains("retained-call"))
            assertTrue(wire.contains("unknown-call"))
            assertTrue(wire.contains("replay_allowed"))
            assertFalse(wire.contains("old-provider-only-snapshot"))
        }
        assertEquals(RunStatus.STOPPED, stopped.status)
        assertNull(pending.result)
    }

    @Test fun messagesVersionUsesDefaultOrConfiguredHeaderButNeverBodyField() {
        val events = listOf(
            JSONObject().put("type", "message_start").put("message", JSONObject().put("id", "msg")
                .put("role", "assistant").put("content", JSONArray())),
            JSONObject().put("type", "content_block_start").put("index", 0)
                .put("content_block", JSONObject().put("type", "text").put("text", "ok")),
            JSONObject().put("type", "content_block_stop").put("index", 0),
            JSONObject().put("type", "message_delta").put("delta", JSONObject().put("stop_reason", "end_turn")),
            JSONObject().put("type", "message_stop"))
        val user = Message(MessageId("u"), ConversationId("c"), RunId("r"), "user",
            listOf(MessageBlock.Text("u", "hi")), RunStatus.COMPLETED)
        for (version in listOf(null, "2024-02-29")) {
            val config = versionMessagesSettings(version)
            val conn = Connection(events.joinToString("") { "event: ${it.getString("type")}\ndata: $it\n\n" })
            var calls = 0
            MessagesModel(config) { calls++; conn }.open(listOf(user)).next(emptyList()) {}
            assertEquals(1, calls)
            assertEquals(version ?: "2023-06-01", conn.getRequestProperty("anthropic-version"))
            assertEquals("synthetic-key", conn.getRequestProperty("x-api-key"))
            val body = conn.body()
            assertEquals("claude-fixture", body.getString("model"))
            assertEquals(1, body.getJSONArray("messages").length())
            assertTrue(body.getBoolean("stream"))
            assertFalse(body.has("anthropic_version"))
            assertFalse(body.has("anthropic-version"))
            assertTrue(conn.closed)
        }
    }

    @Test fun arkPlanMessagesPostsToThePlanPathWithBearer() {
        val base = "https://ark.cn-beijing.volces.com/api/plan"
        val config = versionMessagesSettings(null).copy(endpoint = base, model = "ark-code-latest")
        val user = Message(MessageId("u"), ConversationId("c"), RunId("r"), "user",
            listOf(MessageBlock.Text("u", "hi")), RunStatus.COMPLETED)
        val events = listOf(
            JSONObject().put("type", "message_start").put("message", JSONObject().put("id", "msg")
                .put("role", "assistant").put("content", JSONArray())),
            JSONObject().put("type", "content_block_start").put("index", 0)
                .put("content_block", JSONObject().put("type", "text").put("text", "ok")),
            JSONObject().put("type", "content_block_stop").put("index", 0),
            JSONObject().put("type", "message_delta").put("delta", JSONObject().put("stop_reason", "end_turn")),
            JSONObject().put("type", "message_stop"))
        for (origin in listOf(base, "https://example.invalid/api/plan/v1/messages")) {
            val expected = if (origin == base) "$base/v1/messages" else origin
            val conn = Connection(events.joinToString("") { "event: ${it.getString("type")}\ndata: $it\n\n" })
            var requestedUrl: URL? = null
            MessagesModel(config.copy(endpoint = origin)) { url -> requestedUrl = url; conn }
                .open(listOf(user)).next(emptyList()) {}
            assertEquals(expected, requestedUrl.toString())
            assertEquals("POST", conn.requestMethod)
            assertEquals("2023-06-01", conn.getRequestProperty("anthropic-version"))
            assertEquals(if (origin == base) "Bearer synthetic-key" else null, conn.getRequestProperty("Authorization"))
            assertEquals(if (origin == base) null else "synthetic-key", conn.getRequestProperty("x-api-key"))
            assertEquals("ark-code-latest", conn.body().getString("model"))
            assertFalse(conn.instanceFollowRedirects)
        }
    }

    @Test fun arkPlanOpenAiFormatsUseDifferentPathsOnTheSameSubscriptionBase() {
        val config = settings.copy(endpoint = "https://ark.cn-beijing.volces.com/api/plan/v3", model = "ark-code-latest")
        val conn = Connection(response())
        var requestedUrl: URL? = null
        ResponsesModel(config) { url -> requestedUrl = url; conn }.open(emptyList()).next(emptyList()) {}
        assertEquals("${config.endpoint}/responses", requestedUrl.toString())
        assertEquals("Bearer synthetic-key", conn.getRequestProperty("Authorization"))
        assertEquals("${config.endpoint}/chat/completions",
            config.copy(protocol = ProviderProtocol.CHAT_COMPLETIONS).requestEndpoint())
    }

    @Test fun invalidMessagesVersionFailsBeforeConnectionFactory() {
        for (version in listOf("", " ", "2023-6-01", "2023-02-29", "2023-13-01", "2023-06-31",
            "2023-06-01\r\nX-Injected: yes")) {
            var calls = 0
            expectRejected {
                MessagesModel(versionMessagesSettings(version)) {
                    calls++; throw AssertionError("connection attempted")
                }.open(emptyList()).next(emptyList()) {}
            }
            assertEquals(0, calls)
        }
    }

    @Test fun inactiveAnthropicVersionOnResponsesNeverBecomesAHeader() {
        val conn = Connection(response())
        ResponsesModel(settings.copy(requestOptions = ProviderRequestOptions(anthropicVersion = "2023-06-01"))) { conn }
            .open(emptyList()).next(emptyList()) {}
        assertNull(conn.getRequestProperty("anthropic-version"))
        assertEquals("Bearer synthetic-key", conn.getRequestProperty("Authorization"))
    }

    @Test fun responsesCustomEndpointAndKeyStayInBodyWithoutChangingConfiguration() {
        val custom = """{"endpoint":"https://body.invalid/v1/responses","key":"body-key","apiKey":"body-api-key","metadata":{"enabled":false,"attempt":7,"labels":["fixture"],"optional":null}}"""
        val config = settings.copy(requestOptions = ProviderRequestOptions(custom))
        val before = config.requestSnapshot()
        val conn = Connection(response())
        var requestedUrl: URL? = null
        ResponsesModel(config) { url -> requestedUrl = url; conn }.open(emptyList()).next(emptyList()) {}
        assertEquals("https://example.invalid/v1/responses", requestedUrl.toString())
        assertEquals("POST", conn.requestMethod)
        assertEquals("Bearer synthetic-key", conn.getRequestProperty("Authorization"))
        val body = conn.body()
        assertEquals("https://body.invalid/v1/responses", body.get("endpoint"))
        assertEquals("body-key", body.get("key"))
        assertEquals("body-api-key", body.get("apiKey"))
        val metadata = body.getJSONObject("metadata")
        assertEquals(false, metadata.get("enabled"))
        assertEquals(7, metadata.get("attempt"))
        assertEquals("fixture", metadata.getJSONArray("labels").get(0))
        assertSame(JSONObject.NULL, metadata.get("optional"))
        assertEquals(before, config.requestSnapshot())
        assertEquals(custom, config.requestOptions.customBody)
        assertTrue(conn.closed)
    }

    @Test fun messagesCustomEndpointAndKeyStayInBodyWithoutChangingConfiguration() {
        val events = listOf(
            JSONObject().put("type", "message_start").put("message", JSONObject().put("id", "msg").put("role", "assistant").put("content", JSONArray())),
            JSONObject().put("type", "content_block_start").put("index", 0).put("content_block", JSONObject().put("type", "text").put("text", "ok")),
            JSONObject().put("type", "content_block_stop").put("index", 0),
            JSONObject().put("type", "message_delta").put("delta", JSONObject().put("stop_reason", "end_turn")),
            JSONObject().put("type", "message_stop")
        )
        val custom = """{"endpoint":"https://body.invalid/v1/messages","key":"body-key","apiKey":"body-api-key","metadata":{"enabled":false,"attempt":7,"labels":["fixture"],"optional":null}}"""
        val config = settings.copy(endpoint = "https://example.invalid/v1/messages", model = "claude-fixture",
            protocol = ProviderProtocol.MESSAGES, requestOptions = ProviderRequestOptions(custom))
        val before = config.requestSnapshot()
        val conn = Connection(events.joinToString("") { "event: ${it.getString("type")}\ndata: $it\n\n" })
        val user = Message(MessageId("u"), ConversationId("c"), RunId("r"), "user", listOf(MessageBlock.Text("u", "hi")), RunStatus.COMPLETED)
        var requestedUrl: URL? = null
        MessagesModel(config) { url -> requestedUrl = url; conn }.open(listOf(user)).next(emptyList()) {}
        assertEquals("https://example.invalid/v1/messages", requestedUrl.toString())
        assertEquals("POST", conn.requestMethod)
        assertEquals("synthetic-key", conn.getRequestProperty("x-api-key"))
        val body = conn.body()
        assertEquals("https://body.invalid/v1/messages", body.get("endpoint"))
        assertEquals("body-key", body.get("key"))
        assertEquals("body-api-key", body.get("apiKey"))
        assertEquals(MessagesRequest.DEFAULT_MAX_TOKENS, body.get("max_tokens"))
        val metadata = body.getJSONObject("metadata")
        assertEquals(false, metadata.get("enabled"))
        assertEquals(7, metadata.get("attempt"))
        assertEquals("fixture", metadata.getJSONArray("labels").get(0))
        assertSame(JSONObject.NULL, metadata.get("optional"))
        assertEquals(before, config.requestSnapshot())
        assertEquals(custom, config.requestOptions.customBody)
        assertTrue(conn.closed)
    }

    @Test fun actualResponsesPostMergesBeforeSelectingFinalModelTier() {
        val custom = """{"model":"relay/gpt-6","reasoning":{"effort":"high"},"metadata":{"user":"yes"},"service_tier":"auto"}"""
        val config = settings.copy(requestOptions = ProviderRequestOptions(custom, GptSpeedMode.FAST))
        val conn = Connection(response())
        var requestedUrl: URL? = null
        ResponsesModel(config) { url -> requestedUrl = url; conn }.open(emptyList()).next(emptyList()) {}
        assertEquals(config.requestEndpoint(), requestedUrl.toString())
        assertEquals("POST", conn.requestMethod); assertTrue(conn.doOutput); assertFalse(conn.instanceFollowRedirects)
        assertEquals("application/json", conn.getRequestProperty("Content-Type"))
        assertEquals("text/event-stream", conn.getRequestProperty("Accept"))
        val body = conn.body()
        assertEquals("relay/gpt-6", body.getString("model"))
        assertEquals("fast", body.getString("service_tier"))
        assertEquals("high", body.getJSONObject("reasoning").getString("effort"))
        assertEquals("yes", body.getJSONObject("metadata").getString("user"))
        assertEquals("Bearer synthetic-key", conn.getRequestProperty("Authorization"))
        assertTrue(body.getBoolean("stream")); assertFalse(body.getBoolean("store")); assertTrue(conn.closed)
        assertEquals("gpt-5", config.model)
        assertEquals(custom, config.requestOptions.customBody)
    }

    @Test fun codexPriorityAndUltraFastLeaveReasoningIndependent() {
        for ((mode, tier) in listOf(GptSpeedMode.FAST to "priority", GptSpeedMode.ULTRA_FAST to "ultrafast")) {
            val config = settings.copy(requestOptions = ProviderRequestOptions("""{"reasoning":{"effort":"low"}}""", mode, codex = true))
            val conn = Connection(response())
            ResponsesModel(config) { conn }.open(emptyList()).next(emptyList()) {}
            assertEquals(tier, conn.body().getString("service_tier"))
            assertEquals("low", conn.body().getJSONObject("reasoning").getString("effort"))
        }
    }

    @Test fun nonGptFinalModelDoesNotAcquireGptTier() {
        val config = settings.copy(requestOptions = ProviderRequestOptions("""{"model":"o3","service_tier":"auto"}""", GptSpeedMode.FAST))
        val conn = Connection(response())
        ResponsesModel(config) { conn }.open(emptyList()).next(emptyList()) {}
        assertEquals("auto", conn.body().getString("service_tier"))
    }

    @Test fun continuationReappliesFrozenPolicyAndKeepsBothPendingOutputs() {
        fun call(id: String) = JSONObject().put("type", "function_call").put("id", "fc-$id")
            .put("call_id", id).put("name", "fixture").put("arguments", "{}")
        val first = Connection(response(call("a"), call("b")))
        val second = Connection(response())
        var count = 0
        val config = settings.copy(requestOptions = ProviderRequestOptions("""{"metadata":{"source":"frozen"}}""", GptSpeedMode.FAST))
        val user = Message(MessageId("u"), ConversationId("c"), RunId("r"), "user", listOf(MessageBlock.Text("u", "trusted-user")), RunStatus.COMPLETED)
        val tool = app.daiyu.android.domain.ToolDefinition("fixture", "fixture tool", """{"type":"object","properties":{},"required":[],"additionalProperties":false}""")
        val session = ResponsesModel(config.requestSnapshot().asModelSettings()) { if (count++ == 0) first else second }.open(listOf(user), listOf(tool))
        session.next(emptyList()) {}
        session.next(listOf(ToolOutput(ToolCallId("a"), "one"), ToolOutput(ToolCallId("b"), "two"))) {}
        assertEquals(2, count)
        for (conn in listOf(first, second)) {
            assertEquals("frozen", conn.body().getJSONObject("metadata").getString("source"))
            val body = conn.body()
            assertEquals("fast", body.getString("service_tier")); assertTrue(conn.closed)
            assertEquals(false, body.get("store")); assertEquals(true, body.get("stream"))
            assertEquals("reasoning.encrypted_content", body.getJSONArray("include").getString(0))
            val schema = body.getJSONArray("tools").getJSONObject(0)
            assertEquals("fixture", schema.getString("name")); assertEquals(false, schema.get("strict"))
            assertEquals("object", schema.getJSONObject("parameters").getString("type"))
            assertFalse(body.has("previous_response_id"))
            assertEquals("trusted-user", body.getJSONArray("input").getJSONObject(0).getString("content"))
        }
        val input = second.body().getJSONArray("input")
        val outputs = (0 until input.length()).map { input.getJSONObject(it) }.filter { it.optString("type") == "function_call_output" }
        assertEquals(listOf("a" to "one", "b" to "two"), outputs.map { it.getString("call_id") to it.getString("output") })
        try { session.next(emptyList()) {}; fail("terminal must not replay") } catch (_: IllegalStateException) {}
        assertEquals(2, count)
    }

    @Test fun invalidPolicyCannotOpenTransportOrDiscloseCustomValues() {
        for (custom in listOf("{'secret':'sensitive'}", "{} trailing", "[]", """{"model":3}""", """{"stream":false}""", """{"input":null}""")) {
            var connections = 0
            expectRejected {
                ResponsesModel(settings.copy(requestOptions = ProviderRequestOptions(custom))) {
                    connections++; Connection(response())
                }.open(emptyList()).next(emptyList()) {}
            }
            assertEquals(0, connections)
        }
        val option = ProviderRequestOptions("""{"private":"sensitive"}""")
        val config = settings.copy(requestOptions = option)
        assertFalse(option.toString().contains("sensitive"))
        assertFalse(config.toString().contains("sensitive"))
        assertFalse(config.requestSnapshot().toString().contains("sensitive"))
    }

    @Test fun protocolOwnedFieldsCannotReplaceTrustedHistoryOrToolAdvertisement() {
        for (field in listOf("input", "messages", "tools", "stream", "store", "include",
            "previous_response_id", "conversation", "background", "tool_choice", "parallel_tool_calls")) {
            var connections = 0
            expectRejected {
                ResponsesModel(settings.copy(requestOptions = ProviderRequestOptions(JSONObject().put(field, JSONObject.NULL).toString()))) {
                    connections++; Connection(response())
                }.open(emptyList()).next(emptyList()) {}
            }
            assertEquals(field, 0, connections)
        }
    }

    @Test fun customArrayReplacementDoesNotShareMutableHistoryOrSchema() {
        val base = JSONObject().put("nested", JSONObject().put("a", true)).put("items", JSONArray().put(1))
        val supplied = JSONObject().put("nested", JSONObject().put("b", true)).put("items", JSONArray().put(2))
        val merged = RequestBodyMerge.merge(base, supplied)
        merged.getJSONObject("nested").put("a", false)
        merged.getJSONArray("items").put(3)
        assertTrue(base.getJSONObject("nested").getBoolean("a"))
        assertEquals(1, supplied.getJSONArray("items").length())
        assertEquals(2, merged.getJSONArray("items").getInt(0))
    }

    @Test fun messagesActualPostConsumesCustomBodyWithoutGptPolicy() {
        val events = listOf(
            JSONObject().put("type", "message_start").put("message", JSONObject().put("id", "msg").put("role", "assistant").put("content", JSONArray())),
            JSONObject().put("type", "content_block_start").put("index", 0).put("content_block", JSONObject().put("type", "text").put("text", "ok")),
            JSONObject().put("type", "content_block_stop").put("index", 0),
            JSONObject().put("type", "message_delta").put("delta", JSONObject().put("stop_reason", "end_turn")),
            JSONObject().put("type", "message_stop")
        )
        val conn = Connection(events.joinToString("") { "event: ${it.getString("type")}\ndata: $it\n\n" })
        val config = ModelSettings("https://example.invalid/v1/messages", "claude-fixture", "messages-key", false,
            customHeaders = settings.customHeaders, protocol = ProviderProtocol.MESSAGES, requestOptions = ProviderRequestOptions("""{"max_tokens":99,"service_tier":"standard_only","metadata":{"user_id":"fixture"}}"""))
        val user = Message(MessageId("u"), ConversationId("c"), RunId("r"), "user", listOf(MessageBlock.Text("u", "hi")), RunStatus.COMPLETED)
        var requestedUrl: URL? = null
        MessagesModel(config) { url -> requestedUrl = url; conn }.open(listOf(user)).next(emptyList()) {}
        assertEquals(config.requestEndpoint(), requestedUrl.toString())
        assertEquals("POST", conn.requestMethod); assertTrue(conn.doOutput); assertFalse(conn.instanceFollowRedirects)
        assertEquals(99, conn.body().getInt("max_tokens"))
        assertEquals("fixture", conn.body().getJSONObject("metadata").getString("user_id"))
        assertEquals("standard_only", conn.body().getString("service_tier"))
        assertEquals("messages-key", conn.getRequestProperty("x-api-key")); assertTrue(conn.closed)
        val retained = config.copy(requestOptions = ProviderRequestOptions(speedMode = GptSpeedMode.FAST))
        assertTrue(ModelFactory.create(retained) is MessagesModel)
        val wire = retained.requestOptions.apply(MessagesRequest.body(retained.model, JSONArray(), emptyList(), MessagesRequest.DEFAULT_MAX_TOKENS), ProviderProtocol.MESSAGES)
        assertFalse(wire.has("service_tier"))
    }

    @Test fun optionsRoundTripSnapshotAndBoundsStayImmutable() {
        val option = ProviderRequestOptions("""{"temperature":0.1}""", GptSpeedMode.NORMAL)
        assertEquals(option, ProviderRequestOptions.decode(option.encode()))
        val snapshot = settings.copy(requestOptions = option).requestSnapshot()
        assertEquals(option, snapshot.requestOptions)
        assertEquals(option, snapshot.asModelSettings().requestOptions)
        assertNotEquals(snapshot, settings.requestSnapshot())
        expectRejected { ProviderRequestOptions("{\"x\":\"" + "中".repeat(22000) + "\"}").validate(ProviderProtocol.RESPONSES) }
        val deep = "{\"x\":".repeat(65) + "0" + "}".repeat(65)
        expectRejected { ProviderRequestOptions(deep).validate(ProviderProtocol.RESPONSES) }
    }
    @Test fun criticalTypesRejectBeforeEitherProtocolConnects() {
        for (value in listOf<Any>(JSONObject.NULL, false, JSONObject(), JSONArray(), "   ")) {
            var connections = 0
            expectRejected {
                ResponsesModel(settings.copy(requestOptions = ProviderRequestOptions(JSONObject().put("model", value).toString()))) {
                    connections++; Connection(response())
                }.open(emptyList()).next(emptyList()) {}
            }
            assertEquals(0, connections)
        }
        val messages = settings.copy(endpoint = "https://example.invalid/v1/messages", protocol = ProviderProtocol.MESSAGES)
        val invalid = listOf("""{"max_tokens":"99"}""", """{"max_tokens":99.5}""", """{"max_tokens":true}""",
            """{"max_tokens":null}""", """{"max_tokens":0}""", """{"max_tokens":-1}""", """{"messages":[]}""", """{"tools":[]}""")
        for (body in invalid) {
            var connections = 0
            expectRejected {
                MessagesModel(messages.copy(requestOptions = ProviderRequestOptions(body))) {
                    connections++; Connection("")
                }.open(emptyList()).next(emptyList()) {}
            }
            assertEquals(body, 0, connections)
        }
    }

    @Test fun invalidServiceTierNeverReachesEitherTransport() {
        for (protocol in listOf(ProviderProtocol.RESPONSES, ProviderProtocol.MESSAGES)) {
            val invalid = mutableListOf<Any>(7, false, JSONObject(), JSONArray(), "", "   ")
            if (protocol == ProviderProtocol.MESSAGES) invalid.addAll(listOf(JSONObject.NULL, "priority", "fast", "ultrafast"))
            for (tier in invalid) {
                val options = ProviderRequestOptions(JSONObject().put("service_tier", tier).toString(),
                    if (protocol == ProviderProtocol.RESPONSES) GptSpeedMode.FAST else null)
                val config = settings.copy(protocol = protocol, requestOptions = options,
                    endpoint = if (protocol == ProviderProtocol.MESSAGES) "https://example.invalid/v1/messages" else settings.endpoint)
                var connections = 0
                expectRejected {
                    val factory: (URL) -> HttpsURLConnection = { connections++; Connection("") }
                    val model: ModelPort = if (protocol == ProviderProtocol.RESPONSES) ResponsesModel(config, factory)
                        else MessagesModel(config, factory)
                    model.open(emptyList()).next(emptyList()) {}
                }
                assertEquals("$protocol must reject a malformed tier before connecting", 0, connections)
            }
        }
    }

    @Test fun finalModelOverridesDetermineTierInBothDirections() {
        val nonGpt = Connection(response())
        ResponsesModel(settings.copy(requestOptions = ProviderRequestOptions("""{"model":"claude-fixture"}""", GptSpeedMode.FAST))) { nonGpt }
            .open(emptyList()).next(emptyList()) {}
        assertFalse(nonGpt.body().has("service_tier"))
        val gpt = Connection(response())
        ResponsesModel(settings.copy(model = "other", requestOptions = ProviderRequestOptions("""{"model":"vendor/GPT-5"}""", GptSpeedMode.FAST))) { gpt }
            .open(emptyList()).next(emptyList()) {}
        assertEquals("fast", gpt.body().getString("service_tier"))
    }


    @Test fun explicitOffUsesTheSamePolicyInTheInitialPostAndToolContinuation() {
        val call = JSONObject().put("type", "function_call").put("id", "fc-a")
            .put("call_id", "a").put("name", "fixture").put("arguments", "{}")
        val first = Connection(response(call))
        val second = Connection(response())
        val config = settings.copy(model = "gpt-6.1-sol")
        val frozen = ReasoningRequestPolicy.freeze(config.requestSnapshot(), app.daiyu.android.delegation.ReasoningEffort.OFF)
        val tool = ToolDefinition("fixture", "fixture tool", """{"type":"object","properties":{},"required":[],"additionalProperties":false}""")
        var calls = 0
        val session = ResponsesModel(frozen.asModelSettings()) { if (calls++ == 0) first else second }
            .open(emptyList(), listOf(tool))
        session.next(emptyList()) {}
        session.next(listOf(ToolOutput(ToolCallId("a"), "result"))) {}
        assertEquals(2, calls)
        for (connection in listOf(first, second)) {
            assertEquals("gpt-6.1-sol", connection.body().getString("model"))
            assertEquals("none", connection.body().getJSONObject("reasoning").getString("effort"))
        }
        assertEquals("", config.requestOptions.customBody)
    }

    @Test fun customModelOverrideSendsTheSelectedEffortInsteadOfRejectingLocally() {
        val custom = """{"model":"gpt-6.1-sol","reasoning":{"effort":"none"}}"""
        val conn = Connection(response())
        var calls = 0
        ResponsesModel(settings.copy(requestOptions = ProviderRequestOptions(custom))) {
            calls++; conn
        }.open(emptyList()).next(emptyList()) {}
        assertEquals("gpt-6.1-sol", conn.body().getString("model"))
        assertEquals("none", conn.body().getJSONObject("reasoning").getString("effort"))
        assertEquals(1, calls)
    }

    @Test fun unsupportedEffortsFailOnlyAfterTheProviderRespondsWithoutRetryOrFallback() {
        for (effort in app.daiyu.android.delegation.ReasoningEffort.textChoices()) {
            val wire = if (effort == app.daiyu.android.delegation.ReasoningEffort.OFF) "none" else effort.wireValue
            val rejected = Connection("""{"error":{"type":"invalid_request_error","code":"unsupported_value","param":"reasoning.effort"}}""", 400)
            var calls = 0
            val frozen = ReasoningRequestPolicy.freeze(settings.copy(model = "gpt-6.1-sol").requestSnapshot(), effort)
            val failure = assertThrows(ModelRequestException::class.java) {
                ResponsesModel(frozen.asModelSettings()) { calls++; rejected }.open(emptyList()).next(emptyList()) {}
            }
            assertEquals(1, calls)
            assertEquals(wire, rejected.body().getJSONObject("reasoning").getString("effort"))
            assertEquals(400, failure.diagnostic?.httpStatus)
            assertEquals("模型不支持${effort.displayName}思考", failure.userMessage)
            assertTrue(rejected.closed)
        }
    }

    @Test fun finalOldModelPreservesOffEvenWhenTheSelectedNameIsMandatory() {
        val selected = settings.copy(model = "gpt-6.1-sol", requestOptions = ProviderRequestOptions("""{"model":"gpt-5"}"""))
        val frozen = ReasoningRequestPolicy.freeze(selected.requestSnapshot(), app.daiyu.android.delegation.ReasoningEffort.OFF)
        val conn = Connection(response())
        ResponsesModel(frozen.asModelSettings()) { conn }.open(emptyList()).next(emptyList()) {}
        assertEquals("gpt-5", conn.body().getString("model"))
        assertEquals("none", conn.body().getJSONObject("reasoning").getString("effort"))
        assertEquals("gpt-6.1-sol", selected.model)
    }

}
