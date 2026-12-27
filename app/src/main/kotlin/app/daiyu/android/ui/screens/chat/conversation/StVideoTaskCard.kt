package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.runtime.*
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
private fun StVideoTaskContent(turnKey: String, running: Boolean) {
    if (running) {
        val progress by StChatVideo.live.collectAsState()
        progress[turnKey]?.let { Text(it) }
        return
    }
    val app = LocalContext.current.applicationContext
    var ticket by remember { mutableStateOf<StVideoTask.Ticket?>(null) }
    var progress by remember { mutableStateOf("正在查询原任务…") }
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
    VideoPlayerCard(receipt.option, if (pending) "继续查询原任务" else "播放视频",
        if (pending) progress else "正在下载视频…") { show ->
        val settings = withContext(Dispatchers.IO) {
            try { ProviderRepository(app).freezeConversation(receipt.binding).settings.also(receipt::verify) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { throw VideoTaskNotice("原服务或账号不可用，请检查模型设置") }
        }
        val api = StVideoApi(settings)
        val current = withContext(Dispatchers.IO) {
            try {
                watch(api) {
                    task.follow(api, receipt, false) { progress = it }
                    checkNotNull(task.read()).also { check(it.sameJob(receipt)) }
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { throw VideoTaskNotice("原任务查询中断，未重新提交") }
        }
        ticket = current
        if (current.status == "failed") return@VideoPlayerCard
        if (current.status != "completed") throw VideoTaskNotice("仍在生成，请稍后继续查询")
        progress = "正在下载视频…"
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
