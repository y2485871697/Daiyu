package app.daiyu.android.model

import app.daiyu.android.domain.*
import app.daiyu.android.domain.runtime.RunnerOptions
import app.daiyu.android.model.reconnect.FrozenReconnectAdapter
import app.daiyu.android.model.reconnect.ReconnectDurationPreset
import app.daiyu.android.model.reconnect.ReconnectSettings
import app.daiyu.android.storage.ModelSettings
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.URL
import java.security.cert.Certificate
import javax.net.ssl.HttpsURLConnection

class ResponsesEncryptedReasoningRecoveryTest {
    private class Connection(body: String, private val status: Int = 200) : HttpsURLConnection(URL("https://example.invalid")) {
        private val response = body.byteInputStream()
        private val sent = ByteArrayOutputStream()
        override fun connect() {}
        override fun disconnect() { response.close() }
        override fun usingProxy() = false
        override fun getCipherSuite() = "fixture"
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate> = emptyArray()
        override fun getOutputStream() = sent
        override fun getInputStream() = response
        override fun getErrorStream() = response
        override fun getResponseCode() = status
        override fun getContentType() = if (status == 200) "text/event-stream" else "application/json"
        fun request() = JSONObject(sent.toString("UTF-8"))
    }

    private val settings = ModelSettings("https://example.invalid/v1/responses", "fixture", "synthetic-key", true,
        requestOptions = ProviderRequestOptions("""{"model":"frozen-wire-model","reasoning":{"effort":"low"}}"""))
    private val assistant = Message(MessageId("a"), ConversationId("c"), RunId("r"), "assistant", emptyList(), RunStatus.RUNNING)
    private val user = assistant.copy(id = MessageId("u"), role = "user", status = RunStatus.COMPLETED,
        blocks = listOf(MessageBlock.Text("u", "hello")))
    private val reasoning = JSONObject("""{"type":"reasoning","id":"rs_1","encrypted_content":"synthetic-opaque-blob","summary":[]}""")
    private val secondReasoning = JSONObject("""{"type":"reasoning","id":"rs_2","encrypted_content":"other-opaque-blob","summary":[]}""")
    private val call = JSONObject("""{"type":"function_call","id":"fc_1","call_id":"call_1","name":"get_battery_status","arguments":"{}","status":"completed"}""")
    private val answer = JSONObject("""{"type":"message","id":"msg_1","role":"assistant","status":"completed","content":[{"type":"output_text","text":"done","annotations":[]}]}""")
    private val exactMessage = "The encrypted content synthetic-opaque... could not be verified. Reason: The encrypted content could not be decrypted or parsed."

    private fun completed(vararg items: JSONObject): Connection {
        val events = items.filter { it.opt("type") == "function_call" }.map {
            JSONObject().put("type", "response.output_item.done").put("item", it)
        } + JSONObject().put("type", "response.completed").put("response",
            JSONObject().put("status", "completed").put("output", JSONArray(items.toList())))
        return Connection(events.joinToString("") { "data: $it\n\n" })
    }

    private fun rejected(param: String? = null, status: Int = 400, type: String = "invalid_request_error",
                         message: String = exactMessage, code: String? = null): Connection = Connection(
        JSONObject().put("error", JSONObject().put("type", type).put("message", message)
            .put("code", code ?: JSONObject.NULL).put("param", param ?: JSONObject.NULL)).toString(), status)

    private fun rows(connection: Connection): List<JSONObject> = connection.request().getJSONArray("input").let { input ->
        (0 until input.length()).map(input::getJSONObject)
    }

    @Test fun repairsRejectedToolContinuationWithoutReexecutingTheToolOrChangingTheFrozenRequest() {
        val first = completed(reasoning, secondReasoning, call)
        val rejection = rejected("input[1].encrypted_content")
        val repaired = completed(answer)
        val connections = listOf(first, rejection, repaired)
        var posts = 0
        var executions = 0
        val adapter = FrozenReconnectAdapter.freeze(ReconnectSettings(), ProviderProtocol.RESPONSES)
        val model = ResponsesModel(settings) { connections[posts++] }
        val runner = ChatRunner(adapter.observeFailures(model) {}, object : ConversationStore {
            override fun save(message: Message) {}
        }, BatteryTool { executions++; "retained-result" }, RunnerOptions(reconnect = adapter.runnerPolicy().copy(delayMillis = 0))) {}
        val result = runner.run(assistant, listOf(user))
        assertEquals(RunStatus.COMPLETED, result.status)
        assertEquals(3, posts)
        assertEquals(1, executions)
        assertEquals("retained-result", result.blocks.filterIsInstance<MessageBlock.Tool>().single().result)
        assertTrue(result.protocolItems.any { JSONObject(it).opt("id") == "rs_1" })

        val originalRows = rows(rejection)
        assertEquals("rs_1", originalRows[1].getString("id"))
        assertEquals("rs_2", originalRows[2].getString("id"))
        assertEquals("fc_1", originalRows[3].getString("id"))
        assertEquals("call_1", originalRows[3].getString("call_id"))
        assertEquals("call_1", originalRows[4].getString("call_id"))
        assertEquals("retained-result", originalRows[4].getString("output"))
        assertEquals(originalRows.filterIndexed { i, _ -> i != 1 }.map { it.toString() }, rows(repaired).map { it.toString() })
        assertEquals("frozen-wire-model", repaired.request().getString("model"))
        assertEquals(rejection.request().apply { remove("input") }.toString(), repaired.request().apply { remove("input") }.toString())
    }

    @Test fun absentIndexRemovesAllInlineCiphertextsAndAnIndexedRepairCanOnlyRunOnce() {
        val history = assistant.copy(status = RunStatus.COMPLETED, protocolItems = listOf(reasoning.toString(), secondReasoning.toString()))
        for (firstIndex in listOf(null, "input[0]")) {
            val first = rejected(firstIndex, code = "invalid_encrypted_content")
            val second = rejected(if (firstIndex == null) null else "input[0]")
            val connections = listOf(first, second)
            var posts = 0
            val session = ResponsesModel(settings) { connections[posts++] }.open(listOf(history, user)) as RequestRetryModelSession
            val failure = runCatching { session.next(emptyList()) {} }.exceptionOrNull() as ModelRequestException
            assertEquals(ModelFailure.REQUEST, failure.failure)
            assertEquals(RequestRejection.ENCRYPTED_REASONING_REJECTED, failure.diagnostic?.rejection)
            assertFalse(failure.detailedMessage.contains("synthetic-opaque"))
            assertTrue(session.canResume)
            val repeated = runCatching { session.resume {} }.exceptionOrNull() as ModelRequestException
            assertEquals(RequestRejection.ENCRYPTED_REASONING_REJECTED, repeated.diagnostic?.rejection)
            assertFalse(session.canResume)
            assertEquals(2, posts)
            val remainingRows = rows(first).drop(if (firstIndex == null) 2 else 1)
            assertEquals(remainingRows.map { it.toString() }, rows(second).map { it.toString() })
        }
        assertEquals(2, history.protocolItems.size)
    }

    @Test fun unrelatedFailuresAndUnrepairableInputsNeverOfferRecovery() {
        val history = assistant.copy(status = RunStatus.COMPLETED, protocolItems = listOf(reasoning.toString()))
        for ((connection, messages) in listOf(
            rejected() to listOf(user),
            rejected() to listOf(history), // Removing the only row would leave no input.
            rejected("input[1]") to listOf(history, user), // Points to the user row.
            rejected("input[999]") to listOf(history, user),
            rejected("model") to listOf(history, user),
            rejected(status = 422) to listOf(history, user),
            rejected(type = "api_error") to listOf(history, user),
            rejected(code = "invalid_value") to listOf(history, user),
            rejected(message = "The encrypted content could not be verified.") to listOf(history, user),
            rejected(message = "Invalid model.") to listOf(history, user),
        )) {
            var posts = 0
            val session = ResponsesModel(settings) { posts++; connection }.open(messages) as RequestRetryModelSession
            val failure = runCatching { session.next(emptyList()) {} }.exceptionOrNull() as ModelRequestException
            assertEquals(ModelFailure.REQUEST, failure.failure)
            assertFalse(session.canResume)
            assertEquals(1, posts)
        }
    }

    @Test fun disabledReconnectAndStopAtRecoveryBoundaryNeverPostAgain() {
        val history = assistant.copy(id = MessageId("prior"), status = RunStatus.COMPLETED, protocolItems = listOf(reasoning.toString()))
        for (preset in listOf(ReconnectDurationPreset.NONE, ReconnectDurationPreset.CONTINUOUS)) {
            val connection = rejected()
            var posts = 0
            val adapter = FrozenReconnectAdapter.freeze(ReconnectSettings(preset), ProviderProtocol.RESPONSES)
            lateinit var runner: ChatRunner
            val policy = adapter.runnerPolicyWithDiagnostics { runner.stop() }.copy(delayMillis = 0)
            val model = ResponsesModel(settings) { posts++; connection }
            runner = ChatRunner(adapter.observeFailures(model) {}, object : ConversationStore {
                override fun save(message: Message) {}
            }, BatteryTool { error("no tool expected") }, RunnerOptions(reconnect = policy)) {}
            val result = runner.run(assistant, listOf(history, user))
            assertEquals(if (preset == ReconnectDurationPreset.NONE) RunStatus.FAILED else RunStatus.STOPPED, result.status)
            assertEquals(1, posts)
        }
    }
}
