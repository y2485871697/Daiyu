package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.daiyu.android.R

// Drafts and IME changes are not sends. A pending text/media bubble is already content,
// even before persistence assigns the first message ID. Never greet over a restoring page.
internal fun ChatScreenState.showChatWelcome(): Boolean = historyReady && turns.isEmpty() &&
    indexedPrefixSize == 0 && indexedHistory?.index?.rows.isNullOrEmpty() && timeline.isEmpty() &&
    submissionPreview == null && acceptedMediaPreviews.isEmpty() && localSendFailure == null &&
    compressionActivity == null && compressionActivities.isEmpty() && progressText == null &&
    composer.phase == ComposerPhase.IDLE

@Composable
internal fun EmptyChatWelcome(visible: Boolean, topInset: Dp, bottomInset: Dp) {
    var exiting by remember { mutableStateOf(false) }
    if (!visible && !exiting) return
    val exit = remember { Animatable(0f) }
    LaunchedEffect(visible) {
        if (visible) {
            exiting = true
            exit.snapTo(0f)
        } else {
            exit.animateTo(1f, tween(340, easing = androidx.compose.animation.core.LinearEasing))
            exiting = false
        }
    }
    val colors = conversationColors()
    BoxWithConstraints(Modifier.fillMaxSize().padding(top = topInset, bottom = bottomInset),
        contentAlignment = Alignment.Center) {
        if (maxHeight < 124.dp) return@BoxWithConstraints
        Column(Modifier.testTag("chat-welcome"), horizontalAlignment = Alignment.CenterHorizontally) {
            Image(painterResource(R.drawable.ic_daiyu_cat_mark), contentDescription = null,
                colorFilter = ColorFilter.tint(if (colors.dark) colors.accent else Color(0xff816695)),
                modifier = Modifier.size(81.dp, 72.dp).graphicsLayer {
                    val t = FastOutSlowInEasing.transform(((exit.value - .12f) / .88f).coerceIn(0f, 1f))
                    val bounce = 4f * t * (1f - t)
                    scaleX = 1f + .085f * bounce - .25f * t
                    scaleY = scaleX
                    translationY = -28.dp.toPx() * t
                    rotationZ = -5f * bounce
                    alpha = 1f - t * t
                })
            Spacer(Modifier.height(13.dp))
            Text("你好，我是代鱼", color = colors.text, fontSize = 23.sp, lineHeight = 32.sp,
                fontWeight = FontWeight.SemiBold, modifier = Modifier.graphicsLayer {
                    val t = FastOutSlowInEasing.transform((exit.value / .64f).coerceIn(0f, 1f))
                    alpha = 1f - t
                    translationY = -12.dp.toPx() * t
                    scaleX = 1f - .045f * t
                    scaleY = scaleX
                })
        }
    }
}
