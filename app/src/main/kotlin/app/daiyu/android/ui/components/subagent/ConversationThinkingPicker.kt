package app.daiyu.android.ui.components.subagent

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.interaction.MutableInteractionSource
import app.daiyu.android.ui.haptics.clickable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import app.daiyu.android.ui.layout.appWindowSize
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.daiyu.android.delegation.ReasoningEffort
import app.daiyu.android.ui.haptics.TouchHaptics
import kotlin.math.roundToInt

@Composable internal fun ConversationThinkingPicker(show: Boolean, effort: ReasoningEffort, options: List<ReasoningEffort>,
    onDismiss: () -> Unit, onEffortChange: (ReasoningEffort) -> Unit,
    speedMode: app.daiyu.android.model.GptSpeedMode? = null, onCycleSpeed: (() -> Unit)? = null, speedEnabled: Boolean = true) {
    if (!show) return
    val colors = conversationAgentColors()
    val subagent = LocalConversationAgentStyle.current
    val choices = if (subagent) options else options.filter { it != ReasoningEffort.DEFAULT }
    if (choices.isEmpty()) return
    var selected by remember(show, effort, choices) {
        mutableIntStateOf(choices.indexOf(effort))
    }
    val maxHeight = (appWindowSize().height - 50.dp).coerceAtLeast(0.dp)
    ConversationAgentTypography {
        ConversationAgentSheet(onDismiss, radius = 28, modifier = Modifier.heightIn(max = maxHeight)) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 22.dp).padding(top = 22.dp, bottom = 24.dp).verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally) {
                Text("调整思考深度", fontSize = 20.sp, lineHeight = 28.sp, fontWeight = FontWeight.Medium,
                    modifier = Modifier.fillMaxWidth().testTag(if (subagent) "subagent-thinking-title" else "chat-thinking-title").padding(bottom = 19.dp),
                    textAlign = TextAlign.Center, color = colors.text)
                val speedClick = onCycleSpeed?.takeIf { speedMode != null }
                Box(Modifier.size(48.dp).testTag("chat-thinking-speed")
                    .then(if (speedClick != null) Modifier.clickable(enabled = speedEnabled, role = Role.Button,
                        interactionSource = remember { MutableInteractionSource() }, indication = null,
                        onClickLabel = "切换 GPT 速度", onClick = speedClick) else Modifier),
                    contentAlignment = Alignment.Center) {
                    app.daiyu.android.ui.components.ChatThinkingSpeedIcon(speedMode,
                        tint = colors.primary, modifier = Modifier.size(36.dp).testTag("chat-thinking-speed-icon"))
                }
                Text(choices.getOrNull(selected)?.displayName ?: effort.displayName, fontSize = 22.sp,
                    lineHeight = 30.sp, fontWeight = FontWeight(450), color = colors.text,
                    modifier = Modifier.testTag(if (subagent) "subagent-thinking-value" else "chat-thinking-value").padding(top = 8.dp, bottom = 13.dp))
                if (choices.size > 1) {
                    if (subagent) ConversationDepthSlider(selected, choices.lastIndex, { selected = it }, { index ->
                        if (choices[index] != effort) onEffortChange(choices[index])
                    })
                    else ConversationDepthSlider(selected, choices.lastIndex, { index ->
                        if (choices[index] != effort) onEffortChange(choices[index])
                    }, {})
                }
            }
        }
    }
}

/** .depth-slider final cascade: 28px pill, 7px stops, 22px inset white thumb. */
@Composable internal fun ConversationDepthSlider(selected: Int, maximum: Int, onPreview: (Int) -> Unit, onCommit: (Int) -> Unit) {
    val colors = conversationAgentColors()
    val view = LocalView.current
    val preview by rememberUpdatedState(onPreview)
    val commit by rememberUpdatedState(onCommit)
    // Only the drawing lags behind: the confirmed stop and accessibility state update immediately.
    val position by animateFloatAsState(
        targetValue = selected.coerceAtLeast(0).toFloat(),
        animationSpec = tween(durationMillis = 200, easing = FastOutSlowInEasing),
        label = "thinking-depth-position",
    )
    val sky = remember(colors.dark) { LilacStarfield(colors.dark) }
    val phase = rememberInfiniteTransition(label = "thinking-sky").animateFloat(
        0f, 1f, infiniteRepeatable(tween(180_000, easing = LinearEasing)), label = "star-drift",
    )
    // Sample the idle sky at 30 fps in the draw phase. Thumb motion stays at display refresh rate.
    val skyFrame by remember(phase) { derivedStateOf(structuralEqualityPolicy()) { (phase.value * 5400).toInt() } }
    Canvas(Modifier.testTag("thinking-depth-slider").fillMaxWidth().height(28.dp).clip(CircleShape).semantics {
        contentDescription = "思考深度"
        if (selected >= 0) progressBarRangeInfo = ProgressBarRangeInfo(selected.toFloat(), 0f..maximum.toFloat(), (maximum - 1).coerceAtLeast(0))
        else stateDescription = "尚未选择"
        setProgress { value ->
            val index = value.roundToInt().coerceIn(0, maximum)
            if (index == selected) false else {
                TouchHaptics.action(view) { preview(index); commit(index) }; true
            }
        }
    }.pointerInput(maximum) {
        awaitEachGesture {
            val down = awaitFirstDown(); down.consume()
            fun index(x: Float) = (((x - 14.dp.toPx()) / (size.width - 28.dp.toPx()).coerceAtLeast(1f)).coerceIn(0f, 1f) * maximum).roundToInt()
            var current = index(down.position.x)
            preview(current); TouchHaptics.click(view)
            while (true) {
                val event = awaitPointerEvent()
                val change = event.changes.firstOrNull() ?: break
                val next = index(change.position.x)
                if (next != current) { current = next; preview(current); TouchHaptics.click(view) }
                change.consume()
                if (!event.changes.any { it.pressed }) break
            }
            commit(current)
        }
    }) {
        val radius = 14.dp.toPx()
        val drawnPosition = position
        val thumbX = radius + (size.width - 2 * radius) * drawnPosition / maximum.coerceAtLeast(1)
        val active = Color(if (colors.dark) 0xffb2a0c9 else 0xffa38db9)
        drawRoundRect(Color(if (colors.dark) 0xff332f3d else 0xffeee9f3), cornerRadius = CornerRadius(radius))
        if (selected >= 0) drawRoundRect(active, size = Size((thumbX + radius).coerceAtMost(size.width), size.height), cornerRadius = CornerRadius(radius))
        sky.drawSky(this, skyFrame / 5400f, thumbX.takeIf { selected >= 0 })
        for (i in 0..maximum) {
            drawCircle(if (selected >= 0 && i <= drawnPosition) Color(0xe6ffffff) else Color(if (colors.dark) 0xff8b8199 else 0xffb6adbf), 3.5.dp.toPx(),
                Offset(radius + (size.width - 2 * radius)*i/maximum.coerceAtLeast(1), size.height/2))
        }
        if (selected >= 0) sky.drawMoon(this, thumbX, 11.dp.toPx())
    }
}
