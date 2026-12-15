package app.daiyu.android

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.daiyu.android.ui.haptics.clickable
import app.daiyu.android.ui.icons.ChatPreviewIcons
import app.daiyu.android.ui.icons.DaiyuIcons
import app.daiyu.android.ui.screens.assistants.assistantPreviewPalette
import app.daiyu.android.ui.components.OptionSelectionSheet
import app.daiyu.android.ui.screens.settings.SettingsRadioRow
import top.yukonga.miuix.kmp.basic.Text
import kotlin.math.*

private val studioRates = listOf(0.75f to "慢速", 1f to "正常", 1.25f to "稍快", 1.5f to "快速", 2f to "倍速")
private val phrases = listOf("你好，这是我的声音。", "阳光晒过的被子，闻起来有夏天的味道。", "晚风吹过树梢，街边的灯一盏一盏亮了起来。", "今天也辛苦啦，戴上耳机，休息一下吧。")

/** Page-local only. Selecting a sample must never write the speech profile. */
@Stable
internal class StudioDraft {
    var selectedId by mutableStateOf("")
    var text by mutableStateOf(phrases.first())
    var rate by mutableFloatStateOf(1f)
    var search by mutableStateOf(false)
    var query by mutableStateOf("")
    fun matches(name: String) = !search || name.contains(query.trim(), ignoreCase = true)
    fun clearSearch() { search = false; query = "" }
}

@Composable
private fun StudioBars(seed: Int, tint: Color, modifier: Modifier, count: Int) {
    Canvas(modifier) {
        val step = size.width / count
        val width = min(step * .63f, 3.dp.toPx())
        repeat(count) { i ->
            val x = (i + .5f) * step
            val envelope = sin(PI * (i + .5) / count).toFloat()
            val h = size.height * (.10f + envelope * (.25f + .50f * abs(sin(i * 2.4f + (seed % 31) * .59f)))) / 2f
            drawLine(tint, Offset(x, center.y - h), Offset(x, center.y + h), width, StrokeCap.Round)
        }
    }
}

@Composable
internal fun StudioCard(draft: StudioDraft, mimo: Boolean, name: String?, detail: String,
    enabled: Boolean, active: Boolean, started: Boolean, onPlay: () -> Unit,
    onStop: () -> Unit, editable: Boolean = true) {
    val c = assistantPreviewPalette()
    var rates by remember { mutableStateOf(false) }
    val muted = if (c.dark) Color(0xFFC1B6CE) else Color(0xFF70647A)
    val gradient = if (c.dark) listOf(Color(0xFF312A3C), Color(0xFF42374F), Color(0xFF584861))
        else listOf(Color(0xFFF5F1F7), Color(0xFFEBE4EF), Color(0xFFD2C6D9))
    Column(Modifier.fillMaxWidth().padding(vertical = 7.dp).testTag(if (mimo) "voice-mimo-preview-card" else "voice-doubao-preview-card")
        .clip(RoundedCornerShape(23.dp)).background(if (c.dark) Color(0xFF24212D) else Color.White)) {
        Box(Modifier.fillMaxWidth().background(Brush.linearGradient(gradient))) {
            Canvas(Modifier.matchParentSize()) {
                val w = size.width; val h = size.height
                repeat(7) { i ->
                    val y = h * (.70f + .037f * i)
                    val path = Path().apply {
                        moveTo(0f, y); cubicTo(w*.29f,y+h*.24f, w*.44f,y-h*.33f, w*.70f,y-h*.11f)
                        cubicTo(w*.87f,y, w*.95f, y-h*.36f, w,y-h*.34f)
                    }
                    drawPath(path, Color.White.copy(alpha = if (c.dark) .08f else .38f), style = Stroke(1.dp.toPx()))
                }
            }
            Image(painterResource(if (mimo) R.drawable.voice_art_mimo else R.drawable.voice_art_doubao), null,
                Modifier.align(Alignment.CenterEnd).fillMaxWidth(.49f).height(150.dp), alpha = if (c.dark) .88f else 1f)
            Column(Modifier.fillMaxWidth(.55f).align(Alignment.CenterStart).padding(start = 19.dp, top = 16.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(7.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    StudioBars(2, muted, Modifier.size(18.dp), 5)
                    Text("试听音色", modifier = Modifier.padding(start = 5.dp), color = muted, fontSize = 13.sp)
                }
                Text(name ?: "暂无声音", color = c.text, fontSize = if (name == null) 23.sp else 29.sp,
                    fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(detail, color = muted, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
        Column(Modifier.padding(horizontal = 18.dp, vertical = 13.dp)) {
            if (editable) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("试听文本", modifier = Modifier.weight(1f), color = c.text, fontWeight = FontWeight.Medium, fontSize = 14.sp)
                    Row(Modifier.clip(CircleShape).clickable {
                        if (active) onStop()
                        draft.text = phrases[(phrases.indexOf(draft.text) + 1) % phrases.size]
                    }.heightIn(min = 36.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(DaiyuIcons.Refresh, null, Modifier.size(15.dp), tint = c.accent)
                        Text("换一句", modifier = Modifier.padding(start = 5.dp), fontSize = 13.sp, color = c.accent)
                    }
                }
                BasicTextField(draft.text, { if (active) onStop(); draft.text = it.take(300) },
                    Modifier.testTag("settings-field:试听文字").fillMaxWidth().heightIn(min = 50.dp).padding(vertical = 4.dp),
                    maxLines = 4, textStyle = TextStyle(color = c.text, fontSize = 16.sp, lineHeight = 24.sp),
                    cursorBrush = SolidColor(c.accent), decorationBox = { field ->
                        Box { if (draft.text.isEmpty()) Text("输入一段想听的话…", color = muted, fontSize = 15.sp); field() }
                    })
            } else Text(if (name == null) "制作或导入声音后即可试听。" else "播放原音色样音，不进行正式合成。",
                color = muted, fontSize = 13.sp, modifier = Modifier.padding(vertical = 6.dp))
            Row(Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(13.dp)) {
                StudioButton(if (active) "停止" else "试听", Modifier.testTag("voice-preview"),
                    active || enabled && (!editable || draft.text.isNotBlank()), icon = if (active) DaiyuIcons.Stop else ChatPreviewIcons.Play,
                    onClick = if (active) onStop else onPlay)
                StudioBars(7, if (started) c.accent else c.accent.copy(alpha = .46f), Modifier.weight(1f).height(34.dp), 23)
                Box(Modifier.testTag("voice-preview-rate").heightIn(min = 44.dp).clickable(role = Role.Button) { rates = true }, contentAlignment = Alignment.Center) {
                    Text("${draft.rate}×", modifier = Modifier.clip(RoundedCornerShape(11.dp)).background(c.fieldBackground)
                        .padding(horizontal = 10.dp, vertical = 7.dp), color = c.accent, fontSize = 13.sp)
                }
            }
        }
    }
    if (rates) OptionSelectionSheet("试听语速", onDismiss = { rates = false }) {
        val finish = app.daiyu.android.ui.components.rememberBottomSheetAction()
            studioRates.forEach { (rate, label) ->
                SettingsRadioRow("${rate}×  $label", draft.rate == rate) {
                    finish {
                        if (draft.rate != rate && active) onStop()
                        draft.rate = rate; rates = false
                    }
                }
            }
    }
}

@Composable
internal fun StudioButton(label: String, modifier: Modifier, enabled: Boolean, primary: Boolean = true,
    icon: androidx.compose.ui.graphics.vector.ImageVector? = null, onClick: () -> Unit) {
    val c = assistantPreviewPalette()
    val ink = if (primary) c.onPrimary else c.accent
    Row(modifier.alpha(if (enabled) 1f else .52f).clip(RoundedCornerShape(18.dp))
        .background(if (primary) c.primary else c.fieldBackground).clickable(enabled = enabled, role = Role.Button, onClick = onClick)
        .heightIn(min = 44.dp).padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
        if (icon != null) { Icon(icon, null, Modifier.size(17.dp), tint = ink); Spacer(Modifier.width(6.dp)) }
        Text(label, color = ink, fontSize = 14.sp, fontWeight = FontWeight.Medium)
    }
}

@Composable
internal fun StudioLibraryHeader(draft: StudioDraft, count: Int) {
    val c = assistantPreviewPalette()
    Column(Modifier.padding(vertical = 5.dp)) {
        Row(Modifier.fillMaxWidth().padding(start = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("我的声音", color = c.text, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
            Text(count.toString(), color = c.accent, fontSize = 12.sp, modifier = Modifier.padding(start = 8.dp)
                .clip(RoundedCornerShape(8.dp)).background(c.fieldBackground).padding(horizontal = 7.dp, vertical = 2.dp))
            Spacer(Modifier.weight(1f))
            Box(Modifier.size(44.dp).clip(CircleShape).clickable(role = Role.Button) {
                if (draft.search) draft.clearSearch() else draft.search = true
            }, contentAlignment = Alignment.Center) {
                Icon(DaiyuIcons.Search, if (draft.search) "收起搜索" else "搜索声音", Modifier.size(21.dp), tint = c.toolbar)
            }
        }
        if (draft.search) BasicTextField(draft.query, { draft.query = it.take(80) }, Modifier.fillMaxWidth().clip(RoundedCornerShape(15.dp))
            .background(c.fieldBackground).padding(13.dp), singleLine = true, textStyle = TextStyle(color = c.text, fontSize = 16.sp),
            cursorBrush = SolidColor(c.accent), decorationBox = { field -> Box {
                if (draft.query.isBlank()) Text("搜索声音名称", color = c.toolbar, fontSize = 15.sp); field()
            } })
    }
}

@Composable
internal fun StudioVoiceRow(id: String, name: String, detail: String, selectedForPreview: Boolean,
    active: Boolean, started: Boolean, enabled: Boolean, playable: Boolean, first: Boolean, last: Boolean,
    onSelect: () -> Unit, onPlay: () -> Unit, onMore: () -> Unit) {
    val c = assistantPreviewPalette()
    val t = if (first) 22.dp else 0.dp; val b = if (last) 22.dp else 0.dp
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(t,t,b,b)).background(if (c.dark) Color(0xFF24212D) else Color.White)) {
        Row(Modifier.fillMaxWidth().padding(start = 14.dp, end = 5.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).semantics { selected = selectedForPreview }.clickable(enabled = enabled, onClick = onSelect)
                .heightIn(min = 77.dp).padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(46.dp).clip(RoundedCornerShape(16.dp)).background(if (selectedForPreview) c.primary else c.fieldBackground),
                    contentAlignment = Alignment.Center) {
                    StudioBars(id.hashCode(), if (selectedForPreview) c.onPrimary else c.accent, Modifier.size(28.dp), 7)
                }
                Column(Modifier.padding(start = 11.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(name, modifier = Modifier.weight(1f, fill = false), color = c.text, fontSize = 16.sp,
                            fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (started) Text("试听中", color = c.accent, fontSize = 11.sp,
                            modifier = Modifier.padding(start = 5.dp).clip(RoundedCornerShape(7.dp)).background(c.fieldBackground).padding(4.dp))
                    }
                    Text(detail, modifier = Modifier.padding(top = 3.dp), color = c.toolbar, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
            Box(Modifier.size(48.dp).testTag("voice-preview:$id").clip(CircleShape).alpha(if (playable || active) 1f else .4f)
                .clickable(enabled = active || enabled && playable, role = Role.Button, onClick = onPlay), contentAlignment = Alignment.Center) {
                Icon(if (active) DaiyuIcons.Stop else ChatPreviewIcons.Play, if (active) "停止试听" else "播放试听",
                    Modifier.size(33.dp).clip(CircleShape).background(c.fieldBackground).padding(8.dp), tint = c.accent)
            }
            Box(Modifier.size(48.dp).testTag("voice-menu:$id").clip(CircleShape).clickable(enabled = enabled, role = Role.Button, onClick = onMore), contentAlignment = Alignment.Center) {
                Icon(ChatPreviewIcons.More, "音色菜单", Modifier.size(21.dp), tint = c.toolbar)
            }
        }
        if (!last) Spacer(Modifier.padding(start = 70.dp,end = 16.dp).fillMaxWidth().height(1.dp).background(c.line))
    }
}

@Composable
internal fun StudioSteps(step: Int) {
    val c = assistantPreviewPalette()
    Row(Modifier.fillMaxWidth().padding(vertical = 14.dp)) {
        listOf("选择名额", "选择录音", "确认制作").forEachIndexed { index, label ->
            Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                Box(Modifier.size(31.dp).clip(CircleShape).background(if (index == step) c.primary else c.fieldBackground), contentAlignment = Alignment.Center) {
                    if (index < step) Icon(DaiyuIcons.Check, "已完成", Modifier.size(17.dp), tint = c.accent)
                    else Text("${index + 1}", color = if (index == step) c.onPrimary else c.toolbar, fontSize = 14.sp)
                }
                Text(label, color = if (index == step) c.text else c.toolbar, fontSize = 13.sp, modifier = Modifier.padding(top = 5.dp))
            }
        }
    }
}
