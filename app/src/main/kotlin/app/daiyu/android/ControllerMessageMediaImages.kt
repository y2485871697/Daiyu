package app.daiyu.android

import android.graphics.Bitmap
import app.daiyu.android.media.AndroidMessageImagePreviews
import app.daiyu.android.media.MessageImageOwner
import app.daiyu.android.media.MessageImageReference
import app.daiyu.android.media.MessageImageResolver

/** 查看器使用的图片读取与解码。 */
internal fun decodeMessageMediaDisplay(resolver: MessageImageResolver, owner: MessageImageOwner,
    reference: MessageImageReference, edge: Int): Bitmap = AndroidMessageImagePreviews(resolver).decodeDisplay(owner, reference, edge)
