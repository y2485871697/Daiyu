package app.daiyu.android.ui.screens.settings

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.daiyu.android.diagnostics.DiagnosticLogState
import app.daiyu.android.diagnostics.DiagnosticLogStore
import app.daiyu.android.diagnostics.exportDocument
import app.daiyu.android.diagnostics.RuntimeDiagnostics
import app.daiyu.android.ui.components.DaiyuConfirmDialog
import app.daiyu.android.ui.navigation.LocalPageEntering
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class SettingsDiagnosticsUi(val state: DiagnosticLogState, val busy: Boolean,
    val notice: String?, val toggle: (Boolean) -> Unit, val export: () -> Unit,
    val clear: () -> Unit, val retirePicker: () -> Unit = {})

private val LoadingDiagnosticsUi = SettingsDiagnosticsUi(DiagnosticLogState(), busy = true,
    notice = null, toggle = {}, export = {}, clear = {})

/** Run the optional host outside the scaffold restart scope and keep it for this visit. */
@Composable
internal fun SettingsDiagnosticsHost(store: DiagnosticLogStore?, isCurrent: () -> Boolean,
    output: MutableState<SettingsDiagnosticsUi>) {
    // Retain the list but dispose the picker, observers and confirmation on cover.
    // Keep this read out of the scaffold and its lazy item provider.
    if (!app.daiyu.android.ui.navigation.LocalPageContentActive.current) {
        SideEffect { output.value = LoadingDiagnosticsUi }
        return
    }
    var started by remember { mutableStateOf(false) }
    if (!started) {
        val entering = LocalPageEntering.current
        LaunchedEffect(entering) {
            if (!entering) {
                // Also leave the first layout alone if the host could not animate this entry.
                withFrameNanos { }
                started = true
            }
        }
    }
    if (started) {
        val ui = rememberSettingsDiagnostics(store, isCurrent)
        SideEffect { output.value = ui }
    }
}

@Composable
internal fun rememberSettingsDiagnosticsSlot(): MutableState<SettingsDiagnosticsUi> =
    remember { mutableStateOf(LoadingDiagnosticsUi) }

/** One settings visit; the picker roundtrip survives its own pause, never a replacement visit. */
@Composable
private fun rememberSettingsDiagnostics(store: DiagnosticLogStore?, isCurrent: () -> Boolean): SettingsDiagnosticsUi {
    val context = LocalContext.current
    val view = LocalView.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    val current by rememberUpdatedState(isCurrent)
    val state = store?.state?.collectAsState()?.value ?: DiagnosticLogState(loaded = true, unavailable = true)
    var busy by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    var confirming by remember { mutableStateOf(false) }
    var pickerPending by remember { mutableStateOf(false) }
    var pickerRetired by remember { mutableStateOf(false) }
    var pendingUri by remember { mutableStateOf<Uri?>(null) }
    var pickerReturned by remember { mutableStateOf(false) }
    var hidePickerImeOnReturn by remember { mutableStateOf(false) }
    val pickerSoftInput = remember(view) { DiagnosticPickerSoftInputState() }
    DisposableEffect(pickerSoftInput) { onDispose { pickerSoftInput.restore() } }
    val imeObservation = remember { arrayOfNulls<Job>(1) }
    var resumed by remember(lifecycle) { mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) }
    fun admitted() = current() && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            resumed = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
            if (event == Lifecycle.Event.ON_PAUSE) confirming = false
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(store) { if (store != null) withContext(Dispatchers.IO) { store.load() } }
    val pickerWindow = LocalWindowInfo.current
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (DiagnosticPickerSoftInputState.policyProbe != null)
            pickerSoftInput.sample(2, view, resumed, pickerWindow.isWindowFocused)
        if (pickerPending && !pickerRetired && current()) {
            pickerReturned = true
            pendingUri = uri
            hidePickerImeOnReturn = uri?.scheme == "content"
            if (hidePickerImeOnReturn) RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.DIAGNOSTIC_PICKER_IME,
                RuntimeDiagnostics.Code.PICKER_IME_SAVE_RETURN, size = diagnosticPickerImeFlags(view))
            if (uri == null) {
                pickerPending = false
                // A cancelled picker can return without ever taking focus. Restore in
                // the result callback in that case, not a recomposition later. If the
                // window is still away, keep the guarded focus handoff below.
                if (resumed && admitted() && pickerWindow.isWindowFocused &&
                    view.isAttachedToWindow && view.hasWindowFocus()) {
                    pickerReturned = false
                    pickerSoftInput.restore()
                }
            }
        } else {
            pendingUri = null; pickerPending = false; pickerReturned = false
            pickerSoftInput.restore()
        }
    }
    // Keep the window policy until Android actually hands focus back, including on cancel.
    // The visibility/control fallback remains independent of writing the document.
    val windowFocused = pickerReturned && resumed && LocalWindowInfo.current.isWindowFocused
    LaunchedEffect(pickerReturned, resumed, windowFocused, view) {
        if (pickerReturned && DiagnosticPickerSoftInputState.policyProbe != null)
            pickerSoftInput.sample(3, view, resumed, windowFocused)
        if (pickerReturned && resumed && windowFocused && view.hasWindowFocus()) {
            pickerReturned = false
            pickerSoftInput.restore()
            val shouldHide = hidePickerImeOnReturn
            hidePickerImeOnReturn = false
            if (shouldHide && admitted()) {
                imeObservation[0]?.cancel()
                imeObservation[0] = requestDiagnosticPickerImeHide(view, scope) { admitted() && !pickerRetired }
            }
        }
    }
    LaunchedEffect(pendingUri, resumed) {
        val uri = pendingUri
        if (uri != null && resumed) {
            pendingUri = null; pickerPending = false
            if (admitted() && store != null && uri.scheme == "content") {
                busy = true; notice = null
                scope.launch {
                    try {
                        withContext(Dispatchers.IO) {
                            // Validate and freeze everything before truncating the selected target.
                            store.exportDocument(context.cacheDir,
                                output = { checkNotNull(context.contentResolver.openOutputStream(uri, "wt")) },
                                readBack = { checkNotNull(context.contentResolver.openInputStream(uri)) })
                        }
                        notice = "诊断日志已导出"
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { notice = "导出失败，目标文件可能不完整；源日志保留" }
                    finally { busy = false }
                }
            }
        }
    }
    fun mutate(success: String? = null, work: () -> Unit) {
        if (!admitted() || busy || pickerPending || store == null) return
        busy = true; notice = null
        scope.launch {
            try { withContext(Dispatchers.IO) { work() }; notice = success }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { notice = "诊断日志操作失败；请重试或清除损坏的日志" }
            finally { busy = false }
        }
    }
    if (confirming) DaiyuConfirmDialog(title = "清除诊断日志？", confirmText = "清除", destructive = true, deletionAppearance = true,
        message = "仅清除本机诊断日志，不删除聊天、通知、终端输出或执行防重记录；已导出的文件不受影响。" +
            if (state.unavailable) "日志不可用，清除后记录开关重置为关闭。" else "记录开关保持不变。",
        onDismiss = { confirming = false }, onConfirm = {
            if (confirming && admitted()) {
                confirming = false
                mutate("诊断日志已清除") { checkNotNull(store).clear() }
            }
        })
    return SettingsDiagnosticsUi(state, busy || pickerPending, notice,
        toggle = { enabled -> if (state.loaded && !state.unavailable)
            mutate { checkNotNull(store).setEnabled(enabled) } },
        export = {
            if (admitted() && state.loaded && !state.unavailable && !busy && !pickerPending && store != null) {
                imeObservation[0]?.cancel(); imeObservation[0] = null
                pickerRetired = false; pickerPending = true; notice = null
                try {
                    pickerSoftInput.arm(view)
                    picker.launch("daiyu-diagnostics.json")
                } catch (_: Exception) {
                    pickerSoftInput.restore()
                    pickerPending = false; notice = "无法打开文件保存位置"
                }
            }
        }, clear = {
            if (admitted() && state.loaded && !busy && !pickerPending && store != null) confirming = true
        }, retirePicker = {
            pickerRetired = true
            confirming = false
            pickerReturned = false
            pickerSoftInput.restore()
            hidePickerImeOnReturn = false
            imeObservation[0]?.cancel(); imeObservation[0] = null
            // Keep an outstanding launcher slot occupied until its original result drains.
            if (pendingUri != null) pickerPending = false
            pendingUri = null
        })
}

@Composable
internal fun SettingsDiagnosticRow(entry: SettingsEntry, ui: SettingsDiagnosticsUi) {
    val available = ui.state.loaded && !ui.state.unavailable && !ui.busy
    val status = when {
        !ui.state.loaded -> "正在读取诊断日志…"
        ui.state.unavailable -> "诊断日志不可用；可清除后重新记录"
        else -> ui.notice
    }
    when (entry.id) {
        "logging" -> SettingsSwitchRow(entry.title, ui.state.enabled, enabled = available,
            tag = "settings-row:${entry.title}", summary = status ?: "记录页面帧率、帧耗时与故障",
            leading = { SettingsIcon(entry.icon) }, onCheckedChange = ui.toggle)
        "export_logs" -> SettingsRow(entry.title, leading = { SettingsIcon(entry.icon) }, showChevron = true, onClick = if (available) ui.export else null,
            summary = "导出页面性能与诊断事件JSON")
        "clear_logs" -> SettingsRow(entry.title, leading = { SettingsIcon(entry.icon) },
            showChevron = true, onClick = if (ui.state.loaded && !ui.busy) ui.clear else null,
            summary = "清理所有日志")
    }
}
