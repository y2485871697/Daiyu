package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.ui.graphics.ImageBitmap
import app.daiyu.android.domain.MessageImageOwner
import app.daiyu.android.domain.MessageImageReference
import kotlinx.coroutines.CancellationException

/**
 * Read-only host capability. Return a bounded decoded thumbnail, or null for unavailable assets.
 * UI never opens a URI/path, fetches a URL, or treats reference metadata as proof of ownership.
 *
 * The host MUST independently authorize the persisted conversation/message, resolve using
 * expectedOwner (not reference.owner alone), and verify manifest, digest and image limits.
 * expectedOwner is a lookup constraint, NOT authorization. Do not return unverified bytes.
 * Implementations must be cancellation-cooperative; work is invoked on Dispatchers.IO.
 */
fun interface MessageImageLoader {
    suspend fun load(expectedOwner: MessageImageOwner, reference: MessageImageReference, maxEdge: Int): ImageBitmap?

    suspend fun loadVideo(expectedOwner: app.daiyu.android.media.video.MessageVideoOwner,
        reference: app.daiyu.android.media.video.MessageVideoReference, maxEdge: Int): ImageBitmap? = null

    fun cachedVideo(expectedOwner: app.daiyu.android.media.video.MessageVideoOwner,
        reference: app.daiyu.android.media.video.MessageVideoReference, maxEdge: Int): ImageBitmap? = null

    // The retained tile may miss the entire unplaced composition. This one-way
    // bit can outlive a covered lease, but cannot keep the host or its cache alive.
    class ThumbnailCover internal constructor() {
        @Volatile var covered = false
            private set
        internal fun markCovered() { covered = true }
    }
    val thumbnailCover: ThumbnailCover? get() = null

    val keepPreparedPreviewOnUnavailable: Boolean get() = false

    // History only: an exact bitmap from a still-current verified cache can serve as the final inline result.
    fun verifiedInlineImage(expectedOwner: MessageImageOwner, reference: MessageImageReference, maxEdge: Int): ImageBitmap? = null

    fun verifiedInlineVideo(expectedOwner: app.daiyu.android.media.video.MessageVideoOwner,
        reference: app.daiyu.android.media.video.MessageVideoReference, maxEdge: Int): ImageBitmap? = null

    /** Non-blocking, page-scoped, already authorized thumbnail; it may be below maxEdge. */
    fun cached(expectedOwner: MessageImageOwner, reference: MessageImageReference, maxEdge: Int): ImageBitmap? = null
}

internal const val CHAT_INLINE_IMAGE_EDGE = 384
internal const val CHAT_INLINE_VIDEO_EDGE = 384

internal sealed interface MessageImageLoadResult {
    data object Loading : MessageImageLoadResult
    data object Unavailable : MessageImageLoadResult
    data class Ready(val bitmap: ImageBitmap) : MessageImageLoadResult
}

internal suspend fun loadMessageImage(
    image: MessageImageUi,
    loader: MessageImageLoader?,
    maxEdge: Int,
): MessageImageLoadResult {
    // Reject self-reported owners that disagree with the actual row/segment before any IO.
    if (loader == null || image.expectedOwner != image.reference.owner || maxEdge <= 0) {
        return MessageImageLoadResult.Unavailable
    }
    return try {
        val bitmap = loader.load(image.expectedOwner, image.reference, maxEdge)
        if (bitmap == null) MessageImageLoadResult.Unavailable else MessageImageLoadResult.Ready(bitmap)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        // Never display exception text: resolver failures may contain local paths/URIs.
        MessageImageLoadResult.Unavailable
    }
}

internal suspend fun loadMessageVideo(video: MessageVideoUi, loader: MessageImageLoader?, maxEdge: Int): MessageImageLoadResult {
    if (loader == null || video.expectedOwner != video.reference.owner || maxEdge <= 0)
        return MessageImageLoadResult.Unavailable
    return try {
        loader.loadVideo(video.expectedOwner, video.reference, maxEdge)?.let(MessageImageLoadResult::Ready)
            ?: MessageImageLoadResult.Unavailable
    } catch (cancelled: CancellationException) { throw cancelled }
    catch (_: Exception) { MessageImageLoadResult.Unavailable }
}
