package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.foundation.background
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import app.daiyu.android.model.DirectMediaRoute
import app.daiyu.android.ui.app.LocalAppearanceDark

/** A capability of the current chat model, never a receipt for an earlier send. */
internal val LocalDirectMediaRoute = compositionLocalOf { DirectMediaRoute.NONE }

@Composable
internal fun canDirectFile(reference: ComposerReferences.Reference): Boolean {
    if (reference.kind != "文件") return false
    val route = LocalDirectMediaRoute.current
    return remember(route, reference.serialized) { route.acceptsFile(reference.serialized) }
}

@Composable
internal fun canDirectVideo(mime: String?, bytes: Long?): Boolean =
    mime != null && bytes != null && LocalDirectMediaRoute.current.acceptsVideo(mime, bytes)

@Composable
internal fun Modifier.mediaAttachmentBackground(
    direct: Boolean, ordinary: Color = Color.Unspecified, shape: Shape = RectangleShape,
): Modifier {
    if (!direct) return if (ordinary == Color.Unspecified) this else background(ordinary, shape)
    val tint = chatChromeColors().accent.copy(alpha = if (LocalAppearanceDark.current) .26f else .20f)
    return background(tint, shape).semantics { stateDescription = "当前模型可直传" }
}
