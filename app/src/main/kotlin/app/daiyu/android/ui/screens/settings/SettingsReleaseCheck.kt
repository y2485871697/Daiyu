package app.daiyu.android.ui.screens.settings

import android.content.SharedPreferences
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.withResumed
import app.daiyu.android.BuildConfig
import app.daiyu.android.update.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

private class ReleaseCheckVisit { var active = true; var request = 0L }
internal data class SettingsReleaseUi(val checking: Boolean, val check: () -> Unit)

@Composable
internal fun rememberSettingsReleaseCheck(
    checker: ReleaseCheck,
    currentVersion: String,
    dialogs: ReleaseDialogs,
    ownerCurrent: () -> Boolean,
    onNotice: (String) -> Unit,
): SettingsReleaseUi {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    val visit = remember(checker) { ReleaseCheckVisit() }
    val currentOwner by rememberUpdatedState(ownerCurrent)
    val enabled = ownerCurrent()
    val notify by rememberUpdatedState(onNotice)
    var job by remember(visit) { mutableStateOf<Job?>(null) }
    var checking by remember(visit) { mutableStateOf(false) }
    var available by dialogs.manual
    fun current() = visit.active && currentOwner() && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
    fun stopChecking() {
        visit.request++
        job?.cancel(); job = null
        checking = false
    }
    DisposableEffect(visit, lifecycle) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_PAUSE) stopChecking() }
        lifecycle.addObserver(observer)
        onDispose { visit.active = false; stopChecking(); available = null; lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(enabled) { if (!enabled) { stopChecking(); available = null } }
    val check: () -> Unit = {
        val existing = ReleaseDownloads.state.value
        if (current() && !checking && existing != null) {
            available = existing.release
        } else if (current() && !checking) {
            val request = ++visit.request
            checking = true; available = null
            job = scope.launch {
                val result = try { checker.check(currentVersion) }
                catch (failure: CancellationException) { throw failure }
                catch (_: Exception) { ReleaseCheckResult.Failed(ReleaseCheckFailure.NETWORK) }
                if (current() && request == visit.request) {
                    checking = false; job = null
                    when (result) {
                        is ReleaseCheckResult.Available -> {
                            if (result.comparison != null && result.comparison <= 0) notify("已是最新版本")
                            else available = result
                        }
                        is ReleaseCheckResult.Failed -> notify(when (result.reason) {
                            ReleaseCheckFailure.NOT_FOUND -> "未找到公开稳定版本，或仓库当前不可访问"
                            ReleaseCheckFailure.RATE_LIMITED -> "GitHub 限流，请稍后重试"
                            ReleaseCheckFailure.HTTP -> "发布服务拒绝了本次检查"
                            ReleaseCheckFailure.NETWORK -> "无法连接发布服务，请检查网络后重试"
                            ReleaseCheckFailure.INVALID_RESPONSE -> "发布信息格式无效"
                            ReleaseCheckFailure.TOO_LARGE -> "发布信息超过读取上限"
                        })
                    }
                }
            }
        }
    }
    val release = available
    if (release != null && enabled) {
        ReleaseDialog(release, current = { current() && available == release }, dismiss = { if (visit.active && available === release) available = null })
    }
    return SettingsReleaseUi(checking, check)
}

// 0.3.0 起不再读取旧的 automatic，后续版本沿用此键，保留用户的新选择。
private const val AUTO_CHECK_RELEASES = "auto_check_releases"
private fun SharedPreferences.autoCheckReleases() = getBoolean(AUTO_CHECK_RELEASES, true)

@Composable
internal fun AutoReleaseSetting() {
    val prefs = LocalContext.current.updatePrefs()
    var automatic by remember(prefs) { mutableStateOf(prefs.autoCheckReleases()) }
    SettingsSwitchRow("自动检查更新", automatic, summary = "启动时检查 GitHub 正式版，不自动下载") {
        automatic = it
        prefs.edit().putBoolean(AUTO_CHECK_RELEASES, it).apply()
    }
}

private val startupAttempted = AtomicBoolean()

/** Once per process unless disabled. A manual check always bypasses a skipped tag. */
@Composable
internal fun StartupReleaseReminder(eligible: Boolean, dialogs: ReleaseDialogs) {
    val app = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var offer by dialogs.startup
    DisposableEffect(dialogs) { onDispose { offer = null } }
    LaunchedEffect(eligible, lifecycle) {
        if (!eligible) { offer = null; return@LaunchedEffect }
        if (offer != null || !startupAttempted.compareAndSet(false, true)) return@LaunchedEffect
        val prefs = withContext(Dispatchers.IO) { app.updatePrefs().takeIf { it.autoCheckReleases() } }
            ?: return@LaunchedEffect
        if (ReleaseDownloads.state.value != null) return@LaunchedEffect
        lifecycle.withResumed { }
        val result = try { GithubReleaseChecker().check(BuildConfig.VERSION_NAME) }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { return@LaunchedEffect }
        if (result is ReleaseCheckResult.Available && (result.comparison ?: 0) > 0 &&
            lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && ReleaseDownloads.state.value == null &&
            prefs.autoCheckReleases() && prefs.getString("skipped", null) != result.tag) offer = result
    }
    val release = offer
    if (eligible && release != null) {
        ReleaseDialog(release, current = { offer == release }, dismiss = { offer = null })
    }
}
