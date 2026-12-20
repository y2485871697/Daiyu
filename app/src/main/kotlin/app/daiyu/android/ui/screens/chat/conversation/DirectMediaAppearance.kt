package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import app.daiyu.android.media.DirectMediaReceipts
import app.daiyu.android.ui.app.LocalAppearanceDark

/** Only a settled user bubble supplies a logical message key. Never inherit a model capability. */
internal val LocalDirectMediaMessageKey = compositionLocalOf<String?> { null }

internal data class DirectMediaAppearance(val confirmed: Boolean, val progress: Float)
private val ordinaryMedia = DirectMediaAppearance(false, 0f)
private val historicalMedia = DirectMediaAppearance(true, 1f)

@Composable
internal fun fileAppearance(reference: ComposerReferences.Reference): DirectMediaAppearance {
    if (reference.kind != "文件" || reference.details == null) return ordinaryMedia
    val owner = LocalDirectMediaMessageKey.current ?: return ordinaryMedia
    return receiptAppearance(remember(owner, reference.serialized) {
        DirectMediaReceipts.fileKey(owner, reference.serialized)
    })
}

@Composable
internal fun videoAppearance(video: MessageVideoUi): DirectMediaAppearance {
    val owner = LocalDirectMediaMessageKey.current ?: return ordinaryMedia
    val expected = video.expectedOwner
    if (expected != video.reference.owner) return ordinaryMedia
    return receiptAppearance(remember(owner, expected, video.reference.id) {
        DirectMediaReceipts.videoKey(owner, expected.conversationId, expected.messageId, video.reference.id)
    })
}

@Composable
private fun receiptAppearance(receipt: String): DirectMediaAppearance = key(receipt) {
    val context = LocalContext.current.applicationContext
    val mounted = remember { DirectMediaReceipts.revision }
    val stamp by produceState(initialValue = DirectMediaReceipts.cached(receipt)) {
        if (value == null) value = DirectMediaReceipts.await(context, receipt)
    }
    val version = stamp
    when {
        version == null -> ordinaryMedia
        version <= mounted -> historicalMedia
        else -> {
            val progress = remember { Animatable(0f) }
            LaunchedEffect(progress) { progress.animateTo(1f, tween(350, easing = LinearEasing)) }
            DirectMediaAppearance(true, progress.value)
        }
    }
}

@Composable
internal fun Modifier.mediaAttachmentBackground(
    appearance: DirectMediaAppearance, ordinary: Color = Color.Transparent, shape: Shape = RectangleShape,
): Modifier {
    if (!appearance.confirmed) return if (ordinary == Color.Transparent) this else background(ordinary, shape)
    val tint = chatChromeColors().accent.copy(alpha = if (LocalAppearanceDark.current) .26f else .20f)
    val start = if (ordinary == Color.Transparent) tint.copy(alpha = 0f) else ordinary
    return background(lerp(start, tint, appearance.progress), shape)
        .semantics(mergeDescendants = true) { stateDescription = "已直传给模型" }
}
