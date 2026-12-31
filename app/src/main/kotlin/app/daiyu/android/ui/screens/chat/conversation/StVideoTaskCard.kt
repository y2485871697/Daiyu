package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.runtime.*
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.unit.sp
import app.daiyu.android.model.generation.StProgress
import app.daiyu.android.diagnostics.RuntimeDiagnostics
import androidx.compose.ui.platform.LocalContext
import app.daiyu.android.GeneratedReplyVideo
import app.daiyu.android.ReplyVideoLoad
import app.daiyu.android.model.generation.StChatVideo
import app.daiyu.android.model.generation.StVideoApi
import app.daiyu.android.model.generation.StVideoTask
import app.daiyu.android.storage.ProviderRepository
import kotlinx.coroutines.*
import top.yukonga.miuix.kmp.basic.Text
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal class VideoTaskNotice(val hint: String) : Exception()

/** Text alone grants no access. A matching local receipt is required; credentials are reloaded
 * only on tap. Opening history never performs a network request or opens a generation session. */
@Composable
internal fun StVideoTaskCard(turnKey: String, running: Boolean) = key(turnKey) {
    StVideoTaskContent(turnKey, running)
}

@Composable
private fun elapsedText(state: StProgress): String {
    val now by produceState(System.currentTimeMillis(), state) {
        while (isActive) { value = System.currentTimeMillis(); delay(1000) }
    }
    return state.detail(now)
}

@Composable
private fun StVideoTaskContent(turnKey: String, running: Boolean) {
    if (running) {
        val progress by StChatVideo.live.collectAsState()
        val state = progress[turnKey] ?: return
        Column {
            Text(state.label)
            Text(elapsedText(state), fontSize = 13.sp)
        }
        return
    }
    val app = LocalContext.current.applicationContext
    var ticket by remember { mutableStateOf<StVideoTask.Ticket?>(null) }
    var progress by remember { mutableStateOf<StProgress?>(null) }
    val task = remember(turnKey) { StVideoTask(app.noBackupFilesDir, turnKey) }
    LaunchedEffect(turnKey) {
        ticket = withContext(Dispatchers.IO) { runCatching { task.read() }.getOrNull() }
    }
    val receipt = ticket ?: return
    if (receipt.status == "failed") {
        GeneratedResultWarning("视频生成失败，请核对原任务。")
        return
    }
    val pending = receipt.status == "pending"
    val latest = progress
    val loading = if (latest == null) "正在查询原任务…" else latest.label + "\n" + elapsedText(latest)
    VideoPlayerCard(receipt.option, if (pending) "继续查询原任务" else "播放视频",
        if (pending) loading else "正在下载视频…") { show ->
        val settings = withContext(Dispatchers.IO) {
            try { ProviderRepository(app).freezeConversation(receipt.binding).settings.also(receipt::verify) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { throw VideoTaskNotice("原服务或账号不可用，请检查模型设置") }
        }
        val api = StVideoApi(settings, trace = if (pending) RuntimeDiagnostics.beginVideoChat(
            settings.protocol, false, receipt.option) else null)
        val current = withContext(Dispatchers.IO) {
            try {
                watch(api) {
                    try {
                        task.follow(api, receipt, false) { progress = StProgress(it, receipt.acceptedAt, System.currentTimeMillis()) }
                    } finally { progress = null }
                    checkNotNull(task.read()).also { check(it.sameJob(receipt)) }
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { throw VideoTaskNotice("原任务查询中断，未重新提交") }
        }
        ticket = current
        if (current.status == "failed") return@VideoPlayerCard
        if (current.status != "completed") throw VideoTaskNotice("仍在生成，请稍后继续查询")
        GeneratedReplyVideo.stageFile(app.cacheDir, { file, load ->
            load.phase = ReplyVideoLoad.Phase.CONNECT
            watch(api) { api.download(receipt.id, file) }
        }, show)
    }
}

private suspend fun <T> watch(api: StVideoApi, run: () -> T) = suspendCancellableCoroutine<T> { continuation ->
    continuation.invokeOnCancellation { api.cancel() }
    try { continuation.resume(run()) }
    catch (e: Exception) { continuation.resumeWithException(e) }
}
