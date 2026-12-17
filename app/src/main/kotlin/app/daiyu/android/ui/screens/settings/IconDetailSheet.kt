package app.daiyu.android.ui.screens.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.daiyu.android.domain.appearance.*
import app.daiyu.android.ui.components.PreviewDialog
import app.daiyu.android.ui.components.rememberBottomSheetAction
import app.daiyu.android.ui.components.subagent.ConversationAgentSwitch
import app.daiyu.android.ui.haptics.clickable
import app.daiyu.android.ui.haptics.material.Slider
import app.daiyu.android.ui.haptics.selectable
import app.daiyu.android.ui.haptics.toggleable
import app.daiyu.android.ui.icons.DaiyuIcon
import app.daiyu.android.ui.icons.DaiyuIcons
import app.daiyu.android.ui.screens.assistants.assistantPreviewPalette
import kotlin.math.roundToInt

@Composable
internal fun IconDetailSheet(original: IconAppearance, dismiss: () -> Unit, accept: (IconAppearance) -> Unit) {
    val colors = assistantPreviewPalette()
    var value by rememberSaveable(stateSaver = IconDraftSaver) { mutableStateOf(original) }
    var dark by rememberSaveable { mutableStateOf(colors.dark) }
    var editingInk by rememberSaveable { mutableStateOf<Boolean?>(null) }
    var system by rememberSaveable { mutableStateOf(false) }
    val (base, ink) = value.colors(dark)
    PreviewDialog(dismiss, scrimColor = Color(0x54231e39), scrimBlurRadius = 12f, bottomSheet = true) {
        val finish = rememberBottomSheetAction()
        val shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
        Column(Modifier.align(Alignment.BottomCenter).widthIn(max = 540.dp).fillMaxWidth()
            .heightIn(max = maxHeight * .93f).testTag("icon-detail-sheet").clip(shape)
            .background(settingsCardColor()).pointerInput(Unit) { detectTapGestures(onTap = {}) }
            .padding(horizontal = 19.dp)) {
            Box(Modifier.align(Alignment.CenterHorizontally).padding(top = 10.dp, bottom = 2.dp)
                .size(32.dp, 4.dp).background(colors.toolbar.copy(alpha = .28f), CircleShape))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("取消", Modifier.testTag("detail-cancel").clickable { finish(dismiss) }.padding(vertical = 14.dp, horizontal = 2.dp),
                    color = colors.toolbar, fontSize = 14.sp)
                Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                    Text("自定义细节", color = colors.text, fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
                }
                Text("完成", Modifier.testTag("detail-done").clickable { finish { accept(value) } }
                    .padding(vertical = 14.dp, horizontal = 2.dp), color = colors.accent, fontSize = 14.sp, fontWeight = FontWeight.Medium)
            }
            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(bottom = 12.dp)) {
                Row(Modifier.fillMaxWidth().padding(top = 9.dp, bottom = 13.dp), horizontalArrangement = Arrangement.spacedBy(18.dp, Alignment.CenterHorizontally)) {
                    listOf(false, true).forEach { night ->
                        val active = night == dark
                        Column(Modifier.testTag(if (night) "phase-dark" else "phase-light").clip(RoundedCornerShape(20.dp))
                            .selectable(active, role = Role.RadioButton) { dark = night }, horizontalAlignment = Alignment.CenterHorizontally) {
                            IconSample(value, night, Modifier.size(88.dp).border(2.dp, if (active) colors.accent else Color.Transparent,
                                RoundedCornerShape(23.dp)).padding(6.dp))
                            Text(if (night) "深色" else "浅色", Modifier.padding(top = 3.dp), color = if (active) colors.accent else colors.toolbar, fontSize = 12.sp)
                        }
                    }
                }
                listOf(false, true).forEach { isInk ->
                    val rgb = if (isInk) ink else base
                    Row(Modifier.fillMaxWidth().heightIn(min = 51.dp).testTag(if (isInk) "pick-ink" else "pick-base")
                        .clickable { editingInk = isInk }, verticalAlignment = Alignment.CenterVertically) {
                        Text(if (isInk) "主题色" else "背景色", Modifier.weight(1f), color = colors.text, fontSize = 14.sp)
                        Row(Modifier.background(colors.soft, RoundedCornerShape(12.dp)).padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Box(Modifier.size(21.dp).background(Color(rgb), CircleShape).border(1.dp, colors.line, CircleShape))
                            Text("#${iconHex(rgb)}", color = colors.text, fontWeight = FontWeight.Medium, fontSize = 13.sp)
                        }
                    }
                    DetailRule()
                }
                val design = value.design
                DetailSlider("图案大小", "icon-size", design.scale, 78f..112f, "%") { value = value.withDesign(design.copy(scale = it)) }
                if (value.style == 0) DetailSlider("叠层角度", "icon-angle", design.angle, 0f..20f, "°") { value = value.withDesign(design.copy(angle = it)) }
                if (value.style != 1) Row(Modifier.fillMaxWidth().heightIn(min = 51.dp).testTag("icon-dots")
                    .toggleable(design.dots, role = Role.Switch) { value = value.withDesign(design.copy(dots = it)) }, verticalAlignment = Alignment.CenterVertically) {
                    Text("窗口圆点", Modifier.weight(1f), color = colors.text, fontSize = 14.sp)
                    ConversationAgentSwitch(design.dots, true)
                }
                Row(Modifier.fillMaxWidth().padding(top = 3.dp), verticalAlignment = Alignment.CenterVertically) {
                    Row(Modifier.weight(1f).testTag("detail-reset").clickable { value = original }.padding(vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                        DaiyuIcon(DaiyuIcons.Refresh, null, tint = colors.accent, size = 16.dp)
                        Text("  还原本次调整", fontSize = 13.sp, color = colors.accent)
                    }
                    Text("系统图标  ›", Modifier.testTag("icon-system").clickable { system = true }.padding(vertical = 14.dp), color = colors.toolbar, fontSize = 13.sp)
                }
            }
        }
        editingInk?.let { isInk ->
            IconColorPicker(value, dark, isInk, cancel = { editingInk = null }) { next ->
                value = next
                editingInk = null
            }
        }
        if (system) SystemIconSheet(value, { system = false }) { value = it; system = false }
    }
}

@Composable private fun DetailRule() {
    Box(Modifier.fillMaxWidth().height(1.dp).background(assistantPreviewPalette().line))
}

@Composable private fun DetailSlider(label: String, tag: String, amount: Int, range: ClosedFloatingPointRange<Float>, unit: String, change: (Int) -> Unit) {
    val c = assistantPreviewPalette()
    Row(Modifier.fillMaxWidth().heightIn(min = 50.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, color = c.text, fontSize = 14.sp)
        Slider(amount.toFloat(), { change(it.roundToInt()) }, Modifier.weight(1f).padding(horizontal = 10.dp).testTag(tag),
            valueRange = range, colors = SliderDefaults.colors(thumbColor = c.primary, activeTrackColor = c.primary, inactiveTrackColor = c.line))
        Box(Modifier.widthIn(min = 41.dp), contentAlignment = Alignment.CenterEnd) {
            Text("$amount$unit", color = c.accent, fontSize = 13.sp)
        }
    }
    DetailRule()
}

@Composable private fun SystemIconSheet(original: IconAppearance, cancel: () -> Unit, accept: (IconAppearance) -> Unit) {
    val c = assistantPreviewPalette()
    var local by rememberSaveable(stateSaver = IconDraftSaver) { mutableStateOf(original) }
    app.daiyu.android.ui.screens.chat.conversation.ChatSelectionSheet("系统图标", cancel, showCloseButton = false,
        titleStart = {
            val finish = rememberBottomSheetAction()
            Text("取消", Modifier.clickable { finish(cancel) }.padding(vertical = 10.dp), color = c.toolbar, fontSize = 14.sp)
        }, titleEnd = {
            val finish = rememberBottomSheetAction()
            Text("完成", Modifier.testTag("system-done").clickable { finish { accept(local) } }.padding(vertical = 10.dp), color = c.accent, fontSize = 14.sp)
        }) {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            IconStyleOptions("mode", listOf("跟随系统", "浅色", "深色"), local.themeMode.ordinal) { local = local.copy(themeMode = IconThemeMode.entries[it]) }
            Text("桌面、分享和通知使用相近的预设。以下是当前草稿对应的浅色和深色图标。", color = c.toolbar, fontSize = 12.sp)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(24.dp, Alignment.CenterHorizontally)) {
                listOf(false, true).forEach { dark -> IconSample(local, dark, Modifier.size(60.dp), system = true) }
            }
            IconSurfaceReport()
        }
    }
}
