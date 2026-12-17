package app.daiyu.android.ui.screens.settings

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.daiyu.android.appearance.*
import app.daiyu.android.domain.appearance.*
import app.daiyu.android.ui.components.subagent.ConversationAgentSwitch
import app.daiyu.android.ui.haptics.TouchHaptics
import app.daiyu.android.ui.haptics.clickable
import app.daiyu.android.ui.haptics.selectable
import app.daiyu.android.ui.haptics.toggleable
import app.daiyu.android.ui.icons.DaiyuIcon
import app.daiyu.android.ui.icons.DaiyuIcons
import app.daiyu.android.ui.navigation.PageBackHandler
import app.daiyu.android.ui.navigation.PageBackStack
import app.daiyu.android.ui.components.MiuixBackButton
import app.daiyu.android.ui.screens.assistants.assistantPreviewPalette
import app.daiyu.android.ui.screens.chat.conversation.EmptyChatWelcome
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal val IconDraftSaver = listSaver<IconAppearance, Int>(
    save = { listOf(it.themeMode.ordinal, it.iconLightColor, it.iconDarkColor, it.iconCatColor,
        it.style, it.lightPalette, it.darkPalette, it.detail, if (it.syncWelcome) 1 else 0,
        it.design.dayBase, it.design.dayInk, it.design.nightBase, it.design.nightInk,
        it.design.scale, it.design.angle, if (it.design.dots) 1 else 0) },
    restore = { IconAppearance(IconThemeMode.entries[it[0]], it[1], it[2], it[3],
        it[4], it[5], it[6], it[7], it[8] != 0,
        if (it.size >= 16) TerminalDesign(it[9], it[10], it[11], it[12], it[13], it[14], it[15] != 0)
        else TerminalDesign.legacy(it[7])) },
)
private class IconEditorVisit { var active = true }

@Composable
internal fun IconAppearanceEditor(
    coordinator: IconAppearanceCoordinator,
    expanded: Boolean,
    close: () -> Unit,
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
    var saved by remember { mutableStateOf(false) }
    var sheet by rememberSaveable { mutableStateOf(false) }
    var panel by rememberSaveable { mutableStateOf("main") }
    fun confirm() {
        if (panel == "main" && !sheet && current() && (draft != confirmed || error != null)) {
            val failure = iconSyncFailureMessage(runCatching { coordinator.saveAndApply(draft) })
            error = failure?.let { "未能完成图标应用：$it" }
            if (failure == null) { confirmed = draft; saved = true }
        }
    }
    fun update(value: IconAppearance) { if (current()) { draft = value; saved = false } }
    if (!expanded) return
    fun back() { if (panel == "main") close() else panel = "main" }
    PageBackHandler(onBack = ::back)
    val colors = assistantPreviewPalette()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val scroll = rememberScrollState()
    var exportDark by rememberSaveable { mutableStateOf<Boolean?>(null) }
    var exportDraft by rememberSaveable(stateSaver = IconDraftSaver) { mutableStateOf(draft) }
    var notice by remember { mutableStateOf<String?>(null) }
    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("image/png")) { uri ->
        val chosen = exportDraft
        val night = exportDark
        exportDark = null
        if (uri != null && night != null) scope.launch {
            notice = withContext(Dispatchers.IO) {
                try {
                    val image = if (chosen.needsDrawing(night)) chosen.artwork(night) else {
                        val id = DaiyuIconResources.drawableId(context, chosen.previewIcon(night))
                        checkNotNull(BitmapFactory.decodeResource(context.resources, id))
                    }
                    try {
                        checkNotNull(context.contentResolver.openOutputStream(uri, "wt")).use {
                            check(image.compress(Bitmap.CompressFormat.PNG, 100, it))
                        }
                    } finally { image.recycle() }
                    "已导出 PNG"
                } catch (_: Exception) { "导出失败，请重新选择保存位置" }
            }
        }
    }
    val title = when (panel) { "chat" -> "聊天页预览"; "export" -> "导出"; else -> "应用图标" }
    val card = settingsCardColor()
    val shape = RoundedCornerShape(22.dp)
    val dirty = draft != confirmed || error != null
    PageBackStack(panel.takeUnless { it == "main" }) {
        Column(Modifier.fillMaxSize().background(if (panel == "chat") colors.background else settingsPageBackground())
            .safeDrawingPadding().testTag("icon-appearance-editor")) {
            Box(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 8.dp)) {
                MiuixBackButton(::back, Modifier.align(Alignment.CenterStart).testTag("icon-back"))
                Text(title, Modifier.align(Alignment.Center), color = colors.text, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                if (panel == "main") Box(Modifier.align(Alignment.CenterEnd).size(48.dp).clip(CircleShape)
                    .clickable { update(IconAppearance()); notice = null }, contentAlignment = Alignment.Center) {
                    DaiyuIcon(DaiyuIcons.Refresh, "恢复默认", tint = colors.text, size = 21.dp)
                }
            }
            when (panel) {
                "chat" -> EmptyChatWelcome(true, 0.dp, 56.dp, draft)
                "export" -> Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    DeskPair(draft)
                    listOf(false, true).forEach { dark ->
                        val label = if (dark) "深色" else "浅色"
                        MenuLine("导出${label}图标", "PNG · 256 × 256", Modifier.background(card, shape)) {
                            if (current() && exportDark == null) {
                                exportDraft = draft
                                exportDark = dark
                                try { exporter.launch("代鱼-$label.png") }
                                catch (_: android.content.ActivityNotFoundException) { exportDark = null; notice = "未找到文件选择器" }
                            }
                        }
                    }
                    notice?.let { Text(it, color = colors.text) }
                }
                else -> {
                    Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(scroll).testTag("page:应用图标")
                        .padding(horizontal = 16.dp).padding(top = 4.dp, bottom = 20.dp)) {
                        DeskPair(draft)
                        Row(Modifier.fillMaxWidth().padding(start = 6.dp, top = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                            Heading("图标样式")
                            Spacer(Modifier.weight(1f))
                            Text("聊天页预览  ↗", Modifier.testTag("icon-chat").clickable { panel = "chat" }.padding(vertical = 13.dp, horizontal = 6.dp),
                                color = colors.accent, fontSize = 13.sp)
                        }
                        IconStyleOptions("style", listOf("叠层终端", "极简", "线框"), draft.style, draft) { update(draft.copy(style = it)) }
                        val custom = draft.design.hasColors(false) || draft.design.hasColors(true)
                        val same = !custom && draft.darkPalette == draft.lightPalette
                        Row(Modifier.fillMaxWidth().padding(start = 6.dp, end = 6.dp, top = 15.dp, bottom = 9.dp), verticalAlignment = Alignment.CenterVertically) {
                            Heading("配色")
                            Spacer(Modifier.weight(1f))
                            Text(if (custom) "自定义" else if (same) paletteNames[draft.lightPalette] else "分开设置", color = colors.toolbar, fontSize = 13.sp)
                        }
                        Column(Modifier.fillMaxWidth().clip(shape).background(card)) {
                            PaletteStrip("pair", if (same) draft.lightPalette else -1) {
                                update(draft.copy(lightPalette = it, darkPalette = it, design = draft.design.withColors(false).withColors(true)))
                            }
                            Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp).height(1.dp).background(colors.line))
                            MenuLine("自定义细节", "调色与构图", Modifier.testTag("icon-custom")) { sheet = true }
                        }
                        Spacer(Modifier.height(12.dp))
                        Row(Modifier.fillMaxWidth().clip(shape).background(card).toggleable(draft.syncWelcome, role = Role.Switch) {
                            update(draft.copy(syncWelcome = it))
                        }.padding(start = 16.dp, end = 10.dp, top = 9.dp, bottom = 9.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Heading("同步到空聊天页")
                                Text("只显示图案，隐藏桌面底色", color = colors.toolbar, fontSize = 12.sp)
                            }
                            ConversationAgentSwitch(draft.syncWelcome, true)
                        }
                    }
                    if (draft.needsDrawing(false) || draft.needsDrawing(true)) {
                        Text("自定义效果用于聊天图案与导出；系统入口使用相近预设。", Modifier.padding(horizontal = 16.dp), color = colors.toolbar, fontSize = 12.sp)
                    }
                    error?.let { Text(it, Modifier.testTag("icon-appearance-error").padding(horizontal = 16.dp), color = colors.danger, fontSize = 13.sp) }
                    if (saved) Text("方案已保存 · 可在自定义细节中核对系统图标", Modifier.padding(horizontal = 16.dp), color = colors.toolbar, fontSize = 12.sp)
                    Row(Modifier.background(card).fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        val button = RoundedCornerShape(17.dp)
                        Row(Modifier.weight(1f).heightIn(min = 52.dp).clip(button).background(colors.soft).border(1.dp, colors.line, button)
                            .clickable { notice = null; panel = "export" }, horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically) {
                            DaiyuIcon(DaiyuIcons.Export, null, tint = colors.accent, size = 19.dp)
                            Text("  导出", color = colors.accent, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                        }
                        Box(Modifier.weight(1f).heightIn(min = 52.dp).clip(button).background(colors.primary)
                            .testTag("icon-appearance-confirm").semantics {
                                onClick {
                                    if ((draft != confirmed || error != null) && current()) {
                                        TouchHaptics.action(feedbackView) { confirm() }; true
                                    } else false
                                }
                            }.clickable(enabled = dirty) { confirm() }, contentAlignment = Alignment.Center) {
                            Text(if (saved) "已保存" else "保存方案", color = colors.onPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }
        }
    }
    if (sheet) IconDetailSheet(draft, dismiss = { sheet = false }) { value ->
        update(value)
        sheet = false
    }
}

@Composable private fun Heading(text: String) = Text(text, color = assistantPreviewPalette().text,
    fontSize = 14.sp, fontWeight = FontWeight.SemiBold)

@Composable private fun MenuLine(label: String, summary: String, modifier: Modifier, action: () -> Unit) {
    val colors = assistantPreviewPalette()
    Row(modifier.fillMaxWidth().heightIn(min = 54.dp).clickable(onClick = action).padding(horizontal = 15.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Canvas(Modifier.size(19.dp)) {
            for (i in 0..2) {
                val y = size.height * (.2f + i * .3f)
                drawLine(colors.toolbar, Offset(1f, y), Offset(size.width - 1, y), 1.5.dp.toPx(), StrokeCap.Round)
                drawCircle(colors.toolbar, 2.65.dp.toPx(), Offset(size.width * (if (i == 1) .68f else .30f), y))
                drawCircle(colors.background, 1.25.dp.toPx(), Offset(size.width * (if (i == 1) .68f else .30f), y))
            }
        }
        Text(label, Modifier.weight(1f).padding(start = 9.dp), color = colors.text, fontSize = 14.sp)
        Text(summary, color = colors.toolbar, fontSize = 13.sp)
        DaiyuIcon(DaiyuIcons.ChevronRight, null, tint = colors.toolbar, size = 18.dp)
    }
}

@Composable internal fun IconSample(value: IconAppearance, dark: Boolean, modifier: Modifier, description: String? = null, system: Boolean = false) {
    val context = LocalContext.current
    if (!system && value.needsDrawing(dark)) {
        val image = remember(value, dark) { value.artwork(dark).asImageBitmap() }
        Image(image, description, modifier)
        return
    }
    val entry = value.previewIcon(dark)
    val id = remember(context, entry) { DaiyuIconResources.drawableId(context, entry) }
    Image(painterResource(if (id != 0) id else app.daiyu.android.R.drawable.ic_terminal_mark), description, modifier)
}

@Composable private fun DeskPair(draft: IconAppearance) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        listOf(false, true).forEach { dark ->
            BoxWithConstraints(Modifier.weight(1f).clip(RoundedCornerShape(23.dp))) {
                val side = (maxWidth * .42f).coerceIn(56.dp, 92.dp)
                Column(Modifier.fillMaxWidth().drawBehind {
                    val w = size.width; val h = size.height
                    val gradient = if (dark) listOf(Color(0xff423858), Color(0xff201c33))
                        else listOf(Color(0xffebe6ff), Color(0xffb4a4ec))
                    drawRect(Brush.linearGradient(gradient))
                    val wave = Path().apply {
                        moveTo(0f, h); quadraticTo(w * .48f, h * .25f, w, h * .28f); lineTo(w, h); close()
                    }
                    drawPath(wave, Brush.linearGradient(if (dark) listOf(Color(0xff665398), Color(0xff221e39))
                        else listOf(Color(0xfff8f5ff), Color(0xffb7aaef))))
                    drawPath(wave, Color.White.copy(alpha = if (dark) .15f else .58f), style = androidx.compose.ui.graphics.drawscope.Stroke(1.dp.toPx()))
                    drawPath(Path().apply { moveTo(0f, h * .53f); quadraticTo(w * .55f, h * .55f, w, h)
                        lineTo(0f, h); close() }, Color(0x277657c6))
                }.padding(top = 19.dp, bottom = 17.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    IconSample(draft, dark, Modifier.size(side).testTag(if (dark) "icon-preview:dark" else "icon-preview:light"),
                        if (dark) "深色图标预览" else "浅色图标预览")
                    Text("代鱼", Modifier.padding(top = 7.dp), color = if (dark) Color.White else Color(0xff403751), fontSize = 12.sp)
                }
            }
        }
    }
}

@Composable internal fun IconStyleOptions(id: String, labels: List<String>, selected: Int, preview: IconAppearance? = null, choose: (Int) -> Unit) {
    val colors = assistantPreviewPalette()
    val shape = RoundedCornerShape(18.dp)
    Row(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        labels.forEachIndexed { index, label ->
            val active = index == selected
            Box(Modifier.weight(1f).clip(shape).background(if (active) colors.soft else settingsCardColor())
                .then(if (active) Modifier.border(1.8.dp, colors.accent, shape) else Modifier)
                .selectable(active, role = Role.RadioButton) { choose(index) }.testTag("icon-swatch:$id:$index"), contentAlignment = Alignment.Center) {
                Column(Modifier.heightIn(min = 48.dp).padding(vertical = 10.dp), verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally) {
                    if (preview != null) IconSample(preview.copy(style = index), colors.dark, Modifier.padding(bottom = 7.dp).size(49.dp))
                    Text(label, color = if (active) colors.accent else colors.text, fontSize = 12.sp)
                }
                if (active && preview != null) Box(Modifier.align(Alignment.TopEnd).padding(5.dp).size(19.dp)
                    .background(colors.primary, CircleShape).border(1.5.dp, settingsCardColor(), CircleShape), contentAlignment = Alignment.Center) {
                    DaiyuIcon(DaiyuIcons.Check, null, tint = colors.onPrimary, size = 12.dp)
                }
            }
        }
    }
}

private val paletteNames = listOf("鸢尾", "海盐", "松石", "琥珀", "蔷薇", "石墨")
@Composable private fun PaletteStrip(id: String, selected: Int, modifier: Modifier = Modifier, dark: Boolean = false, choose: (Int) -> Unit) {
    val colors = assistantPreviewPalette()
    Row(modifier.fillMaxWidth().selectableGroup().padding(horizontal = 9.dp, vertical = 10.dp)) {
        paletteNames.forEachIndexed { index, name ->
            val active = index == selected
            val (base, accent) = TerminalDesign.preset(dark, index)
            val tone = Color(base)
            val ink = Color(accent)
            Column(Modifier.weight(1f).selectable(active, role = Role.RadioButton) { choose(index) }
                .testTag("icon-swatch:$id:$index").padding(vertical = 2.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Box(Modifier.size(39.dp).border(1.8.dp, if (active) colors.accent else Color.Transparent, CircleShape)
                    .padding(4.dp).background(Brush.linearGradient(0f to tone, .495f to lerp(tone, ink, .19f), .505f to ink, 1f to ink), CircleShape))
                Text(name, Modifier.padding(top = 4.dp), color = if (active) colors.accent else colors.toolbar, fontSize = 11.sp)
            }
        }
    }
}
