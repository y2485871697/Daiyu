package app.daiyu.android

import app.daiyu.android.domain.Message
import app.daiyu.android.domain.MessageBlock
import app.daiyu.android.media.ImageAttachment
import app.daiyu.android.media.ImageAttachmentOwner
import app.daiyu.android.media.MessageImageOwner
import app.daiyu.android.media.MessageImageReference
import app.daiyu.android.media.MessageImageResolver
import app.daiyu.android.media.video.MessageVideoOwner
import app.daiyu.android.media.video.VideoAttachment
import app.daiyu.android.media.video.VideoAttachmentOwner
import app.daiyu.android.storage.videoAssets

/** Keep the serialized references, including quote details. Only the UI projects them into chips. */
internal fun Message.queuedSource(): String = blocks.filterIsInstance<MessageBlock.Text>()
    .filterNot { it.itemId == "queued-video-attachments" }.joinToString("\n") { it.text }

/** Originals stay queue-owned until the draft journals and text have all been saved. */
internal class QueuedDraft(val entry: SupplementQueueStore.Entry, private val controller: ChatController,
    private val resolver: () -> MessageImageResolver) {
    val text = entry.message.queuedSource()
    val images = mutableListOf<ImageAttachment>()
    val videos = mutableListOf<VideoAttachment>()

    fun copyOriginals(imageOwner: ImageAttachmentOwner, videoOwner: VideoAttachmentOwner, cancelled: () -> Boolean) {
        val message = entry.message
        val conversation = message.conversationId.value
        val id = message.id.value
        require(imageOwner.conversationId == conversation && videoOwner.conversationId == conversation)
        for (block in message.blocks.filterIsInstance<MessageBlock.Image>()) {
            val ref = block.reference
            require(ref.owner.conversationId == conversation && ref.owner.messageId == id)
            val owner = MessageImageOwner(conversation, id)
            val asset = MessageImageReference(owner, ref.id, ref.mime, ref.bytes, ref.sha256, ref.width, ref.height)
            val bytes = resolver().read(owner, asset)
            images += controller.imageAttachments.store.import(imageOwner, bytes.inputStream(), cancelled)
            check(images.last().sha256 == ref.sha256)
        }
        for (ref in message.blocks.videoAssets()) {
            require(ref.owner == MessageVideoOwner(conversation, id))
            val store = controller.videoAttachments.store
            videos += store.import(videoOwner, store.openOriginal(ref.owner, ref, cancelled), cancelled)
            check(videos.last().sha256 == ref.sha256)
        }
        check(text.isNotEmpty() || images.isNotEmpty() || videos.isNotEmpty())
    }

    fun discardCopies() {
        images.forEach { runCatching { controller.imageAttachments.store.remove(it.owner, it) } }
        videos.forEach { runCatching { controller.videoAttachments.store.remove(it.owner, it) } }
    }
}
