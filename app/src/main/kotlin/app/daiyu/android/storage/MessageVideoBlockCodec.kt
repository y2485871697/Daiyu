package app.daiyu.android.storage

import app.daiyu.android.domain.Message
import app.daiyu.android.domain.MessageId
import app.daiyu.android.domain.MessageBlock
import app.daiyu.android.media.video.MessageVideoOwner
import app.daiyu.android.media.video.MessageVideoReference
import app.daiyu.android.media.video.VIDEO_HASH
import app.daiyu.android.media.video.VIDEO_ID
import app.daiyu.android.media.video.VIDEO_MIMES
import app.daiyu.android.model.videos.MessageVideoInput
import java.net.URI
import org.json.JSONObject

internal object MessageVideoBlockCodec {
    fun fromAsset(ref: MessageVideoReference) = MessageBlock.Video(
        URI("daiyu-video", null, "/${ref.owner.conversationId}/${ref.owner.messageId}/${ref.id}", null).toASCIIString(),
        ref.mime, ref.bytes, ref.sha256, ref.durationMs, ref.width, ref.height)

    fun toAsset(block: MessageBlock.Video): MessageVideoReference {
        val uri = URI.create(block.url)
        require(uri.scheme == "daiyu-video" && uri.rawAuthority == null && uri.rawQuery == null && uri.rawFragment == null)
        val parts = uri.path.orEmpty().split('/')
        require(parts.size == 4 && parts.first().isEmpty() && VIDEO_ID.matches(parts[3]))
        require(block.mime in VIDEO_MIMES && block.bytes in 1..(256L * 1024 * 1024) && VIDEO_HASH.matches(block.sha256))
        require(block.durationMs in 1..86_400_000 && block.width > 0 && block.height > 0 &&
            block.width.toLong() * block.height <= 40_000_000)
        return MessageVideoReference(MessageVideoOwner(parts[1], parts[2]), parts[3], block.mime,
            block.bytes, block.sha256, block.durationMs, block.width, block.height)
    }

    fun encodeBlock(block: MessageBlock.Video) = JSONObject().put("type", "video").put("url", block.url)
        .put("mime", block.mime).put("bytes", block.bytes).put("sha256", block.sha256)
        .put("duration_ms", block.durationMs).put("width", block.width).put("height", block.height)

    fun decodeBlock(block: JSONObject): MessageBlock.Video {
        require(block.keys().asSequence().toSet() == setOf("type", "url", "mime", "bytes", "sha256", "duration_ms", "width", "height"))
        fun text(key: String) = block.get(key) as String
        fun integer(key: String): Long {
            val value = block.get(key)
            require(value is Int || value is Long)
            return (value as Number).toLong()
        }
        return MessageBlock.Video(text("url"), text("mime"), integer("bytes"), text("sha256"),
            integer("duration_ms"), Math.toIntExact(integer("width")), Math.toIntExact(integer("height"))).also(::toAsset)
    }
}

internal fun List<MessageBlock>.videoAssets(): List<MessageVideoReference> =
    filterIsInstance<MessageBlock.Video>().map(MessageVideoBlockCodec::toAsset)

internal fun Message.inlineVideoInputs(): List<MessageVideoInput> =
    (listOf(blocks) + historySegments.map { it.blocks }).flatMap { part ->
        part.videoAssets().groupBy { it.owner }.entries
    }.distinctBy { it.key }.map { (owner, references) -> MessageVideoInput(owner, references) }

internal fun Message.withVideoInputs(inputs: List<MessageVideoInput>): Message {
    if (inputs.isEmpty()) return this
    val byMessage = inputs.associate { it.owner.messageId to it.references.map(MessageVideoBlockCodec::fromAsset) }
    fun merge(id: MessageId, blocks: List<MessageBlock>): List<MessageBlock> {
        val videos = byMessage[id.value] ?: return blocks
        if (blocks.filterIsInstance<MessageBlock.Video>() == videos) return blocks
        return blocks.filterNot { it is MessageBlock.Video || it is MessageBlock.Text && it.itemId == "queued-video-attachments" } + videos
    }
    return copy(blocks = merge(id, blocks),
        historySegments = historySegments.map { it.copy(blocks = merge(it.messageId, it.blocks)) })
}

internal fun Message.rebindVideoBlocks(inputs: List<MessageVideoInput>): Message {
    val byMessage = inputs.associateBy { it.owner.messageId }
    fun rebind(id: String, blocks: List<MessageBlock>): List<MessageBlock> {
        val refs = byMessage[id]?.references?.associateBy { it.id } ?: return blocks
        return blocks.map { block -> if (block is MessageBlock.Video) {
            refs[MessageVideoBlockCodec.toAsset(block).id]?.let(MessageVideoBlockCodec::fromAsset) ?: block
        } else block }
    }
    return copy(blocks = rebind(id.value, blocks), historySegments = historySegments.map {
        it.copy(blocks = rebind(it.messageId.value, it.blocks))
    })
}
