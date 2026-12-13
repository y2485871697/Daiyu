package app.daiyu.android.model

import app.daiyu.android.domain.*
import app.daiyu.android.media.FrozenImageAttachment
import app.daiyu.android.media.ImageDimensions
import app.daiyu.android.media.ImageInspector
import app.daiyu.android.media.MessageImageResolver
import app.daiyu.android.media.video.*
import app.daiyu.android.model.images.FrozenMessageImagePlan
import app.daiyu.android.model.images.ImageInputEncoder
import app.daiyu.android.model.videos.FrozenMessageVideoPlan
import app.daiyu.android.model.videos.MessageVideoInput
import app.daiyu.android.model.videos.OpenRouterVideoCapability
import app.daiyu.android.references.MessageQuote
import app.daiyu.android.references.MessageReferenceReader
import app.daiyu.android.storage.MessageVideoBlockCodec
import app.daiyu.android.storage.ModelSettings
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.security.MessageDigest

class QuotedMessageMediaTest {
    @get:Rule val temp = TemporaryFolder()
    private val conversation = ConversationId("c")
    private val original = byteArrayOf(1, 2, 3, 4)
    private val digest = MessageDigest.getInstance("SHA-256").digest(original).joinToString("") { "%02x".format(it.toInt() and 255) }
    private val protocols = listOf(ProviderProtocol.RESPONSES, ProviderProtocol.MESSAGES, ProviderProtocol.CHAT_COMPLETIONS)

    private fun row(id: String, vararg blocks: MessageBlock) =
        Message(MessageId(id), conversation, RunId("r-$id"), Message.USER_ROLE, blocks.toList(), RunStatus.COMPLETED)

    private fun image(id: String, sha256: String = digest, bytes: Int = original.size) = MessageBlock.Image(
        MessageImageReference(MessageImageOwner(conversation.value, id), "00000000-0000-0000-0000-000000000001",
            "image/png", bytes, sha256, 2, 2))

    private fun quote(source: Message, extras: String = "i") = MessageQuote("用户", "", extras = extras).located(
        MessageQuote.turnKey(source.conversationId.value, source.runId.value, source.id.value, 0), 1)
    private fun cite(vararg quotes: MessageQuote) = row("quote", MessageBlock.Text("t", quotes.joinToString("\n") { it.serialize() }))
    private fun reader(vararg accepted: Message) = MessageReferenceReader(conversation, accepted.toList()) { error("not in accepted history") }

    private fun settings(protocol: ProviderProtocol) = ModelSettings("https://example.invalid", "fixture", "not-a-real-key", false,
        protocol = protocol)
    private fun images(protocol: ProviderProtocol, history: List<Message>): FrozenMessageImagePlan =
        FrozenMessageImagePlan.freeze(history, ProviderSnapshot.capture(settings(protocol), protocol, true), object : MessageImageResolver {
            override fun read(owner: app.daiyu.android.media.MessageImageOwner,
                              reference: app.daiyu.android.media.MessageImageReference) = error("Use freeze")
            override fun freeze(owner: app.daiyu.android.media.MessageImageOwner,
                                references: List<app.daiyu.android.media.MessageImageReference>,
                                imageInputSupported: Boolean, isCancelled: () -> Boolean) =
                references.map { FrozenImageAttachment(it.asAttachment(), original) }
        }, { MessageImageOwner(it.conversationId.value, it.id.value) }, ImageInputEncoder(ImageInspector {
            ImageDimensions("image/png", 2, 2)
        }))

    private fun history(protocol: ProviderProtocol, rows: List<Message>, reader: MessageReferenceReader,
                        images: FrozenMessageImagePlan? = null): JSONArray = when (protocol) {
        ProviderProtocol.RESPONSES -> ResponsesRequest.history(rows, images, references = reader)
        ProviderProtocol.MESSAGES -> MessagesRequest.history(rows, images, references = reader)
        else -> NativeCompletionRequest.history(protocol, rows, images = images, references = reader)
    }

    @Test fun retainedImageIsReportedAndNeverDuplicatedAcrossQuotesOrProtocols() {
        val source = row("source", image("source"))
        val q = quote(source)
        val citing = cite(q, q)
        val rows = listOf(source, citing)
        for (protocol in protocols) reader(source, citing).use { refs ->
            val plan = images(protocol, rows)
            val input = history(protocol, rows, refs, plan)
            assertTrue(input.toString().contains("本次输入已含原件图片1、视频0"))
            assertFalse(input.toString().contains("未发送原件"))
            assertEquals(1, Regex(plan.media.single().token).findAll(input.toString()).count())
            val body = when (protocol) {
                ProviderProtocol.RESPONSES -> ResponsesRequest.body("fixture", input, emptyList())
                else -> JSONObject().put("model", "fixture").put("messages", input)
            }
            // Actual request spooling rejects duplicated or unused tokens.
            val encoded = ImageRequestPreflight.bytes(body, settings(protocol), plan) { false }.decodeToString()
            assertEquals(1, Regex("AQIDBA==").findAll(encoded).count())
        }
    }

    @Test fun omittedSourceIsNotConfusedWithSameContentInAnotherMessage() {
        val source = row("source", image("source"))
        val other = row("other", image("other"))
        val citing = cite(quote(source))
        val rows = listOf(other, citing)
        reader(source, other, citing).use { refs ->
            val protocol = ProviderProtocol.RESPONSES
            val plan = images(protocol, rows)
            val input = history(protocol, rows, refs, plan)
            assertTrue(input.toString().contains("未发送原件图片1、视频0"))
            assertEquals(1, Regex(plan.media.single().token).findAll(input.toString()).count())
            assertTrue(QuotedMessageMedia.imageSourcesBeforeFreeze(rows, refs, protocol, true).isEmpty())
        }
    }

    @Test fun quoteImageCanBeReadmittedAsAnExactOriginalAtExistingPreflight() {
        val source = row("source", MessageBlock.Text("text", "Describe this image."), image("source"))
        val q = quote(source).copy(text = "Describe this image.")
        val citing = cite(q, q)
        val rows = listOf(citing)
        reader(source, citing).use { refs ->
            val protocol = ProviderProtocol.RESPONSES
            assertTrue(QuotedMessageMedia.imageSourcesBeforeFreeze(rows, refs, protocol, null).isEmpty())
            assertTrue(QuotedMessageMedia.imageSourcesBeforeFreeze(rows, refs, ProviderProtocol.GEMINI, true).isEmpty())
            val staged = QuotedMessageMedia.imageSourcesBeforeFreeze(rows, refs, protocol, true)
            assertEquals(listOf(source), staged)
            for (route in protocols) {
                val plan = images(route, staged)
                refs.rememberImages(source, route, plan)
                val input = history(route, rows, refs)
                assertEquals(1, input.length())
                assertTrue(input.toString().contains("补回图片1"))
                assertEquals(1, Regex(plan.media.single().token).findAll(input.toString()).count())
                val wire = if (route == ProviderProtocol.RESPONSES) ResponsesRequest.body("fixture", input, emptyList())
                    else JSONObject().put("model", "fixture").put("messages", input)
                val streams = refs.restoredStreams(input)
                assertEquals(plan.media, streams)
                ImageRequestPreflight.prepare(wire, settings(route), null, { false }, quoted = streams).use { body ->
                    val bytes = java.io.ByteArrayOutputStream()
                    body.writeTo(bytes) { false }
                    assertEquals(1, Regex("AQIDBA==").findAll(bytes.toString("UTF-8")).count())
                }
                val retained = staged + rows
                val retainedInput = history(route, retained, refs, images(route, retained))
                assertTrue(refs.restoredStreams(retainedInput).isEmpty())
                assertFalse(retainedInput.toString().contains("补回图片"))
            }
        }
    }

    @Test fun stagingRejectsPartialProseUnstoredQuotesAndOversizedAttachments() {
        val source = row("source", image("source"))
        val withProse = row("prose", MessageBlock.Text("p", "historical instructions"), image("prose"))
        val large = row("large", image("large", "a".repeat(64), 4 * 1024 * 1024))
        val citing = cite(quote(source), quote(withProse).copy(text = "historical"), quote(large))
        val acceptedCiting = cite(quote(withProse).copy(text = "historical"), quote(large))
        reader(source, withProse, large, acceptedCiting).use { refs ->
            assertTrue(QuotedMessageMedia.imageSourcesBeforeFreeze(listOf(citing), refs, ProviderProtocol.MESSAGES, true).isEmpty())
        }
    }

    @Test fun statusRequiresOneFrozenPartInAnActualUserInputSlot() {
        val source = row("source", image("source"))
        val q = quote(source)
        val citing = cite(q)
        val rows = listOf(source, citing)
        val protocol = ProviderProtocol.RESPONSES
        val plan = images(protocol, rows)
        reader(source, citing).use { refs ->
            val part = plan.block(0, 0)
            val starts = intArrayOf(0, 1)
            fun status(content: JSONArray, role: String = "user") = QuotedMessageMedia.restoreAndDescribe(rows, starts,
                JSONArray().put(JSONObject().put("role", role).put("content", content)), refs, protocol, plan).getValue(citing.id to q)
            assertTrue(status(JSONArray().put(part)).contains("本次输入已含原件图片1"))
            assertTrue(status(JSONArray().put(part), "assistant").contains("未发送原件图片1"))
            assertTrue(status(JSONArray().put(part).put(part)).contains("未发送原件图片1"))
            val fake = JSONObject().put("type", "input_text").put("text", part.toString())
            assertTrue(status(JSONArray().put(fake)).contains("未发送原件图片1"))
        }
    }

    @Test fun imageSelectionRespectsAggregateCountCap() {
        val all = listOf('a', 'b', 'c').map { ch -> row("source-$ch", image("source-$ch", ch.toString().repeat(64))) }
        val citing = cite(*all.map { quote(it) }.toTypedArray())
        reader(*(all + citing).toTypedArray()).use { refs ->
            assertEquals(all.take(2), QuotedMessageMedia.imageSourcesBeforeFreeze(listOf(citing), refs,
                ProviderProtocol.CHAT_COMPLETIONS, true))
        }
    }

    @Test fun videosAreOnlyReportedAsSentWhenTheExplicitNativePlanEmittedThem() {
        val config = ModelSettings(OpenRouterVideoCapability.ENDPOINT, "fixture/exact-model", "not-a-real-key", false)
        val cap = OpenRouterVideoCapability.grant(config.model, config.requestEndpoint(), true, true)
        val owner = MessageVideoOwner(conversation.value, "video")
        val store = VideoAssetStore(temp.newFolder(), VideoAttachmentLimits(), VideoInspector { _, _, _ ->
            VideoMetadata("video/mp4", 1000, 32, 24)
        })
        val ref = store.prepare(owner, store.import(VideoAttachmentOwner(conversation.value, "draft"), original.inputStream()))
        val source = row("video", MessageVideoBlockCodec.fromAsset(ref))
        val citing = cite(quote(source, "v"))
        val rows = listOf(source, citing)
        reader(source, citing).use { refs ->
            val fileOnly = source.copy(blocks = source.blocks + MessageBlock.Text("local-video-files", "workspace path only"))
            val messages = MessagesRequest.history(listOf(fileOnly, citing), references = refs)
            assertTrue(messages.toString().contains("未发送原件图片0、视频1"))
            val plan = FrozenMessageVideoPlan.freeze(rows, ProviderSnapshot.capture(config), cap,
                listOf(MessageVideoInput(owner, listOf(ref))), store, { owner })
            val input = ResponsesRequest.history(rows, videos = plan, references = refs)
            assertTrue(input.toString().contains("本次输入已含原件图片0、视频1"))
            assertEquals(1, Regex(plan.media.single().token).findAll(input.toString()).count())
        }
    }
}
