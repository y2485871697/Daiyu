package app.daiyu.android.model

import android.graphics.Bitmap
import app.daiyu.android.gui.GuiScreenToolFactory
import app.daiyu.android.gui.GuiScreenshot
import app.daiyu.android.media.ScreenToolImageStore
import app.daiyu.android.diagnostics.RuntimeDiagnostics
import app.daiyu.android.diagnostics.RuntimeDiagnostics.Code as TraceCode
import app.daiyu.android.domain.*
import app.daiyu.android.domain.runtime.*
import app.daiyu.android.context.ArchiveCodec
import app.daiyu.android.context.ProductionRunContext
import app.daiyu.android.domain.context.CompressionPolicy
import app.daiyu.android.storage.ConversationDatabase
import app.daiyu.android.storage.MessageHistoryCodec
import app.daiyu.android.storage.RunCheckpointCodec
import app.daiyu.android.storage.SQLiteRuntimeStore
import app.daiyu.android.media.ImageAttachmentException
import app.daiyu.android.media.ImageAttachmentFailure
import app.daiyu.android.media.NativeScreenImage
import app.daiyu.android.storage.ModelSettings
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.SQLiteMode
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.net.URL
import java.nio.ByteBuffer
import java.security.cert.Certificate
import java.util.Base64
import java.util.zip.CRC32
import javax.net.ssl.HttpsURLConnection

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class ScreenToolImageInputTest {
    private val protocols = listOf(ProviderProtocol.RESPONSES, ProviderProtocol.MESSAGES, ProviderProtocol.CHAT_COMPLETIONS)
    private val args = """{"operation":"observe"}"""
    private val definition = ToolDefinition("screen", "fixture", """{"type":"object","properties":{}}""", false)
    private fun png(): ByteArray {
        val bitmap = Bitmap.createBitmap(4, 3, Bitmap.Config.ARGB_8888)
        return ByteArrayOutputStream().use { stream ->
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)); bitmap.recycle(); stream.toByteArray()
        }
    }
    private fun receipt(bytes: ByteArray = png(), capture: String = "capture"): String = JSONObject()
        .put("screen_read_mode", "visual_fallback").put("node_tree_available", false)
        .put("node_failure_code", "APPLICATION_WINDOW_NOT_ACTIVE_NOT_EXECUTED")
        .put("visual_actions_available", true).put("capture_id", capture).put("width", 4).put("height", 3)
        .put("mime_type", "image/png").put("data_base64", Base64.getEncoder().encodeToString(bytes)).toString()
    private fun settings(protocol: ProviderProtocol): ModelSettings = ModelSettings(
        "https://example.invalid/v1/" + when (protocol) {
            ProviderProtocol.RESPONSES -> "responses"
            ProviderProtocol.MESSAGES -> "messages"
            else -> "chat/completions"
        }, "fixture", "synthetic-key", false, protocol = protocol)
    private fun history(output: String, name: String = "screen", arguments: String = args, id: String = "call") =
        Message(MessageId(id), ConversationId("c"), RunId("r"), "assistant", listOf(
            MessageBlock.Tool(ToolInvocation(ToolCallId(id), name, arguments), output)), RunStatus.COMPLETED)
    private fun rows(protocol: ProviderProtocol, history: List<Message>): JSONArray = when (protocol) {
        ProviderProtocol.RESPONSES -> ResponsesRequest.history(history)
        ProviderProtocol.MESSAGES -> MessagesRequest.history(history)
        else -> NativeCompletionRequest.history(protocol, history)
    }
    private fun body(protocol: ProviderProtocol, rows: JSONArray): JSONObject = when (protocol) {
        ProviderProtocol.RESPONSES -> ResponsesRequest.body("fixture", rows, listOf(definition))
        ProviderProtocol.MESSAGES -> MessagesRequest.body("fixture", rows, listOf(definition), 4096)
        else -> NativeCompletionRequest.body(settings(protocol), rows, listOf(definition), null)
    }
    private fun imageCount(node: Any?): Int = when (node) {
        is JSONObject -> (if (node.optString("type") in setOf("input_image", "image", "image_url")) 1 else 0) +
            node.keys().asSequence().sumOf { imageCount(node.opt(it)) }
        is JSONArray -> (0 until node.length()).sumOf { imageCount(node.opt(it)) }
        else -> 0
    }
    private class Connection(events: String) : HttpsURLConnection(URL("https://example.invalid/fixture")) {
        val sent = ByteArrayOutputStream()
        private val incoming = events.byteInputStream()
        override fun connect() {}
        override fun disconnect() { incoming.close() }
        override fun usingProxy() = false
        override fun getCipherSuite() = "fixture"
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate> = emptyArray()
        override fun getOutputStream() = sent
        override fun getInputStream() = incoming
        override fun getResponseCode() = 200
        override fun getContentType() = "text/event-stream"
    }
    private fun events(protocol: ProviderProtocol, tool: Boolean, toolName: String = "screen", toolArguments: String = args): String {
        if (protocol == ProviderProtocol.RESPONSES) {
            val call = JSONObject().put("type", "function_call").put("id", "fc").put("call_id", "call")
                .put("name", toolName).put("arguments", toolArguments)
            return (if (tool) "data: ${JSONObject().put("type", "response.output_item.done").put("item", call)}\n\n" else "") +
                "data: ${JSONObject().put("type", "response.completed").put("response", JSONObject().put("status", "completed")
                    .put("output", JSONArray().apply { if (tool) put(call) }))}\n\n"
        }
        if (protocol == ProviderProtocol.CHAT_COMPLETIONS) {
            val delta = JSONObject().put("role", "assistant")
            if (tool) delta.put("tool_calls", JSONArray().put(JSONObject().put("index", 0).put("id", "call")
                .put("type", "function").put("function", JSONObject().put("name", toolName).put("arguments", toolArguments))))
            else delta.put("content", "ok")
            return "data: ${JSONObject().put("id", "fixture").put("choices", JSONArray().put(JSONObject().put("index", 0)
                .put("delta", delta).put("finish_reason", if (tool) "tool_calls" else "stop")))}\n\ndata: [DONE]\n\n"
        }
        val block = if (tool) JSONObject().put("type", "tool_use").put("id", "call").put("name", toolName)
            .put("input", JSONObject(toolArguments)) else JSONObject().put("type", "text").put("text", "ok")
        return listOf(
            JSONObject().put("type", "message_start").put("message", JSONObject().put("id", "m").put("role", "assistant").put("content", JSONArray())),
            JSONObject().put("type", "content_block_start").put("index", 0).put("content_block", block),
            JSONObject().put("type", "content_block_stop").put("index", 0),
            JSONObject().put("type", "message_delta").put("delta", JSONObject().put("stop_reason", if (tool) "tool_use" else "end_turn")),
            JSONObject().put("type", "message_stop")
        ).joinToString("") { "event: ${it.getString("type")}\ndata: $it\n\n" }
    }
    private fun model(protocol: ProviderProtocol, capability: Boolean?, connect: (URL) -> HttpsURLConnection): ModelPort = when (protocol) {
        ProviderProtocol.RESPONSES -> ResponsesModel(settings(protocol), connect, capability)
        ProviderProtocol.MESSAGES -> MessagesModel(settings(protocol), 4096, connect, capability)
        else -> NativeCompletionModel(settings(protocol), connect, imageInputSupported = capability)
    }
    private fun live(protocol: ProviderProtocol, output: String): List<Connection> {
        val connections = mutableListOf<Connection>()
        val session = model(protocol, true) { Connection(events(protocol, connections.isEmpty())).also(connections::add) }
            .open(emptyList(), listOf(definition))
        session.next(emptyList()) {}
        val delivered = mutableListOf<ModelEvent>()
        session.next(listOf(ToolOutput(ToolCallId("call"), output)), delivered::add)
        assertEquals(2, connections.size)
        val wire = JSONObject(connections.last().sent.toString("UTF-8"))
        assertEquals(1, imageCount(wire)); assertFalse(wire.toString().contains("data_base64"))
        val saved = delivered.filterIsInstance<ModelEvent.ProtocolOutput>().last().items.joinToString()
        assertTrue(saved.contains("data_base64")); assertFalse(saved.contains("image_attached"))
        session.cancel()
        return connections
    }

    @Test fun liveObserveFallbackBecomesNativeImageForAllThreeTransports() {
        protocols.forEach { protocol ->
            val bytes = png(); val output = receipt(bytes)
            val sent = live(protocol, output).last().sent.toString("UTF-8")
            assertTrue(sent.contains(Base64.getEncoder().encodeToString(bytes)))
            assertTrue(sent.contains("image_attached"))
        }
    }
    @Test fun virtualCycleFallbackCarriesOneImageAcrossAllThreeProtocolsAndRejectsMixedIds() {
        val data = JSONObject(receipt()).put("node_failure_code", "VIRTUAL_SCREEN_CYCLE_DETECTED").put("package_name", "test.app")
        assertFalse(NativeScreenImage.isVisualFallback(data.toString()))
        data.put("surface", "virtual")
        protocols.forEach { protocol -> assertTrue(live(protocol, data.toString()).last().sent.toString("UTF-8").contains("image_attached")) }
        assertFalse(NativeScreenImage.isVisualFallback(data.put("observation_id", "stale").toString()))
        data.remove("observation_id")
        assertFalse(NativeScreenImage.isVisualFallback(data.put("nodes", JSONArray()).toString()))
    }
    @Test fun virtualScreenshotFromTreeSendsOnlyFreshCaptureOnceAcrossProtocols() {
        val root = java.nio.file.Files.createTempDirectory("virtual-screenshot").toFile()
        try {
            val store = ScreenToolImageStore(root)
            val image = GuiScreenshot("fresh", 4, 3, png(), observationBound = false, visualPackage = "sample.app")
            val inline = GuiScreenToolFactory.screenshotJson(image, null, virtualPrior = "tree")
            val asset = store.receipt("c", "r", "call", image, inline)
            val requestArgs = """{"operation":"screenshot","observation_id":"tree"}"""
            for (output in listOf(inline, asset)) for (protocol in protocols) {
                val input = rows(protocol, listOf(history(output, arguments = requestArgs)))
                var reads = 0
                fun project(pending: Set<String>) = ScreenToolImageInput.prepare(body(protocol, input), input,
                    settings(protocol), true, emptyList(), { false }, { id, raw ->
                        reads++; store.read("c", id, raw, "r")
                    }, pending)
                val current = project(setOf("call"))
                assertEquals(TraceCode.SCREEN_IMAGE_SELECTED, current.screenDecision)
                assertEquals(1, imageCount(current.request))
                val wire = current.request.toString()
                assertTrue(wire.contains("capture_id") && wire.contains("fresh") && wire.contains("image_attached"))
                assertFalse(wire.contains("source_observation_id") || wire.contains("image_asset") || wire.contains("data_base64"))
                assertEquals(0, imageCount(project(emptySet()).request))
                assertEquals(if (output == asset) 1 else 0, reads)
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun virtualScreenshotRequiresMatchingSourceAndDistinctVisualFrame() {
        val image = GuiScreenshot("fresh", 4, 3, png(), observationBound = false, visualPackage = "sample.app")
        val output = GuiScreenToolFactory.screenshotJson(image, null, virtualPrior = "tree")
        val requestArgs = """{"operation":"screenshot","observation_id":"tree"}"""
        fun reject(change: JSONObject.() -> Unit) {
            assertNull(NativeScreenImage.metadata("screen", requestArgs, JSONObject(output).apply(change).toString()))
        }
        reject { remove("source_observation_id") }
        reject { put("source_observation_id", "wrong") }
        reject { remove("surface") }
        reject { put("surface", "physical") }
        reject { put("capture_id", "tree") }
        reject { put("observation_id", "tree") }
        reject { put("nodes", JSONArray()) }
        reject { put("visual_actions_available", false) }
        reject { remove("package_name") }
        reject { put("screen_read_mode", "visual_fallback") }
        assertNull(NativeScreenImage.metadata("screen", """{"operation":"screenshot"}""", output))
        assertNull(NativeScreenImage.metadata("screen", requestArgs.replace("screenshot", "observe"), output))
        val direct = GuiScreenToolFactory.screenshotJson(image)
        assertNull(NativeScreenImage.metadata("screen", requestArgs, direct))
        assertNotNull(NativeScreenImage.parse("screen", """{"operation":"screenshot"}""", direct))
    }

    @Test fun explicitNodeBoundScreenshotUsesTheSameNativeImagePath() {
        protocols.forEach { protocol ->
            val output = JSONObject(receipt()).apply {
                remove("capture_id"); put("observation_id", "obs")
                remove("screen_read_mode"); remove("node_tree_available"); remove("node_failure_code")
            }.toString()
            val source = rows(protocol, listOf(history(output, arguments = """{"operation":"screenshot","observation_id":"obs"}""")))
            val projected = ScreenToolImageInput.project(body(protocol, source), source, settings(protocol), true, emptyList()) { false }
            assertEquals(1, imageCount(projected)); assertFalse(projected.toString().contains("data_base64"))
        }
    }
    @Test fun screenDecisionDistinguishesLiveHistorySupersededAndNonResultTail() {
        for (protocol in protocols) {
            val raw = history(receipt())
            val source = rows(protocol, listOf(raw))
            fun project(input: JSONArray, pending: Set<String>, request: JSONObject = body(protocol,input)) =
                ScreenToolImageInput.prepare(request,input,settings(protocol),true,emptyList(),{ false },null,pending)
            val current = project(source,setOf("call"))
            assertEquals(TraceCode.SCREEN_IMAGE_SELECTED,current.screenDecision)
            assertEquals(1,imageCount(current.request))
            val past = project(source,emptySet())
            assertEquals(TraceCode.SCREEN_IMAGE_NOT_PENDING,past.screenDecision)
            assertEquals(0,imageCount(past.request)); assertTrue(past.request.toString().contains("consumed_screen"))
            val newer = rows(protocol, listOf(raw,history("""{"nodes":[]}""",id="second")))
            assertEquals(TraceCode.SCREEN_IMAGE_NEWER_OBSERVATION, project(newer,setOf("call")).screenDecision)
            val withTail = body(protocol,source)
            withTail.getJSONArray(if (protocol == ProviderProtocol.RESPONSES) "input" else "messages")
                .put(JSONObject().put("role","user").put("content","next"))
            val blocked = project(source,setOf("call"),withTail)
            assertEquals(TraceCode.SCREEN_IMAGE_NON_RESULT_TAIL,blocked.screenDecision)
            assertEquals(0,imageCount(blocked.request))
        }
    }
    @Test fun completedScreenshotHistoryDoesNotReplayPixels() {
        protocols.forEach { protocol ->
            val output = receipt()
            val calls = mutableListOf<Connection>()
            val session = model(protocol, true) { Connection(events(protocol, false)).also(calls::add) }
                .open(listOf(history(output)), listOf(definition))
            session.next(emptyList()) {}
            assertEquals(0, imageCount(JSONObject(calls.single().sent.toString("UTF-8"))))
            assertTrue(output.contains("data_base64")); session.cancel()
        }
    }
    @Test fun unsupportedOrUnknownVisionCapabilityFailsBeforeTheContinuationPost() {
        protocols.forEach { protocol -> for (capability in listOf(false, null)) {
            val calls = mutableListOf<Connection>()
            val session = model(protocol, capability) { Connection(events(protocol, true)).also(calls::add) }
                .open(emptyList(), listOf(definition))
            session.next(emptyList()) {}
            val failure = runCatching { session.next(listOf(ToolOutput(ToolCallId("call"), receipt()))) {} }.exceptionOrNull()
            assertTrue(failure.toString(), failure is ImageAttachmentException)
            assertEquals(ImageAttachmentFailure.MODEL_UNSUPPORTED, (failure as ImageAttachmentException).failure)
            assertEquals(1, calls.size); session.cancel()
        } }
    }
    @Test fun aTruncatedPngHeaderNeverReachesTheProvider() {
        protocols.forEach { protocol ->
            val calls = mutableListOf<Connection>()
            val session = model(protocol, true) { Connection(events(protocol, true)).also(calls::add) }
                .open(emptyList(), listOf(definition))
            session.next(emptyList()) {}
            val output = receipt(png().copyOf(33))
            assertNotNull(NativeScreenImage.parse("screen", args, output))
            val failure = runCatching { session.next(listOf(ToolOutput(ToolCallId("call"), output))) {} }.exceptionOrNull()
            assertTrue(failure.toString(), failure is ImageAttachmentException)
            assertEquals(ImageAttachmentFailure.INVALID_IMAGE, (failure as ImageAttachmentException).failure)
            assertEquals(1, calls.size); session.cancel()
        }
    }
    @Test fun onlyLatestScreenImageIsSentAndOldBase64NeverBecomesText() {
        protocols.forEach { protocol ->
            val source = rows(protocol, (0 until 12).map { history(receipt(capture = "capture-$it"), id = "call-$it") })
            val original = source.toString()
            val projected = ScreenToolImageInput.project(body(protocol, source), source, settings(protocol), true, emptyList()) { false }
            assertEquals(1, imageCount(projected)); assertFalse(projected.toString().contains("data_base64"))
            assertTrue(projected.toString().contains("superseded_screen")); assertEquals(original, source.toString())
        }
    }
    @Test fun aNewerNodeObservationDoesNotAttachAnOlderScreenImage() {
        protocols.forEach { protocol ->
            val source = rows(protocol, listOf(history(receipt(), id = "old"),
                history("""{"observation_id":"nodes","nodes":[]}""", id = "new")))
            val projected = ScreenToolImageInput.project(body(protocol, source), source, settings(protocol), false, emptyList()) { false }
            assertEquals(0, imageCount(projected)); assertFalse(projected.toString().contains("data_base64"))
        }
    }
    @Test fun businessToolsMalformedObserveAndUnmatchedOutputsCannotBecomeImages() {
        protocols.forEach { protocol ->
            val output = receipt()
            val cases = listOf(history(output, name = "other"), history(output, arguments = """{"operation":"tap"}"""),
                history(JSONObject(output).apply { remove("screen_read_mode") }.toString()),
                history(JSONObject(output).put("width", 9).toString()))
            cases.forEach { item ->
                val source = rows(protocol, listOf(item)); val request = body(protocol, source)
                val projected = ScreenToolImageInput.project(request, source, settings(protocol), true, emptyList()) { false }
                assertEquals(0, imageCount(projected)); assertEquals(request.toString(), projected.toString())
            }
            val source = rows(protocol, listOf(history(output)))
            val injected = rows(protocol, listOf(history(receipt(capture = "different"))))
            val projected = ScreenToolImageInput.project(body(protocol, injected), source, settings(protocol), true, emptyList()) { false }
            assertEquals(0, imageCount(projected))
        }
    }
    @Test fun businessCallsCannotUseTheNativeScreenshotReceiptAllowance() {
        val protocol = ProviderProtocol.CHAT_COMPLETIONS
        val output = receipt()
        val source = rows(protocol, listOf(history(output, name = "other")))
        val result = source.getJSONObject(source.length() - 1)
        val calls = JSONArray()
        for (i in 0 until source.length() - 1) calls.put(source.get(i))
        assertFalse(ScreenToolImageInput.boundedNativeReceipt(calls, protocol, result))
        val real = rows(protocol, listOf(history(output)))
        val realCalls = JSONArray()
        for (i in 0 until real.length() - 1) realCalls.put(real.get(i))
        assertTrue(ScreenToolImageInput.boundedNativeReceipt(realCalls, protocol, real.getJSONObject(real.length() - 1)))
    }
    @Test fun imageRowsFollowTheWholeToolResultBatch() {
        for (protocol in listOf(ProviderProtocol.RESPONSES, ProviderProtocol.CHAT_COMPLETIONS)) {
            val message = history(receipt()).copy(blocks = listOf(
                MessageBlock.Tool(ToolInvocation(ToolCallId("call"), "screen", args), receipt()),
                MessageBlock.Tool(ToolInvocation(ToolCallId("other"), "other", "{}"), "ok")))
            val built = rows(protocol, listOf(message))
            // Responses legacy blocks serialize call/result pairs; construct one real parallel batch.
            val source = if (protocol == ProviderProtocol.RESPONSES) JSONArray().also { sorted ->
                for (kind in listOf("function_call", "function_call_output")) {
                    for (i in 0 until built.length()) if (built.getJSONObject(i).optString("type") == kind) sorted.put(built.get(i))
                }
            } else built
            val request = ScreenToolImageInput.project(body(protocol, source), source, settings(protocol), true, emptyList()) { false }
            val result = request.getJSONArray(if (protocol == ProviderProtocol.RESPONSES) "input" else "messages")
            assertEquals("user", result.getJSONObject(result.length() - 1).optString("role"))
            val before = result.getJSONObject(result.length() - 2)
            assertEquals(if (protocol == ProviderProtocol.RESPONSES) "function_call_output" else "tool",
                before.optString(if (protocol == ProviderProtocol.RESPONSES) "type" else "role"))
        }
    }
    @Test fun messagesSplitResultRowsReceiveTheImageOnlyAfterTheLastResult() {
        val protocol = ProviderProtocol.MESSAGES
        val calls = JSONArray().put(JSONObject().put("type", "tool_use").put("id", "call").put("name", "screen").put("input", JSONObject(args)))
            .put(JSONObject().put("type", "tool_use").put("id", "other").put("name", "other").put("input", JSONObject()))
        val source = JSONArray().put(MessagesRequest.message("assistant", calls))
            .put(MessagesRequest.message("user", JSONArray().put(MessagesRequest.result("call", receipt()))))
            .put(MessagesRequest.message("user", JSONArray().put(MessagesRequest.result("other", "ok"))))
        val original = source.toString()
        val projected = ScreenToolImageInput.project(body(protocol, source), source, settings(protocol), true, emptyList()) { false }
        val messages = projected.getJSONArray("messages")
        assertEquals(1, messages.getJSONObject(1).getJSONArray("content").length())
        val content = messages.getJSONObject(2).getJSONArray("content")
        assertEquals("tool_result", content.getJSONObject(0).getString("type"))
        assertEquals("text", content.getJSONObject(1).getString("type"))
        assertEquals("image", content.getJSONObject(2).getString("type"))
        assertEquals(1, imageCount(projected)); assertEquals(original, source.toString())
    }
    @Test fun cancellationAndModelReplacementFailBeforeEncodingAnImage() {
        val protocol = ProviderProtocol.RESPONSES
        val source = rows(protocol, listOf(history(receipt())))
        assertTrue(runCatching { ScreenToolImageInput.project(body(protocol, source), source, settings(protocol), true, emptyList()) { true } }
            .exceptionOrNull() is ImageAttachmentException)
        assertTrue(runCatching { ScreenToolImageInput.project(body(protocol, source).put("model", "other"), source, settings(protocol), true, emptyList()) { false } }
            .exceptionOrNull() is IllegalArgumentException)
    }
    private fun largePng(): ByteArray {
        val image = png(); val data = ByteArray(1_360_000)
        val type = "raNd".toByteArray(Charsets.US_ASCII)
        val crc = CRC32().apply { update(type); update(data) }.value.toInt()
        val chunk = ByteArrayOutputStream().apply {
            write(ByteBuffer.allocate(4).putInt(data.size).array()); write(type); write(data)
            write(ByteBuffer.allocate(4).putInt(crc).array())
        }.toByteArray()
        return image.copyOfRange(0, image.size - 12) + chunk + image.copyOfRange(image.size - 12, image.size)
    }
    @Test fun inlineProofMatchesFullDecodeAcrossSlabsAndRejectsMalformedTails() {
        val image = png()
        fun verify(raw: String, accepted: Boolean) {
            val full = NativeScreenImage.parse("screen", args, raw)?.metadata
            assertEquals(accepted, full != null)
            val proof = NativeScreenImage.verifiedInlineMetadata("screen", args, raw)
            check(full == proof)
        }
        val slab = 16 * 1024
        val template = JSONObject(receipt(image))
        fun row(encoded: String) = template.put("data_base64", encoded).toString()
        for (delta in -4..4) {
            val bytes = image.copyOf(3 * slab / 2 + delta)
            val encoded = Base64.getEncoder().encodeToString(bytes)
            verify(row(encoded), true)
            verify(row(encoded.trimEnd('=')), true)
        }
        val original = image.copyOf(3 * slab / 2 + 7)
        val valid = Base64.getEncoder().encodeToString(original)
        for (i in listOf(0, slab - 1, slab, slab + 1, 2 * slab - 1, valid.lastIndex)) {
            for (invalid in listOf("!", "\u0141", "\n")) verify(row(valid.replaceRange(i, i+1, invalid)), false)
        }
        verify(row(valid.replaceRange(slab - 1, slab, "=")), false)
        verify(row(valid.take(slab + 1)), false)
        verify(row(valid.take(slab) + "=="), false)
        verify(row(valid + "AA"), false)
        for (i in listOf(0, 8, 12, 16, 20)) {
            val changed = original.copyOf()
            changed[i] = (changed[i].toInt() xor 1).toByte()
            verify(receipt(changed), false)
        }
        verify(row(valid), true)
        template.put("image_asset", JSONObject())
        verify(template.toString(), false)
        template.remove("data_base64")
        verify(template.toString(), false)
    }

    @Test fun largeInlineRangeMatchesPlatformAcrossEscapesPaddingAndMetadataBoundaries() {
        val image = png()
        fun verify(raw: String) {
            val expected = NativeScreenImage.parse("screen", args, raw)?.metadata
            val old = NativeScreenImage.materializedInlineMetadata("screen", args, raw)
            check(old == expected && NativeScreenImage.verifiedInlineMetadata("screen", args, raw) == expected)
        }
        val bytes = ByteArray(90_001) { if (it < image.size) image[it] else (-1).toByte() }
        val encoded = Base64.getEncoder().encodeToString(bytes)
        val marker = "\"data_base64\":\""
        val head = receipt(bytes).substringBefore(marker) + marker
        fun row(body: String) = head + body + "\"}"
        verify(row(encoded)); verify(row(encoded.trimEnd('=')))
        verify(row(encoded.replace("/", "\\/")))
        verify(row(encoded.replaceFirst("/", "\\u002f")))
        for (i in listOf(0, 16383, 16384, 65535, encoded.length - 4)) {
            for (c in listOf("!", "=", "\\", "\u0141")) verify(row(encoded.replaceRange(i, i+1, c)))
        }
        verify(row(encoded.take(65534) + "==" + encoded.drop(65536)))
        verify(row(encoded + "AA"))
        verify(row(encoded).dropLast(1) + ",\"extra\":true}")
        verify(row(encoded).dropLast(1) + ",\"image_asset\":{}}")
        verify(row(encoded).replace(marker, "\"data_base64\":\"bad\"," + marker))
        verify(row(encoded).replace(marker, "\"nested\":{" + marker) + "}")
        verify(row(encoded).replace("\"width\":4", "\"width\":5"))
    }

    @Test fun inlineHistoryProofAllocatesLessThanFullDecodeForIdenticalReceipt() {
        val output = receipt(largePng())
        val bean = Class.forName("java.lang.management.ManagementFactory").getMethod("getThreadMXBean").invoke(null)
        val api = Class.forName("com.sun.management.ThreadMXBean")
        check(api.getMethod("isThreadAllocatedMemoryEnabled").invoke(bean) == true)
        val readBytes = api.getMethod("getCurrentThreadAllocatedBytes")
        fun used() = (readBytes.invoke(bean) as Long).also { check(it >= 0) }
        fun proof() = checkNotNull(NativeScreenImage.verifiedInlineMetadata("screen", args, output))
        fun full() = checkNotNull(NativeScreenImage.parse("screen", args, output)).metadata
        val expected = full()
        check(proof() == expected)
        fun measure(work: () -> String): Long {
            val before = used()
            check(work() == expected)
            return used() - before
        }
        val prior = LongArray(3)
        val bounded = LongArray(3)
        repeat(3) { i ->
            if (i % 2 == 0) prior[i] = measure(::full)
            bounded[i] = measure(::proof)
            if (i % 2 != 0) prior[i] = measure(::full)
        }
        val old = prior.sorted()[1]
        val now = bounded.sorted()[1]
        check(now > 0 && now < old)
        println("INLINE_ALLOC full=$old bounded=$now")
    }

    @Test fun largeInlineAndAssetReceiptsKeepExactlyTheSameMetadataAndReadAuthority() {
        val bytes = largePng()
        val inline = receipt(bytes)
        val clean = JSONObject(inline).apply { remove("data_base64") }.toString()
        var reads = 0
        val direct = checkNotNull(NativeScreenImage.parse("screen", args, inline) { reads++; bytes })
        assertEquals(0, reads)
        assertArrayEquals(bytes, direct.bytes)
        assertEquals(clean, direct.metadata)
        assertEquals(clean, NativeScreenImage.metadata("screen", args, inline))
        val both = JSONObject(inline).put("image_asset", JSONObject())
        assertNull(NativeScreenImage.parse("screen", args, both.toString()) { reads++; bytes })
        assertEquals(0, reads)
        both.remove("data_base64")
        val asset = both.toString()
        val loaded = checkNotNull(NativeScreenImage.parse("screen", args, asset) { raw ->
            reads++
            if (raw == asset) bytes else null
        })
        assertEquals(1, reads)
        assertEquals(clean, loaded.metadata)
        assertArrayEquals(bytes, loaded.bytes)
        assertNull(NativeScreenImage.parse("screen", args, both.put("width", 5).toString()) { bytes })
        assertNull(NativeScreenImage.parse("screen", args, both.put("width", 0).toString()) { reads++; bytes })
        assertEquals(1, reads)
    }

    @Test fun nativeHistoryProofIsSharedByCodecArchiveAndCheckpointAcrossTextDeltas() {
        val output = receipt(largePng())
        protocols.forEach { protocol ->
            val original = history(output)
            val wire = rows(protocol, listOf(original))
            val items = (0 until wire.length()).map { wire.getJSONObject(it).toString() }
            val reuse = app.daiyu.android.storage.ScreenHistoryReceiptReuse()
            val writer = app.daiyu.android.storage.CheckpointJsonWriter()
            var last: RunCheckpoint? = null
            var encoded: ByteArray? = null
            repeat(4) { n ->
                val blocks = original.blocks + MessageBlock.Text("body", "append-$n")
                val segment = MessageHistorySegment(original.id, original.role, blocks, items)
                val owner = original.copy(status = RunStatus.RUNNING, blocks = blocks,
                    protocolItems = items, historySegments = listOf(segment))
                MessageHistoryCodec.validate(owner, reuse)
                assertEquals(listOf(segment), MessageHistoryCodec.decode(MessageHistoryCodec.encode(listOf(segment), reuse), reuse))
                last = RunCheckpoint(owner, emptyList(), ExecutionPhase.BOUNDARY, owner = "owner", revision = n + 1L)
                encoded = RunCheckpointCodec.encodeUtf8(last!!, writer, historyReceipts = reuse)
            }
            assertEquals("The real bounded history receipt predicate must execute only once per exact receipt", 1L, reuse.validationCalls)
            assertTrue(reuse.hits >= 12)
            assertEquals(last, RunCheckpointCodec.decode(String(encoded!!, Charsets.UTF_8)))
            assertArrayEquals(RunCheckpointCodec.encodeUtf8(last!!, app.daiyu.android.storage.CheckpointJsonWriter()), encoded)
        }
    }

    @Test fun aChangedNativePngOrProtocolCannotBorrowAnOldSuccessfulProof() {
        val output = receipt(largePng())
        val original = history(output)
        val wire = rows(ProviderProtocol.RESPONSES, listOf(original))
        val items = (0 until wire.length()).map { wire.getJSONObject(it).toString() }
        val reuse = app.daiyu.android.storage.ScreenHistoryReceiptReuse()
        val segment = MessageHistorySegment(original.id, original.role, original.blocks, items)
        MessageHistoryCodec.encode(listOf(segment), reuse)
        val badOutput = JSONObject(output).apply {
            val bytes = getString("data_base64")
            put("data_base64", "A" + bytes.substring(1))
        }.toString()
        val badItems = items.toMutableList().apply {
            this[lastIndex] = JSONObject(last()).put("output", badOutput).toString()
        }
        val badTool = (original.blocks.single() as MessageBlock.Tool).copy(result = badOutput)
        listOf(segment.copy(blocks = listOf(badTool), protocolItems = badItems),
            segment.copy(protocolItems = listOf(items.first(), items.first(), items.last())),
            segment.copy(protocolItems = items.reversed()),
            segment.copy(blocks = listOf((original.blocks.single() as MessageBlock.Tool).copy(
                invocation = (original.blocks.single() as MessageBlock.Tool).invocation.copy(arguments = "{}")))))
            .forEach { bad -> assertThrows(IllegalArgumentException::class.java) { MessageHistoryCodec.encode(listOf(bad), reuse) } }
        assertEquals(5L, reuse.validationCalls)
        assertEquals(1, reuse.retainedEntries)
    }

    @Test fun largeScreenshotIsProjectedOnceWithoutDuplicatingBase64InText() {
        val output = receipt(largePng())
        assertTrue(JSONObject(output).getString("data_base64").length >= 1_800_000)
        protocols.forEach { protocol ->
            val source = rows(protocol, listOf(history(output)))
            val projected = ScreenToolImageInput.project(body(protocol, source), source, settings(protocol), true, emptyList()) { false }
            assertEquals(1, imageCount(projected))
            assertFalse(projected.toString().contains("data_base64"))
            assertTrue(source.toString().contains("data_base64"))
        }
    }

    @Test fun nativeChatLargePngUsesOnlyTheBoundedNativeReceiptAllowance() {
        val large = largePng()
        assertNotNull(NativeScreenImage.parse("screen", args, receipt(large)))
        assertTrue(receipt(large).length > 1_000_000)
        live(ProviderProtocol.CHAT_COMPLETIONS, receipt(large))
    }
    @Test fun largeNativeProtocolSegmentsSurviveHistoryArchiveCheckpointAndRecovery() {
        val output = receipt(largePng())
        protocols.forEach { protocol ->
            val original = history(output)
            val wire = rows(protocol, listOf(original))
            val items = (0 until wire.length()).map { wire.getJSONObject(it).toString() }
            assertTrue(items.any { it.length > 1_000_000 })
            val segment = MessageHistorySegment(original.id, original.role, original.blocks, items)
            assertEquals(listOf(segment), MessageHistoryCodec.decode(MessageHistoryCodec.encode(listOf(segment))))
            val owner = original.copy(protocolItems = items, historySegments = listOf(segment))
            assertEquals(listOf(owner), ArchiveCodec.decode(ArchiveCodec.encode(listOf(owner))))
            val checkpoint = RunCheckpoint(owner.copy(status = RunStatus.RUNNING), emptyList(), ExecutionPhase.BOUNDARY,
                owner = "owner", revision = 1)
            assertEquals(checkpoint, RunCheckpointCodec.decode(RunCheckpointCodec.encode(checkpoint)))
            val recovered = ProcessRecovery.interrupt(checkpoint)
            assertFalse(recovered.messageReconciled)
            val reconciled = recovered.copy(messageReconciled = true)
            assertEquals(reconciled, RunCheckpointCodec.decode(RunCheckpointCodec.encode(reconciled)))
            assertEquals(items, rows(protocol, listOf(owner)).let { array ->
                (0 until array.length()).map { array.getJSONObject(it).toString() }
            })
        }
    }

    @Test fun largeHistoryResultBorrowsOnlyExactScreenTextAndFallsBackForEveryOtherShape() {
        val output = "a".repeat(1_000_001) + "\"\\/tail"
        val original = history(output, id = "call_1-a")
        val blocks = original.blocks
        for (chat in listOf(false, true)) {
            val key = if (chat) "content" else "output"
            val obj = if (chat) JSONObject().put("role", "tool").put("tool_call_id", "call_1-a")
                else JSONObject().put("type", "function_call_output").put("call_id", "call_1-a")
            fun parse(text: String) = ScreenToolImageInput.historyResultObject(text, blocks)
            val canonical = obj.put(key, output).toString()
            assertSame(output, parse(canonical).getString(key))
            for (changed in listOf(output.dropLast(1), output + "x", output.dropLast(1) + "X",
                output + "\n", output + "中文🙂", "b" + output.drop(1))) {
                val wire = obj.put(key, changed).toString()
                assertEquals(changed, parse(wire).getString(key))
            }
            val alt = canonical.replace("tail", "ta\\u0069l")
            assertEquals(output, parse(alt).getString(key))
            val extra = obj.put(key, output).put("extra", 123).toString()
            assertEquals(123, parse(extra).getInt("extra"))
            val other = canonical.replace("call_1-a", "call_1-b")
            assertEquals("call_1-b", parse(other).getString(if (chat) "tool_call_id" else "call_id"))
            for (bad in listOf(canonical + "x", canonical.dropLast(1), canonical.replace("tail", "\\x"),
                canonical.replace("tail", "\"injected"), canonical.replace("tail", "\n"))) {
                assertTrue(runCatching { parse(bad) }.isFailure)
            }
        }
    }

    @Test fun largeHistoryAllowanceRejectsBusinessOrOrphanConflictingAndDuplicateReceipts() {
        val output = receipt(largePng())
        val original = history(output)
        val wire = rows(ProviderProtocol.RESPONSES, listOf(original))
        val call = wire.getJSONObject(0).toString()
        val result = wire.getJSONObject(1).toString()
        fun rejects(items: List<String>, blocks: List<MessageBlock> = original.blocks) {
            assertFalse(ScreenToolImageInput.boundedHistoryReceipt(items, blocks, items.lastIndex))
            val segment = MessageHistorySegment(original.id, original.role, blocks, items)
            assertThrows(IllegalArgumentException::class.java) { MessageHistoryCodec.encode(listOf(segment)) }
        }
        rejects(listOf(result))
        rejects(listOf(call, call, result))
        rejects(listOf(call, result, result))
        val suffix = listOf(call, result, call)
        assertFalse(ScreenToolImageInput.boundedHistoryReceipt(suffix, original.blocks, 1))
        val messageRows = rows(ProviderProtocol.MESSAGES, listOf(original))
        val messageResult = messageRows.getJSONObject(1).getJSONArray("content")
        val good = messageResult.getJSONObject(0)
        messageRows.getJSONObject(1).put("content", JSONArray()
            .put(JSONObject(good.toString()).put("is_error", true).put("content", "failed")).put(good))
        val duplicateError = (0 until messageRows.length()).map { messageRows.getJSONObject(it).toString() }
        rejects(duplicateError)
        rejects(listOf(JSONObject(call).put("name", "business").toString(), result))
        rejects(listOf(call, result), listOf((original.blocks.single() as MessageBlock.Tool).copy(result = "different")))
        rejects(listOf(call, JSONObject(result).put("call_id", "other").toString()))
        rejects(listOf("x".repeat(1_000_001)), emptyList())
        val inflated = history(JSONObject(output).put("unrelated", "x".repeat(1_000_001)).toString())
        val inflatedRows = rows(ProviderProtocol.RESPONSES, listOf(inflated))
        rejects((0 until inflatedRows.length()).map { inflatedRows.getJSONObject(it).toString() }, inflated.blocks)
        val invalid = history(JSONObject(output).put("width", 99).toString())
        val invalidRows = rows(ProviderProtocol.RESPONSES, listOf(invalid))
        rejects((0 until invalidRows.length()).map { invalidRows.getJSONObject(it).toString() }, invalid.blocks)
        val segment = MessageHistorySegment(original.id, original.role, emptyList(), listOf("x".repeat(1_000_000)))
        assertEquals(listOf(segment), MessageHistoryCodec.decode(MessageHistoryCodec.encode(listOf(segment))))
    }

    private fun actionEvents(): String {
        val action = JSONObject().put("type", "function_call").put("id", "fc_action").put("call_id", "action")
            .put("name", "screen_action").put("arguments", "{}")
        return "data: ${JSONObject().put("type", "response.output_item.done").put("item", action)}\n\n" +
            "data: ${JSONObject().put("type", "response.completed").put("response", JSONObject().put("status", "completed")
                .put("output", JSONArray().put(action)).put("usage", JSONObject().put("input_tokens", 9734).put("output_tokens", 139)))}\n\n"
    }

    private fun runnerStorage(failProtocolCommit: Boolean) {
        val context = RuntimeEnvironment.getApplication()
        context.deleteDatabase("conversations.db")
        val database = ConversationDatabase(context)
        var runtime: SQLiteRuntimeStore? = null
        try {
            val store = SQLiteRuntimeStore.acquire(database).also { runtime = it; it.recoverPending() }
            val conversation = database.create("default").id
            val user = Message(MessageId("user"), conversation, RunId("run"), "user",
                listOf(MessageBlock.Text("question", "synthetic screen task")), RunStatus.COMPLETED)
            val assistant = user.copy(id = MessageId("assistant"), role = "assistant", blocks = emptyList(), status = RunStatus.RUNNING)
            database.send(user, assistant)
            val output = receipt(largePng())
            val capacity = ProductionRunContext(CompressionPolicy(true, 272000, reserveTokens = 4096),
                assistant, null, automatic = false)
            var posts = 0; var actions = 0
            val port = ResponsesModel(settings(ProviderProtocol.RESPONSES), {
                Connection(when (posts++) {
                    0 -> events(ProviderProtocol.RESPONSES, true)
                    1 -> actionEvents()
                    else -> events(ProviderProtocol.RESPONSES, false)
                })
            }, true)
            val recording = object : AtomicRuntimeStore by store {
                override fun commitCheckpoint(checkpoint: RunCheckpoint) {
                    if (failProtocolCommit && checkpoint.message.protocolItems.any { it.length > 1_000_000 })
                        throw IllegalStateException("injected protocol commit failure")
                    store.commitCheckpoint(checkpoint)
                }
            }
            val runner = ChatRunner(port, database, BatteryTool { call ->
                when (call.name) {
                    "screen" -> output
                    "screen_action" -> {
                        val committed = SQLiteRuntimeStore.readCheckpointSnapshot(database.readableDatabase, assistant.id.value)!!
                        assertEquals(ExecutionPhase.TOOL_EXECUTING, committed.phase)
                        assertFalse(committed.requestUnconfirmed)
                        assertTrue(committed.message.historySegments.any { it.protocolItems.any { raw -> raw.length > 1_000_000 } })
                        assertEquals(output, (committed.message.blocks.first() as MessageBlock.Tool).result)
                        assertEquals(ToolDisposition.IN_FLIGHT, committed.tools.single { it.invocation.id == call.id }.disposition)
                        actions++; "synthetic action confirmed"
                    }
                    else -> error("unexpected tool")
                }
            }, RunnerOptions(runtimeStore = recording, contextRuntime = capacity)) {}
            if (failProtocolCommit) {
                assertThrows(Exception::class.java) { runner.startSlice(assistant, listOf(user)) }
                val kept = SQLiteRuntimeStore.readCheckpointSnapshot(database.readableDatabase, assistant.id.value)!!
                assertEquals(ExecutionPhase.STREAMING, kept.phase); assertTrue(kept.requestUnconfirmed)
                assertEquals(ToolDisposition.READY, kept.tools.single { it.invocation.name == "screen_action" }.disposition)
                assertTrue(kept.message.protocolItems.all { it.length <= 1_000_000 })
                assertEquals(139L, kept.usage.last().snapshot.outputTokens)
                assertEquals(0, actions); assertEquals(2, posts)
            } else {
                val completed = runner.startSlice(assistant, listOf(user)) as RunSlice.Completed
                assertEquals(RunStatus.COMPLETED, completed.message.status)
                assertEquals(1, actions); assertEquals(3, posts)
                assertEquals(completed.message, database.messages(conversation).last().second)
                val saved = SQLiteRuntimeStore.readCheckpointSnapshot(database.readableDatabase, assistant.id.value)!!
                assertEquals(saved, store.readCommittedCheckpoint(saved))
                assertNull(saved.context!!.capacity)
                assertEquals(output, (saved.message.blocks.first() as MessageBlock.Tool).result)
                assertTrue(saved.message.historySegments.any { it.protocolItems.any { raw -> raw.length > 1_000_000 } })
                val backup = database.exportConversationBackup(conversation)
                store.close(); runtime = null; database.close()
                context.deleteDatabase("conversations.db")
                ConversationDatabase(context).use { restored ->
                    assertEquals(1 to 2, restored.importBackup(backup))
                    assertEquals(completed.message, restored.messages(conversation).last().second)
                }
            }
        } finally {
            runtime?.close(); database.close(); context.deleteDatabase("conversations.db")
        }
    }

    @Test fun responsesLargeScreenshotCommitsBeforeTheNextSyntheticActionAndRoundTripsBackup() = runnerStorage(false)
    @Test fun failedTailProtocolCommitPreservesReadyAndUsageWithoutExecutingOrReposting() = runnerStorage(true)

    private fun modelWithImages(protocol: ProviderProtocol,
        context: app.daiyu.android.model.sessiongateway.SessionGatewayContext,
        connect: (URL) -> HttpsURLConnection): ModelPort = when (protocol) {
        ProviderProtocol.RESPONSES -> ResponsesModel(settings(protocol), connect, true, sessionContext = context)
        ProviderProtocol.MESSAGES -> MessagesModel(settings(protocol), 4096, connect, true, sessionContext = context)
        else -> NativeCompletionModel(settings(protocol), connect, sessionContext = context, imageInputSupported = true)
    }

    @Test fun compactReceiptsUseThePrivateReaderInAllThreeProductionModels() {
        val root = java.nio.file.Files.createTempDirectory("screen-assets").toFile()
        try {
            val store = app.daiyu.android.media.ScreenToolImageStore(root)
            val bytes = png()
            val output = store.receipt("c", "r", "call", app.daiyu.android.gui.GuiScreenshot("capture", 4, 3, bytes,
                observationBound = false, visualPackage = "sample.app"), receipt(bytes))
            protocols.forEach { protocol ->
                var reads = 0
                val context = app.daiyu.android.model.sessiongateway.SessionGatewayContext(ConversationId("c")) { call, value ->
                    reads++; store.read("c", call, value, "r")
                }
                val calls = mutableListOf<Connection>()
                val session = modelWithImages(protocol, context) {
                    Connection(events(protocol, calls.isEmpty())).also(calls::add)
                }.open(emptyList(), listOf(definition))
                session.next(emptyList()) {}
                val delivered = mutableListOf<ModelEvent>()
                session.next(listOf(ToolOutput(ToolCallId("call"), output)), delivered::add)
                assertEquals(1, reads)
                val wire = JSONObject(calls.last().sent.toString("UTF-8"))
                assertEquals(1, imageCount(wire)); assertFalse(wire.toString().contains("image_asset"))
                val persisted = delivered.filterIsInstance<ModelEvent.ProtocolOutput>().last().items.joinToString()
                assertTrue(persisted.contains("image_asset")); assertFalse(persisted.contains("data_base64"))
                assertFalse(persisted.contains(Base64.getEncoder().encodeToString(bytes)))
                session.cancel()
                val historical = modelWithImages(protocol, context) { Connection(events(protocol, false)) }
                    .open(listOf(history(output)), listOf(definition))
                historical.next(emptyList()) {}; assertEquals(1, reads); historical.cancel()
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun historicalPixelsAreRemovedOnceFromEveryNewRunCopyWithoutEditingTheOriginal() {
        val output = receipt(largePng())
        protocols.forEach { protocol ->
            val original = history(output)
            val wire = rows(protocol, listOf(original))
            val items = (0 until wire.length()).map { wire.getJSONObject(it).toString() }
            val segment = MessageHistorySegment(original.id, original.role, original.blocks, items)
            val source = original.copy(protocolItems = items, historySegments = listOf(segment))
            val projected = app.daiyu.android.media.ScreenHistoryProjection.messages(listOf(source)).single()
            assertTrue((source.blocks.single() as MessageBlock.Tool).result!!.contains("data_base64"))
            assertFalse(projected.toString().contains("data_base64"))
            assertTrue(projected.toString().contains("consumed_screen"))
            MessageHistoryCodec.validate(projected)
            assertEquals(listOf(projected), app.daiyu.android.media.ScreenHistoryProjection.messages(listOf(projected)))
            val current = Message(MessageId("new"), ConversationId("c"), RunId("new-run"), "assistant", emptyList(), RunStatus.RUNNING)
            val checkpoint = RunCheckpoint(current, listOf(projected), ExecutionPhase.STREAMING, owner = "owner", revision = 1)
            val encoded = RunCheckpointCodec.encodeUtf8(checkpoint, app.daiyu.android.storage.CheckpointJsonWriter())
            assertTrue(encoded.size < 8192); assertFalse(String(encoded, Charsets.UTF_8).contains("data_base64"))
            assertEquals(checkpoint, RunCheckpointCodec.decode(String(encoded, Charsets.UTF_8)))
        }
    }

    @Test fun historyProjectionCannotRepairInvalidProtocolJson() {
        val output = receipt()
        val source = history(output)
        val protocol = rows(ProviderProtocol.MESSAGES, listOf(source))
        val items = (0 until protocol.length()).map { protocol.getJSONObject(it).toString().replace("\"role\"", "'role'") }
        assertThrows(org.json.JSONException::class.java) {
            app.daiyu.android.media.ScreenHistoryProjection.messages(listOf(source.copy(protocolItems = items)))
        }
    }

    @Test fun pendingFileImageReachesAllThreeRealProviderRequestsAsActualPixels() {
        val root = java.nio.file.Files.createTempDirectory("file-image-input").toFile()
        try {
            val store = app.daiyu.android.media.ScreenToolImageStore(root)
            val bytes = png()
            val arguments = """{"path":"/tmp/daiyu-video-fixture/frame.png"}"""
            val output = store.fileReceipt("c", "r", "call", bytes)
            val fileTool = ToolDefinition("read_image", "fixture", """{"type":"object","properties":{"path":{"type":"string"}}}""", false)
            protocols.forEach { protocol ->
                var reads = 0
                val context = app.daiyu.android.model.sessiongateway.SessionGatewayContext(ConversationId("c")) { call, value ->
                    reads++; store.read("c", call, value, "r")
                }
                val connections = mutableListOf<Connection>()
                val session = modelWithImages(protocol, context) {
                    Connection(events(protocol, connections.isEmpty(), "read_image", arguments)).also(connections::add)
                }.open(emptyList(), listOf(fileTool))
                session.next(emptyList()) {}
                val delivered = mutableListOf<ModelEvent>()
                session.next(listOf(ToolOutput(ToolCallId("call"), output)), delivered::add)
                assertEquals(1, reads)
                val wire = JSONObject(connections.last().sent.toString("UTF-8"))
                assertEquals(1, imageCount(wire))
                assertTrue(wire.toString().contains(Base64.getEncoder().encodeToString(bytes)))
                assertFalse(wire.toString().contains("image_asset"))
                val persisted = delivered.filterIsInstance<ModelEvent.ProtocolOutput>().last().items.joinToString()
                assertTrue(persisted.contains("image_asset"))
                assertFalse(persisted.contains(Base64.getEncoder().encodeToString(bytes)))
                session.cancel()
                val old = modelWithImages(protocol, context) { Connection(events(protocol, false)) }
                    .open(listOf(history(output, "read_image", arguments)), listOf(fileTool))
                old.next(emptyList()) {}
                assertEquals(1, reads)
                old.cancel()
            }
            store.finishRun("c", "r")
        } finally { root.deleteRecursively() }
    }

    @Test fun nativeVideoAndFileImageContinuationKeepBothPayloadsReasoningAndFreshPostPermits() {
        val root = java.nio.file.Files.createTempDirectory("native-video-file-frame").toFile()
        try {
            val config = ModelSettings(app.daiyu.android.model.videos.OpenRouterVideoCapability.ENDPOINT,
                "fixture/exact-model", "synthetic-key", false,
                requestOptions = ProviderRequestOptions("""{"reasoning":{"effort":"high","summary":"auto"}}"""))
            val videoStore = app.daiyu.android.media.video.VideoAssetStore(java.io.File(root, "videos"),
                app.daiyu.android.media.video.VideoAttachmentLimits(),
                app.daiyu.android.media.video.VideoInspector { _, _, _ ->
                    app.daiyu.android.media.video.VideoMetadata("video/mp4", 1000, 32, 24)
                })
            val original = byteArrayOf(5, 4, 3, 2, 1)
            val videoOwner = app.daiyu.android.media.video.MessageVideoOwner("c", "u")
            val ref = videoStore.prepare(videoOwner, videoStore.import(
                app.daiyu.android.media.video.VideoAttachmentOwner("c", "d"), original.inputStream()))
            val user = Message(MessageId("u"), ConversationId("c"), RunId("r"), "user",
                listOf(MessageBlock.Text("t", "Describe the video")), RunStatus.COMPLETED)
            val capability = app.daiyu.android.model.videos.OpenRouterVideoCapability.grant(
                config.model, config.requestEndpoint(), true, true)
            val plan = app.daiyu.android.model.videos.FrozenMessageVideoPlan.freeze(listOf(user), ProviderSnapshot.capture(config),
                capability, listOf(app.daiyu.android.model.videos.MessageVideoInput(videoOwner, listOf(ref))), videoStore,
                { app.daiyu.android.media.video.MessageVideoOwner(it.conversationId.value, it.id.value) })
            val frames = app.daiyu.android.media.ScreenToolImageStore(java.io.File(root, "frames"))
            val bytes = png()
            val receipt = frames.fileReceipt("c", "r", "call", bytes)
            val arguments = """{"path":"/tmp/daiyu-video-fixture/frame.png"}"""
            val connections = mutableListOf<Connection>()
            var consumed = 0
            val approvals = app.daiyu.android.model.videos.VideoPostApprovalProvider { request ->
                val spent = java.util.concurrent.atomic.AtomicBoolean(false)
                request.bindPermitConsumption { check(spent.compareAndSet(false, true)); consumed++ }
            }
            val context = app.daiyu.android.model.sessiongateway.SessionGatewayContext(ConversationId("c")) { call, output ->
                frames.read("c", call, output, "r")
            }
            val session = ResponsesModel(config, {
                Connection(events(ProviderProtocol.RESPONSES, connections.isEmpty(), "read_image", arguments)).also(connections::add)
            }, true, videoInputCapability = capability, videoPostApprovalProvider = approvals, sessionContext = context)
                .open(listOf(user), listOf(ToolDefinition("read_image", "fixture", """{"type":"object","properties":{"path":{"type":"string"}}}""", false)), plan)
            session.next(emptyList()) {}
            val delivered = mutableListOf<ModelEvent>()
            session.next(listOf(ToolOutput(ToolCallId("call"), receipt)), delivered::add)
            assertEquals(2, connections.size)
            assertEquals(2, consumed)
            connections.forEachIndexed { index, connection ->
                val wire = JSONObject(connection.sent.toString("UTF-8"))
                assertEquals("high", wire.getJSONObject("reasoning").getString("effort"))
                assertEquals("data:video/mp4;base64," + Base64.getEncoder().encodeToString(original),
                    wire.getJSONArray("input").getJSONObject(0).getJSONArray("content").getJSONObject(1).getString("video_url"))
                assertEquals(index, imageCount(wire))
            }
            assertTrue(connections.last().sent.toString("UTF-8").contains(Base64.getEncoder().encodeToString(bytes)))
            val persisted = delivered.filterIsInstance<ModelEvent.ProtocolOutput>().last().items.joinToString()
            assertTrue(persisted.contains("image_asset"))
            assertFalse(persisted.contains(Base64.getEncoder().encodeToString(bytes)))
            session.cancel()
        } finally { root.deleteRecursively() }
    }

    @Test fun fileDiagnosticsSeparateDeliveryFromOmittedFramesAndNeverLogPrivateFields() {
        val root = java.nio.file.Files.createTempDirectory("file-projection").toFile()
        val previous = RuntimeDiagnostics.enabled
        RuntimeDiagnostics.install(java.io.File(RuntimeEnvironment.getApplication().cacheDir, "file-projection-trace"))
        RuntimeDiagnostics.clear()
        RuntimeDiagnostics.enabled = true
        try {
            val store = ScreenToolImageStore(root)
            val bytes = png()
            val output = store.fileReceipt("private-conversation", "private-run", "private-call", bytes)
            val args = """{"path":"/tmp/private-frame.png"}"""
            val frame = history(output, "read_image", args, "private-call")
            val protocol = ProviderProtocol.RESPONSES
            val source = rows(protocol, listOf(frame))
            var reads = 0
            fun project(request: JSONObject = body(protocol, source), pending: Set<String> = setOf("private-call"),
                        run: String = "private-run") = ScreenToolImageInput.prepare(request, source,
                settings(protocol), true, emptyList(), { false }, { id, receipt ->
                    reads++; store.read("private-conversation", id, receipt, run)
                }, pending)
            val current = project()
            assertEquals(1, imageCount(current.request))
            current.bodySent(); current.response(200)
            val old = project(pending = emptySet())
            assertTrue(old.request.toString().contains("consumed_read_image"))
            val tail = body(protocol, JSONArray(source.toString()))
            tail.getJSONArray("input").put(JSONObject().put("role", "user").put("content", "later"))
            val unmatched = body(protocol, JSONArray(source.toString()))
            unmatched.getJSONArray("input").getJSONObject(source.length() - 1).put("output", "changed")
            for (omitted in listOf(old, project(tail), project(unmatched))) {
                assertEquals(0, imageCount(omitted.request))
                omitted.bodySent(); omitted.response(400)
            }
            assertEquals(1, reads)
            assertThrows(IllegalStateException::class.java) { project(run = "wrong-run") }
            val rejected = project()
            rejected.bodySent(); rejected.response(413)
            assertEquals(3, reads)
            val events = RuntimeDiagnostics.export()
            val file = (0 until events.length()).map { events.getJSONObject(it) }
                .filter { it.getString("code").startsWith("FILE_IMAGE_") }
            val sent = listOf("SELECTED", "ASSETS_READ", "PROJECTED", "BODY_SENT")
            assertEquals(sent + listOf("HTTP_OK", "NOT_PENDING", "NON_RESULT_TAIL", "UNMATCHED",
                "SELECTED", "ASSET_FAILED") + sent + "HTTP_REJECTED",
                file.map { it.getString("code").removePrefix("FILE_IMAGE_") })
            assertEquals(1, file.take(5).map { it.getLong("span") }.distinct().size)
            assertEquals(413, file.last().getInt("revision_or_count"))
            val log = file.joinToString()
            assertFalse(log.contains("private-"))
            assertFalse(log.contains(JSONObject(output).getJSONObject("image_asset").getString("id")))
            assertFalse(log.contains(Base64.getEncoder().encodeToString(bytes)))
        } finally {
            RuntimeDiagnostics.clear(); RuntimeDiagnostics.enabled = previous
            root.deleteRecursively()
        }
    }

    @Test fun pendingFileImageBatchKeepsEveryFrameButUnknownAndNonPendingCallsGetNoPixels() {
        val root = java.nio.file.Files.createTempDirectory("file-image-batch").toFile()
        try {
            val store = app.daiyu.android.media.ScreenToolImageStore(root)
            val arguments = """{"path":"/tmp/daiyu-video-fixture/frame.png"}"""
            val first = store.fileReceipt("c", "r", "frame1", png())
            val second = store.fileReceipt("c", "r", "frame2", png())
            protocols.forEach { protocol ->
                val frames = listOf("frame1" to first, "frame2" to second)
                val source = when (protocol) {
                    ProviderProtocol.RESPONSES -> JSONArray().apply {
                        frames.forEach { (id, _) -> put(JSONObject().put("type", "function_call")
                            .put("call_id", id).put("name", "read_image").put("arguments", arguments)) }
                        frames.forEach { (id, output) -> put(JSONObject().put("type", "function_call_output")
                            .put("call_id", id).put("output", output)) }
                    }
                    ProviderProtocol.MESSAGES -> JSONArray().put(JSONObject().put("role", "assistant")
                        .put("content", JSONArray().apply { frames.forEach { (id, _) ->
                            put(JSONObject().put("type", "tool_use").put("id", id).put("name", "read_image")
                                .put("input", JSONObject(arguments)))
                        } })).put(JSONObject().put("role", "user").put("content", JSONArray().apply {
                            frames.forEach { (id, output) -> put(JSONObject().put("type", "tool_result")
                                .put("tool_use_id", id).put("content", output)) }
                        }))
                    else -> JSONArray().put(JSONObject().put("role", "assistant").put("tool_calls", JSONArray().apply {
                        frames.forEach { (id, _) -> put(JSONObject().put("id", id).put("type", "function")
                            .put("function", JSONObject().put("name", "read_image").put("arguments", arguments))) }
                    })).apply { frames.forEach { (id, output) ->
                        put(JSONObject().put("role", "tool").put("tool_call_id", id).put("content", output))
                    } }
                }
                var reads = 0
                val reader: (String, String) -> ByteArray? = { call, value -> reads++; store.read("c", call, value, "r") }
                val pending = setOf("frame1", "frame2")
                val result = ScreenToolImageInput.prepare(body(protocol, source), source, settings(protocol), true,
                    emptyList(), { false }, reader, pending)
                assertEquals(2, reads)
                assertEquals(2, imageCount(result.request))
                assertFalse(result.request.toString().contains("image_asset"))
                for (notPending in listOf<Set<String>?>(null, emptySet())) {
                    val old = ScreenToolImageInput.prepare(body(protocol, source), source, settings(protocol), true,
                        emptyList(), { false }, reader, notPending)
                    assertEquals(0, imageCount(old.request))
                }
                val foreign = ScreenToolImageInput.prepare(body(protocol, source), JSONArray(), settings(protocol), true,
                    emptyList(), { false }, reader, pending)
                assertEquals(0, imageCount(foreign.request))
                assertEquals(2, reads)
                val historyBytes = List(12) { 2 * 1024 * 1024 }
                val withHistory = ScreenToolImageInput.prepare(body(protocol, source), source, settings(protocol), true,
                    historyBytes, { false }, reader, pending)
                assertEquals(2, imageCount(withHistory.request))
                assertEquals(4, reads)
                assertThrows(ImageAttachmentException::class.java) {
                    ScreenToolImageInput.prepare(body(protocol, source), source, settings(protocol), true,
                        listOf(Int.MAX_VALUE), { false }, reader, pending)
                }
                assertEquals(4, reads)
            }
            store.finishRun("c", "r")
        } finally { root.deleteRecursively() }
    }

}
