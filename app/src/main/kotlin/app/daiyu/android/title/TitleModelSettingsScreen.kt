package app.daiyu.android.title

import androidx.compose.runtime.*
import app.daiyu.android.ui.screens.settings.SettingsModelSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun TitleModelSettingsScreen(
    owner: TitleModelSettingsEditor,
    ownerCurrent: () -> Boolean,
    onBack: () -> Unit,
    source: SettingsModelSource,
) {
    var settings by remember(owner) { mutableStateOf<TitleModelSettings?>(null) }
    var busy by remember(owner) { mutableStateOf(true) }
    var notice by remember(owner) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    suspend fun execute(work: TitleModelSettingsEditor.Work, saving: Boolean) {
        val result = withContext(Dispatchers.IO) { work.runWorker() }
        if (!ownerCurrent() || !owner.isCurrent(result)) return
        if (result.failed && saving) {
            // A concurrent visit or uncertain write invalidates the displayed revision.
            notice = "标题设置未能确认保存，请检查所选模型"
            owner.prepareLoad()?.let { execute(it, false) }
            return
        }
        settings = result.settings
        if (result.failed) notice = "无法读取标题配置"
        busy = false
    }
    LaunchedEffect(owner) { owner.prepareLoad()?.let { execute(it, false) } }
    DisposableEffect(owner) { onDispose { owner.revoke() } }

    val displayed = settings
    fun save(prepare: (TitleModelSettings) -> TitleModelSettingsEditor.Work?) {
        if (!ownerCurrent() || busy || displayed == null || settings !== displayed) return
        val work = prepare(displayed) ?: return
        busy = true
        notice = null
        scope.launch { execute(work, true) }
    }
    TitleModelSettingsPanel(
        settings = displayed ?: TitleModelSettings(), source = source,
        enabled = displayed != null && !busy, saving = displayed != null && busy, notice = notice,
        onBack = { if (ownerCurrent()) onBack() },
        onAutomatic = { value -> save { owner.prepareAutomatic(it, value) } },
        onCustom = { value -> save { owner.prepareCustom(it, value) } },
        onApply = { entries -> save { owner.prepareApply(it, source, entries) } },
    )
}
