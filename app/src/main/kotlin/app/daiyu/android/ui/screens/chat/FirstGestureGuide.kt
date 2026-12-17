package app.daiyu.android.ui.screens.chat

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.withResumed
import app.daiyu.android.ui.components.DaiyuDialog
import app.daiyu.android.ui.haptics.clickable
import app.daiyu.android.ui.icons.ChatPreviewIcons
import app.daiyu.android.ui.icons.DaiyuIcons

internal enum class GuideStep(val title: String, val detail: String, val target: String) {
    SPEED("长按思考按钮，切换速度", "使用 GPT 时，长按输入框下方的思考按钮，\n可在标准、Fast 和 Ultra 之间切换。", "思考按钮"),
    PICKER("点一下图标，也能调速", "轻点思考按钮，打开弹窗。\n点中间的图标调速度，拖动滑块调深度。", "弹窗里的速度图标"),
    STOP("长按即可停止任务", "长按右下角的任务按钮，无需先暂停。\n轻点可以暂停或继续，长按都能停止。", "右下角的任务按钮"),
    VOICE("长按语音按钮，切换功能", "长按输入框底部中间的圆点，\n再选择语音输入、语音对话等可用功能。", "语音按钮"),
    AGENT("单独调整子代理的思考深度", "在「本会话协作」里，找到子代理卡片。\n长按卡片上的模型名称，打开思考设置。", "子代理卡片上的模型名称"),
    CALL("通话中也能调整思考深度", "在语音对话里，长按左上角的模型名称，\n不用挂断，就能调整思考深度。", "通话模型名称"),
    WORKSPACE("向上轻扫，打开工作区", "输入框为空时，从输入框向上滑，\n就能查看或切换当前会话的工作目录。", "空白输入框"),
}

internal val GuideInk = Color(0xff36333f)
internal val GuideAccent = Color(0xff816695)
internal val GuideSoft = Color(0xfff3eff6)

@Composable
internal fun FirstGestureGuide(onShown: () -> Unit = {}, onFinish: () -> Unit) {
    var page by rememberSaveable { mutableIntStateOf(0) }
    var replay by remember { mutableIntStateOf(0) }
    val steps = GuideStep.entries
    val step = steps[page]
    val last = page == steps.lastIndex
    DaiyuDialog(onDismissRequest = onFinish, properties = DialogProperties(
        dismissOnClickOutside = false, usePlatformDefaultWidth = false)) {
        // Count an actual foreground presentation, not a queued or failed mode choice.
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        LaunchedEffect(lifecycle) { lifecycle.withResumed { onShown() } }
        Column(Modifier.padding(horizontal = 15.dp, vertical = 12.dp).widthIn(max = 384.dp)
            .fillMaxWidth().clip(RoundedCornerShape(31.dp)).background(Color.White)
            .testTag("first-guide").pointerInput(page) {
                var dx = 0f
                detectHorizontalDragGestures(onDragStart = { dx = 0f }, onDragEnd = {
                    if (dx > 48.dp.toPx() && page > 0) page--
                    else if (dx < -48.dp.toPx() && page < steps.lastIndex) page++
                }) { _, delta -> dx += delta }
            }.verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.fillMaxWidth().background(Brush.verticalGradient(
                listOf(Color(0xffeee7f4), Color(0xfff4edf7), Color.White)))) {
                GuideSky()
                Column {
                    Row(Modifier.fillMaxWidth().height(52.dp).padding(start = 22.dp, end = 10.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text("手势指南", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = GuideAccent)
                        Text("  ${page + 1} / ${steps.size}", fontSize = 12.sp, color = GuideAccent)
                        Spacer(Modifier.weight(1f))
                        Text(if (last) "完成" else "跳过", color = GuideAccent, fontSize = 14.sp,
                            modifier = Modifier.testTag("guide-skip").clickable(role = Role.Button, onClick = onFinish).padding(13.dp))
                    }
                    // Only the miniature artwork scales. The instructions keep the user's type size.
                    BoxWithConstraints(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        val density = LocalDensity.current
                        val scale = (maxWidth / 340.dp).coerceAtMost(1f)
                        CompositionLocalProvider(LocalDensity provides Density(density.density * scale, 1f)) {
                            key(step, replay) { GesturePractice(step) }
                        }
                    }
                }
            }
            Text(step.title, Modifier.testTag("guide-title").padding(horizontal = 12.dp), color = GuideInk,
                fontSize = 21.sp, lineHeight = 30.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
            Text(step.detail, Modifier.padding(horizontal = 12.dp, vertical = 8.dp), color = Color(0xff706779),
                fontSize = 14.sp, lineHeight = 23.sp, textAlign = TextAlign.Center)
            Row(verticalAlignment = Alignment.CenterVertically) {
                steps.forEachIndexed { i, item ->
                    Box(Modifier.size(26.dp, 43.dp).semantics { contentDescription = "第${i+1}步：${item.title}" }
                        .clickable(role = Role.Button) { page = i }, contentAlignment = Alignment.Center) {
                        Box(Modifier.size(if (i == page) 19.dp else 6.dp, 6.dp)
                            .background(if (i == page) GuideAccent else Color(0xffded7e4), CircleShape))
                    }
                }
            }
            Row(Modifier.fillMaxWidth().padding(start = 18.dp, end = 18.dp, top = 4.dp, bottom = 20.dp),
                horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                GuideButton("重播", if (page == 0) Modifier.weight(1f) else Modifier.width(49.dp),
                    icon = DaiyuIcons.Refresh, iconOnly = page != 0, tag = "guide-replay") { replay++ }
                if (page > 0) GuideButton("上一步", Modifier.weight(1f), tag = "guide-back") { page-- }
                GuideButton(if (last) "开始使用" else "下一步", Modifier.weight(1.55f), primary = true,
                    icon = if (last) DaiyuIcons.Check else ChatPreviewIcons.ChevronRight, tag = "guide-next") {
                    if (last) onFinish() else page++
                }
            }
        }
    }
}

@Composable
private fun GuideButton(label: String, modifier: Modifier, tag: String, primary: Boolean = false,
    icon: ImageVector? = null, iconOnly: Boolean = false, onClick: () -> Unit) {
    val tint = if (primary) Color.White else GuideAccent
    Row(modifier.heightIn(min = 49.dp).clip(CircleShape)
        .background(if (primary) Color(0xff8f7d9e) else GuideSoft).testTag(tag)
        .clickable(role = Role.Button, onClick = onClick), horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically) {
        if (icon != null && !primary) Icon(icon, if (iconOnly) label else null, Modifier.size(19.dp), tint = tint)
        if (!iconOnly) Text(label, color = tint, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
        if (icon != null && primary) Icon(icon, null, Modifier.size(18.dp), tint = tint)
    }
}

@Composable
private fun BoxScope.GuideSky() {
    Canvas(Modifier.matchParentSize()) {
        rotate(-17f) { drawOval(Color.White.copy(alpha = .8f), Offset(-size.width * .1f, size.height * .23f),
            androidx.compose.ui.geometry.Size(size.width * 1.2f, size.height * .54f), style = Stroke(1.dp.toPx())) }
        for (i in 0..9) {
            val p = Offset(size.width * (if (i % 2 == 0) .08f else .92f) + (i % 3 - 1) * 12.dp.toPx(),
                size.height * (.2f + i * .055f))
            val tint = if (i % 3 == 0) Color.White else Color(0xffb9a1cc)
            if (i % 3 == 1) {
                val v = Offset(0f, 6.dp.toPx()); val h = Offset(4.dp.toPx(), 0f)
                drawLine(tint, p-v, p+v, 2.dp.toPx()); drawLine(tint, p-h, p+h, 2.dp.toPx())
            } else drawCircle(tint, 2.dp.toPx(), p)
        }
    }
}
