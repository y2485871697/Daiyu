package app.daiyu.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import app.daiyu.android.ui.media.ChatMediaPreviewItem
import app.daiyu.android.ui.screens.chat.conversation.ChatTurnUi
import app.daiyu.android.ui.screens.chat.conversation.TurnSnapshotKey
import app.daiyu.android.ui.screens.chat.conversation.StreamingTurns
import app.daiyu.android.ui.screens.chat.conversation.MessageContentUi
import app.daiyu.android.ui.screens.chat.conversation.messageImagePreviewKey
import app.daiyu.android.ui.screens.chat.conversation.messageVideoPreviewKey
import java.io.Closeable
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream

/** Route-scoped original streams. Closing the route revokes existing reads as well as new opens. */
internal class MessageMediaOriginals : Closeable {
    private val gate = Any()
    private var open = true
    private val streams = mutableSetOf<InputStream>()
    fun isOpen(): Boolean = synchronized(gate) { open }
    fun retain(source: InputStream): InputStream = synchronized(gate) {
        if (!open) {
            source.close()
            throw IOException("Media page left")
        }
        val wrapped = object : FilterInputStream(source) {
            private var released = false
            private fun authorize() { if (!isOpen()) throw IOException("Media page left") }
            override fun read(): Int { authorize(); return super.read() }
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                authorize(); return `in`.read(buffer, offset, length)
            }
            override fun skip(count: Long): Long { authorize(); return super.skip(count) }
            override fun close() {
                synchronized(gate) {
                    if (released) return
                    released = true
                    streams.remove(this)
                }
                super.close()
            }
        }
        streams += wrapped
        wrapped
    }
    override fun close() {
        val closing = synchronized(gate) {
            if (!open) return
            open = false
            streams.toList().also { streams.clear() }
        }
        closing.forEach { try { it.close() } catch (_: IOException) { } }
    }
}

/** Display order, not physical row order or image-only offsets, defines viewer navigation. */
internal fun messageMediaSequence(turns: List<ChatTurnUi>): List<MessageContentUi> = StreamingTurns.media(turns)

// Classify each immutable publication. A full remap may change every text object
// without changing a single candidate. Only the ordered Image/Video values (including
// duplicate entries and expected owners) cross this boundary, never a lease or pixels.
@Composable
internal fun rememberGalleryCandidates(publishedTurns: List<ChatTurnUi>, galleryOpen: Boolean): List<MessageContentUi> {
    val publication = when {
        !galleryOpen -> null
        publishedTurns is StreamingTurns -> publishedTurns.galleryBasis
        else -> TurnSnapshotKey(publishedTurns)
    }
    return remember(publication) {
        if (galleryOpen) messageMediaSequence(publishedTurns) else emptyList()
    }
}

internal fun chatMediaPreviewGallery(turns: List<ChatTurnUi>, lease: PreviewLease?,
    snapshot: ControllerMessageMediaSnapshot?,
    displayLoader: app.daiyu.android.ui.screens.chat.conversation.MessageImageLoader? = null,
    archived: List<ChatTurnUi> = emptyList()): List<ChatMediaPreviewItem> {
    if (lease == null || !lease.isOpen()) return emptyList()
    val current = messageMediaSequence(turns)
    return bindChatMediaGallery(current, lease, snapshot, displayLoader, messageMediaSequence(archived))
}

internal fun bindChatMediaGallery(current: List<MessageContentUi>, lease: PreviewLease?,
    snapshot: ControllerMessageMediaSnapshot?,
    displayLoader: app.daiyu.android.ui.screens.chat.conversation.MessageImageLoader?,
    archived: List<MessageContentUi>): List<ChatMediaPreviewItem> {
    if (lease == null || !lease.isOpen() || current.isEmpty() && archived.isEmpty()) return emptyList()
    val visible = if (archived.isEmpty()) current else archived + current
    return visible.mapNotNull { item ->
        when (item) {
            is MessageContentUi.Image -> {
                val image = item.image
                if (image.expectedOwner != image.reference.owner ||
                    image.expectedOwner.conversationId != lease.conversation) null
                // The visible reference is only a candidate. Both reads recheck the current
                // persisted binding through the route-scoped resolver before opening pixels.
                else ChatMediaPreviewItem(messageImagePreviewKey(image), image.reference.mime,
                    messageMediaDisplayName("image", image.reference.mime),
                    loadImage = { edge -> lease.loadDisplay(image, edge.coerceIn(1, 4096)) },
                    openOriginal = { lease.openImageOriginal(image) })
            }
            is MessageContentUi.Video -> {
                val video = item.video
                val binding = snapshot?.takeIf { it.conversation.value == lease.conversation }?.binding(video)
                if (binding == null || video.expectedOwner != video.reference.owner) null
                else ChatMediaPreviewItem(messageVideoPreviewKey(video), video.reference.mime,
                    messageMediaDisplayName("video", video.reference.mime),
                    loadImage = { edge -> lease.historyLoader.loadVideo(video.expectedOwner, video.reference, edge.coerceIn(1, 1024)) },
                    openOriginal = { lease.openVideoOriginal(binding) },
                    cachedImage = {
                        if (!lease.isOpen()) null else displayLoader?.cachedVideo(video.expectedOwner, video.reference, 4096)
                            ?: lease.historyLoader.cachedVideo(video.expectedOwner, video.reference, 4096)
                    })
            }
            else -> null
        }
    }.distinctBy { it.key }
}

internal fun messageMediaDisplayName(kind: String, mime: String): String = "$kind." + when (mime) {
    "image/jpeg" -> "jpg"
    "image/png" -> "png"
    "image/webp" -> "webp"
    "image/gif" -> "gif"
    "video/mp4" -> "mp4"
    "video/webm" -> "webm"
    "video/quicktime" -> "mov"
    else -> "bin"
}
