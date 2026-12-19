package app.daiyu.android.model.generation

import app.daiyu.android.GeneratedVideoLink
import app.daiyu.android.GeneratedVideoSource
import app.daiyu.android.GeneratedReplyVideo
import app.daiyu.android.MarkdownBlock
import app.daiyu.android.MarkdownInline
import app.daiyu.android.MarkdownParser
import app.daiyu.android.domain.*
import app.daiyu.android.media.ImageDimensions
import app.daiyu.android.media.ImageInspector
import app.daiyu.android.media.ReplyImageCache
import app.daiyu.android.model.ResponsesImageOutput
import app.daiyu.android.model.ResponsesStream
import app.daiyu.android.model.sessiongateway.SessionGatewayContext
import app.daiyu.android.ui.screens.chat.conversation.ChatTurnMapper
import app.daiyu.android.ui.screens.chat.conversation.ChatTurnUi
import app.daiyu.android.model.ProviderRequestOptions
import app.daiyu.android.model.ResponsesModel
import app.daiyu.android.model.catalog.CatalogOutput
import app.daiyu.android.storage.ModelSettings
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.URL
import java.security.cert.Certificate
import javax.net.ssl.HttpsURLConnection

class DirectMediaReplyTest {
    private val url = "https://media.example/v1/tasks/sample/artifacts/video/content?access=fixture%2B1&part=2"
    private val tag = """<video controls src="$url"></video>"""

    @Test fun directImageUsesFinalWireModelWithoutChangingChatOrReposting() {
        val image = "gpt-image-2.6-flare"
        val images = listOf(image, "relay/$image", "gpt-image-1", "dall-e-3", "flux.1-dev", "sdxl", "qwen-image-edit",
            "doubao-seedream-4-5", "imagen-3.0", "grok-imagine-image-2.0", "gemini-2.5-flash-image", "custom-render")
        val chat = listOf("gpt-5", "gpt-4o", "qwen-vl", "vision-image-chat", "image-understanding", "imagination",
            "image-host/chat-v1", "grok-imagine-video-1.5", "image-embedding", "fluxion", "unknown-model")
        // Exercise the original explicit image paths and replay the same IDs as ordinary chat.
        for ((actual, enabled) in images.map { it to true } + (images + chat).map { it to false }) {
            val base = when (actual) { "relay/$image" -> "alias"; "gpt-5" -> image; else -> actual }
            val extra = JSONObject().put("metadata", JSONObject().put("fixture", "kept"))
            if (base != actual) extra.put("model", actual)
            if (actual == "custom-render") extra.put("daiyu_image_config", JSONObject()).put("daiyu_media_reasoning", JSONObject())
            val options = ProviderRequestOptions(extra.toString())
            val settings = ModelSettings("https://example.invalid/v1/responses", base, "fixture", false, requestOptions = options,
                generationOutput = if (enabled) CatalogOutput.IMAGE else CatalogOutput.OTHER)
            val sent = ByteArrayOutputStream()
            var connections = 0
            val connection = object : HttpsURLConnection(URL(settings.endpoint)) {
                override fun connect() = Unit
                override fun disconnect() = Unit
                override fun usingProxy() = false
                override fun getCipherSuite() = "fixture"
                override fun getLocalCertificates(): Array<Certificate>? = null
                override fun getServerCertificates(): Array<Certificate> = emptyArray()
                override fun getOutputStream() = sent
                override fun getInputStream() = "data: {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\",\"output\":[]}}\n\n".byteInputStream()
                override fun getResponseCode() = 200
                override fun getContentType() = "text/event-stream"
            }
            val definitions = listOf("device_time", "generate_images", "web_search").map { ToolDefinition(it, "fixture", "{}") }
            val session = ResponsesModel(settings) { connections++; connection }.open(emptyList(), definitions)
            session.updateToolDefinitions(definitions.reversed())
            session.next(emptyList()) {}
            val body = JSONObject(sent.toString("UTF-8"))
            assertEquals(1, connections)
            assertEquals(actual, body.getString("model"))
            assertTrue(body.getBoolean("stream")); assertFalse(body.getBoolean("store"))
            assertEquals("kept", body.getJSONObject("metadata").getString("fixture"))
            assertFalse(body.has("daiyu_image_config") || body.has("daiyu_media_reasoning"))
            if (!enabled) assertEquals("reasoning.encrypted_content", body.getJSONArray("include").getString(0))
            else assertFalse(body.has("include"))
            val tools = body.getJSONArray("tools")
            if (enabled && actual in listOf(image, "relay/$image", "gpt-image-1")) {
                assertEquals(1, tools.length())
                assertEquals("image_generation", tools.getJSONObject(0).getString("type"))
                assertEquals(1, tools.getJSONObject(0).length())
                assertFalse(body.has("tool_choice") || body.has("parallel_tool_calls"))
            } else {
                assertEquals(3, tools.length())
                assertEquals("function", tools.getJSONObject(0).getString("type"))
            }
        }
    }

    private fun complete(items: String) = """data: {"type":"response.completed","response":{"status":"completed","output":[$items]}}""" + "\n\n"
    private fun image(encoded: String) = """{"type":"image_generation_call","id":"ig_1","status":"completed","result":"$encoded"}"""
    private fun done(item: String) = """data: {"type":"response.output_item.done","item":$item}""" + "\n\n"

    @Test fun hostedImagePublishedOnceAndBoundToItsAssistantWithoutProtocolPayload() {
        val root = java.nio.file.Files.createTempDirectory("reply-images").toFile()
        try {
            val store = ReplyImageCache(root, ImageInspector { ImageDimensions("image/png", 1, 1) })
            val owner = MessageImageOwner("chat", "assistant")
            val original = ByteArray(820000) { (it % 127).toByte() }
            val encoded = java.util.Base64.getEncoder().encodeToString(original)
            val item = image(encoded)
            val stream = done(item) + complete(item)
            assertTrue(runCatching { ResponsesStream.read(stream.reader().buffered(), { false }) {} }.isFailure)
            var published = 0
            val context = SessionGatewayContext(ConversationId(owner.conversationId), publishReplyImage = { bytes ->
                published++; store.store(owner, bytes) { true }
            })
            val settings = ModelSettings("https://example.invalid/v1/responses", "gpt-image-2.6-flare", "fixture", false, generationOutput = CatalogOutput.IMAGE)
            val conn = object : HttpsURLConnection(URL(settings.endpoint)) {
                override fun connect() = Unit
                override fun disconnect() = Unit
                override fun usingProxy() = false
                override fun getCipherSuite() = "fixture"
                override fun getLocalCertificates(): Array<Certificate>? = null
                override fun getServerCertificates(): Array<Certificate> = emptyArray()
                override fun getOutputStream() = ByteArrayOutputStream()
                override fun getInputStream() = stream.byteInputStream()
                override fun getResponseCode() = 200
                override fun getContentType() = "text/event-stream"
            }
            val events = mutableListOf<ModelEvent>()
            ResponsesModel(settings, { conn }, null, sessionContext = context).open(emptyList()).next(emptyList()) { events.add(it) }
            assertEquals(1, published)
            assertTrue(events.none { it is ModelEvent.ToolReady })
            assertTrue(events.filterIsInstance<ModelEvent.ProtocolOutput>().single().items.isEmpty())
            val result = events.filterIsInstance<ModelEvent.TextFinal>().single()
            assertEquals("生成的图片", result.text)
            assertArrayEquals(original, store.read(owner, result.itemId))
            assertTrue(runCatching { store.read(owner.copy(messageId = "wrong"), result.itemId) }.isFailure)
            assertTrue(runCatching { store.read(owner.copy(conversationId = "wrong"), result.itemId) }.isFailure)
            val row = Message(MessageId(owner.messageId), ConversationId(owner.conversationId), RunId("run"), "assistant",
                listOf(MessageBlock.Text(result.itemId, result.text)), RunStatus.COMPLETED)
            val turn = ChatTurnMapper.map(listOf(row)).filterIsInstance<ChatTurnUi.Assistant>().single()
            assertEquals(owner, turn.finalContent.single().replyImageOwner)
            store.deleteConversation(owner.conversationId)
            assertTrue(runCatching { store.read(owner, result.itemId) }.isFailure)
        } finally { root.deleteRecursively() }
    }

    @Test fun noEarlyImageOrLocalToolAndNoInvalidPayloadInHistory() {
        var published = 0
        fun read(stream: String) = ResponsesStream.readBuffered(stream.reader().buffered(), { false }, {},
            imageOutput = ResponsesImageOutput { published++; "local" })
        val item = image("AQID")
        val tool = """{"type":"function_call","call_id":"x","name":"device_time","arguments":"{}"}"""
        for (bad in listOf(done(item), complete(image("!")), complete(item.replace("completed", "failed")),
            complete("$item,$tool"), done(tool) + complete(item), complete("$item,$item"))) {
            assertTrue(runCatching { read(bad) }.isFailure)
        }
        assertEquals(0, published)
        assertTrue(read(done(item) + complete("")).isEmpty())
        assertTrue(read(complete(item)).isEmpty())
        assertEquals(2, published)
    }

    @Test fun uncertainImagePostCannotBeReplayed() {
        var connections = 0
        val settings = ModelSettings("https://example.invalid/v1/responses", "gpt-image-2.6-flare", "fixture", false, generationOutput = CatalogOutput.IMAGE)
        val session = ResponsesModel(settings) { connections++; throw java.io.IOException("fixture") }
            .open(emptyList()) as RequestRetryModelSession
        assertTrue(runCatching { session.next(emptyList()) {} }.isFailure)
        assertFalse(session.canResume)
        assertEquals(1, connections)
    }

    @Test fun independentImagesDoNotInheritChatEnvelopeAndKeepSize() {
        val fields = listOf("include", "store", "tools", "tool_choice", "stream", "messages", "stream_options", "previous_response_id")
        val extras = JSONObject().also { json -> fields.forEach { json.put(it, "chat-only") } }
        val request = GenerationRequest(GenerationIdentity("port", "image"), GenerationProtocol.OPENAI_IMAGES_JSON,
            "https://api.example/v1/images/generations", "fixture-key", "custom-alias", "一只小猫，2K，9:16", requestBodyJson = extras.toString())
        val plan = GenerationRequestPlan.prepare(request, TestGenerationAssets())
        val json = JSONObject(plan.body.toString(Charsets.UTF_8))
        assertTrue(fields.none(json::has))
        assertEquals("1152x2048", json.getString("size"))
        assertEquals("custom-alias", json.getString("model"))
        assertEquals(1, json.getInt("n"))
    }

    @Test fun signedVideoIsOneNativeCardInLiveAndRestoredAnswers() {
        val expected = listOf(MarkdownBlock.Paragraph(listOf(MarkdownInline.Text("生成的视频")), GeneratedVideoSource(java.net.URI(url))))
        assertFalse(expected.toString().contains("access="))
        for (input in listOf(tag, "<video src='$url' controls></video>",
            "<video controls>\n<source src='${url.replace("&", "&amp;")}' type='video/mp4' />\n</video>")) {
            assertEquals(expected, MarkdownParser.parse(input))
            assertEquals(expected, MarkdownParser.parseStreaming(input))
            val doc = MarkdownParser.parseDocument(input)
            assertTrue(doc.window(0, input.length - 1).isEmpty())
            assertEquals(expected, doc.window(input.length - 1, input.length))
        }
    }

    @Test fun onlyCompleteStandaloneHttpsPlayersBecomeCards() {
        for (invalid in listOf(tag.dropLast(1), tag + tag, "example: $tag", "`$tag`", "```html\n$tag\n```",
            tag.replace("controls", "onclick='run()'"), tag.replace(url, "javascript:alert(1)"),
            tag.replace(url, "https://user@media.example/video"), tag.replace("https:", "http:"),
            tag.replace(url, "https://media.example/" + "a".repeat(8200)))) {
            assertNull(GeneratedVideoLink.parse(invalid))
            assertFalse(MarkdownParser.parse(invalid).filterIsInstance<MarkdownBlock.Paragraph>().any { block ->
                block.video != null || block.content.any { it is MarkdownInline.Link }
            })
        }
    }

    @Test fun playbackStagingRejectsOversizeEmptyAndCancelledStreams() {
        fun copy(n: Int, cancel: Boolean = false): Int {
            val sink = ByteArrayOutputStream()
            GeneratedReplyVideo.copyBounded(ByteArray(n).inputStream(), sink, 1024) { cancel }
            return sink.size()
        }
        assertEquals(1024, copy(1024))
        assertTrue(runCatching { copy(1025) }.isFailure)
        assertTrue(runCatching { copy(0) }.isFailure)
        assertTrue(runCatching { copy(500, true) }.isFailure)
    }

    @Test fun generationToolAcceptsPlainAndJsonPlayersButNeverPromptEchoes() {
        val payload = JSONObject().put("choices", org.json.JSONArray().put(JSONObject().put("message", JSONObject().put("content", tag))))
        for (body in listOf(tag, payload.toString())) {
            val parsed = VideoGenerationParser.parse(body)
            assertEquals(url, parsed.videos.single().url)
            assertTrue(parsed.text.isEmpty())
        }
        assertTrue(VideoGenerationParser.parse(JSONObject().put("revised_prompt", tag).toString()).videos.isEmpty())
    }
}
