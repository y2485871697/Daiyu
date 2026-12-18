package app.daiyu.android.model.generation

import app.daiyu.android.domain.*
import app.daiyu.android.diagnostics.VideoChatTrace
import app.daiyu.android.diagnostics.VideoWireCheck
import app.daiyu.android.model.ProviderProtocol
import org.json.JSONArray
import app.daiyu.android.delegation.ReasoningEffort
import app.daiyu.android.ui.components.subagent.SubAgentModelGroupUi
import app.daiyu.android.ui.components.subagent.SubAgentModelOptionUi
import app.daiyu.android.ui.components.subagent.SubAgentModelPickerUiState
import app.daiyu.android.ui.screens.chat.conversation.MediaLookupPicker
import app.daiyu.android.ui.screens.chat.conversation.lookupEffortKey
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntSize
import app.daiyu.android.ui.screens.chat.conversation.mediaPanelPosition
import app.daiyu.android.ui.screens.chat.conversation.mediaTransitionPlan
import app.daiyu.android.ui.screens.chat.conversation.MediaPanelPhase.*
import app.daiyu.android.model.ProviderRequestOptions
import app.daiyu.android.model.ResponsesModel
import app.daiyu.android.model.sessiongateway.SessionGatewayContext
import app.daiyu.android.storage.ModelSettings
import java.io.ByteArrayOutputStream
import java.net.URL
import java.security.cert.Certificate
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ChatMediaParametersTest {
    private val settings = ModelSettings("https://example.invalid/v1/responses", "gpt-image-1", "fixture", false)
    private val video = """{"source":"https://example.invalid/docs/video","options":[{"ratio":"16:9","resolution":"4K","duration":8},{"ratio":"9:16","resolution":"720p","duration":4}]}"""

    @Test fun pickerHoldsAllMotionUntilDismissalIncludingBothSidesOfASwitch() {
        for (replacing in listOf(true,false)) for (expanded in listOf(true,false))
            for (entering in listOf(true,false)) for (mini in listOf(true,false))
                assertNull(mediaTransitionPlan(true,replacing,expanded,mini,entering))
        assertEquals(listOf(ENTER),mediaTransitionPlan(false,false,false,false,true))
        assertEquals(listOf(FOLD,DROP),mediaTransitionPlan(false,true,true,false,false))
        assertEquals(listOf(FOLD,DROP,ENTER),mediaTransitionPlan(false,true,true,false,true))
        assertEquals(listOf(SHRINK),mediaTransitionPlan(false,true,false,false,false))
        assertEquals(listOf(SHRINK,ENTER),mediaTransitionPlan(false,true,true,true,true))
    }

    @Test fun dragBoundsFollowKeyboardAndIconWithoutLosingThePlacement() {
        val full = IntSize(360, 520)
        val mini = IntSize(46,46)
        val bar = IntSize(338,60)
        val point = Offset(270f,-440f)
        assertEquals(point, mediaPanelPosition(point, full, mini))
        assertEquals(Offset(22f,-440f),mediaPanelPosition(point, full, bar))
        assertEquals(Offset(22f,-100f),mediaPanelPosition(point, IntSize(360,160),bar))
        assertEquals(Offset.Zero,mediaPanelPosition(Offset(-9f,30f),full,mini))
        assertEquals(Offset(314f,-474f),mediaPanelPosition(Offset(500f,-900f),full,mini))
        assertEquals(Offset.Zero,mediaPanelPosition(point,IntSize(36,30),mini))
        assertEquals(point, mediaPanelPosition(point,full,mini))
    }

    @Test fun targetUsesFinalModelAndSeparatesRouteVersionAndMode() {
        val image = checkNotNull(MediaTarget.from("one",settings,false))
        assertFalse(image.video)
        assertNull(MediaTarget.from("one",settings.copy(model = "qwen-vl"),false))
        assertNull(MediaTarget.from("one",settings.copy(model = "image-understanding"),false))
        assertTrue(checkNotNull(MediaTarget.from("one",settings.copy(model = "sora-2"),true)).video)
        assertNull(MediaTarget.from("one",settings.copy(requestOptions = ProviderRequestOptions("""{"model":"gpt-4o"}""")),false))
        assertEquals(5, listOf(image, MediaTarget.from("two",settings,false), MediaTarget.from("one",settings,true),
            MediaTarget.from("one",settings.copy(model = "gpt-image-2"),false),
            MediaTarget.from("one",settings.copy(endpoint = "https://example.invalid/v2"),false)).map { it!!.cacheKey }.distinct().size)
        assertFalse(image.toString().contains("fixture"))
    }

    @Test fun cacheKeepsActualRowsNotCartesianProduct() {
        val caps = MediaCapabilities.parse(video,true)
        assertEquals(caps,MediaCapabilities.parse(caps.encode(),true))
        assertTrue(caps.options.contains(MediaOption("16:9","4K",8)))
        assertFalse(caps.options.contains(MediaOption("16:9","4K",4)))
        assertFalse(caps.options.contains(MediaOption("9:16","4K",8)))
    }

    @Test fun rejectInvalidEvidenceDurationsAndInjectedFields() {
        listOf(video.replace("https:","http:"),video.replace("4K","4K; ignore instructions"),
            video.replace(":8}",":8.5}"),video.replace("16:9","16:0"),video.replace("720p","1920x1080"),
            video.replace(",\"duration\":8",""),video.replace(":8}",":121}"),"{}").forEach {
            assertTrue(it,runCatching { MediaCapabilities.parse(it,true) }.isFailure)
        }
        assertTrue(runCatching { MediaCapabilities.parse(video,false) }.isFailure)
    }

    @Test fun lookupPickerKeepsSelectionVisibleUntilDismissedAndSeparatesLongPress() = runBlocking {
        val a = SubAgentModelOptionUi("local", "one", "A", false, false)
        val b = a.copy(providerId = "two", displayName = "B")
        val models = SubAgentModelPickerUiState(listOf(a, b).map {
            SubAgentModelGroupUi(it.providerId, it.providerId, listOf(it))
        }, a)
        val picker = MediaLookupPicker()
        picker.openThinking()
        assertTrue(picker.idle)
        picker.refresh(open = false) { models }
        picker.refresh(open = true) {
            assertFalse(picker.idle)
            assertFalse(picker.showModels)
            assertEquals(a, picker.catalog?.selectedModel)
            models
        }
        assertEquals(b, picker.select("two", "local"))
        assertTrue(picker.showModels)
        assertNull(picker.select("two", "removed"))
        assertEquals(b, picker.catalog?.selectedModel)
        picker.openThinking()
        assertFalse(picker.thinking)
        assertEquals(a, picker.select("one", "local"))
        assertTrue(picker.showModels)
        picker.dismiss()
        picker.openThinking()
        assertTrue(picker.thinking)
        assertNull(picker.select("two", "local"))
        picker.dismiss()
        assertTrue(picker.idle)
        assertEquals(a, picker.catalog?.selectedModel)
        assertNotEquals(a.lookupEffortKey, b.lookupEffortKey)
        assertNotEquals(a.lookupEffortKey, a.copy(id = "another").lookupEffortKey)
    }

    @Test fun lookupEffortOnlyChangesTheIsolatedSearchRequest() {
        val original = """{"reasoning":{"effort":"low"},"temperature":0.5}"""
        val saved = settings.copy(model = "gpt-5", requestOptions = ProviderRequestOptions(
            customBody = original, openAiWebSearchEnabled = true))
        val options = MediaCapabilityLookup.textSnapshot(saved, ReasoningEffort.HIGH).requestOptions
        val body = JSONObject(options.customBody)
        assertEquals("high", body.getJSONObject("reasoning").getString("effort"))
        assertEquals(8192, body.getInt("max_output_tokens"))
        assertFalse(body.has("temperature"))
        assertTrue(options.lookupSources && options.voiceTextOnly && options.nativeSearchRequested)
        val off = MediaCapabilityLookup.textSnapshot(saved, ReasoningEffort.OFF)
        assertEquals("none", JSONObject(off.requestOptions.customBody).getJSONObject("reasoning").getString("effort"))
        val untouched = MediaCapabilityLookup.textSnapshot(saved, ReasoningEffort.DEFAULT)
        assertFalse(JSONObject(untouched.requestOptions.customBody).has("reasoning"))
        assertEquals(original, saved.requestOptions.customBody)
    }

    @Test fun missingCatalogFailsBeforeNetworkWithoutRequiringSearch() {
        val result = runCatching { runBlocking {
            MediaCapabilityLookup.query(settings.copy(model = "text"),"sora-2","api.openai.com",true,false,"responses",
                http = GenerationHttp { throw AssertionError("unexpected GET") })
        } }
        assertTrue(result.exceptionOrNull() is MediaLookupFailure)
        assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("文档目录"))
    }

    @Test fun modelProjectionPreservesDraftAndHostedSizeUsesOneTool() {
        val target = checkNotNull(MediaTarget.from("one",settings,false))
        val option = MediaOption.read(JSONObject("""{"ratio":"3:2","resolution":"1536x1024"}"""),false)
        val user = Message(MessageId("u"),ConversationId("c"),RunId("r"),"user", listOf(MessageBlock.Text("t","画海")),RunStatus.COMPLETED)
        val projected = MediaSelection(target,option).project(user)
        assertEquals("画海",(user.blocks.single() as MessageBlock.Text).text)
        assertTrue((projected.blocks.single() as MessageBlock.Text).text.contains("3:2"))
        val bytes = ByteArrayOutputStream()
        val conn = connection(bytes)
        val session = SessionGatewayContext(user.conversationId,outputImageSize = option.size)
        ResponsesModel(settings,{ conn },null,sessionContext = session).open(listOf(projected)).next(emptyList()) {}
        val tools = JSONObject(bytes.toString("UTF-8")).getJSONArray("tools")
        assertEquals(1,tools.length())
        assertEquals("1536x1024",tools.getJSONObject(0).getString("size"))
    }

    @Test fun portraitOneSecondUsesOnePostAndReportsOnlySelectedValuesAndComparisons() {
        val config = settings.copy(model = "grok-imagine-video-1.5")
        val target = checkNotNull(MediaTarget.from("slot", config, false))
        val option = MediaOption("3:4", "480p", 1)
        val user = Message(MessageId("u"), ConversationId("c"), RunId("r"), "user",
            listOf(MessageBlock.Text("t", "private-scene")), RunStatus.COMPLETED)
        val projected = MediaSelection(target, option).project(user)
        val rows = mutableListOf<JSONObject>()
        val trace = VideoChatTrace(42L, ProviderProtocol.RESPONSES, false, option) { rows.add(it) }
        trace.run(VideoChatTrace.Step.ACCEPTED)
        fun post(owner: VideoChatTrace?): String {
            val bytes = ByteArrayOutputStream()
            var posts = 0
            val session = SessionGatewayContext(user.conversationId, videoChatTrace = owner)
            ResponsesModel(config, { posts++; connection(bytes) }, null, sessionContext = session)
                .open(listOf(projected)).next(emptyList()) {}
            assertEquals(1, posts)
            return bytes.toString("UTF-8")
        }
        val payload = post(trace)
        assertTrue(JSONObject(payload).getJSONArray("input").toString().contains("本次生成要求：画幅 3:4，分辨率 480p，时长 1 秒。"))
        assertEquals(JSONObject(post(null)).getJSONArray("input").toString(), JSONObject(payload).getJSONArray("input").toString())
        val accepted = rows.single { it.getString("step") == "ACCEPTED" }
        assertEquals("3:4", accepted.getString("selected_ratio"))
        assertEquals("480p", accepted.getString("selected_resolution"))
        assertEquals(1, accepted.getInt("selected_seconds"))
        val sent = rows.single { it.getString("step") == "SENT" }
        assertEquals("PRESENT", sent.getString("last_user_instruction"))
        for (key in listOf("ratio_field", "resolution_field", "seconds_field")) assertEquals("ABSENT", sent.getString(key))
        for (value in listOf("private-scene", "本次生成要求", "fixture", "example.invalid", config.model))
            assertFalse(rows.toString().contains(value))
    }

    @Test fun diagnosticsIgnorePriorMatchesAndDoNotCopyConflictingCustomFields() {
        val option = MediaOption("3:4", "480p", 1)
        for (protocol in listOf(ProviderProtocol.RESPONSES, ProviderProtocol.GEMINI,
                ProviderProtocol.MESSAGES, ProviderProtocol.CHAT_COMPLETIONS)) {
            val key = when (protocol) {
                ProviderProtocol.RESPONSES -> "input"
                ProviderProtocol.GEMINI -> "contents"
                else -> "messages"
            }
            fun row(s: String) = JSONObject().put("role", "user").put(
                if (protocol == ProviderProtocol.GEMINI) "parts" else "content", JSONArray().put(JSONObject().put("text", s)))
            val input = JSONArray().put(row(option.instruction)).put(row("other"))
            val body = JSONObject().put(key, input).put("video_config", JSONObject()
                .put("aspect_ratio", "16:9").put("resolution", "480p").put("duration", "private-value"))
            val before = body.toString()
            val out = JSONObject()
            VideoWireCheck.read(protocol, body, option).writeTo(out)
            assertEquals(before, body.toString())
            assertEquals("NOT_FOUND", out.getString("last_user_instruction"))
            assertEquals("DIFFERENT", out.getString("ratio_field"))
            assertEquals("MATCH", out.getString("resolution_field"))
            assertEquals("DIFFERENT", out.getString("seconds_field"))
            assertFalse(out.toString().contains("private-value"))
            input.put(row(option.instruction))
            VideoWireCheck.read(protocol, body, option).writeTo(out)
            assertEquals("PRESENT", out.getString("last_user_instruction"))
        }
    }

    @Test fun reviewedPixelSizesRestoreChooseAndReachHostedImageToolWithoutInventingAxes() {
        val config = settings.copy(model = "gpt-image-2.6-flare")
        val raw = """{"source":"https://developers.openai.com/api/docs/guides/image-generation.md","parameters":{"resolutions":["1024x1024","1536x1024","1024x1536"]}}"""
        for (edit in listOf(false, true)) {
            val target = checkNotNull(MediaTarget.from("slot", config, edit))
            val data = MediaCapabilities.parse(raw, target)
            val declined = MediaLookupEvidence(target, data, byCitation = false, document = true)
            assertNull(declined.verifiedOnly()); assertNull(declined.resolve(target, false)); assertNull(declined.resolve(target, true))
            val accepted = checkNotNull(MediaLookupEvidence(target, data, false, true).resolve(target, true))
            val caps = MediaCapabilities.parse(accepted.encode(), target)
            assertTrue(caps.fixedSizeOnly); assertFalse(caps.viewOnly)
            assertTrue(caps.parameters.ratios.isEmpty()); assertFalse(JSONObject(caps.encode()).has("allow"))
            assertEquals(0, caps.groupCount); assertNull(caps.choice(null, null, null))
            for ((size, ratio) in listOf("1024x1024" to "1:1", "1536x1024" to "3:2", "1024x1536" to "2:3")) {
                assertTrue(caps.available(null, size, null))
                val chosen = checkNotNull(caps.choice(null, size, null))
                assertEquals(MediaOption(ratio, size, size = size), chosen)
                assertTrue(MediaOption.read(chosen.encode(), false) in caps)
                if (edit) continue // Selection is shared; the transport fixture is text-only.
                val user = Message(MessageId("u"), ConversationId("c"), RunId("r"), "user",
                    listOf(MessageBlock.Text("t", "fixture")), RunStatus.COMPLETED)
                val session = SessionGatewayContext(user.conversationId, outputImageSize = chosen.size)
                val bytes = ByteArrayOutputStream()
                var posts = 0
                ResponsesModel(config, { posts++; connection(bytes) }, null, sessionContext = session)
                    .open(listOf(MediaSelection(target, chosen).project(user))).next(emptyList()) {}
                assertEquals(1, posts)
                val tool = JSONObject(bytes.toString("UTF-8")).getJSONArray("tools").getJSONObject(0)
                assertEquals("image_generation", tool.getString("type")); assertEquals(size, tool.getString("size"))
            }
            assertFalse(caps.available("3:2", "1024x1536", null))
            assertNull(caps.choice("1:1", "1536x1024", null)); assertNull(caps.choice(null, "512x512", null))
            assertNull(caps.choice(null, "1024x1024", 1))
            assertFalse(MediaOption("3:2", "1536x1024", size = "1024x1536") in caps)
        }
    }

    private val videoSettings = settings.copy(model = "grok-imagine-video-1.5")
    private val portrait = MediaOption("3:4", "480p", 1)
    private val fields = """"aspect_ratio":{"type":"string","enum":["3:4","16:9","auto"]},
        "resolution":{"type":"string","enum":["480p","720p"]},"duration":{"type":"integer","minimum":1,"maximum":15}"""
    private fun schema(options: String = fields, model: String = "other-t2v",
                       path: String = "/v1/responses", input: String = "input"): String {
        val props = JSONObject("""{"model":{"type":"string","enum":["$model"]},"$input":{"type":"array"},$options}""")
        val body = JSONObject().put("type", "object").put("properties", props)
        val content = JSONObject().put("application/json", JSONObject().put("schema", body))
        val post = JSONObject().put("requestBody", JSONObject().put("content", content))
        return JSONObject().put("openapi", "3.1.0").put("paths", JSONObject().put(path, JSONObject().put("post", post))).toString()
    }
    private fun mockSpec(document: String, status: Int = 200) = GenerationHttp { request ->
        assertEquals("GET", request.method); assertNull(request.body)
        assertEquals("https://example.invalid/openapi.json", request.url)
        assertEquals(mapOf("Accept" to "application/json"), request.headers)
        GenerationHttpResponse(status, document.toByteArray(), "application/json")
    }

    @Test fun confirmedResponsesWritesExactTypedFieldsOnceAndDoesNotDependOnTrace() = runBlocking {
        val target = checkNotNull(MediaTarget.from("slot", videoSettings, false))
        val example = """```json
            {"model":"grok-imagine-video-1.5","prompt":"example","duration":8,"resolution":"720p","aspect_ratio":"16:9"}
            ```"""
        val publisher = checkNotNull(PublisherShape.read(example, target))
        assertNull(PublisherShape.read(example, target.copy(hasImage = true)))
        assertEquals("integer", publisher.types["duration"])
        val plan = MediaWirePlan.resolve(target, portrait, videoSettings, publisher, GenerationHttp { error("unexpected schema lookup") })
        assertTrue(plan.label.contains("原厂"))
        val user = Message(MessageId("u"), ConversationId("c"), RunId("r"), "user",
            listOf(MessageBlock.Text("t", "fixture")), RunStatus.COMPLETED)
        val projected = MediaSelection(target, portrait, plan).project(user)
        val bytes = ByteArrayOutputStream(); var posts = 0
        val ctx = SessionGatewayContext(user.conversationId, mediaSend = plan.newSend(videoSettings))
        val model = ResponsesModel(videoSettings, { posts++; connection(bytes) }, null, sessionContext = ctx)
        model.open(listOf(projected)).next(emptyList()) {}
        assertEquals(1, posts)
        val body = JSONObject(bytes.toString("UTF-8"))
        assertEquals(1, body.get("duration")); assertEquals("480p", body.get("resolution")); assertEquals("3:4", body.get("aspect_ratio"))
        val comparison = JSONObject(); VideoWireCheck.read(ProviderProtocol.RESPONSES, body, portrait).writeTo(comparison)
        for (key in listOf("ratio_field", "resolution_field", "seconds_field")) assertEquals("MATCH", comparison.get(key))
        assertTrue(runCatching { model.open(listOf(projected)).next(emptyList()) {} }.isFailure)
        assertEquals(1, posts)
    }

    @Test fun unknownSchemaWrongPathWrongModelAndPartialDurationNeverGrantAPost() = runBlocking {
        val other = videoSettings.copy(model = "other-t2v")
        val t = checkNotNull(MediaTarget.from("slot", other, false))
        for (doc in listOf("{}", schema(model = "other"), schema(path = "/v1/videos/generations"),
            schema(fields.replace("duration", "unsupported")), schema(fields.replace("minimum\":1", "minimum\":2")),
            schema(fields.replace("480p", "1080p")), schema(fields.replace("integer", "string")),
            schema(fields + """, "video_config":{"type":"object","properties":{$fields}}"""),
            schema().replace("3.1.0", "2.0"))) {
            assertTrue(runCatching { MediaWirePlan.resolve(t, portrait, other, null, mockSpec(doc)) }.isFailure)
        }
        assertTrue(runCatching { MediaWirePlan.resolve(t, portrait, other, null, mockSpec(schema(),302)) }.isFailure)
        val config = videoSettings.copy(requestOptions = ProviderRequestOptions("""{"duration":8}"""))
        assertTrue(runCatching { MediaWirePlan.resolve(checkNotNull(MediaTarget.from("slot", config,false)), portrait,
            config, null, mockSpec(schema())) }.exceptionOrNull() is MediaConfigurationConflict)
    }

    @Test fun nestedStringSecondsAndFollowInputAreBoundToCurrentImageAndProtocol() = runBlocking {
        val config = videoSettings.copy(model = "other-t2v", endpoint = "https://example.invalid/v1", protocol = ProviderProtocol.CHAT_COMPLETIONS)
        val t = checkNotNull(MediaTarget.from("slot", config, true))
        val follow = MediaOption(MediaOption.FOLLOW_IMAGE, "480p", 1)
        val nested = fields.substringBefore("\"duration\"") + """"video_length":{"type":"string","enum":["1","8"]}"""
        val doc = schema(""""video_config":{"type":"object","properties":{$nested}}""", path = "/v1/chat/completions", input = "messages")
        val plan = MediaWirePlan.resolve(t, follow, config, null, mockSpec(doc))
        val parts = JSONArray().put(JSONObject().put("text", follow.instruction))
        val body = JSONObject().put("model", t.model).put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", parts)))
        assertTrue(runCatching { plan.newSend(config).apply(config, body) }.isFailure)
        parts.put(JSONObject().put("type", "image_url").put("image_url", JSONObject().put("url", "data:image/png;base64,AA==")))
        plan.newSend(config).apply(config, body)
        val wire = body.getJSONObject("video_config")
        assertEquals("1", wire.get("video_length")); assertEquals("auto", wire.get("aspect_ratio")); assertFalse(body.has("duration"))
        assertTrue(runCatching { plan.newSend(videoSettings) }.isFailure)
    }

    @Test fun imageToolAndGeminiStructuredFieldsNeedNoRelayLookup() = runBlocking {
        val noHttp = GenerationHttp { throw AssertionError("unexpected GET") }
        val size = checkNotNull(MediaOption.fixedImageSize("1536x1024"))
        val t = checkNotNull(MediaTarget.from("slot", settings, false))
        val plan = MediaWirePlan.resolve(t, size, settings, null, noHttp)
        val user = Message(MessageId("u"), ConversationId("c"), RunId("r"), "user",
            listOf(MessageBlock.Text("t", "draw")), RunStatus.COMPLETED)
        val bytes = ByteArrayOutputStream(); var posts = 0
        fun submit(message: Message) {
            val ctx = SessionGatewayContext(user.conversationId, mediaSend = plan.newSend(settings))
            ResponsesModel(settings, { posts++; connection(bytes) }, null, sessionContext = ctx).open(listOf(message)).next(emptyList()) {}
        }
        assertTrue(runCatching { submit(user) }.isFailure); assertEquals(0, posts)
        submit(MediaSelection(t, size, plan).project(user)); assertEquals(1, posts)
        assertEquals(size.size, JSONObject(bytes.toString("UTF-8")).getJSONArray("tools").getJSONObject(0).getString("size"))
        val gemini = settings.copy(endpoint = "https://example.invalid", model = "gemini-3-pro-image", protocol = ProviderProtocol.GEMINI)
        val gt = checkNotNull(MediaTarget.from("slot", gemini, false)); val opt = MediaOption("3:4", "2K")
        val body = JSONObject().put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", JSONArray().put(JSONObject().put("text", opt.instruction)))))
        MediaWirePlan.resolve(gt, opt, gemini, null, noHttp).newSend(gemini).apply(gemini, body)
        val image = body.getJSONObject("generationConfig").getJSONObject("imageConfig")
        assertEquals("3:4", image.get("aspectRatio")); assertEquals("2K", image.get("imageSize"))
    }

    private fun connection(bytes: ByteArrayOutputStream) = object : HttpsURLConnection(URL(settings.endpoint)) {
            override fun connect() = Unit
            override fun disconnect() = Unit
            override fun usingProxy() = false
            override fun getCipherSuite() = "fixture"
            override fun getLocalCertificates(): Array<Certificate>? = null
            override fun getServerCertificates(): Array<Certificate> = emptyArray()
            override fun getOutputStream() = bytes
            override fun getInputStream() = "data: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\",\"output\":[]}}\n\n".byteInputStream()
            override fun getResponseCode() = 200
            override fun getContentType() = "text/event-stream"
        }
}
