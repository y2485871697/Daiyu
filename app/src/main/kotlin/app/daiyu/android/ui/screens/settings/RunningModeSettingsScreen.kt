package app.daiyu.android.ui.screens.settings

import app.daiyu.android.ui.app.DaiyuPalette
import app.daiyu.android.ui.navigation.PageBackHandler as BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import app.daiyu.android.ui.haptics.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.daiyu.android.ChatApplication
import app.daiyu.android.terminal.KsuWitness
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import app.daiyu.android.runningmode.*
import app.daiyu.android.ui.icons.DaiyuIcon
import app.daiyu.android.ui.icons.DaiyuIcons
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun RunningModeSettingsScreen(onBack: () -> Unit, modifier: Modifier = Modifier,
    store: RunningModeStore = AndroidRunningModeStore.get(LocalContext.current),
    authorization: RunningModeAuthorization? = null) {
    val context = LocalContext.current
    val permissions = authorization ?: remember(context) {
        AndroidRunningModeAuthorization((context.applicationContext as ChatApplication).shizuku)
    }
    val editor = remember(store, permissions) { RunningModeEditor(store, permissions) }
    val selected by store.mode.collectAsState()
    val state by editor.state.collectAsState()
    val witness by KsuWitness.active.collectAsState()
    var checking by remember { mutableStateOf(false) }
    var checkFailed by remember { mutableStateOf(false) }
    val present = remember(editor) { java.util.concurrent.atomic.AtomicBoolean(true) }
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(editor, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) scope.launch { editor.refreshShizuku() }
        }
        lifecycle.addObserver(observer)
        onDispose { present.set(false); editor.close(); lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(editor) { editor.refreshShizuku() }
    val back = { editor.close(); onBack() }
    BackHandler(onBack = back)
    SettingsScaffoldPage("运行模式", back, modifier) {
        item("running-modes") {
            SettingsCard(Modifier.padding(top = 12.dp).selectableGroup()) {
                RunningMode.entries.forEach { mode ->
                    val name = when (mode) {
                        RunningMode.NORMAL -> "普通模式"
                        RunningMode.ROOT -> "Root"
                        RunningMode.SHIZUKU -> "Shizuku"
                    }
                    val failure = when (mode) {
                        RunningMode.NORMAL -> state.normalFailure
                        RunningMode.ROOT -> state.rootFailure
                        RunningMode.SHIZUKU -> state.shizukuFailure
                    }
                    Box(Modifier.fillMaxWidth().testTag("running-mode:${mode.name.lowercase()}")
                        .selectable(selected = selected == mode, role = Role.RadioButton,
                            enabled = state.pending == null && !checking, onClick = {
                                if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) scope.launch {
                                    editor.select(mode) {
                                        lifecycle.currentStateFlow.first { it.isAtLeast(Lifecycle.State.RESUMED) }
                                    }
                                    if (mode == RunningMode.ROOT && editor.state.value.pending == null &&
                                        editor.state.value.rootFailure == null && store.mode.value == RunningMode.ROOT &&
                                        lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                                        (permissions as? AndroidRunningModeAuthorization)?.confirmRootSelection()
                                    }
                                }
                            })) {
                        SettingsRow(title = if (failure == null) name else "$name · $failure",
                            summary = if (selected == RunningMode.ROOT && mode == RunningMode.ROOT)
                                "确认已更新 Root 组件后，再点一次可重新验证，供新任务使用。" else null,
                            trailing = {
                            if (selected == mode) DaiyuIcon(DaiyuIcons.Check, "已选择",
                                tint = DaiyuPalette.selectionAccent, size = 24.dp)
                        })
                    }
                }
            }
        }
        if (selected == RunningMode.ROOT && authorization == null) {
            item("ksu-witness") {
                SettingsCard(Modifier.padding(top = 12.dp)) {
                    SettingsRow(
                        title = when {
                            checking -> "正在核验 KernelSU…"
                            witness -> "关闭 KernelSU 只读校验"
                            else -> "启用 KernelSU 只读校验"
                        },
                        summary = when {
                            checking -> "等待 Root 授权和文件核验。"
                            witness -> "本次运行已启用。文件内容相同才允许自动恢复。退出 Root 模式或应用进程结束后关闭。"
                            checkFailed -> "未启用。请核对 Root 授权和 KernelSU 版本，仅兼容虚拟 su。"
                            else -> "请在打开 KernelSU 前启用。仅信任当前 Root 来源时使用。本次运行保留一个只读 Root 进程，仅校验 ksud，不接收命令。"
                        },
                        showChevron = false,
                        onClick = if (checking || state.pending != null) null else ({
                            if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                                checkFailed = false
                                if (witness) KsuWitness.stop() else {
                                    checking = true
                                    scope.launch {
                                        try {
                                            val granted = withContext(Dispatchers.IO) {
                                                KsuWitness.enable {
                                                    present.get() && store.mode.value == RunningMode.ROOT &&
                                                        lifecycle.currentStateFlow.value.isAtLeast(Lifecycle.State.RESUMED)
                                                }
                                            }
                                            checkFailed = !granted
                                        } finally { checking = false }
                                    }
                                }
                            }
                        })
                    )
                }
            }
        }
    }
}
