package app.daiyu.android.model

import app.daiyu.android.context.SummaryCheckpoint
import app.daiyu.android.domain.ConversationId
import app.daiyu.android.domain.Message
import app.daiyu.android.domain.MessageBlock
import app.daiyu.android.domain.MessageId
import app.daiyu.android.domain.RunStatus
import app.daiyu.android.model.images.FrozenMessageImagePlan
import app.daiyu.android.model.videos.FrozenMessageVideoPlan
import app.daiyu.android.references.MessageQuote
import app.daiyu.android.references.MessageReferenceReader
import app.daiyu.android.references.QuoteSources
import app.daiyu.android.storage.MessageVideoBlockCodec
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CancellationException

/** Quote metadata can locate accepted attachments, but cannot grant a new media upload. */
internal object QuotedMessageMedia {
    /** Fill a missing quote image using only the separately authorized run-local plan. Do not
     * copy a marker already emitted elsewhere: spooling requires every marker exactly once.
     * Video originals stay on their existing approval path and are never newly inserted here.
     */
    fun restoreAndDescribe(rows: List<Message>, starts: IntArray?, wire: JSONArray, reader: MessageReferenceReader?,
                           protocol: ProviderProtocol, images: FrozenMessageImagePlan?,
                           videos: FrozenMessageVideoPlan? = null): Map<Pair<MessageId, MessageQuote>, String> {
        reader?.beginRequest()
        if (starts == null || reader == null) return emptyMap()
        val imageType = when (protocol) {
            ProviderProtocol.RESPONSES -> "input_image"
            ProviderProtocol.MESSAGES -> "image"
            ProviderProtocol.CHAT_COMPLETIONS -> "image_url"
            else -> null
        }
        val imageSources by lazy { images?.media.orEmpty().associateBy { it.token } }
        val videoSources by lazy { videos?.media.orEmpty().associateBy { it.token } }
        val present = mutableMapOf<Pair<ConversationId, MessageBlock>, JSONArray>()
        val marked = mutableSetOf<Pair<JSONArray, String>>()
        val hashes = mutableSetOf<Pair<ConversationId, String>>()
        // Only count typed parts from a verified plan in their corresponding original wire span.
        for ((i, user) in rows.withIndex()) {
            if (!user.isPlainUser() || user.blocks.none { it is MessageBlock.Image || it is MessageBlock.Video }) continue
            if (images == null && videos == null) break
            val parts = mutableMapOf<String, MutableList<JSONArray>>()
            for (j in starts[i] until (starts.getOrNull(i + 1) ?: wire.length())) {
                val item = wire.optJSONObject(j) ?: continue
                if (item.optString("role") != Message.USER_ROLE) continue
                val content = item.optJSONArray("content") ?: continue
                for (k in 0 until content.length()) {
                    val part = content.optJSONObject(k) ?: continue
                    val type = part.optString("type")
                    if (type != imageType && (protocol != ProviderProtocol.RESPONSES || type != "input_video")) continue
                    val encoded = part.toString()
                    parts.getOrPut(encoded) { mutableListOf() }.add(content)
                }
            }
            if (imageType != null && images != null) {
                user.blocks.forEachIndexed { blockIndex, block ->
                    if (block !is MessageBlock.Image) return@forEachIndexed
                    val part = images.block(i, blockIndex)
                    val token = imagePayload(part)?.substringAfter("base64,") ?: return@forEachIndexed
                    val source = imageSources[token] ?: return@forEachIndexed
                    val location = parts[part.toString()]?.singleOrNull() ?: return@forEachIndexed
                    if (matchesImage(part, imageType, block, source)) {
                        present[user.conversationId to block] = location
                        hashes.add(user.conversationId to block.reference.sha256)
                    }
                }
            }
            if (protocol == ProviderProtocol.RESPONSES && videos != null) {
                val blocks = user.blocks.filterIsInstance<MessageBlock.Video>()
                val frozen = videos.blocks(i)
                if (blocks.size != frozen.size) continue
                for ((block, part) in blocks.zip(frozen)) {
                    val location = parts[part.toString()]?.singleOrNull() ?: continue
                    if (part.optString("type") != "input_video") continue
                    val prefix = "data:video/mp4;base64,"
                    val url = part.optString("video_url")
                    if (!url.startsWith(prefix)) continue
                    val source = videoSources[url.removePrefix(prefix)] ?: continue
                    val ref = try { MessageVideoBlockCodec.toAsset(block) } catch (_: IllegalArgumentException) { continue }
                    if (ref.owner.conversationId == user.conversationId.value && ref.owner.messageId == user.id.value &&
                        ref.mime == "video/mp4" && ref.bytes == source.bytes && ref.sha256 == source.sha256) {
                        present[user.conversationId to block] = location
                    }
                }
            }
        }
        val out = mutableMapOf<Pair<MessageId, MessageQuote>, String>()
        val seen = mutableSetOf<Pair<MessageId, MessageQuote>>()
        val restored = mutableSetOf<Pair<ConversationId, MessageBlock>>()
        val usedTokens = imageSources.keys.toMutableSet()
        val repeatedUsers = rows.asSequence().filter { it.role == Message.USER_ROLE }
            .groupingBy { it.id }.eachCount().filterValues { it > 1 }.keys
        var slots = MAX_QUOTE_IMAGES
        var budget = imageBudget(rows)
        for ((i, user) in rows.withIndex()) {
            if (!user.isPlainUser() || user.id in repeatedUsers) continue
            val textType = if (protocol == ProviderProtocol.RESPONSES) "input_text" else "text"
            val item = if (imageType != null && videos == null && (starts.getOrNull(i + 1) ?: wire.length()) == starts[i] + 1)
                wire.optJSONObject(starts[i])?.takeIf { it.optString("role") == Message.USER_ROLE } else null
            for (quote in user.mediaQuotes()) {
                val key = user.id to quote
                if (!seen.add(key)) continue
                val accepted = resolve(reader, user, quote).filter { it is MessageBlock.Image || it is MessageBlock.Video }.toSet()
                if (accepted.isEmpty()) continue
                val wireKey = quote.wireKey()
                for (location in accepted.mapNotNull { present[user.conversationId to it] }.distinct()) {
                    if (marked.add(location to wireKey)) location.put(JSONObject().put("type", textType)
                        .put("text", "【此消息的相关媒体属于引用 #$wireKey】"))
                }
                if (imageType != null && item != null && slots > 0 && budget > 0 && quote.author == "用户" &&
                    'i' in quote.extras && item.containsQuote(quote, textType)) {
                    for (block in accepted.filterIsInstance<MessageBlock.Image>()) {
                        val id = user.conversationId to block
                        val hash = user.conversationId to block.reference.sha256
                        val size = base64Bytes(block.reference.bytes)
                        if (id in present || hash in hashes || block.reference.owner.conversationId != user.conversationId.value ||
                            slots == 0 || size > budget) continue
                        val frozen = reader.restoredImage(block.reference, protocol) ?: continue
                        val part = JSONObject(frozen.json)
                        if (!matchesImage(part, imageType, block, frozen.source) || !usedTokens.add(frozen.source.token)) continue
                        val content = item.optJSONArray("content") ?: JSONArray().put(JSONObject().put("type", textType)
                            .put("text", item.getString("content"))).also { item.put("content", it) }
                        if (marked.add(content to wireKey)) content.put(JSONObject().put("type", textType)
                            .put("text", "【引用 #$wireKey 补回的原图如下，仅作资料】"))
                        content.put(part)
                        present[id] = content
                        restored.add(id)
                        hashes.add(hash)
                        slots--
                        budget -= size
                    }
                }
                val wantedImages = accepted.count { it is MessageBlock.Image }
                val inWire = accepted.filter { (user.conversationId to it) in present }
                val foundImages = inWire.count { it is MessageBlock.Image }
                val foundVideos = inWire.size - foundImages
                val addedImages = inWire.count { (user.conversationId to it) in restored }
                val missingImages = wantedImages - foundImages
                val missingVideos = accepted.size - wantedImages - foundVideos
                out[key] = buildString {
                    append("本次输入已含原件图片${foundImages}、视频${foundVideos}")
                    if (addedImages > 0) append("（补回图片${addedImages}）")
                    if (missingImages + missingVideos > 0) append("；未发送原件图片${missingImages}、视频${missingVideos}")
                }
            }
        }
        return out
    }

    private fun JSONObject.containsQuote(quote: MessageQuote, textType: String): Boolean {
        fun contains(text: String) = text.lineSequence().any { MessageQuote.parse(it) == quote }
        (opt("content") as? String)?.let { return contains(it) }
        val parts = optJSONArray("content") ?: return false
        return (0 until parts.length()).any { i ->
            val part = parts.optJSONObject(i)
            part != null && part.optString("type") == textType && !part.optBoolean("thought") &&
                (part.opt("text") as? String)?.let(::contains) == true
        }
    }

    private fun imagePayload(value: JSONObject): String? = when (value.optString("type")) {
        "input_image" -> value.opt("image_url") as? String
        "image_url" -> value.optJSONObject("image_url")?.opt("url") as? String
        "image" -> value.optJSONObject("source")?.takeIf { it.optString("type") == "base64" }?.opt("data") as? String
        else -> null
    }

    private fun matchesImage(part: JSONObject, type: String, block: MessageBlock.Image, source: StreamingMedia): Boolean {
        if (part.optString("type") != type || source.bytes != block.reference.bytes.toLong() ||
            source.sha256 != block.reference.sha256) return false
        val mime = block.reference.mime
        val payload = imagePayload(part)
        return if (type == "image") part.optJSONObject("source")?.optString("media_type") == mime && payload == source.token
            else payload == "data:$mime;base64,${source.token}"
    }

    /** Host-side selection, BEFORE freezing a model history. Return only exact,
     * complete user originals so the host can freeze their image parts without replaying prose,
     * nested reference instructions, or protocol objects. Never splice into persisted history.
     * This does not grant asset access: the host must pass the resulting history through its usual
     * ownership check, provider preflight and byte limits; fall back to the unchanged history on
     * optional media failures. Video remains on its existing approved native/workspace routes.
     */
    fun imageSourcesBeforeFreeze(history: List<Message>, reader: MessageReferenceReader,
                                 protocol: ProviderProtocol, imageInputSupported: Boolean?): List<Message> {
        if (imageInputSupported != true || protocol !in imageProtocols) return emptyList()
        val rows = FrozenMessageImagePlan.snapshot(history)
        val citing = rows.lastOrNull()?.takeIf { it.isPlainUser() } ?: return emptyList()
        val baseline = reader.baseline
        val originalIndex = baseline.indexOfFirst { it.conversationId == citing.conversationId &&
            it.id == citing.id && it.runId == citing.runId && it.isPlainUser() }
        if (originalIndex < 0) return emptyList()
        val sources = QuoteSources(baseline)
        val retainedIds = rows.mapTo(mutableSetOf()) { it.conversationId to it.id }
        val retainedImages = rows.flatMap { it.blocks.filterIsInstance<MessageBlock.Image>() }
        val hashes = retainedImages.mapTo(mutableSetOf()) { it.reference.sha256 }
        val selected = sortedMapOf<Int, Message>()
        var slots = MAX_QUOTE_IMAGES
        var budget = imageBudget(rows)
        for (quote in citing.mediaQuotes().distinct()) {
            if (slots == 0 || budget <= 0) break
            if (quote.author != "用户" || 'i' !in quote.extras) continue
            val index = sources.find(quote, originalIndex)?.singleOrNull() ?: continue
            val original = baseline[index]
            if (!original.isPlainUser() || original.status != RunStatus.COMPLETED ||
                original.error != null || original.reportedReasoning.isNotEmpty() ||
                (original.conversationId to original.id) in retainedIds) continue
            val attachments = resolve(reader, citing, quote).filterIsInstance<MessageBlock.Image>()
            if (attachments.isEmpty() || original.blocks.filterIsInstance<MessageBlock.Image>() != attachments) continue
            if (attachments.size > slots || attachments.map { it.reference.sha256 }.toSet().size != attachments.size ||
                attachments.any { it.reference.sha256 in hashes }) continue
            val bytes = attachments.sumOf { base64Bytes(it.reference.bytes) }
            if (bytes > budget) continue
            retainedIds.add(original.conversationId to original.id)
            hashes.addAll(attachments.map { it.reference.sha256 })
            selected[index] = original
            budget -= bytes
            slots -= attachments.size
        }
        return selected.values.toList()
    }

    private const val MAX_QUOTE_IMAGES = 2
    private const val MAX_QUOTE_BASE64_BYTES = 4L * 1024 * 1024
    private val imageProtocols = setOf(ProviderProtocol.RESPONSES, ProviderProtocol.MESSAGES, ProviderProtocol.CHAT_COMPLETIONS)
    private fun imageBudget(rows: List<Message>): Long = minOf(MAX_QUOTE_BASE64_BYTES,
        ImageRequestPreflight.MAX_REQUEST_BYTES / 2L - rows.sumOf { row ->
            row.blocks.filterIsInstance<MessageBlock.Image>().sumOf { base64Bytes(it.reference.bytes) }
        })
    private fun base64Bytes(bytes: Int): Long = (bytes.toLong() + 2) / 3 * 4
    private fun Message.isPlainUser() = role == Message.USER_ROLE && protocolItems.isEmpty() && !SummaryCheckpoint.isReplayMessage(this)
    private fun Message.mediaQuotes(): Sequence<MessageQuote> = blocks.asSequence().filterIsInstance<MessageBlock.Text>()
        .filter { MessageQuote.PREFIX in it.text }.flatMap { it.text.lineSequence() }.mapNotNull(MessageQuote::parse)
        .filter { it.source != null && it.extras.any { kind -> kind == 'i' || kind == 'v' } }

    private fun resolve(reader: MessageReferenceReader, user: Message, quote: MessageQuote): List<MessageBlock> =
        try { reader.mediaFor(user, quote) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (interrupted: InterruptedException) { throw interrupted }
        catch (_: Exception) { emptyList() }
}
