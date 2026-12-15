package app.daiyu.android

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import app.daiyu.android.ui.icons.DaiyuIcons
import app.daiyu.android.ui.screens.settings.SettingsNote
import app.daiyu.android.ui.screens.settings.SettingsRow
import app.daiyu.android.voice.personal.MimoPersonalVoices
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun MimoStudio(runtime: ControllerVoiceRuntime, profile: VoiceProfile, connection: VoiceConfiguration?,
    voices: List<MimoPersonalVoices.Voice>, providerLabel: String, enabled: Boolean, isCurrent: () -> Boolean,
    installRevoke: (() -> Unit) -> (() -> Unit), onChooseProvider: () -> Unit, onAdd: () -> Unit,
    onRemove: (String) -> Unit, notice: String, report: (String) -> Unit) {
    val studio = remember { StudioDraft() }
    val scope = rememberCoroutineScope()
    var menu by remember(connection?.revision) { mutableStateOf<MimoPersonalVoices.Voice?>(null) }
    var rename by remember(connection?.revision) { mutableStateOf<MimoPersonalVoices.Voice?>(null) }
    val library = voices.filter { it.providerId == connection?.referenceOwner() }
    val selected = library.find { it.id == studio.selectedId } ?: library.firstOrNull()
    val rows = library.filter { studio.matches(it.name) }
    fun meta(v: MimoPersonalVoices.Voice) = "$providerLabel · ${v.durationMs / 1000.0} 秒"
    key(connection?.revision) {
        VoiceSettingsPreview(runtime, profile, enabled && selected != null && studio.text.isNotBlank(),
            isCurrent, installRevoke, sampleText = studio.text, studio = studio) { playback ->
            fun play(voice: MimoPersonalVoices.Voice) {
                if (!enabled || !isCurrent() || connection == null) return
                if (voice == selected && playback.active) { playback.stop(); return }
                if (studio.text.isBlank()) { report("请先填写试听文本。"); return }
                val frozen = runCatching { runtime.preparePersonalPreview(connection, voice.id) }.getOrNull()
                if (frozen == null) { report("提供商或声音已变化，请重新选择。"); return }
                studio.selectedId = voice.id; report(""); playback.play(frozen)
            }
            LazyColumn(Modifier.fillMaxSize().testTag("page:语音设置"), contentPadding = PaddingValues(bottom = 24.dp)) {
                item { VoiceSettingsCard {
                    SettingsRow("MiMo 提供商", summary = providerLabel, showChevron = true, onClick = if (!enabled) null else ({
                        if (isCurrent() && playback.stop()) onChooseProvider()
                    }))
                } }
                item { StudioCard(studio, true, selected?.name, selected?.let(::meta) ?: "添加参考录音后即可试听",
                    enabled && selected != null, playback.active, playback.started, { selected?.let(::play) }, { playback.stop() }) }
                item { StudioButton("添加声音", Modifier.fillMaxWidth().testTag("voice-mimo-add"), enabled,
                    icon = DaiyuIcons.Add) { if (isCurrent() && playback.stop()) onAdd() } }
                if (notice.isNotBlank()) item { SettingsNote(notice) }
                playback.error?.let { msg -> item { SettingsNote(msg, error = true) } }
                item { StudioLibraryHeader(studio, library.size) }
                if (rows.isEmpty()) item { SettingsNote(if (library.isEmpty()) "当前提供商还没有声音。" else "没有匹配的声音。") }
                items(rows.size, key = { rows[it].id }) { i ->
                    val v = rows[i]; val picked = selected == v
                    StudioVoiceRow(v.id, v.name, meta(v), picked, picked && playback.active, picked && playback.started,
                        enabled, studio.text.isNotBlank(), i == 0, i == rows.lastIndex,
                        onSelect = { if (!picked && isCurrent() && playback.stop()) studio.selectedId = v.id },
                        onPlay = { play(v) }, onMore = { if (isCurrent() && playback.stop()) menu = v })
                }
            }
        }
    }
    menu?.let { v -> VoiceChoiceDialog(v.name, listOf("rename" to "修改名称", "delete" to "删除声音"), "",
        onSelect = { action ->
            menu = null
            if (isCurrent() && enabled && v in library) {
                if (action == "rename") rename = v else onRemove(v.id)
            }
        }, onDismiss = { menu = null }) }
    rename?.let { v -> VoiceTextDialog("修改名称", v.name, onSave = { value ->
        if (isCurrent() && enabled && v in library && value.isNotBlank()) {
            rename = null
            scope.launch {
                try { withContext(Dispatchers.IO) { runtime.personal.rename(v, value) } }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { if (isCurrent()) report("未能修改名称，请检查名称或重新选择声音。") }
            }
        }
    }, onDismiss = { rename = null }) }
}
