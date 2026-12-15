package app.daiyu.android

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.daiyu.android.ui.haptics.clickable
import app.daiyu.android.ui.icons.DaiyuIcons
import app.daiyu.android.ui.screens.assistants.assistantPreviewPalette
import app.daiyu.android.ui.screens.settings.SettingsTextField
import app.daiyu.android.voice.account.PersonalVoices
import top.yukonga.miuix.kmp.basic.Text

@Composable internal fun studioSurface() = if (assistantPreviewPalette().dark) Color(0xFF24212D) else Color.White

@Composable
internal fun StudioPanel(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(modifier.padding(bottom = 14.dp).fillMaxWidth().clip(RoundedCornerShape(23.dp)).background(studioSurface()),
        content = content)
}

@Composable
internal fun StudioCaption(label: String, pill: String? = null, link: String? = null, onLink: (() -> Unit)? = null) {
    val c = assistantPreviewPalette()
    Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp).heightIn(min = 34.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, modifier = Modifier.weight(1f), color = c.text, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
        if (pill != null) Text(pill, color = c.accent, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.widthIn(max = 160.dp).clip(RoundedCornerShape(10.dp)).background(c.fieldBackground).padding(horizontal = 9.dp, vertical = 4.dp))
        if (link != null && onLink != null) StudioLink(link, onLink)
    }
}

@Composable
internal fun StudioLink(label: String, onClick: () -> Unit) {
    Text(label, color = assistantPreviewPalette().accent, fontSize = 13.sp, fontWeight = FontWeight.Medium,
        modifier = Modifier.clip(RoundedCornerShape(10.dp)).clickable(role = Role.Button, onClick = onClick).padding(8.dp))
}

@Composable
internal fun StudioHint(text: String, modifier: Modifier = Modifier) {
    val c = assistantPreviewPalette()
    Row(modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
        Icon(DaiyuIcons.Info, null, Modifier.size(15.dp), tint = c.toolbar)
        Text(text, color = c.toolbar, fontSize = 12.sp, lineHeight = 19.sp, modifier = Modifier.padding(start = 6.dp))
    }
}

@Composable
internal fun StudioItem(title: String, summary: String? = null, icon: ImageVector = DaiyuIcons.File,
    modifier: Modifier = Modifier, onClick: (() -> Unit)? = null) {
    val c = assistantPreviewPalette()
    Row(modifier.fillMaxWidth().then(if (onClick == null) Modifier else Modifier.clickable(role = Role.Button, onClick = onClick))
        .heightIn(min = 66.dp).padding(horizontal = 17.dp, vertical = 14.dp),
        horizontalArrangement = Arrangement.spacedBy(13.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, Modifier.size(38.dp).clip(RoundedCornerShape(13.dp)).background(c.fieldBackground).padding(9.dp), tint = c.accent)
        Column(Modifier.weight(1f)) {
            Text(title, color = c.text, fontSize = 15.sp, lineHeight = 21.sp, fontWeight = FontWeight.SemiBold)
            if (!summary.isNullOrBlank()) Text(summary, color = c.toolbar, fontSize = 12.sp, lineHeight = 18.sp, modifier = Modifier.padding(top = 3.dp))
        }
        if (onClick != null) Icon(DaiyuIcons.ChevronRight, null, Modifier.size(17.dp), tint = c.toolbar)
    }
}

internal val StudioFormInset = 18.dp

@Composable
internal fun StudioProvider(label: String, enabled: Boolean, inSheet: Boolean = false, onClick: () -> Unit) {
    val c = assistantPreviewPalette()
    val shape = RoundedCornerShape(if (inSheet) 16.dp else 17.dp)
    val fill = if (!inSheet) studioSurface() else if (c.dark) Color(0xFF393244) else Color(0xFFF1EDF6)
    val edge = if (c.dark) Color(0xFF61566F) else Color(0xFFDBD3E5)
    Row(Modifier.padding(horizontal = if (inSheet) StudioFormInset else 0.dp).padding(bottom = if (inSheet) 4.dp else 15.dp)
        .fillMaxWidth().clip(shape).background(fill)
        .then(if (inSheet) Modifier.border(1.dp, edge, shape) else Modifier)
        .clickable(enabled = enabled, role = Role.Button, onClick = onClick).heightIn(min = 54.dp).padding(horizontal = 17.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Icon(DaiyuIcons.Provider, null, Modifier.size(19.dp), tint = c.accent)
        Text("MiMo 提供商", color = c.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
        Text(label, color = c.accent, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.End, modifier = Modifier.weight(1f))
        Icon(DaiyuIcons.ChevronRight, null, Modifier.size(16.dp), tint = c.accent)
    }
}

@Composable
internal fun StudioLabel(title: String) {
    Text(title, color = assistantPreviewPalette().text, fontSize = 14.sp, fontWeight = FontWeight.Medium,
        modifier = Modifier.padding(top = 10.dp, bottom = 7.dp))
}

@Composable
internal fun StudioInput(label: String, value: String, enabled: Boolean, onChange: (String) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(start = StudioFormInset, end = StudioFormInset, top = 6.dp, bottom = 17.dp)) {
        StudioLabel(label)
        SettingsTextField(label, value, onChange, enabled = enabled, compact = true, embedded = true)
    }
}

@Composable
internal fun StudioUpload(label: String, detail: String, tag: String, horizontalInset: Dp = 17.dp,
    onClick: (() -> Unit)?) {
    val c = assistantPreviewPalette()
    val shape = RoundedCornerShape(16.dp)
    Column(Modifier.padding(horizontal = horizontalInset, vertical = 12.dp).fillMaxWidth().testTag(tag).clip(shape)
        .background(c.soft).border(1.dp, c.line, shape).clickable(enabled = onClick != null, role = Role.Button) { onClick?.invoke() }
        .padding(horizontal = 14.dp, vertical = 25.dp), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(7.dp)) {
        Icon(DaiyuIcons.Voice, null, Modifier.size(28.dp), tint = c.accent)
        Text(label, color = c.text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
        Text(detail, color = c.toolbar, fontSize = 12.sp, textAlign = TextAlign.Center)
    }
}

@Composable
internal fun StudioImportMode(manual: Boolean, enabled: Boolean, change: (Boolean) -> Unit) {
    val c = assistantPreviewPalette()
    val gradient = if (c.dark) listOf(Color(0xFF332C41), Color(0xFF4A3D58)) else listOf(Color(0xFFF2EDF8), Color(0xFFDED5E8))
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(22.dp)).background(Brush.linearGradient(gradient)).padding(21.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text("无需录音", color = c.accent, fontSize = 12.sp, modifier = Modifier.clip(RoundedCornerShape(10.dp))
                .background(studioSurface().copy(alpha = .66f)).padding(horizontal = 9.dp, vertical = 4.dp))
            Text("添加已有音色", color = c.text, fontSize = 21.sp, fontWeight = FontWeight.Bold)
            Text("不消耗制作次数", color = c.toolbar, fontSize = 12.sp)
        }
        Icon(DaiyuIcons.Import, null, Modifier.size(59.dp).rotate(9f).clip(RoundedCornerShape(19.dp))
            .background(studioSurface().copy(alpha = .58f)).padding(14.dp), tint = c.accent)
    }
    Row(Modifier.fillMaxWidth().padding(vertical = 14.dp).clip(RoundedCornerShape(14.dp)).background(c.fieldBackground).padding(4.dp)) {
        listOf("选取我的名额", "输入音色 ID").forEachIndexed { i, label ->
            val active = manual == (i == 1)
            Box(Modifier.weight(1f).semantics { selected = active }.clip(RoundedCornerShape(11.dp))
                .background(if (active) studioSurface() else Color.Transparent).clickable(enabled = enabled, role = Role.Tab) {
                    if (!active) change(i == 1)
                }.heightIn(min = 38.dp), contentAlignment = Alignment.Center) {
                Text(label, color = if (active) c.text else c.toolbar, fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal, fontSize = 14.sp)
            }
        }
    }
}

@Composable
internal fun StudioQuotaStats(slots: List<PersonalVoices.Voice>) {
    val c = assistantPreviewPalette()
    Spacer(Modifier.fillMaxWidth().height(1.dp).background(c.line))
    Row(Modifier.fillMaxWidth().padding(vertical = 18.dp).testTag("voice-sync-stats"), verticalAlignment = Alignment.CenterVertically) {
        listOf("全部名额" to slots.size, "未使用" to slots.count { it.unused }, "可导入" to slots.count { it.canImport }).forEachIndexed { i, (label, number) ->
            if (i > 0) Spacer(Modifier.width(1.dp).height(36.dp).background(c.line))
            Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(number.toString(), color = c.accent, fontSize = 23.sp, fontWeight = FontWeight.Bold)
                Text(label, color = c.toolbar, fontSize = 12.sp)
            }
        }
    }
}

@Composable
internal fun StudioLine(label: String, value: String) {
    val c = assistantPreviewPalette()
    Row(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 13.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, color = c.toolbar, fontSize = 14.sp)
        Text(value, color = c.text, fontSize = 14.sp, fontWeight = FontWeight.Medium, textAlign = TextAlign.End,
            modifier = Modifier.weight(1f).padding(start = 14.dp))
    }
}

@Composable
internal fun StudioAction(title: String, modifier: Modifier = Modifier, back: (() -> Unit)? = null, onClick: (() -> Unit)?) {
    Row(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        if (back != null) StudioButton("上一步", Modifier.weight(.32f), true, primary = false, onClick = back)
        StudioButton(title, Modifier.weight(.68f), onClick != null) { onClick?.invoke() }
    }
}

@Composable
internal fun StudioQuotaRow(slot: PersonalVoices.Voice, index: Int, total: Int, onClick: () -> Unit) {
    val top = if (index == 0) 23.dp else 0.dp
    val bottom = if (index == total - 1) 23.dp else 0.dp
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(top, top, bottom, bottom)).background(studioSurface())) {
        StudioItem(if (slot.unused) "空闲名额" else personalVoiceSlotTitle(slot, index),
            "${slot.id} · ${voiceSlotSummary(slot)}", if (slot.unused) DaiyuIcons.Id else DaiyuIcons.Voice, onClick = onClick)
        if (index < total - 1) Spacer(Modifier.padding(start = 68.dp, end = 17.dp).fillMaxWidth().height(1.dp)
            .background(assistantPreviewPalette().line))
    }
}
