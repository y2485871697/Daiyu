package app.daiyu.android.ui.media

import android.graphics.Bitmap
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import app.daiyu.android.memory.Dmr
import app.daiyu.android.memory.DmrArea
import app.daiyu.android.memory.DmrLease

/** A page can stay composed behind a dialog or beside the active pager item. Count
 * its pixels until replacement/disposal, not just while it has focus. The graphics
 * stack owns bitmap lifetime; a lease is never permission to recycle a bitmap. */
@Composable
internal fun HoldPreviewPixels(image: Bitmap?, borrow: (() -> DmrLease?)? = null) {
    if (image == null) return
    val source = rememberUpdatedState(borrow)
    DisposableEffect(image) {
        val pin = source.value?.invoke() ?: Dmr.track(DmrArea.IMAGE, image.allocationByteCount.toLong(), Dmr.owner())
        onDispose { pin.close() }
    }
}

internal fun ImageBitmap.previewBytes(): Long = try {
    asAndroidBitmap().allocationByteCount.toLong()
} catch (_: UnsupportedOperationException) {
    width.toLong() * height * 4L
}

@Composable
internal fun HoldPreviewPixels(image: ImageBitmap?, borrow: (() -> DmrLease?)? = null) {
    if (image == null) return
    // Do not keep a covered page's old loader solely via an effect closure.
    val source = rememberUpdatedState(borrow)
    DisposableEffect(image) {
        val pin = source.value?.invoke() ?: Dmr.track(DmrArea.IMAGE, image.previewBytes(), Dmr.owner())
        onDispose { pin.close() }
    }
}
