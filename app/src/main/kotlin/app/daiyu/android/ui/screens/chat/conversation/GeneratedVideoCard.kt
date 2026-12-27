package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.daiyu.android.GeneratedReplyVideo
import app.daiyu.android.GeneratedVideoSource
import app.daiyu.android.ReplyVideoLoad
import app.daiyu.android.model.generation.resultWarning
import app.daiyu.android.model.generation.MediaOption
import app.daiyu.android.media.video.VideoMetadata
import app.daiyu.android.ui.media.ChatMediaPreviewDialog
import app.daiyu.android.ui.media.ChatMediaPreviewItem
import app.daiyu.android.ui.media.ChatMediaPreviewVideo
import app.daiyu.android.ui.media.chatMediaPreviewSelection
import app.daiyu.android.ui.navigation.LocalPageContentActive
import app.daiyu.android.ui.navigation.LocalPageInputOwned
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import top.yukonga.miuix.kmp.basic.Text

/** The source never becomes a browser link or a remote MediaPlayer URI. */
@Composable
internal fun GeneratedVideoCard(source: GeneratedVideoSource) = key(source) {
    val context = LocalContext.current
    VideoPlayerCard(generatedReplyOption(video = true)) { show ->
        GeneratedReplyVideo.stage(context.cacheDir, source, show)
    }
}

@Composable
internal fun VideoPlayerCard(option: MediaOption?, caption: String = "播放视频", loading: String = "正在加载视频…",
    stage: suspend (suspend (ChatMediaPreviewItem, VideoMetadata, Int?) -> Unit) -> Unit) {
    val active = LocalPageContentActive.current && LocalPageInputOwned.current && LocalChatPresentationActive.current
    var warning by remember(option) { mutableStateOf<String?>(null) }
    var requested by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<String?>(null) }
    var inlinePlayback by remember { mutableStateOf(true) }
    var fullScreen by remember { mutableStateOf(false) }
    var loaded by remember { mutableStateOf<ChatMediaPreviewItem?>(null) }
    var aspect by remember { mutableFloatStateOf(16f / 9f) }
    LaunchedEffect(requested, active) {
        if (!active) { requested = false; loaded = null; fullScreen = false; return@LaunchedEffect }
        if (!requested) return@LaunchedEffect
        try {
            stage { item, info, rotation ->
                aspect = (info.width.toFloat() / info.height).coerceIn(0.54f, 2.4f)
                warning = option?.resultWarning(info.width, info.height, rotation, info.durationMs)
                loaded = item
                awaitCancellation()
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) {
            failure = (error as? VideoTaskNotice)?.hint ?: (error as? ReplyVideoLoad.Failure)?.hint ?: "视频加载失败"
            loaded = null; requested = false
        }
    }
    val item = loaded
    Box(Modifier.padding(top = 8.dp).widthIn(max = 400.dp).heightIn(max = 420.dp)
        .aspectRatio(aspect).clip(RoundedCornerShape(16.dp)).background(Color(0xff1c1c26))
        .testTag("generated-video-card"), contentAlignment = Alignment.Center) {
        if (item == null || !inlinePlayback) {
            Column(Modifier.fillMaxSize().conversationClickable(enabled = active && (!requested || item != null), onClickLabel = "播放生成的视频") {
                if (item == null) warning = null
                failure = null; inlinePlayback = true; requested = true
            }, verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
                if (!requested || item != null) Icon(Icons.Rounded.PlayArrow, "播放视频", tint = Color.White,
                    modifier = Modifier.size(54.dp).background(Color.White.copy(alpha = 0.18f), CircleShape).padding(9.dp))
                Text(when {
                    requested && item == null -> loading
                    failure != null -> "$failure\n点按重新加载原视频"
                    else -> caption
                }, color = Color.White, fontSize = 14.sp, textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 8.dp))
            }
        } else if (active && !fullScreen) {
            ChatMediaPreviewVideo(item, true, Modifier.fillMaxSize(), onToggleOrientation = { fullScreen = true })
            Text("全屏 / 保存", color = Color.White, fontSize = 12.sp,
                modifier = Modifier.align(Alignment.TopEnd).padding(8.dp).clip(RoundedCornerShape(12.dp))
                    .background(Color.Black.copy(alpha = 0.58f)).conversationClickable { fullScreen = true }
                    .padding(horizontal = 12.dp, vertical = 8.dp))
        } else if (active) {
            val selection = remember(item) { checkNotNull(chatMediaPreviewSelection(listOf(item), item.key)) }
            ChatMediaPreviewDialog(selection) { fullScreen = false; inlinePlayback = false }
        }
    }
    warning?.let { GeneratedResultWarning(it) }
}
