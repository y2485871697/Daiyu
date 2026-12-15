package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.ui.graphics.asImageBitmap
import app.daiyu.android.delivery.DeliveryActions
import app.daiyu.android.delivery.NamedFile
import app.daiyu.android.delivery.mime
import app.daiyu.android.delivery.textual
import app.daiyu.android.ui.media.CHAT_MEDIA_PREVIEW_DISPLAY_EDGE
import app.daiyu.android.ui.media.ChatMediaPreviewItem
import app.daiyu.android.ui.media.ChatMediaPreviewSelection
import app.daiyu.android.ui.media.chatMediaPreviewIsVideo
import app.daiyu.android.ui.media.chatMediaPreviewSelection
import app.daiyu.android.ui.media.stagedMediaOriginal
import java.io.File

// Some Android versions return octet-stream for known video containers. Never route
// TypeScript (.ts) to the video player just because the platform recognizes MPEG-TS.
internal val NamedFile.galleryMime: String? get() = when (extension) {
    "jpg", "jpeg" -> "image/jpeg"
    "png", "webp", "bmp", "gif", "heic", "heif", "avif" -> "image/$extension"
    "svg" -> "image/svg+xml"
    "mp4", "m4v" -> "video/mp4"
    "mov" -> "video/quicktime"
    "webm" -> "video/webm"
    "mkv" -> "video/x-matroska"
    "avi" -> "video/x-msvideo"
    "3gp" -> "video/3gpp"
    else -> if (textual) null else mime.takeIf { it.startsWith("image/") }
}

/** A single owner-scoped snapshot. Only the viewer's IO callbacks may obtain verified copies. */
internal fun <T : NamedFile> fileMediaSelection(
    selected: T,
    available: List<T>,
    stage: suspend (T) -> File,
): ChatMediaPreviewSelection? {
    val initial = available.indexOf(selected)
    if (initial < 0) return null
    val items = available.mapIndexedNotNull { index, file ->
        val type = file.galleryMime ?: return@mapIndexedNotNull null
        ChatMediaPreviewItem("file-media:$index", type, file.name,
            loadImage = { edge ->
                // Playback already stages the video. Don't read a second copy for a poster.
                if (chatMediaPreviewIsVideo(type)) null else {
                    val copy = stage(file)
                    try { loadFileImage(copy.absolutePath, edge.coerceIn(1, CHAT_MEDIA_PREVIEW_DISPLAY_EDGE))?.asImageBitmap() }
                    finally { DeliveryActions.discard(copy) }
                }
            },
            openOriginal = { stagedMediaOriginal(stage(file), type, file.name) { DeliveryActions.discard(it) } })
    }
    return chatMediaPreviewSelection(items, "file-media:$initial")
}
