package app.daiyu.android.model.generation

import app.daiyu.android.domain.*
import app.daiyu.android.model.ProviderProtocol
import app.daiyu.android.model.ResponsesModel
import app.daiyu.android.model.catalog.CatalogOutput
import app.daiyu.android.model.sessiongateway.SessionGatewayContext
import app.daiyu.android.storage.ModelSettings
import java.io.ByteArrayOutputStream
import java.net.URL
import java.security.cert.Certificate
import javax.net.ssl.HttpsURLConnection
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Capture the serialized bytes from ResponsesModel; the connection never touches the network. */
class RegistryResponsesWireTest {
    private val user = Message(MessageId("u"), ConversationId("c"), RunId("r"), "user",
        listOf(MessageBlock.Text("t", "a still life")), RunStatus.COMPLETED)
    private val settings = ModelSettings("https://registry-wire.invalid/v1/responses", "orchard/leaf", "fixture", false,
        protocol = ProviderProtocol.RESPONSES, generationOutput = CatalogOutput.IMAGE)
    private val definitions = listOf("device_time", "web_search", "generate_images").map { ToolDefinition(it, "fixture", "{}") }
    private fun selection(s: ModelSettings, size: String, edit: Boolean = false): MediaSelection {
        val target = requireNotNull(MediaTarget.from("slot",s,edit))
        val mode = if (edit) "image-to-image" else "text-to-image"
        val fields = requireNotNull(MediaRegistryIndex.parse("""{"version":1,"model_count":1,"live_model_count":1,
            "deprecated_model_count":0,"models":[{"endpoint_id":"${s.model}","category":"$mode","inputs":[
            {"name":"image_size","type":"enum","enum":["square","portrait_16_9","landscape_16_9","portrait_4_3","1024x1536"]}]}]}""").find(target).fields)
        val option = requireNotNull(fields.choice(null,size,null))
        return MediaSelection(target,option,MediaWirePlan.resolve(target,option,s,null,
            MediaRegistryWire(fields,MediaServiceFields.lookup(s))))
    }
    private class Capture(url: URL, val status: Int) : HttpsURLConnection(url) {
        val sent = ByteArrayOutputStream()
        override fun connect() = Unit
        override fun disconnect() = Unit
        override fun usingProxy() = false
        override fun getCipherSuite() = "fixture"
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate> = emptyArray()
        override fun getOutputStream() = sent
        override fun getResponseCode() = status
        override fun getContentType() = if (status == 200) "text/event-stream" else "application/json"
        override fun getInputStream() = ("""data: {"type":"response.completed","response":{"status":"completed","output":[{"type":"image_generation_call","id":"ig","status":"completed","result":"AQI="}]}}""" + "\n\n").byteInputStream()
        override fun getErrorStream() = (if (status == 503)
            """{"error":{"type":"new_api_error","code":"model_not_found","message":"No available channel for model in group"}}"""
            else """{"error":{"type":"invalid_request_error","message":"only one image_generation tool"}}""").byteInputStream()
    }
    private fun capture(s: ModelSettings, selection: MediaSelection, status: Int, tools: List<ToolDefinition>): JSONObject {
        val sent = mutableListOf<Capture>()
        var published = 0
        val ctx = SessionGatewayContext(user.conversationId, mediaSend = selection.wire!!.newSend(s),
            publishReplyImage = { assertArrayEquals(byteArrayOf(1,2), it); published++; "cached" })
        val session = ResponsesModel(s,{ url -> Capture(url,status).also { sent.add(it) } },null,sessionContext=ctx)
            .open(listOf(selection.project(user)),tools) as RequestRetryModelSession
        if (status == 200) {
            session.next(emptyList()) { assertFalse(it is ModelEvent.ToolReady) }
            assertEquals(1,published)
        } else {
            val error = assertThrows(ModelRequestException::class.java) { session.next(emptyList()) {} }
            assertEquals(status,error.diagnostic?.httpStatus)
            if (status == 503) assertEquals(ProviderErrorCode.MODEL_NOT_FOUND,error.diagnostic?.providerCode)
            assertFalse(session.canResume)
            assertEquals(0,published)
        }
        val post = sent.single()
        assertEquals(s.requestEndpoint(),post.url.toString())
        val body = JSONObject(post.sent.toString("UTF-8"))
        assertEquals(s.model,body.getString("model"))
        assertTrue(body.getJSONArray("input").getJSONObject(0).getString("content").contains(selection.option.instruction))
        return body
    }
    private fun onlyTool(body: JSONObject): JSONObject {
        assertFalse(listOf("tool_choice","parallel_tool_calls","max_tool_calls","include").any(body::has))
        val tools = body.getJSONArray("tools")
        assertEquals(1,tools.length())
        return tools.getJSONObject(0).also { assertEquals("image_generation",it.getString("type")) }
    }
    @Test fun registryPresetReplacesChatToolsEvenWithAnUnknownModelAndAnEmptyToolList() {
        for (model in listOf("gpt-image-2","orchard/leaf")) for (tools in listOf(emptyList(),definitions)) {
            val s = settings.copy(model=model)
            val body = capture(s,selection(s,"竖版 9:16"),200,tools)
            assertEquals("864x1536",onlyTool(body).getString("size"))
            assertFalse(body.has("image_size") || body.has("size") || body.has("aspect_ratio"))
        }
    }
    @Test fun presetsUseTheSelectedOrientationAndNeverRetryOrAcceptAnOverride() {
        for ((label, size) in mapOf("横版 16:9" to "1536x864", "竖版 3:4" to "1152x1536")) {
            val selected = selection(settings,label)
            assertTrue(selected.wire!!.label.contains(size.replace('x','×')))
            assertEquals(size,onlyTool(capture(settings,selected,400,definitions)).getString("size"))
        }
        val other = settings.copy(requestOptions=settings.requestOptions.copy(customBody="""{"image_size":"square"}"""))
        assertThrows(MediaConfigurationConflict::class.java) { selection(other,"竖版 9:16") }
    }
    @Test fun relayDeclarationsHaveOneDestinationAndTakePriorityOverToolSize() {
        val s = settings.copy(endpoint="https://preset-fields.invalid/v1/responses")
        fun schema(fields: String) = MediaServiceFields.observed(s.endpoint,s.apiKey,
            """{"data":[{"id":"${s.model}","input_schema":{"properties":{"parameters":{"properties":{$fields}}}}}]}""")
        for ((name, expected) in mapOf("size" to "1080x1920", "aspect_ratio" to "9:16", "image_size" to "portrait_16_9")) {
            schema(""""$name":{"type":"string","enum":["$expected","1024x1024"]}""")
            val body = capture(s,selection(s,"竖版 9:16"),200,definitions)
            assertFalse(onlyTool(body).has("size") || body.has("image_size"))
            assertEquals(expected,body.getJSONObject("parameters").getString(name))
        }
        schema(""""width":{"type":"integer"},"height":{"type":"integer"}""")
        val dimensions = capture(s,selection(s,"竖版 9:16"),200,definitions).getJSONObject("parameters")
        assertEquals(864,dimensions.getInt("width")); assertEquals(1536,dimensions.getInt("height"))
        schema(""""size":{"type":"string"},"ratio":{"type":"string"}""")
        assertThrows(IllegalArgumentException::class.java) { selection(s,"竖版 9:16") }
        schema(""""size":{"type":"string","enum":["1024x1024"]}""")
        assertThrows(NoSuchElementException::class.java) { selection(s,"竖版 9:16") }
    }
    @Test fun otherTransportsKeepTheExactCodeAndSelectionsAreRebuiltFromTheInventory() {
        val s = settings.copy(protocol=ProviderProtocol.CHAT_COMPLETIONS,endpoint="https://chat-wire.invalid/v1")
        val target = requireNotNull(MediaTarget.from("slot",s,false))
        val fields = requireNotNull(RegistryFields.read(mapOf("image_size" to
            JSONObject("""{"type":"enum","enum":["portrait_16_9","1024x1536"]}""")),false))
        for (label in fields.axes.resolutions) {
            val choice = requireNotNull(fields.choice(null,label,null))
            val saved = choice.encode()
            val restored = fields.choice(saved.getString("ratio"),saved.getString("resolution"),null)
            assertEquals(choice, restored)
            val body = JSONObject()
            val wire = MediaRegistryWire(fields,null)
            wire.placement(target,choice,s).write(body)
            assertEquals(fields.sizeCodes[label],body.getString("image_size"))
            assertThrows(IllegalArgumentException::class.java) { wire.placement(target,choice.copy(size="640x640"),s) }
        }
    }
    @Test fun exactPixelsHaveOneDestinationAndConflictsNeverConnect() {
        val selected = selection(settings,"1024x1536")
        val body = capture(settings,selected,200,definitions)
        assertEquals("1024x1536",onlyTool(body).getString("size"))
        assertFalse(body.has("image_size") || body.has("size"))
        for (extra in listOf("""{"size":"auto"}""","""{"tools":[]}""","""{"image_config":{"width":1024}}""")) {
            val other = settings.copy(requestOptions=settings.requestOptions.copy(customBody=extra))
            assertThrows(MediaConfigurationConflict::class.java) { selection(other,"1024x1536") }
        }
    }
    @Test fun declaredPathStillWinsAndNoImplicitRepostOn400() {
        val s = settings.copy(endpoint="https://declared-wire.invalid/v1/responses")
        MediaServiceFields.observed(s.endpoint,s.apiKey,"""{"data":[{"id":"${s.model}","input_schema":{"properties":{
          "parameters":{"properties":{"size":{"type":"string","enum":["1024x1536"]}}}}}}]}""")
        val body = capture(s,selection(s,"1024x1536"),400,definitions)
        assertFalse(onlyTool(body).has("size"))
        assertEquals("1024x1536",body.getJSONObject("parameters").getString("size"))
    }
    @Test fun editRequiresTheImageAndOneUnmodifiedToolAndConsumesThePermit() {
        val choice = selection(settings,"正方形",edit=true)
        val plan = choice.wire!!
        fun body() = JSONObject("""{"model":"${settings.model}","tools":[{"type":"image_generation"}],"input":[{"role":"user",
            "content":[{"type":"input_text","text":"${choice.option.instruction}"},{"type":"input_image"}]}]}""")
        val valid = body()
        val permit = plan.newSend(settings)
        permit.apply(settings,valid,true)
        assertEquals("1024x1024",onlyTool(valid).getString("size"))
        assertFalse(valid.has("image_size"))
        assertThrows(IllegalArgumentException::class.java) { permit.apply(settings,valid,true) }
        val mixed = body().also { it.getJSONArray("tools").put(JSONObject().put("type","function")) }
        val wrong = body().also { it.getJSONArray("tools").getJSONObject(0).put("type","function") }
        val missing = body().also { it.getJSONArray("input").getJSONObject(0).getJSONArray("content").remove(1) }
        for (invalid in listOf(mixed,wrong,missing)) {
            assertThrows(IllegalArgumentException::class.java) { plan.newSend(settings).apply(settings,invalid,true) }
        }
    }
    @Test fun video503RetainsItsFieldsAndCannotRetryOrAcquireAnImageTool() {
        val s = settings.copy(model="orchard/film",generationOutput=CatalogOutput.VIDEO)
        val target = requireNotNull(MediaTarget.from("slot",s,false))
        val fields = requireNotNull(RegistryFields.read(mapOf(
            "aspect_ratio" to JSONObject("""{"type":"enum","enum":["1:1"]}"""),
            "resolution" to JSONObject("""{"type":"enum","enum":["480p"]}"""),
            "duration" to JSONObject("""{"type":"enum","enum":[3]}""")),true))
        val option = requireNotNull(fields.choice("1:1","480p",3))
        val plan = MediaWirePlan.resolve(target,option,s,null,MediaRegistryWire(fields,null))
        val body = capture(s,MediaSelection(target,option,plan),503,emptyList())
        assertFalse(body.has("tools"))
        assertEquals("1:1",body.getString("aspect_ratio")); assertEquals("480p",body.getString("resolution"))
        assertEquals(3,body.getInt("duration"))
    }
}
