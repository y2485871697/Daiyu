package app.daiyu.android.ui.screens.chat

import android.animation.ValueAnimator
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import app.daiyu.android.ui.haptics.combinedClickable
import app.daiyu.android.ui.icons.ChatPreviewIcons
import app.daiyu.android.ui.icons.DaiyuIcons
import kotlinx.coroutines.delay

/** Deliberately owns no chat callbacks. Touching the miniature takes over from playback. */
@Stable
internal class GuidePractice(val step: GuideStep) {
    val finger = Animatable(0f)
    var manual by mutableStateOf(false)
    var panel by mutableStateOf(false)
    var speed by mutableIntStateOf(if (step == GuideStep.PICKER) 1 else 0)
    var depth by mutableIntStateOf(2)
    var selection by mutableIntStateOf(0)
    var stopped by mutableStateOf(false)
    var paused by mutableStateOf(true)
    var hint by mutableStateOf("")

    fun act() {
        hint = ""
        when (step) {
            GuideStep.SPEED, GuideStep.PICKER -> speed = (speed + 1) % 3
            GuideStep.STOP -> stopped = true
            else -> panel = true
        }
    }

    fun tap() {
        when (step) {
            GuideStep.PICKER -> act()
            GuideStep.STOP -> {
                if (stopped) { paused = true; stopped = false } else paused = !paused
                hint = if (paused) "长按三角按钮，停止任务" else "任务已继续，轻点按钮可再次暂停"
            }
            GuideStep.WORKSPACE -> hint = "从输入框内向上滑动"
            else -> hint = "按住久一点试试"
        }
    }

    suspend fun play() {
        if (ValueAnimator.areAnimatorsEnabled()) {
            delay(360)
            repeat(if (step == GuideStep.SPEED) 2 else 1) { pass ->
                if (pass > 0) delay(900)
                finger.snapTo(0f)
                finger.animateTo(1f, tween(if (step == GuideStep.PICKER) 910 else 1480, easing = LinearEasing))
                act()
            }
            if (step == GuideStep.VOICE) { delay(850); selection = 1 }
            delay(if (panel) 2400 else 1700)
            panel = false
            stopped = false
            selection = 0
            speed = if (step == GuideStep.PICKER) 1 else 0
        }
        hint = when (step) {
            GuideStep.PICKER -> "轻点中间的图标试试"
            GuideStep.WORKSPACE -> "试试向上滑动输入框"
            else -> "试试长按${step.target}"
        }
    }
}

@Composable
internal fun GesturePractice(step: GuideStep) {
    val demo = remember(step) { GuidePractice(step) }
    LaunchedEffect(demo, demo.manual) { if (!demo.manual) demo.play() }
    Box(Modifier.size(340.dp, 267.dp).pointerInput(demo) {
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            demo.manual = true
        }
    }, contentAlignment = Alignment.Center) {
        if (demo.panel) {
            PracticeResult(demo)
        } else {
            when (step) {
                GuideStep.SPEED, GuideStep.PICKER -> SpeedScene(demo)
                GuideStep.AGENT -> AgentScene(demo)
                GuideStep.CALL -> CallScene(demo)
                else -> {
                    PracticeComposer(demo, Modifier.offset(y = 23.dp))
                    if (step == GuideStep.WORKSPACE) {
                        Column(Modifier.offset(y = (-31).dp), horizontalAlignment = Alignment.CenterHorizontally) {
                            Icon(ChatPreviewIcons.ChevronUp, null, Modifier.size(32.dp), tint = GuideAccent)
                            Box(Modifier.offset(y = (-15).dp).size(3.dp, 83.dp).background(Brush.verticalGradient(
                                listOf(GuideAccent, GuideAccent.copy(alpha = .15f))), CircleShape))
                        }
                    } else {
                        Row(Modifier.offset(y = (-87).dp), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            if (demo.stopped) Icon(DaiyuIcons.Check, null, Modifier.size(18.dp), tint = GuideAccent)
                            else if (step == GuideStep.VOICE) PracticeWave(11)
                            Text(when {
                                step == GuideStep.VOICE -> "语音输入"
                                demo.stopped -> "任务已停止"
                                demo.paused -> "任务已暂停"
                                else -> "正在回复…"
                            }, color = GuideAccent, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                        }
                    }
                }
            }
            if (demo.hint.isNotEmpty()) Text(demo.hint, fontSize = 12.sp, color = GuideAccent,
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 4.dp))
        }
    }
}

internal fun Modifier.practiceTarget(demo: GuidePractice, radius: Int = 28): Modifier {
    val step = demo.step
    val shape = RoundedCornerShape(radius.dp)
    val highlight = testTag("guide-target").zIndex(1f).semantics { contentDescription = step.target }
        .border(2.dp, Color(0xffac92c1), shape).drawWithCache {
            val finger = PathParser().parsePathString(
                "M14 39V9.5C14 2 24.5 2 24.5 9.5V26Q26 21 30 22Q34 22 35 26Q40 21 44 27L45 30Q50 27 53 33C56 40 54 49 51 56L47 64Q46 67 43 67H26Q23 67 21 64L5 42C.5 35 7 30 12 36Z M24.5 25V33 M35 26V34 M45 30V37"
            ).toPath()
            val radiusPx = radius.dp.toPx()
            onDrawWithContent {
                drawRoundRect(GuideAccent.copy(alpha = .15f), cornerRadius = androidx.compose.ui.geometry.CornerRadius(radiusPx),
                    style = Stroke(9.dp.toPx()))
                drawContent()
                if (!demo.manual) {
                    val progress = demo.finger.value
                    if (progress > 0f && progress < 1f) {
                        val press = ((progress - .32f) / .60f).coerceIn(0f, 1f)
                        val approach = (1f - progress / .32f).coerceAtLeast(0f)
                        val x = if (step == GuideStep.AGENT) size.width * .34f else center.x
                        val y = when (step) {
                            GuideStep.WORKSPACE -> center.y - 96.dp.toPx() * press
                            GuideStep.AGENT -> size.height * .73f
                            else -> center.y
                        }
                        translate(x, y) {
                            scale(density, density, Offset.Zero) {
                                drawCircle(GuideAccent.copy(alpha = .14f), 23f + 7f * press, Offset.Zero)
                                drawArc(GuideAccent, -90f, 360f * press, false, Offset(-25f, -25f), Size(50f, 50f),
                                    style = Stroke(2.6f, cap = StrokeCap.Round))
                                val mirror = if (step == GuideStep.STOP) -1f else 1f
                                val zoom = .84f + approach * .12f
                                translate(12f * mirror * approach, 13f * approach) {
                                    scale(mirror * zoom, zoom, Offset.Zero) {
                                        rotate(-18f, Offset.Zero) {
                                            translate(-19f, -7f) {
                                                drawPath(finger, Color.White)
                                                drawPath(finger, GuideAccent, style = Stroke(2f, cap = StrokeCap.Round))
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    if (step == GuideStep.WORKSPACE) return highlight.semantics {
        onClick("打开会话工作区") { demo.manual = true; demo.act(); true }
    }.pointerInput(demo) {
        var distance = 0f
        detectVerticalDragGestures(onDragStart = { distance = 0f }, onDragEnd = {
            if (distance > 28.dp.toPx()) demo.act() else demo.tap()
        }) { _, delta -> distance -= delta }
    }
    return highlight.combinedClickable(interactionSource = null, indication = null, role = Role.Button,
        onLongClickLabel = if (step == GuideStep.PICKER) null else step.title,
        onLongClick = if (step == GuideStep.PICKER) null else ({ demo.manual = true; demo.act() }),
        onClick = { demo.manual = true; demo.tap() })
}
