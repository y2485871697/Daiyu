package app.daiyu.android.ui.screens.chat

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.daiyu.android.R
import app.daiyu.android.model.GptSpeedMode
import app.daiyu.android.ui.components.ChatThinkingSpeedIcon
import app.daiyu.android.ui.haptics.clickable
import app.daiyu.android.ui.icons.ChatPreviewIcons
import app.daiyu.android.ui.icons.DaiyuIcons
import kotlin.math.roundToInt

private val card = RoundedCornerShape(24.dp)
private val speedModes = listOf(GptSpeedMode.NORMAL, GptSpeedMode.FAST, GptSpeedMode.ULTRA_FAST)
private val speedNames = listOf("标准", "Fast", "Ultra")
private val depths = listOf("极低", "低", "中等", "高", "极高")
private fun Modifier.paper() = width(302.dp).shadow(10.dp, card, clip = false).background(Color.White, card)

@Composable
internal fun SpeedScene(demo: GuidePractice) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            speedNames.forEachIndexed { i, name ->
                if (i > 0) Icon(ChatPreviewIcons.ChevronRight, null, Modifier.size(21.dp), tint = Color(0xffb9a7c7))
                val selected = demo.speed == i
                Column(Modifier.width(60.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    val colors = if (selected) listOf(Color(0xffceb7dd), GuideAccent) else listOf(Color.White, Color(0xffe4d9ea))
                    Box(Modifier.size(43.dp).shadow(3.dp, CircleShape).background(Brush.linearGradient(colors)),
                        contentAlignment = Alignment.Center) {
                        ChatThinkingSpeedIcon(speedModes[i], if (selected) Color.White else GuideAccent, Modifier.size(24.dp))
                    }
                    Text(name, fontSize = 12.sp, lineHeight = 18.sp, fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                        color = if (selected) GuideInk else GuideAccent)
                }
            }
        }
        if (demo.step == GuideStep.PICKER) DepthScene(demo) else PracticeComposer(demo, Modifier)
    }
}

@Composable
internal fun PracticeComposer(demo: GuidePractice, modifier: Modifier) {
    fun Modifier.target(step: GuideStep) = if (step == demo.step) practiceTarget(demo) else this
    val tools = Modifier.size(39.dp)
    Column(modifier.target(GuideStep.WORKSPACE).paper().padding(horizontal = 11.dp, vertical = 10.dp)) {
        Row(Modifier.padding(5.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            Icon(DaiyuIcons.Model, null, Modifier.size(14.dp), tint = GuideInk)
            Text("GPT-5", color = GuideInk, fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium)
            Icon(ChatPreviewIcons.Chevron, null, Modifier.size(12.dp), tint = GuideInk)
            Spacer(Modifier.weight(1f))
            Text("0%", color = GuideAccent, fontSize = 11.sp, lineHeight = 16.sp)
        }
        Text("给代鱼发消息，或使用 @ 和 / 引用", Modifier.padding(horizontal = 5.dp, vertical = 11.dp),
            fontSize = 13.sp, lineHeight = 20.sp, color = Color(0xffa196ab))
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            Row(Modifier.align(Alignment.CenterStart), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                Icon(ChatPreviewIcons.Attach, null, tools.padding(8.dp), tint = GuideInk)
                ChatThinkingSpeedIcon(speedModes[demo.speed], GuideAccent, tools.target(GuideStep.SPEED).padding(7.dp))
                Image(painterResource(R.drawable.ic_daiyu_cat_mark), null,
                    tools.padding(8.dp).background(GuideSoft, CircleShape).padding(2.dp), colorFilter = ColorFilter.tint(GuideAccent))
            }
            Box(tools.target(GuideStep.VOICE).padding(9.dp).background(Color(0xffe5e0ee), CircleShape)
                .padding(3.dp).background(Color(0xff4b4357), CircleShape))
            val control = demo.step == GuideStep.STOP && !demo.stopped
            val icon = when { !control -> ChatPreviewIcons.Send; demo.paused -> ChatPreviewIcons.Play; else -> ChatPreviewIcons.Pause }
            val end = tools.align(Alignment.CenterEnd)
            Icon(icon, null, (if (control) end.target(GuideStep.STOP) else end).padding(5.dp)
                .background(if (control) GuideAccent else GuideSoft, CircleShape).padding(5.dp),
                tint = if (control) Color.White else GuideAccent)
        }
    }
}

@Composable
private fun DepthScene(demo: GuidePractice) {
    Column(Modifier.paper().padding(horizontal = 20.dp, vertical = 11.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text("调整思考深度", color = GuideInk, fontSize = 16.sp, lineHeight = 22.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(8.dp))
        val icon = Modifier.size(42.dp)
        ChatThinkingSpeedIcon(speedModes[demo.speed], GuideAccent,
            (if (demo.step == GuideStep.PICKER) icon.practiceTarget(demo) else icon).padding(6.dp))
        Text(depths[demo.depth], Modifier.padding(vertical = 5.dp), fontSize = 16.sp, lineHeight = 21.sp, color = GuideInk)
        fun depth(x: Float, width: Int) { demo.depth = (x * 4 / width.coerceAtLeast(1)).roundToInt().coerceIn(0, 4) }
        Box(Modifier.fillMaxWidth().height(26.dp).background(GuideSoft, CircleShape)
            .pointerInput(demo) { detectTapGestures { depth(it.x, size.width) } }
            .pointerInput(demo) { detectDragGestures { change, _ -> depth(change.position.x, size.width) } }) {
            Box(Modifier.fillMaxHeight().fillMaxWidth(.10f + .225f * demo.depth)
                .background(Brush.horizontalGradient(listOf(GuideAccent, Color(0xffb39bc8))), CircleShape))
            Row(Modifier.fillMaxSize().padding(horizontal = 3.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween) {
                repeat(5) { i ->
                    Box(Modifier.size(20.dp), contentAlignment = Alignment.Center) {
                        if (demo.depth == i) {
                            Box(Modifier.size(18.dp).background(Color(0xfffff9dc), CircleShape))
                            Box(Modifier.offset(3.dp, (-2).dp).size(14.dp).background(Color(0xffb39bc8), CircleShape))
                        } else Box(Modifier.size(6.dp).background(if (i < demo.depth) Color.White else Color(0xffc7bbd2), CircleShape))
                    }
                }
            }
        }
    }
}

@Composable
internal fun AgentScene(demo: GuidePractice) {
    Column(Modifier.paper().padding(18.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("本会话协作", Modifier.weight(1f), fontWeight = FontWeight.SemiBold, fontSize = 17.sp, color = GuideInk)
            Icon(ChatPreviewIcons.Attach, null, Modifier.size(20.dp), tint = GuideInk)
        }
        Column(Modifier.fillMaxWidth().practiceTarget(demo, 15).background(GuideSoft, RoundedCornerShape(15.dp)).padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                Icon(DaiyuIcons.Assistant, null, Modifier.size(20.dp), tint = GuideAccent)
                Text("资料助手", color = GuideInk, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                Text("执行", Modifier.weight(1f), color = GuideAccent, fontSize = 11.sp)
                Icon(ChatPreviewIcons.More, null, Modifier.size(18.dp), tint = GuideAccent)
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                Icon(DaiyuIcons.Model, null, Modifier.size(16.dp), tint = GuideInk)
                Text("GPT-5", Modifier.weight(1f), fontSize = 14.sp, color = GuideInk)
                Text("中等", fontSize = 12.sp, color = GuideAccent)
                Icon(ChatPreviewIcons.Thought, null, Modifier.size(19.dp), tint = GuideAccent)
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("自动委派", Modifier.weight(1f), fontSize = 12.sp, color = GuideAccent)
            Box(Modifier.size(28.dp, 16.dp).background(GuideAccent, CircleShape).padding(2.dp), contentAlignment = Alignment.CenterEnd) {
                Box(Modifier.size(12.dp).background(Color.White, CircleShape))
            }
        }
    }
}

@Composable
internal fun PracticeWave(count: Int) {
    Row(horizontalArrangement = Arrangement.spacedBy(3.dp), verticalAlignment = Alignment.CenterVertically) {
        repeat(count) { i -> Box(Modifier.size(4.dp, (6 + i * 13 % (count + 5)).dp).background(GuideAccent, CircleShape)) }
    }
}

@Composable
internal fun CallScene(demo: GuidePractice) {
    Column(Modifier.paper().padding(19.dp), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(30.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.practiceTarget(demo).padding(horizontal = 13.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("GPT-5 ", color = GuideInk, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                Icon(ChatPreviewIcons.Chevron, null, Modifier.size(12.dp), tint = GuideInk)
            }
            Text("    •  00:16", Modifier.weight(1f), fontSize = 11.sp, color = GuideAccent)
            Icon(ChatPreviewIcons.Chevron, null, Modifier.size(17.dp), tint = GuideAccent)
        }
        PracticeWave(23)
        Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
            listOf(DaiyuIcons.Voice, DaiyuIcons.Call, DaiyuIcons.Speak).forEachIndexed { i, icon ->
                Icon(icon, null, Modifier.size(36.dp).background(if (i == 1) Color(0xffe88590) else GuideSoft, CircleShape)
                    .padding(8.dp), tint = if (i == 1) Color.White else GuideInk)
            }
        }
    }
}

@Composable
internal fun PracticeResult(demo: GuidePractice) {
    val reveal = remember { Animatable(0f) }
    LaunchedEffect(Unit) { reveal.animateTo(1f, tween(300)) }
    Column(Modifier.testTag("guide-result").graphicsLayer {
        alpha = reveal.value
        translationY = 36.dp.toPx() * (1f - reveal.value)
    }, horizontalAlignment = Alignment.CenterHorizontally) {
        when (demo.step) {
            GuideStep.AGENT, GuideStep.CALL -> DepthScene(demo)
            GuideStep.VOICE -> Choices(demo, "语音功能", listOf("语音输入" to DaiyuIcons.Voice,
                "语音对话" to DaiyuIcons.Speak, "豆包实时通话" to DaiyuIcons.Call))
            else -> Choices(demo, "会话工作区", listOf("代鱼" to DaiyuIcons.Folder, "旅行计划" to DaiyuIcons.Folder))
        }
        Text("返回练习", Modifier.clickable { demo.manual = true; demo.panel = false }.padding(10.dp),
            color = GuideAccent, fontSize = 13.sp)
    }
}

@Composable
private fun Choices(demo: GuidePractice, title: String, items: List<Pair<String, ImageVector>>) {
    Column(Modifier.paper().padding(15.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(title, fontSize = 17.sp, lineHeight = 26.sp, fontWeight = FontWeight.SemiBold, color = GuideInk)
        Spacer(Modifier.height(9.dp))
        items.forEachIndexed { i, (label, icon) ->
            val active = demo.selection == i
            Row(Modifier.fillMaxWidth().height(44.dp).background(if (active) GuideSoft else Color.White, RoundedCornerShape(12.dp))
                .clickable { demo.selection = i }.padding(horizontal = 13.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Icon(icon, null, Modifier.size(20.dp), tint = GuideAccent)
                Text(label, Modifier.weight(1f), fontSize = 14.sp, color = if (active) GuideAccent else GuideInk)
                if (active) Icon(DaiyuIcons.Check, null, Modifier.size(17.dp), tint = GuideAccent)
            }
        }
    }
}
