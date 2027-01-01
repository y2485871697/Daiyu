package app.daiyu.android.ui.screens.settings

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.daiyu.android.ui.app.daiyuSwitchColors
import app.daiyu.android.ui.components.settingsOptionCardSurface
import app.daiyu.android.ui.components.usagePalette
import app.daiyu.android.ui.haptics.clickable
import app.daiyu.android.ui.haptics.selectable
import app.daiyu.android.ui.haptics.toggleable
import app.daiyu.android.ui.icons.DaiyuIcon
import app.daiyu.android.ui.icons.DaiyuIcons
import app.daiyu.android.ui.icons.ModelBrandIcon
import app.daiyu.android.ui.icons.modelNameOpticalAlignment
import app.daiyu.android.ui.layout.appWindowSize
import kotlinx.coroutines.delay
import top.yukonga.miuix.kmp.basic.Text

internal fun LazyListScope.fingerprintForm(ui: FingerprintUi) {
    item("intro") {
        val title = when {
            ui.loadFailed -> "指纹库加载失败"
            ui.prompts.isEmpty() -> "正在准备指纹库"
            ui.manual -> "手动采样"
            else -> "准备就绪"
        }
        FingerprintHero(title, manual = ui.manual)
        ModeTabs(ui.manual, ui::switchMode)
    }
    if (ui.manual) {
        items(ui.prompts.size, key = { "prompt-$it" }) { index ->
            SampleCard(index, ui.prompts[index], ui.answers[index]) { ui.answers[index] = it }
        }
    } else item("automatic") { AutoCard(ui) }
    if (ui.library.isNotEmpty()) item("library") {
        val focus = LocalFocusManager.current
        val colors = usagePalette()
        Row(Modifier.padding(horizontal = 16.dp).fillMaxWidth().settingsOptionCardSurface()
            .clickable(role = Role.Button) { focus.clearFocus(); ui.panel = FingerprintPanel.LIBRARY }
            .heightIn(min = if (appWindowSize().height < 740.dp) 50.dp else 58.dp).padding(horizontal = 17.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            FingerprintMosaic("library", rows = 5, columns = 5, modifier = Modifier.size(25.dp))
            Text("模型指纹库", Modifier.weight(1f), fontSize = 16.sp, color = colors.text)
            DaiyuIcon(DaiyuIcons.ChevronRight, null, tint = colors.toolbar, size = 18.dp)
        }
    }
}

@Composable
private fun ModeTabs(manual: Boolean, onSelect: (Boolean) -> Unit) {
    val colors = usagePalette()
    val focus = LocalFocusManager.current
    val shape = RoundedCornerShape(13.dp)
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 12.dp)
        .background(colors.line.copy(alpha = .58f), RoundedCornerShape(17.dp)).padding(4.dp)) {
        val left by animateDpAsState(if (manual) maxWidth / 2 else 0.dp, tween(230), label = "fingerprint-tab")
        Box(Modifier.matchParentSize()) {
            Spacer(Modifier.offset(x = left).fillMaxHeight().fillMaxWidth(.5f).shadow(1.dp, shape)
                .background(settingsCardColor(), shape))
        }
        Row(Modifier.fillMaxWidth().selectableGroup()) {
            listOf("自动采样", "手动输入").forEachIndexed { index, label ->
                val active = manual == (index == 1)
                val tint = if (active) colors.onSecondaryContainer else colors.toolbar
                Row(Modifier.weight(1f).clip(shape).selectable(active, role = Role.Tab) {
                    focus.clearFocus(); onSelect(index == 1)
                }.heightIn(min = 42.dp).padding(vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp, Alignment.CenterHorizontally)) {
                    DaiyuIcon(if (index == 0) DaiyuIcons.Model else DaiyuIcons.Edit, null, tint = tint, size = 18.dp)
                    Text(label, color = tint, fontSize = 15.sp,
                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium)
                }
            }
        }
    }
}

@Composable
internal fun FingerprintChip(label: String, modifier: Modifier = Modifier) {
    val colors = usagePalette()
    Text(label, modifier.background(colors.bubble, RoundedCornerShape(9.dp)).padding(horizontal = 9.dp, vertical = 4.dp),
        color = colors.onSecondaryContainer, fontSize = 14.sp, lineHeight = 19.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
}

private val optionInset = 16.dp
private val optionIconSize = 21.dp
private val optionIconGap = 10.dp

@Composable
private fun AutoCard(ui: FingerprintUi) {
    val colors = usagePalette()
    val model = ui.choice
    val switchColors = daiyuSwitchColors().copy(
        checkedTrackColor = colors.primary,
        checkedBorderColor = colors.primary,
        checkedThumbColor = colors.onPrimary,
    )
    Column(Modifier.padding(horizontal = 16.dp).padding(bottom = 12.dp).fillMaxWidth().settingsOptionCardSurface()) {
        Column(Modifier.fillMaxWidth().testTag("fingerprint-model").clickable(role = Role.Button) {
            ui.panel = FingerprintPanel.MODEL
        }.padding(horizontal = optionInset, vertical = 13.dp)) {
            Text("检测模型", color = colors.toolbar, fontSize = 14.sp, lineHeight = 20.sp)
            Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(optionIconGap)) {
                if (model == null) DaiyuIcon(DaiyuIcons.Model, null, tint = colors.accent, size = optionIconSize)
                // Brand marks fill more of their viewBox than the outline icons below.
                else ModelBrandIcon(model.selection.record.id, Modifier.size(optionIconSize).padding(1.dp),
                    model.selection.record.displayName, tint = colors.accent, providerName = model.providerName)
                Text(model?.selection?.record?.displayName ?: "选择模型",
                    Modifier.weight(1f).then(if (model == null) Modifier else Modifier.modelNameOpticalAlignment()),
                    color = colors.text, fontSize = 17.sp, fontWeight = FontWeight.Medium,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (model != null) FingerprintChip(model.providerName, Modifier.widthIn(max = 102.dp))
                DaiyuIcon(DaiyuIcons.ChevronDown, null, tint = colors.toolbar, size = 18.dp)
            }
        }
        val adjustable = ui.efforts.isNotEmpty()
        OptionRow("思考深度", DaiyuIcons.Reasoning, Modifier.clickable(enabled = adjustable, role = Role.Button) {
            ui.panel = FingerprintPanel.EFFORT
        }) {
            Text(if (adjustable) ui.effort.displayName else "关闭", fontSize = 15.sp, color = colors.onSecondaryContainer)
            if (adjustable) DaiyuIcon(DaiyuIcons.ChevronRight, null, Modifier.padding(start = 5.dp),
                tint = colors.toolbar, size = 17.dp)
        }
        OptionRow("采样次数", DaiyuIcons.Context, info = { ui.panel = FingerprintPanel.COUNT }) {
            StepButton(false, ui.count > 1) { ui.count = (ui.count - 1).coerceAtLeast(1) }
            Text("${ui.count} 次", Modifier.widthIn(min = 38.dp), color = colors.text, fontSize = 15.sp,
                textAlign = TextAlign.Center)
            StepButton(true, ui.count < 3) { ui.count = (ui.count + 1).coerceAtMost(3) }
        }
        OptionRow("并行采样", DaiyuIcons.Branch, Modifier.toggleable(ui.parallel, role = Role.Switch) { ui.parallel = it }) {
            SettingsSwitch(ui.parallel, null, colors = switchColors)
        }
        OptionRow("分词器探测", DaiyuIcons.Locate, Modifier.toggleable(ui.probe, role = Role.Switch) { ui.probe = it },
            info = { ui.panel = FingerprintPanel.TOKENIZER }) {
            SettingsSwitch(ui.probe, null, colors = switchColors)
        }
    }
}

@Composable
private fun OptionRow(title: String, icon: ImageVector, modifier: Modifier = Modifier,
    info: (() -> Unit)? = null, content: @Composable RowScope.() -> Unit) {
    val colors = usagePalette()
    val height = appWindowSize().height
    val rowHeight = when { height <= 710.dp -> 48.dp; height > 905.dp -> 61.dp; else -> 54.dp }
    Spacer(Modifier.fillMaxWidth().padding(horizontal = 17.dp).height(1.dp).background(modelDividerColor()))
    Row(modifier.fillMaxWidth().heightIn(min = rowHeight).padding(horizontal = optionInset),
        verticalAlignment = Alignment.CenterVertically) {
        DaiyuIcon(icon, null, tint = colors.accent, size = optionIconSize)
        Row(Modifier.weight(1f).padding(start = optionIconGap), verticalAlignment = Alignment.CenterVertically) {
            Text(title, Modifier.weight(1f, fill = false), color = colors.text, fontSize = 15.sp, lineHeight = 22.sp)
            if (info != null) Box(Modifier.size(33.dp, 42.dp).clip(CircleShape).clickable(role = Role.Button, onClick = info),
                contentAlignment = Alignment.Center) {
                DaiyuIcon(DaiyuIcons.Info, "${title}说明", tint = colors.toolbar, size = 17.dp)
            }
        }
        content()
    }
}

@Composable
private fun StepButton(plus: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val colors = usagePalette()
    Box(Modifier.size(39.dp, 46.dp).clip(RoundedCornerShape(12.dp)).semantics {
        contentDescription = if (plus) "增加次数" else "减少次数"
    }.clickable(enabled = enabled, role = Role.Button, onClick = onClick), contentAlignment = Alignment.Center) {
        Box(Modifier.size(29.dp).alpha(if (enabled) 1f else .4f).background(colors.bubble, RoundedCornerShape(10.dp)),
            contentAlignment = Alignment.Center) {
            if (plus) DaiyuIcon(DaiyuIcons.Add, null, tint = colors.onSecondaryContainer, size = 19.dp)
            else Spacer(Modifier.size(11.dp, 1.6.dp).background(colors.onSecondaryContainer, CircleShape))
        }
    }
}

@Suppress("DEPRECATION")
@Composable
private fun SampleCard(index: Int, prompt: String, answer: String, onAnswer: (String) -> Unit) {
    val colors = usagePalette()
    val number = index + 1
    val clipboard = LocalClipboardManager.current
    var expanded by rememberSaveable(prompt) { mutableStateOf(false) }
    var copyStatus by remember { mutableStateOf<String?>(null) }
    var focused by remember { mutableStateOf(false) }
    LaunchedEffect(copyStatus) {
        if (copyStatus != null) { delay(1500); copyStatus = null }
    }
    Column(Modifier.padding(horizontal = 16.dp).padding(bottom = 12.dp).fillMaxWidth()
        .settingsOptionCardSurface().padding(horizontal = 15.dp).padding(top = 5.dp, bottom = 15.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            val filled = answer.isNotBlank()
            Box(Modifier.size(26.dp).background(if (filled) colors.accent else colors.bubble, RoundedCornerShape(9.dp)),
                contentAlignment = Alignment.Center) {
                Text("$number", color = if (filled) colors.onPrimary else colors.onSecondaryContainer,
                    fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            }
            Text("采样提示词", Modifier.weight(1f).padding(start = 9.dp), color = colors.text,
                fontSize = 16.sp, fontWeight = FontWeight.Medium)
            Row(Modifier.clip(RoundedCornerShape(10.dp)).clickable(role = Role.Button,
                onClickLabel = "复制第 $number 组提示词") {
                copyStatus = try {
                    clipboard.setText(AnnotatedString(prompt))
                    "已复制"
                } catch (_: RuntimeException) { "复制失败" }
            }.heightIn(min = 48.dp).padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                DaiyuIcon(if (copyStatus == "已复制") DaiyuIcons.Check else DaiyuIcons.Copy, null,
                    tint = colors.onSecondaryContainer, size = 17.dp)
                Text(copyStatus ?: "复制", fontSize = 14.sp, color = colors.onSecondaryContainer)
            }
        }
        val shape = RoundedCornerShape(14.dp)
        val rotation by animateFloatAsState(if (expanded) 180f else 0f, label = "prompt-expand")
        Row(Modifier.fillMaxWidth().clip(shape).background(colors.bubble.copy(alpha = .68f))
            .clickable(role = Role.Button, onClickLabel = if (expanded) "收起提示词" else "展开提示词") {
                expanded = !expanded
            }.animateContentSize().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(prompt, Modifier.weight(1f).padding(end = 8.dp), fontSize = 14.sp, lineHeight = 22.sp,
                maxLines = if (expanded) Int.MAX_VALUE else 2, overflow = TextOverflow.Ellipsis, color = colors.text)
            DaiyuIcon(DaiyuIcons.ChevronDown, null, Modifier.rotate(rotation), tint = colors.toolbar, size = 17.dp)
        }
        Row(Modifier.fillMaxWidth().padding(top = 10.dp).border(1.dp, if (focused) colors.accent else colors.line, shape)) {
            BasicTextField(value = answer, onValueChange = { onAnswer(it.take(36_000)) }, minLines = 3, maxLines = 6,
                modifier = Modifier.weight(1f).testTag("fingerprint-answer-$number").onFocusChanged { focused = it.isFocused }
                    .semantics { contentDescription = "第 $number 组模型回答" }.padding(start = 13.dp, top = 11.dp, bottom = 11.dp),
                cursorBrush = SolidColor(colors.accent), textStyle = TextStyle(color = colors.text, fontSize = 15.sp, lineHeight = 23.sp),
                decorationBox = { inner ->
                    Box {
                        if (answer.isEmpty()) Text("模型回答", color = colors.toolbar, fontSize = 15.sp, lineHeight = 23.sp)
                        inner()
                    }
                })
            if (answer.isNotEmpty()) Box(Modifier.size(42.dp).clip(CircleShape).clickable(role = Role.Button) { onAnswer("") },
                contentAlignment = Alignment.Center) {
                DaiyuIcon(DaiyuIcons.Close, "清空第 $number 组回答", tint = colors.toolbar, size = 18.dp)
            }
        }
    }
}

@Composable
internal fun FingerprintActions(ui: FingerprintUi, onStart: () -> Unit, onAdjust: () -> Unit, onReload: () -> Unit) {
    val colors = usagePalette()
    val run = ui.progress
    ui.error?.let { message ->
        Text(message, Modifier.fillMaxWidth().padding(top = 8.dp), color = colors.text,
            fontSize = 15.sp, textAlign = TextAlign.Center)
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 13.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        when {
            ui.loadFailed -> Action("重新加载", onReload)
            run != null -> Action(if (run.stopping) "正在停止" else "停止检测", ui::stop,
                secondary = true, enabled = !run.stopping)
            ui.report != null -> {
                Action("调整参数", onAdjust, secondary = true)
                Action("再次检测", onStart)
            }
            ui.manual -> {
                val count = ui.answers.count { it.isNotBlank() }
                Action("分析指纹", onStart, enabled = count > 0, scan = true, badge = if (count > 0) "$count 组" else null)
            }
            else -> Action("开始检测", onStart, enabled = ui.choice != null && ui.prompts.isNotEmpty(), scan = true)
        }
    }
}

@Composable
private fun RowScope.Action(title: String, onClick: () -> Unit, secondary: Boolean = false,
    enabled: Boolean = true, scan: Boolean = false, badge: String? = null) {
    val colors = usagePalette()
    val ink = if (secondary) colors.onSecondaryContainer else colors.onPrimary
    Row(Modifier.weight(1f).alpha(if (enabled) 1f else .48f).clip(RoundedCornerShape(18.dp))
        .background(if (secondary) colors.line.copy(alpha = .65f) else colors.primary)
        .clickable(enabled = enabled, role = Role.Button, onClick = onClick).heightIn(min = 53.dp).padding(8.dp),
        horizontalArrangement = Arrangement.spacedBy(9.dp, Alignment.CenterHorizontally), verticalAlignment = Alignment.CenterVertically) {
        if (scan) FingerprintScanIcon(ink)
        Text(title, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = ink)
        if (badge != null) Text(badge, Modifier.background(ink.copy(alpha = .18f), CircleShape)
            .padding(horizontal = 9.dp, vertical = 2.dp), color = ink, fontSize = 14.sp)
    }
}
