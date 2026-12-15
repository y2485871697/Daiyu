package app.daiyu.android.ui.screens.chat.conversation

import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.daiyu.android.delivery.DeliveryActions
import app.daiyu.android.ui.haptics.material.Slider
import app.daiyu.android.ui.media.ChatMediaPreviewVideoControlsState
import app.daiyu.android.ui.media.ChatMediaPreviewVideoView
import app.daiyu.android.ui.media.chatMediaPreviewVideoFit
import app.daiyu.android.ui.media.chatMediaPreviewVideoTime
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import top.yukonga.miuix.kmp.basic.Text
import java.io.File

/** The shared player consumes only a verified local copy. Opening a file never starts audio. */
@Composable
internal fun FilePlaybackPreview(audio: Boolean, stage: suspend () -> File) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val colors = conversationColors()
    val view = remember(context) { ChatMediaPreviewVideoView(context) }
    var controls by remember { mutableStateOf(ChatMediaPreviewVideoControlsState(playRequested = false)) }
    var size by remember { mutableStateOf(0 to 0) }
    var ready by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    DisposableEffect(view, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) {
                view.pause()
                controls = controls.copy(playRequested = false)
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer); view.stopPlayback() }
    }
    LaunchedEffect(view) {
        withContext(Dispatchers.IO) {
            try {
                val copy = stage()
                try {
                    withContext(Dispatchers.Main) {
                        view.setOnErrorListener { ready = false; failed = true }
                        view.setOnCompletionListener { controls = controls.completed() }
                        view.setOnPlaybackInterruptedListener { controls = controls.copy(playRequested = false) }
                        view.setOnSeekCompleteListener { controls = controls.seekCompleted() }
                        view.setOnPreparedListener {
                            size = it.videoWidth to it.videoHeight
                            controls = controls.prepared(it.duration)
                            ready = true
                        }
                        view.setVideoURI(Uri.fromFile(copy))
                        try { snapshotFlow { failed }.first { it } } finally { view.stopPlayback() }
                    }
                } finally { DeliveryActions.discard(copy) }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { withContext(Dispatchers.Main) { failed = true } }
        }
    }
    LaunchedEffect(view, ready, controls.playRequested, controls.seeking, controls.seekPending) {
        if (!ready || !controls.shouldPlay(true, lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))) {
            view.pause()
            return@LaunchedEffect
        }
        view.start()
        while (isActive) {
            delay(250)
            controls = controls.positionChanged(view.currentPosition)
        }
    }
    if (failed) {
        Text("无法播放此文件，请从文件菜单选择“用其他应用打开”。", color = colors.muted)
        return
    }
    Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
        BoxWithConstraints(Modifier.fillMaxWidth().weight(1f).clip(RoundedCornerShape(16.dp))
            .background(if (audio) colors.accent.copy(alpha = .08f) else Color.Black),
            contentAlignment = Alignment.Center) {
            val fit = chatMediaPreviewVideoFit(maxWidth.value, maxHeight.value, size.first, size.second)
            AndroidView(factory = { view }, modifier = if (audio) Modifier.size(1.dp) else Modifier.size(fit.first.dp, fit.second.dp))
            if (!ready) Text("正在核验文件…", color = if (audio) colors.muted else Color.White)
            else if (audio) Text("♫", fontSize = 64.sp, color = colors.accent)
        }
        Slider(value = controls.fraction, enabled = ready && !controls.seekPending && controls.durationMillis > 0,
            onValueChange = { controls = controls.scrub(it) }, onValueChangeFinished = {
                if (controls.seeking) {
                    controls = controls.finishSeeking()
                    view.seekTo(controls.positionMillis)
                }
            })
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween) {
            Text(chatMediaPreviewVideoTime(controls.displayedPositionMillis), color = colors.muted, fontSize = 13.sp)
            Text(if (controls.playRequested) "暂停" else "播放", Modifier.clip(RoundedCornerShape(18.dp))
                .background(colors.accent.copy(alpha = .12f)).conversationClickable(enabled = ready && !controls.seekPending) {
                    controls = controls.togglePlayback()
                    if (controls.seekPending) view.seekTo(controls.positionMillis)
                }.padding(horizontal = 24.dp, vertical = 10.dp), color = colors.accent)
            Text(chatMediaPreviewVideoTime(controls.durationMillis), color = colors.muted, fontSize = 13.sp)
        }
    }
}
