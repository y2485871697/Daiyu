package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.ui.graphics.ImageBitmap
import app.daiyu.android.ImageChatHost
import app.daiyu.android.memory.Dmr
import app.daiyu.android.memory.DmrArea
import app.daiyu.android.memory.DmrLease
import app.daiyu.android.storage.ChatCacheBudget
import app.daiyu.android.ui.ChatCacheTrims
import app.daiyu.android.ui.ChatTrimTarget
import app.daiyu.android.ui.media.ThumbnailPins
import app.daiyu.android.ui.media.previewBytes

/** One optional, immutable batch for the complete archive and its O(1) views.
 * Once published, only main changes membership. An IO refresh may read the old
 * snapshot; eviction never mutates its maps, original assets or returned pixels. */
internal class ArchiveThumbnails private constructor(
    initial: ImageChatHost.QueuedThumbnails,
    private val lease: DmrLease,
) : ChatTrimTarget {
    @Volatile var current: ImageChatHost.QueuedThumbnails? = initial
        private set
    private var mounted = 0
    private var retiring = false

    @Synchronized fun mount() { mounted++ }
    @Synchronized fun unmount() {
        if (--mounted == 0 && (retiring || Dmr.pressure() != 0)) trimOptional()
    }
    @Synchronized override fun trimOptional() {
        retiring = true
        if (mounted > 0 || current == null) return
        current = null
        ChatCacheTrims.forget(this)
        lease.close()
    }

    /** A fallback only supplies pixels for a key in this publication. All
     * verified hits, real loads and access to originals stay with the source. */
    fun loader(conversation: String, source: MessageImageLoader): MessageImageLoader {
        val pins = source as? ThumbnailPins
        return object : MessageImageLoader by source, ThumbnailPins {
            override val keepPreparedPreviewOnUnavailable: Boolean
                get() = source.keepPreparedPreviewOnUnavailable || (current != null && acceptsArchive(conversation))
            override fun acceptsArchive(owner: String) = owner == conversation && pins?.acceptsArchive(owner) == true

            override fun cached(owner: app.daiyu.android.domain.MessageImageOwner,
                ref: app.daiyu.android.domain.MessageImageReference, maxEdge: Int) =
                source.cached(owner, ref, maxEdge) ?: if (owner != ref.owner || !acceptsArchive(owner.conversationId)) null
                else current?.images?.get(ref)?.takeIf { it.width <= maxEdge && it.height <= maxEdge }

            override fun cachedVideo(owner: app.daiyu.android.media.video.MessageVideoOwner,
                ref: app.daiyu.android.media.video.MessageVideoReference, maxEdge: Int) =
                source.cachedVideo(owner, ref, maxEdge) ?: if (owner != ref.owner || !acceptsArchive(owner.conversationId)) null
                else current?.videos?.get(ref)?.takeIf { it.width <= maxEdge && it.height <= maxEdge }

            override fun borrow(media: Any, image: ImageBitmap): DmrLease? {
                pins?.borrow(media, image)?.let { return it }
                val batch = current ?: return null
                val same = when (media) {
                    is MessageImageUi -> media.expectedOwner == media.reference.owner &&
                        acceptsArchive(media.expectedOwner.conversationId) && batch.images[media.reference] === image
                    is MessageVideoUi -> media.expectedOwner == media.reference.owner &&
                        acceptsArchive(media.expectedOwner.conversationId) && batch.videos[media.reference] === image
                    else -> false
                }
                if (!same) return null
                return synchronized(this@ArchiveThumbnails) {
                    if (current === batch) lease.share() else null
                }
            }
        }
    }

    companion object {
        const val MAX_ENTRIES = 24

        fun retain(batch: ImageChatHost.QueuedThumbnails, checkActive: () -> Unit,
            reserve: (Long) -> DmrLease? = { Dmr.cache(DmrArea.IMAGE, it, Dmr.owner()) }): ArchiveThumbnails? {
            if (batch.images.size.toLong() + batch.videos.size > MAX_ENTRIES) return null
            var bytes = 0L
            fun charge(image: ImageBitmap) {
                checkActive()
                bytes += 128L + image.previewBytes()
            }
            batch.images.values.forEach(::charge)
            batch.videos.values.forEach(::charge)
            if (bytes !in 1L..ChatCacheBudget.THUMBNAIL_BYTES.toLong()) return null
            val lease = reserve(bytes) ?: return null
            try {
                checkActive()
                return ArchiveThumbnails(batch, lease).also { ChatCacheTrims.watch(it) }
            } catch (failure: Throwable) {
                lease.close()
                throw failure
            }
        }
    }
}
