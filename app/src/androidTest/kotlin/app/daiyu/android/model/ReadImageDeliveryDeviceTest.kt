package app.daiyu.android.model

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.test.platform.app.InstrumentationRegistry
import app.daiyu.android.domain.ConversationId
import app.daiyu.android.domain.Message
import app.daiyu.android.domain.MessageBlock
import app.daiyu.android.domain.MessageId
import app.daiyu.android.domain.RunId
import app.daiyu.android.domain.RunStatus
import app.daiyu.android.domain.ToolCallId
import app.daiyu.android.domain.ToolDefinition
import app.daiyu.android.domain.ToolInvocation
import app.daiyu.android.domain.ToolOutput
import app.daiyu.android.media.ScreenToolImageStore
import app.daiyu.android.model.sessiongateway.SessionGatewayContext
import app.daiyu.android.storage.ModelSettings
import java.io.ByteArrayOutputStream
import java.net.URL
import java.nio.file.Files
import java.security.cert.Certificate
import java.util.Base64
import javax.net.ssl.HttpsURLConnection
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Android Bitmap, real asset store and production request builder; no external provider or live Linux guest. */
class ReadImageDeliveryDeviceTest {
    @Test fun thirdPngReachesTheRequestInOrderAndHistoricalFramesAreNotResent() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = Files.createTempDirectory(context.cacheDir.toPath(), "read-image-fixture").toFile()
        val room = ConversationId("test-room")
        val run = RunId("test-run")
        val colors = listOf(Color.RED, Color.GREEN, Color.BLUE)
        val frames = colors.map { color ->
            val bitmap = Bitmap.createBitmap(32, 24, Bitmap.Config.ARGB_8888)
            try {
                bitmap.eraseColor(color)
                ByteArrayOutputStream().use { stream ->
                    check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream))
                    stream.toByteArray()
                }
            } finally { bitmap.recycle() }
        }
        val calls = frames.indices.map { index ->
            ToolInvocation(ToolCallId("frame-${index + 1}"), "read_image",
                JSONObject().put("path", "/tmp/frame-${index + 1}.png").toString())
        }
        val store = ScreenToolImageStore(root)
        val outputs = calls.zip(frames).map { (call, png) ->
            ToolOutput(call.id, store.fileReceipt(room.value, run.value, call.id.value, png))
        }
        val bodies = mutableListOf<JSONObject>()
        val assetReads = mutableListOf<String>()
        val settings = ModelSettings("https://fixture.invalid/v1/responses", "fixture", "synthetic-key", false,
            protocol = ProviderProtocol.RESPONSES)
        val afterImage = ToolInvocation(ToolCallId("after-image"), "next_step", "{}")
        val nextTool = ToolDefinition("next_step", "fixture", """{"type":"object","properties":{}}""", false)
        val model = ResponsesModel(settings, { url ->
            check(url.host == "fixture.invalid")
            Wire(url, stream(when (bodies.size) {
                0 -> calls
                1 -> listOf(afterImage)
                else -> emptyList()
            }), bodies)
        }, true, sessionContext = SessionGatewayContext(room) { id, receipt ->
            assetReads.add(id)
            store.read(room.value, id, receipt, run.value)
        })
        val tool = ToolDefinition("read_image", "fixture", """{"type":"object","properties":{"path":{"type":"string"}}}""", false)
        try {
            val live = model.open(emptyList(), listOf(tool, nextTool))
            try {
                live.next(emptyList()) {}
                live.next(outputs) {}
                live.next(listOf(ToolOutput(afterImage.id, "done"))) {}
            } finally { live.cancel() }
            assertEquals(3, bodies.size)
            assertEquals(calls.map { it.id.value }, assetReads)
            assertTrue(images(bodies.first()).isEmpty())
            val sent = bodies[1]
            assertTrue(sent.toString().contains("仅本次附图"))
            assertFalse(sent.toString().contains("consumed_read_image"))
            // Same live session, before finishRun: the asset still exists but is not replayed.
            val followUp = bodies[2]
            assertTrue(images(followUp).isEmpty())
            assertFalse(followUp.toString().contains("image_asset"))
            val historyRows = followUp.getJSONArray("input")
            val previous = (0 until historyRows.length()).map { historyRows.getJSONObject(it) }
                .filter { it.optString("type") == "function_call_output" && it.optString("call_id") != afterImage.id.value }
            assertEquals(3, previous.size)
            previous.forEach {
                val metadata = JSONObject(it.getString("output"))
                assertEquals("consumed_read_image", metadata.getString("image_omitted"))
                assertTrue(metadata.getString("image_note").contains("历史回执"))
                assertFalse(metadata.has("image_attached"))
            }
            val rows = sent.getJSONArray("input")
            val results = (0 until rows.length()).map { rows.getJSONObject(it) }
                .filter { it.optString("type") == "function_call_output" }
            assertEquals(calls.map { it.id.value }, results.map { it.getString("call_id") })
            assertTrue(results.all { JSONObject(it.getString("output")).getBoolean("image_attached") })
            assertFalse(sent.toString().contains("image_asset"))
            val wireImages = images(sent)
            assertEquals(3, wireImages.size)
            wireImages.forEachIndexed { index, image ->
                assertTrue(image.startsWith("data:image/png;base64,"))
                val decoded = Base64.getDecoder().decode(image.substringAfter(','))
                assertArrayEquals(frames[index], decoded)
                val bitmap = checkNotNull(BitmapFactory.decodeByteArray(decoded, 0, decoded.size))
                try { assertEquals(colors[index], bitmap.getPixel(16, 12)) } finally { bitmap.recycle() }
            }
            assertEquals(3, store.finishRun(room.value, run.value))
            val history = Message(MessageId("earlier"), room, run, "assistant", calls.zip(outputs).map { (call, output) ->
                MessageBlock.Tool(call, output.output)
            }, RunStatus.COMPLETED)
            val later = model.open(listOf(history), listOf(tool))
            try { later.next(emptyList()) {} } finally { later.cancel() }
            assertEquals(4, bodies.size)
            assertTrue(images(bodies.last()).isEmpty())
            assertTrue(bodies.last().toString().contains("consumed_read_image"))
            assertFalse(bodies.last().toString().contains("image_asset"))
            assertEquals(3, assetReads.size)
        } finally { root.deleteRecursively() }
    }

    @Test fun pendingPngWithLaterMessageIsNotReportedAsConsumedHistory() {
        val settings = ModelSettings("https://fixture.invalid/v1/responses", "fixture", "synthetic-key", false,
            protocol = ProviderProtocol.RESPONSES)
        val id = "pending-frame"
        val receipt = JSONObject().put("image_source", "read_image").put("mime_type", "image/png")
            .put("width", 32).put("height", 24).put("image_asset", JSONObject().put("temporary", true))
        val source = JSONArray().put(JSONObject().put("type", "function_call").put("name", "read_image")
            .put("call_id", id).put("arguments", JSONObject().put("path", "/tmp/frame.png").toString()))
            .put(JSONObject().put("type", "function_call_output").put("call_id", id).put("output", receipt.toString()))
            .put(JSONObject().put("role", "user").put("content", "later"))
        val request = JSONObject().put("model", settings.model).put("input", source)
        val wire = ScreenToolImageInput.prepare(request, source, settings, true, emptyList(), { false },
            { _, _ -> error("blocked image must not be read") }, setOf(id)).request
        val metadata = JSONObject(wire.getJSONArray("input").getJSONObject(1).getString("output"))
        assertEquals("non_result_tail", metadata.getString("image_omitted"))
        assertFalse(metadata.has("image_attached"))
        assertFalse(wire.toString().contains("consumed_read_image"))
        assertFalse(wire.toString().contains("image_asset"))
        assertTrue(images(wire).isEmpty())
        assertEquals(receipt.toString(), source.getJSONObject(1).getString("output"))
    }

    @Test fun finalWireEvidenceRequiresAnExactImageBesideEachUniqueToolLabel() {
        val first = "frame-one"
        val second = "frame-two"
        fun wirePart(protocol: ProviderProtocol, payload: String): JSONObject = when (protocol) {
            ProviderProtocol.RESPONSES -> JSONObject().put("type", "input_image")
                .put("image_url", "data:image/png;base64,$payload")
            ProviderProtocol.CHAT_COMPLETIONS -> JSONObject().put("type", "image_url")
                .put("image_url", JSONObject().put("url", "data:image/png;base64,$payload"))
            ProviderProtocol.MESSAGES -> JSONObject().put("type", "image").put("source", JSONObject()
                .put("type", "base64").put("media_type", "image/png").put("data", payload))
            else -> error("Unexpected test protocol")
        }
        for (protocol in listOf(ProviderProtocol.RESPONSES, ProviderProtocol.CHAT_COMPLETIONS, ProviderProtocol.MESSAGES)) {
            val toolImage1 = wirePart(protocol, "AA==")
            val toolImage2 = wirePart(protocol, "AQ==")
            val evidence = FileImageWireEvidence.capture(protocol, listOf(first to toolImage1, second to toolImage2))
            fun text(label: String) = JSONObject().put("text", label)
                .put("type", if (protocol == ProviderProtocol.RESPONSES) "input_text" else "text")
            fun request(vararg parts: JSONObject) = JSONObject().put(
                if (protocol == ProviderProtocol.RESPONSES) "input" else "messages", JSONArray().put(
                    JSONObject().put("role", "user").put("content", JSONArray(parts.toList()))))
            assertEquals(0, evidence.missingFrom(request(text(first), toolImage1, text(second), toolImage2)))
            assertEquals(1, evidence.missingFrom(request(text(first), text(second), toolImage2)))
            assertEquals(2, evidence.missingFrom(request(text(first), toolImage2, text(second), toolImage1)))
            assertEquals(1, evidence.missingFrom(request(text(first), toolImage1, text(first), toolImage1,
                text(second), toolImage2)))
            assertEquals(2, evidence.missingFrom(JSONObject()))
        }
    }

    private fun images(body: JSONObject): List<String> = buildList {
        val rows = body.getJSONArray("input")
        for (i in 0 until rows.length()) {
            val content = rows.getJSONObject(i).optJSONArray("content") ?: continue
            for (j in 0 until content.length()) {
                val part = content.optJSONObject(j) ?: continue
                if (part.optString("type") == "input_image") add(part.getString("image_url"))
            }
        }
    }

    private fun stream(calls: List<ToolInvocation>) = buildString {
        val items = JSONArray()
        for (call in calls) {
            val item = JSONObject().put("type", "function_call").put("id", "fc_${call.id.value}")
                .put("call_id", call.id.value).put("name", call.name).put("arguments", call.arguments)
            items.put(item)
            append("data: ").append(JSONObject().put("type", "response.output_item.done").put("item", item)).append("\n\n")
        }
        append("data: ").append(JSONObject().put("type", "response.completed")
            .put("response", JSONObject().put("status", "completed").put("output", items))).append("\n\n")
    }

    private class Wire(url: URL, private val events: String, private val bodies: MutableList<JSONObject>) : HttpsURLConnection(url) {
        private val sent = ByteArrayOutputStream()
        override fun connect() {}
        override fun disconnect() {}
        override fun usingProxy() = false
        override fun getCipherSuite() = "fixture"
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate> = emptyArray()
        override fun getOutputStream() = sent
        override fun getInputStream() = events.byteInputStream()
        override fun getContentType() = "text/event-stream"
        override fun getResponseCode(): Int {
            assertEquals("POST", requestMethod)
            bodies.add(JSONObject(sent.toString("UTF-8")))
            return 200
        }
    }
}
