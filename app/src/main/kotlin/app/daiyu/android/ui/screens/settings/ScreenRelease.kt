package app.daiyu.android.ui.screens.settings

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.daiyu.android.update.*
import app.daiyu.android.virtualscreen.SCREEN_PACKAGE
import kotlinx.coroutines.*

internal class ScreenReleaseUi(val installed: Boolean, val open: () -> Unit, val trailing: (@Composable () -> Unit)?)

@Suppress("DEPRECATION")
private fun Context.screenVersionName(): String? = try {
    packageManager.getPackageInfo(SCREEN_PACKAGE, 0).versionName.orEmpty()
} catch (_: PackageManager.NameNotFoundException) { null }

private class ScreenVisit {
    var active = true
    var request: Job? = null
    var revision = 0L
}

@Composable
internal fun rememberScreenRelease(dialogs: ReleaseDialogs, notice: (String) -> Unit): ScreenReleaseUi {
    val app = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    val visit = remember(lifecycle) { ScreenVisit() }
    val task by ScreenDownloads.state.collectAsState()
    var installed by dialogs.installed
    var checking by remember { mutableStateOf(false) }
    var dialog by dialogs.screen
    fun current() = visit.active && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
    fun stopChecking() {
        visit.revision++
        visit.request?.cancel()
        visit.request = null
        checking = false
    }
    fun refreshVersion(version: String?) {
        installed = version
        val cached = ScreenDownloads.state.value
        fun alreadyInstalled(release: ReleaseCheckResult.Available) = version != null &&
            (compareScreenVersions(version, release.tag) ?: 1) <= 0
        if (cached != null && alreadyInstalled(cached.release)) ScreenDownloads.clear()
        if (dialog?.let(::alreadyInstalled) == true) dialog = null
    }
    // Local only. Returning from Android's installer must not trigger another network request.
    DisposableEffect(visit) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) stopChecking()
            if (event == Lifecycle.Event.ON_RESUME) {
                val revision = ++visit.revision
                scope.launch {
                    val version = try { withContext(Dispatchers.IO) { app.screenVersionName() } }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { return@launch }
                    if (current() && revision == visit.revision) refreshVersion(version)
                }
            }
        }
        lifecycle.addObserver(observer)
        onDispose { visit.active = false; stopChecking(); dialog = null; lifecycle.removeObserver(observer) }
    }
    fun open() {
        if (!current() || checking || dialog != null) return
        if (Build.VERSION.SDK_INT < 33) { notice("虚拟屏需要 Android 13 或更高版本"); return }
        val existing = ScreenDownloads.state.value
        // Expanding a minimized transfer must not switch its asset, even if a new tag just appeared.
        if (existing != null && existing.stage in setOf(DownloadStage.RUNNING, DownloadStage.PAUSED, DownloadStage.VERIFYING)) {
            dialog = existing.release
            return
        }
        checking = true
        val revision = ++visit.revision
        visit.request = scope.launch {
            try {
                val result = GithubReleaseChecker().latestScreen()
                val local = withContext(Dispatchers.IO) { app.screenVersionName() }
                if (!current() || revision != visit.revision) return@launch
                refreshVersion(local)
                if (result is ReleaseCheckResult.Failed) {
                    if (ScreenDownloads.state.value?.stage == DownloadStage.READY) {
                        dialog = ScreenDownloads.state.value?.release
                        notice("无法检查新版，显示已下载的安装包")
                    } else notice(when (result.reason) {
                        ReleaseCheckFailure.NOT_FOUND -> "暂未找到虚拟屏正式版"
                        ReleaseCheckFailure.RATE_LIMITED -> "访问 GitHub 暂时受限，请稍后重试或切换网络"
                        ReleaseCheckFailure.INVALID_RESPONSE, ReleaseCheckFailure.TOO_LARGE -> "未找到有效的虚拟屏安装包"
                        else -> "无法获取虚拟屏版本，请检查网络后重试"
                    })
                    return@launch
                }
                if (result !is ReleaseCheckResult.Available) return@launch
                if (existing != null && existing.release != result && ScreenDownloads.state.value === existing) ScreenDownloads.clear()
                if (local != null) {
                    val comparison = compareScreenVersions(local, result.tag)
                    if (comparison == null) { notice("无法识别本机虚拟屏版本"); return@launch }
                    if (comparison <= 0) { notice(if (comparison == 0) "虚拟屏已是最新版本" else "本机虚拟屏版本高于最新发布版"); return@launch }
                }
                dialog = result
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { if (current() && revision == visit.revision) notice("检查虚拟屏版本失败，请重试") }
            finally { if (revision == visit.revision) checking = false }
        }
    }
    dialog?.let { release ->
        ScreenReleaseDialog(release, installed, task?.takeIf { it.release == release },
            active = { current() && dialog === release }, dismiss = { if (visit.active && dialog === release) dialog = null }, notice = notice)
    }
    val trailing: (@Composable () -> Unit)? = if (!checking && task == null) null else {
        { ScreenReleaseStatus(checking, task) }
    }
    return ScreenReleaseUi(installed != null, ::open, trailing)
}
