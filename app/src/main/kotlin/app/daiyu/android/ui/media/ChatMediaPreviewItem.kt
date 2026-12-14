package app.daiyu.android.ui.media

import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.graphics.ImageBitmap
import java.io.Closeable
import java.io.InputStream

/** Only the authorized owner supplies image decoding and access to original bytes. */
data class ChatMediaPreviewItem(
    val key: String,
    val mimeType: String,
    val displayName: String,
    val loadImage: suspend (Int) -> ImageBitmap?,
    val openOriginal: suspend () -> ChatMediaPreviewOriginal?,
    // Video poster shown while playback prepares; never used for still-image previews.
    val cachedImage: () -> ImageBitmap?,
) {
    constructor(key: String, mimeType: String, displayName: String,
        loadImage: suspend (Int) -> ImageBitmap?, openOriginal: suspend () -> ChatMediaPreviewOriginal?) :
        this(key, mimeType, displayName, loadImage, openOriginal, { null })
}

class ChatMediaPreviewOriginal(
    val stream: InputStream,
    val mimeType: String,
    val displayName: String,
) : Closeable {
    override fun close() = stream.close()
}

// The opener captures route ownership. Only media controls subscribe to its replacement.
internal val LocalOpenChatMediaPreview = compositionLocalOf<(String) -> Unit> { {} }
internal val LocalChatMediaPreviewKeys = compositionLocalOf<Set<String>> { emptySet() }
