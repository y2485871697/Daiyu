package app.daiyu.android.ui.screens.settings

import androidx.compose.ui.platform.LocalView
import app.daiyu.android.ui.haptics.TouchHaptics
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import app.daiyu.android.ui.haptics.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.Image
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.sp
import app.daiyu.android.ui.components.subagent.ConversationAgentSwitch
import app.daiyu.android.ui.screens.assistants.assistantPreviewPalette
import app.daiyu.android.appearance.DaiyuIconResources
import app.daiyu.android.R
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.daiyu.android.appearance.IconAppearanceCoordinator
import app.daiyu.android.appearance.iconSyncFailureMessage
import app.daiyu.android.domain.appearance.IconAppearance
import app.daiyu.android.domain.appearance.IconThemeMode
import app.daiyu.android.domain.appearance.DaiyuIconCatalog
import app.daiyu.android.ui.screens.assistants.AssistantPreviewButton
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

private val IconDraftSaver = listSaver<IconAppearance, Int>(
    save = { listOf(it.themeMode.ordinal, it.iconLightColor, it.iconDarkColor, it.iconCatColor,
        it.style, it.lightPalette, it.darkPalette, it.detail, if (it.syncWelcome) 1 else 0) },
    restore = { IconAppearance(IconThemeMode.entries[it[0]], it[1], it[2], it[3],
        it[4], it[5], it[6], it[7], it[8] != 0) },
)
private class IconEditorVisit { var active = true }

@Composable
internal fun IconAppearanceEditor(
    coordinator: IconAppearanceCoordinator,
    expanded: Boolean,
    ownerCurrent: () -> Boolean = { true },
) {
    val feedbackView = LocalView.current
    val initial = remember(coordinator) { runCatching { coordinator.store.load() } }
    var draft by rememberSaveable(coordinator, stateSaver = IconDraftSaver) {
        mutableStateOf(initial.getOrDefault(IconAppearance()))
    }
    var confirmed by remember(coordinator) { mutableStateOf(initial.getOrNull()) }
    var error by rememberSaveable(coordinator) { mutableStateOf(if (initial.isFailure) "无法读取图标设置，请重新选择并确认。" else null) }
    val visit = remember(coordinator) { IconEditorVisit() }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val currentOwner by rememberUpdatedState(ownerCurrent)
    val currentExpanded by rememberUpdatedState(expanded)
    DisposableEffect(visit) { onDispose { visit.active = false } }
    fun current() = visit.active && currentExpanded && currentOwner() && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
    fun confirm() {
        if (current() && (draft != confirmed || error != null)) {
            val failure = iconSyncFailureMessage(runCatching { coordinator.saveAndApply(draft) })
            error = failure?.let { "未能完成图标应用：$it" }
            if (failure == null) confirmed = draft
        }
    }
    fun update(value: IconAppearance) { if (current()) draft = value }
    SettingsExpandableContent(expanded) {
        val colors = assistantPreviewPalette()
        val samples = listOf(0xFF795BDB, 0xFF247BC8, 0xFF148776, 0xFFCE761E, 0xFFD95886, 0xFF484C59)
        val names = listOf("鸢尾", "海盐", "松石", "琥珀", "蔷薇", "石墨")
        val shape = RoundedCornerShape(16.dp)
        Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp).padding(bottom = 16.dp)
            .testTag("icon-appearance-editor"), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                listOf(false, true).forEach { night ->
                    val label = if (night) "深色" else "浅色"
                    val gradient = if (night) listOf(Color(0xff39364e), Color(0xff19172d), Color(0xff554785))
                        else listOf(Color(0xfff2eaff), Color(0xffd5cffc), Color(0xffbaa8ed))
                    Column(Modifier.weight(1f).background(Brush.linearGradient(gradient), shape)
                        .padding(vertical = 12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        IconSample(draft.previewIcon(night), Modifier.size(72.dp)
                            .testTag(if (night) "icon-preview:dark" else "icon-preview:light"), "${label}图标预览")
                        Text(label, color = if (night) Color.White else Color(0xff403751), fontSize = 13.sp,
                            modifier = Modifier.padding(top = 5.dp))
                    }
                }
            }
            IconOptions("style", listOf("叠层终端", "极简", "线框"), draft.style, draft) { update(draft.copy(style = it)) }
            if (draft.style == 0) {
                IconOptions("detail", listOf("标准", "紧凑", "无圆点"), draft.detail) { update(draft.copy(detail = it)) }
            }
            listOf(false, true).forEach { night ->
                val selected = if (night) draft.darkPalette else draft.lightPalette
                val id = if (night) "dark" else "light"
                val label = if (night) "深色配色" else "浅色配色"
                Column {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(label, color = colors.text, fontSize = 14.sp, modifier = Modifier.weight(1f))
                        Text(names[selected], color = colors.toolbar, fontSize = 13.sp)
                    }
                    Row(Modifier.fillMaxWidth().selectableGroup()) {
                        samples.forEachIndexed { index, hex ->
                            val active = selected == index
                            Box(Modifier.weight(1f).heightIn(min = 44.dp)
                                .selectable(active, role = Role.RadioButton) {
                                    update(if (night) draft.copy(darkPalette = index) else draft.copy(lightPalette = index))
                                }.semantics { contentDescription = "$label：${names[index]}" }
                                .testTag("icon-swatch:$id:$index"), contentAlignment = Alignment.Center) {
                                Box(Modifier.size(32.dp).border(2.dp, if (active) colors.primary else Color.Transparent, CircleShape)
                                    .padding(4.dp).background(Brush.linearGradient(listOf(Color(hex).copy(alpha = .27f), Color(hex))), CircleShape))
                            }
                        }
                    }
                }
            }
            Text("桌面、分享与通知", color = colors.text, fontSize = 14.sp)
            IconOptions("mode", listOf("跟随系统", "浅色", "深色"), draft.themeMode.ordinal) {
                update(draft.copy(themeMode = IconThemeMode.entries[it]))
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("同步到空聊天页", color = colors.text, fontSize = 14.sp, modifier = Modifier.weight(1f))
                Box(Modifier.semantics(mergeDescendants = true) { contentDescription = "同步到空聊天页" }) {
                    ConversationAgentSwitch(draft.syncWelcome, true) { update(draft.copy(syncWelcome = it)) }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                AssistantPreviewButton("恢复默认", { update(IconAppearance()) }, Modifier.weight(1f), secondary = true)
                AssistantPreviewButton("保存方案", onClick = { confirm() },
                    modifier = Modifier.weight(1f).testTag("icon-appearance-confirm").semantics {
                        onClick {
                            if ((draft != confirmed || error != null) && current()) {
                                TouchHaptics.action(feedbackView) { confirm() }; true
                            } else false
                        }
                    }, primary = true, enabled = draft != confirmed || error != null)
            }
            error?.let { Text(it, color = MiuixTheme.colorScheme.error, style = MiuixTheme.textStyles.body2,
                modifier = Modifier.testTag("icon-appearance-error")) }
        }
    }
}

@Composable
private fun IconSample(entry: DaiyuIconCatalog.Entry, modifier: Modifier, description: String? = null) {
    val context = LocalContext.current
    val id = remember(context, entry) { DaiyuIconResources.drawableId(context, entry) }
    Image(painterResource(if (id != 0) id else R.drawable.ic_terminal_mark), description, modifier)
}

@Composable
private fun IconOptions(id: String, labels: List<String>, selected: Int, preview: IconAppearance? = null, choose: (Int) -> Unit) {
    val colors = assistantPreviewPalette()
    val shape = RoundedCornerShape(13.dp)
    Row(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        labels.forEachIndexed { index, label ->
            val active = index == selected
            Column(Modifier.weight(1f).clip(shape).background(if (active) colors.soft else Color.Transparent)
                .border(if (active) 1.5.dp else 1.dp, if (active) colors.primary else colors.line, shape)
                .selectable(active, role = Role.RadioButton) { choose(index) }.testTag("icon-swatch:$id:$index")
                .heightIn(min = 42.dp).padding(vertical = 7.dp), verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally) {
                if (preview != null) IconSample(preview.copy(style = index).previewIcon(colors.dark),
                    Modifier.padding(bottom = 5.dp).size(43.dp))
                Text(label, color = if (active) colors.text else colors.toolbar, fontSize = 13.sp)
            }
        }
    }
}
