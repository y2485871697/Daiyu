package app.daiyu.android.model

import app.daiyu.android.domain.*
import app.daiyu.android.storage.ModelSettings
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.URL
import java.security.cert.Certificate
import javax.net.ssl.HttpsURLConnection

class ResponsesBoundaryRegressionTest {
    private val config=ModelSettings("https://example.invalid/v1/responses","fixture","synthetic-key",false)
    private class Connection(private val status:Int=200,
        private val stream:String="data: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\",\"output\":[]}}\n\n"):HttpsURLConnection(URL("https://example.invalid")) {
        val body=ByteArrayOutputStream()
        var disconnected=false
        var inputClosed=false
        override fun connect() {}
        override fun disconnect() {disconnected=true}
        override fun usingProxy()=false
        override fun getCipherSuite()="fixture"
        override fun getLocalCertificates():Array<Certificate>?=null
        override fun getServerCertificates():Array<Certificate> = emptyArray()
        override fun getOutputStream()=body
        override fun getResponseCode()=status
        override fun getContentType()="text/event-stream"
        override fun getInputStream()=object : ByteArrayInputStream(stream.toByteArray(Charsets.UTF_8)) {
            override fun close() {inputClosed=true;super.close()}
        }
    }
    @Test fun initialUtf8BomPreservesCompletedProtocolOutput() {
        val terminal="data: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\",\"output\":[]}}\n\n"
        fun read(prefix:String):List<ModelEvent> {
            val connection=Connection(stream=prefix+terminal)
            val events=mutableListOf<ModelEvent>()
            ResponsesModel(config) {connection}.open(emptyList()).next(emptyList()) {events.add(it)}
            assertTrue(connection.inputClosed);assertTrue(connection.disconnected)
            return events
        }
        val plain=read("");val bom=read("\uFEFF")
        assertEquals(plain,bom)
        assertEquals(1,bom.filterIsInstance<ModelEvent.ProtocolOutput>().size)
    }
    @Test fun oversizedSseLineClosesTransportAndCannotRepost() {
        val connection=Connection(stream="data: "+"x".repeat(1_048_576))
        var connections=0
        val events=mutableListOf<ModelEvent>()
        val session=ResponsesModel(config) {connections++;connection}.open(emptyList())
        try {session.next(emptyList()) {events.add(it)};fail("oversized line accepted")}
        catch(failure:ModelRequestException) {assertEquals(ModelFailure.PROTOCOL,failure.failure)}
        assertTrue(connection.inputClosed);assertTrue(connection.disconnected)
        assertTrue(events.none {it is ModelEvent.ToolReady || it is ModelEvent.ProtocolOutput})
        try {session.next(emptyList()) {};fail("failed request reposted")}
        catch(_:IllegalStateException) {}
        assertEquals(1,connections)
    }
    @Test fun genericDefinitionsReachRequest() {
        val connection=Connection()
        val session=ResponsesModel(config) {connection}.open(emptyList(),listOf(ToolDefinition("lookup","find","""{"type":"object","properties":{"id":{"type":"string","minLength":1}},"required":["id"],"additionalProperties":false}""")))
        session.next(emptyList()) {}
        val tool=JSONObject(connection.body.toString("UTF-8")).getJSONArray("tools").getJSONObject(0)
        assertEquals("lookup",tool.getString("name"))
        assertEquals(1,tool.getJSONObject("parameters").getJSONObject("properties").getJSONObject("id").getInt("minLength"))
    }
    @Test fun failedRequestCannotBePostedTwice() {
        var connections=0
        val session=ResponsesModel(config) {connections++;Connection(500)}.open(emptyList())
        try {session.next(emptyList()) {};fail("first request must fail")} catch(_:ModelRequestException) {}
        try {session.next(emptyList()) {}} catch(_:Exception) {}
        assertEquals("unknown result must not be reposted",1,connections)
    }
    @Test fun completedSessionCannotBePostedTwice() {
        var connections=0
        val session=ResponsesModel(config) {connections++;Connection()}.open(emptyList())
        session.next(emptyList()) {}
        try {session.next(emptyList()) {}} catch(_:Exception) {}
        assertEquals("terminal session must not repost",1,connections)
    }
    @Test fun orphanToolOutputRejectedBeforeConnection() {
        var connections=0
        val session=ResponsesModel(config) {connections++;Connection()}.open(emptyList())
        try {session.next(listOf(ToolOutput(ToolCallId("orphan"),"result"))) {}} catch(_:Exception) {}
        assertEquals("unmatched result cannot be posted",0,connections)
    }
    @Test fun syntheticOutputMarkerIsNotSentAfterToolOrWhenReopeningHistory() {
        val user = Message(MessageId("u"), ConversationId("c"), RunId("r"), "user",
            listOf(MessageBlock.Text("u", "hello")), RunStatus.COMPLETED)
        val payload = """{"synthetic":true}"""
        val reasoning = JSONObject("""{"type":"reasoning","id":"rs","summary":[],"encrypted_content":"opaque"}""")
        val message = JSONObject("""{"type":"message","id":"msg","role":"assistant","status":"completed","synthetic":true,
            "content":[{"type":"output_text","text":"synthetic","annotations":[],"logprobs":[]}]}""")
        val call = JSONObject("""{"type":"function_call","id":"fc","call_id":"ref","name":"conversation_reference_read","status":"completed"}""")
            .put("arguments", payload)
        val terminal = JSONObject().put("type", "response.completed").put("response", JSONObject().put("status", "completed")
            .put("output", org.json.JSONArray().put(reasoning).put(message).put(call)))
        val first = Connection(stream = sse(terminal))
        val next = Connection()
        var posts = 0
        val session = ResponsesModel(config) { listOf(first, next)[posts++] }.open(listOf(user))
        val events = mutableListOf<ModelEvent>()
        session.next(emptyList()) { events.add(it) }
        session.next(listOf(ToolOutput(ToolCallId("ref"), payload))) { events.add(it) }
        assertEquals(2, posts)
        assertEquals(1, events.filterIsInstance<ModelEvent.ToolReady>().size)
        val saved = events.filterIsInstance<ModelEvent.ProtocolOutput>().last().items
        assertTrue(JSONObject(saved[1]).getBoolean("synthetic"))
        val assistant = user.copy(id = MessageId("a"), role = "assistant", blocks = emptyList(), protocolItems = saved)
        val reopened = Connection()
        ResponsesModel(config) { reopened }.open(listOf(user, assistant)).next(emptyList()) {}
        for (request in listOf(next, reopened)) {
            val rows = JSONObject(request.body.toString("UTF-8")).getJSONArray("input")
            assertEquals(5, rows.length())
            assertEquals("opaque", rows.getJSONObject(1).getString("encrypted_content"))
            val replay = rows.getJSONObject(2)
            assertFalse(replay.has("synthetic"))
            assertEquals("msg", replay.getString("id"))
            assertEquals("synthetic", replay.getJSONArray("content").getJSONObject(0).getString("text"))
            assertEquals(payload, rows.getJSONObject(3).getString("arguments"))
            assertEquals("ref", rows.getJSONObject(4).getString("call_id"))
            assertEquals(payload, rows.getJSONObject(4).getString("output"))
        }
    }

    @Test fun allPendingResultsMustMatchExactlyBeforeNextConnection() {
        fun item(id:String)=JSONObject().put("type","function_call").put("id","fc-$id")
            .put("call_id",id).put("name","lookup").put("arguments","{}").put("status","completed")
        val first=item("one");val second=item("two")
        val stream=listOf(JSONObject().put("type","response.output_item.done").put("item",first),
            JSONObject().put("type","response.output_item.done").put("item",second),
            JSONObject().put("type","response.completed").put("response",JSONObject().put("status","completed")
                .put("output",org.json.JSONArray().put(first).put(second))))
            .joinToString("") { "data: $it\n\n" }
        val sent=mutableListOf<Connection>()
        val session=ResponsesModel(config) {
            Connection(stream=if(sent.isEmpty()) stream else "data: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\",\"output\":[]}}\n\n").also {sent.add(it)}
        }.open(emptyList())
        session.next(emptyList()) {}
        val one=ToolOutput(ToolCallId("one"),"first");val two=ToolOutput(ToolCallId("two"),"second")
        for (invalid in listOf(listOf(one),listOf(one,one),listOf(one,two,ToolOutput(ToolCallId("extra"),"bad")))) {
            try {session.next(invalid) {};fail("invalid pending accepted")} catch(_:IllegalArgumentException) {}
            assertEquals(1,sent.size)
        }
        session.next(listOf(two,one)) {}
        assertEquals(2,sent.size)
        val input=JSONObject(sent.last().body.toString("UTF-8")).getJSONArray("input")
        val submitted=(0 until input.length()).map {input.getJSONObject(it)}.filter {it.optString("type")=="function_call_output"}
        assertEquals(listOf("two","one"),submitted.map {it.getString("call_id")})
    }
    @Test fun sinkFailureRetainsIdentityAndSealsSession() {
        var connections=0
        val failure=IllegalStateException("synthetic sink failure")
        val session=ResponsesModel(config) {connections++;Connection()}.open(emptyList())
        try {
            session.next(emptyList()) { event ->
                if (event is ModelEvent.ProtocolOutput) throw failure
            }
            fail("sink failure swallowed")
        } catch(caught:Exception) {assertSame(failure,caught)}
        try {session.next(emptyList()) {};fail("failed sink reposted")} catch(_:IllegalStateException) {}
        assertEquals(1,connections)
    }
    @Test fun usageDeliveryFailureSealsSessionWithoutReposting() {
        var connections=0
        val failure=org.json.JSONException("usage sink")
        val stream="data: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\",\"output\":[],\"usage\":{\"input_tokens\":3}}}\n\n"
        val session=ResponsesModel(config) {connections++;Connection(stream=stream)}.open(emptyList())
        try {session.next(emptyList()) {if(it is ModelEvent.Usage) throw failure};fail("sink failed")}
        catch(actual:Exception) {assertSame(failure,actual)}
        try {session.next(emptyList()) {};fail("failed session reposted")} catch(_:IllegalStateException) {}
        assertEquals(1,connections)
    }
    @Test fun cancellingInsideUsageKeepsObservationButPreventsProtocolOutput() {
        val stream="data: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\",\"output\":[],\"usage\":{\"input_tokens\":3}}}\n\n"
        val session=ResponsesModel(config) {Connection(stream=stream)}.open(emptyList())
        val events=mutableListOf<ModelEvent>()
        try {session.next(emptyList()) {events.add(it);if(it is ModelEvent.Usage) session.cancel()};fail("cancelled")}
        catch(_:InterruptedException) {}
        assertEquals(1,events.filterIsInstance<ModelEvent.Usage>().size)
        assertTrue(events.none {it is ModelEvent.ProtocolOutput})
    }
    @Test fun nestedOptionalSchemaIsNotReplacedOrForcedStrict() {
        val connection=Connection()
        val schema="""{"type":"object","properties":{"query":{"type":"string","minLength":2,"maxLength":8,"enum":["ab","cd"]},"options":{"type":"object","properties":{"tags":{"type":"array","items":{"type":"string"}}},"additionalProperties":false}},"required":["query"],"additionalProperties":false}"""
        ResponsesModel(config) {connection}.open(emptyList(),listOf(ToolDefinition("lookup","find",schema))).next(emptyList()) {}
        val tool=JSONObject(connection.body.toString("UTF-8")).getJSONArray("tools").getJSONObject(0)
        assertFalse(tool.getBoolean("strict"))
        val parameters=tool.getJSONObject("parameters")
        assertEquals(listOf("query"),(0 until parameters.getJSONArray("required").length()).map {parameters.getJSONArray("required").getString(it)})
        assertEquals(8,parameters.getJSONObject("properties").getJSONObject("query").getInt("maxLength"))
        assertEquals("ab",parameters.getJSONObject("properties").getJSONObject("query").getJSONArray("enum").getString(0))
        assertEquals("array",parameters.getJSONObject("properties").getJSONObject("options").getJSONObject("properties").getJSONObject("tags").getString("type"))
    }

    private fun sse(value: JSONObject) = "data: $value\n\n"
    private fun textDelta(id: String, text: String) =
        sse(JSONObject().put("type", "response.output_text.delta").put("item_id", id).put("delta", text))
    private fun capped(reason: String = "max_output_tokens") = sse(JSONObject().put("type", "response.incomplete")
        .put("response", JSONObject().put("status", "incomplete").put("incomplete_details", JSONObject().put("reason", reason))))
    private val completed = sse(JSONObject().put("type", "response.completed")
        .put("response", JSONObject().put("status", "completed").put("output", org.json.JSONArray())))
    @Test fun isolatedLookupCannotContinueAfterOutputCap() {
        val lookup = config.copy(requestOptions = ProviderRequestOptions(lookupSources = true))
        var opened = 0
        val session = ResponsesModel(lookup) { opened++; Connection(stream = textDelta("m", "partial") + capped()) }
            .open(emptyList())
        val failure = assertThrows(app.daiyu.android.model.generation.MediaLookupFailure::class.java) {
            session.next(emptyList()) {}
        }
        assertEquals(app.daiyu.android.diagnostics.RuntimeDiagnostics.Code.LOOKUP_CONTINUATION, failure.code)
        assertEquals(1, opened)
    }
    @Test fun outputCapContinuesTheSameReply() {
        val connections = listOf(Connection(stream = textDelta("m1", "前半") + capped()),
            Connection(stream = textDelta("m2", "后半") + completed))
        var opened = 0
        val events = mutableListOf<ModelEvent>()
        ResponsesModel(config) { connections[opened++] }.open(emptyList()).next(emptyList()) { events.add(it) }
        assertEquals(2, opened)
        val texts = events.filterIsInstance<ModelEvent.TextFinal>()
        assertTrue(texts.all { it.itemId == "m1" })
        assertEquals("前半后半", texts.last().text)
        val input = JSONObject(connections[1].body.toString("UTF-8")).getJSONArray("input")
        assertEquals("assistant", input.getJSONObject(input.length() - 2).getString("role"))
        assertEquals("前半", input.getJSONObject(input.length() - 2).getString("content"))
        assertEquals(1, events.filterIsInstance<ModelEvent.ProtocolOutput>().size)
    }
    @Test fun otherIncompleteReasonsAndEmptyCapStillFail() {
        for (stream in listOf(textDelta("m", "x") + capped("content_filter"), capped())) {
            var opened = 0
            try {
                ResponsesModel(config) { opened++; Connection(stream = stream) }.open(emptyList()).next(emptyList()) {}
                fail("incomplete accepted")
            } catch (failure: ModelRequestException) { assertEquals(ModelFailure.INCOMPLETE, failure.failure) }
            assertEquals(1, opened)
        }
    }

}
