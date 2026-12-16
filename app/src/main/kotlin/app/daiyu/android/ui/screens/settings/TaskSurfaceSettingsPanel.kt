package app.daiyu.android.ui.screens.settings

import app.daiyu.android.ui.navigation.PageBackHandler as BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import android.widget.Toast
import androidx.compose.ui.platform.LocalFocusManager
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import app.daiyu.android.tasksurface.AndroidTaskSurfaceStore
import app.daiyu.android.tasksurface.TaskSurfacePreference
import app.daiyu.android.tasksurface.TaskSurfaceSettings
import app.daiyu.android.tasksurface.TaskSurfaceSettingsEditor
import app.daiyu.android.tasksurface.TaskSurfaceStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun TaskSurfaceSettingsPanel(
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    store: TaskSurfaceStore = AndroidTaskSurfaceStore.get(LocalContext.current),
    releaseDialogs: ReleaseDialogs = remember { ReleaseDialogs() },
) {
    val visit = remember(store) { TaskSurfaceSettingsVisit() }
    DisposableEffect(visit) { onDispose { visit.active = false } }
    val scope = rememberCoroutineScope()
    var editor by remember(store) { mutableStateOf<TaskSurfaceSettingsEditor?>(null) }
    var draft by remember(store) { mutableStateOf<TaskSurfacePreference?>(null) }
    var busy by remember(store) { mutableStateOf(false) }
    val context = LocalContext.current.applicationContext
    val focus = LocalFocusManager.current
    val connection = rememberScreenConnection()
    // The dialog belongs to the page, not a recyclable LazyColumn row.
    val release = rememberScreenRelease(releaseDialogs, connection::notice)
    LaunchedEffect(store) {
        val loaded = withContext(Dispatchers.IO) { TaskSurfaceSettingsEditor(store) }
        if (visit.active) {
            editor = loaded; draft = loaded.draft
            if (loaded.saved === TaskSurfaceSettings.Unavailable)
                Toast.makeText(context, "无法读取执行位置，请重新选择", Toast.LENGTH_SHORT).show()
        }
    }
    fun saveSelection(value: TaskSurfacePreference) {
        val current = editor ?: return
        if (!visit.active || busy) return
        focus.clearFocus()
        current.choose(value); draft = value
        busy = true
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val success = withContext(NonCancellable + Dispatchers.IO) { current.save() }
            if (visit.active) {
                busy = false
                if (!success) {
                    draft = null
                    Toast.makeText(context, "执行位置保存失败，请重新选择", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }
    val back = { if (visit.active) { connection.commit(); onBack() } }
    BackHandler { back() }
    SettingsScaffoldPage(title = "虚拟屏", onBack = back, modifier = modifier) {
        item { SettingsSectionTitle("任务执行位置") }
        item {
            SettingsCard {
                TaskSurfacePreference.entries.forEach { value ->
                    SettingsRadioRow(title = when (value) {
                        TaskSurfacePreference.FOREGROUND -> "前台执行"
                        TaskSurfacePreference.BACKGROUND -> "后台执行"
                        TaskSurfacePreference.ASK -> "每次运行询问"
                    }, selected = draft == value, enabled = editor != null && !busy) {
                        if (visit.active && !busy) {
                            saveSelection(value)
                        }
                    }
                }
            }
        }
        item { ScreenConnectionPanel(connection, release) }
    }
}

private class TaskSurfaceSettingsVisit { @Volatile var active = true }
