package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.dp
import app.daiyu.android.ui.components.subagent.SubAgentModelPickerDialog
import app.daiyu.android.ui.components.subagent.SubAgentThinkingEffortPickerDialog
import app.daiyu.android.delegation.ReasoningEffort
import kotlin.math.roundToInt

internal enum class MediaPanelPhase { ENTER, REST, FOLD, DROP, SHRINK }

/** A null plan holds the current visual owner for the entire sheet lifetime, including dismissal. */
internal fun mediaTransitionPlan(pickerVisible: Boolean, replacing: Boolean, expanded: Boolean,
    minimized: Boolean, entering: Boolean): List<MediaPanelPhase>? {
    if (pickerVisible) return null
    return buildList {
        if (replacing) {
            if (expanded && !minimized) {
                add(MediaPanelPhase.FOLD)
                add(MediaPanelPhase.DROP)
            } else add(MediaPanelPhase.SHRINK)
        }
        if (entering) add(MediaPanelPhase.ENTER)
    }
}

/** The visual owner may outlive the selection briefly. It never owns input or send admission. */
@Stable
internal class MediaParameterMotion {
    var shown by mutableStateOf<MediaParameterState?>(null)
        private set
    var phase by mutableStateOf(MediaPanelPhase.REST)
        private set
    private val visibility = Animatable(0f)
    val fold = Animatable(0f)

    suspend fun switchTo(target: MediaParameterState?, pickerVisible: Boolean) {
        val old = shown
        val replacing = old != null && old !== target
        val steps = mediaTransitionPlan(pickerVisible, replacing, old?.expanded == true,
            old?.minimized == true, target != null) ?: return
        for (step in steps) {
            if (step == MediaPanelPhase.ENTER) {
                fold.snapTo(0f)
                shown = target
            }
            phase = step
            when (step) {
                MediaPanelPhase.FOLD -> fold.animateTo(1f, tween(200, easing = FastOutSlowInEasing))
                MediaPanelPhase.DROP -> visibility.animateTo(0f, tween(155, easing = FastOutLinearInEasing))
                MediaPanelPhase.SHRINK -> visibility.animateTo(0f, tween(175, easing = FastOutSlowInEasing))
                MediaPanelPhase.ENTER -> visibility.animateTo(1f, tween(245, easing = LinearOutSlowInEasing))
                MediaPanelPhase.REST -> Unit
            }
        }
        shown = target
        phase = MediaPanelPhase.REST
    }

    fun transform(minimized: Boolean): Modifier = Modifier.graphicsLayer {
        val visible = visibility.value.coerceIn(0f, 1f)
        val hidden = 1f - visible
        alpha = visible
        val shrink = phase == MediaPanelPhase.SHRINK
        transformOrigin = when {
            shrink && !minimized -> TransformOrigin((29.dp.toPx() / size.width.coerceAtLeast(1f)).coerceAtMost(.5f), .5f)
            shrink -> TransformOrigin.Center
            else -> TransformOrigin(.5f, 1f)
        }
        val scale = when (phase) {
            MediaPanelPhase.SHRINK -> if (minimized) .48f else .7f
            MediaPanelPhase.DROP -> .04f
            else -> .08f
        }
        scaleX = 1f - hidden * scale
        scaleY = 1f - hidden * (if (shrink && !minimized) .32f else scale)
        translationY = if (shrink) 0f else hidden * (if (phase == MediaPanelPhase.DROP) 23.dp else 16.dp).toPx()
    }
}

internal class MediaParameterLayer(val panel: MediaParameterState, val enabled: Boolean, val motion: MediaParameterMotion) {
    val floating: @Composable () -> Unit = { key(panel) { MediaParameterOverlay(panel, enabled, motion) } }
}

/** Keep one visual owner through rapid A -> B -> C switches; cancel the previous animation,
 * not the latest selection. No subcomposition or frame clock in ordinary text conversations. */
@Composable
internal fun mediaParameterLayer(owner: String?, target: MediaParameterState?, isPickerVisible: () -> Boolean, enabled: Boolean): MediaParameterLayer? {
    val motion = remember(owner) { MediaParameterMotion() }
    val panel = motion.shown
    if (panel == null && target == null) return null
    // Text chats do not need to observe the picker, even on open/close.
    val pickerVisible = isPickerVisible()
    // DialogMotionProvider dismisses the model picker only after both sheet and scrim animate out.
    // Keep rendering the old owner while covered. A re-open cancels any in-flight handoff.
    LaunchedEffect(motion, target, pickerVisible) {
        if (!pickerVisible) withFrameNanos { }
        if (target !== motion.shown || motion.phase != MediaPanelPhase.REST) motion.switchTo(target, pickerVisible)
    }
    if (panel == null) return null
    val interactive = enabled && !pickerVisible && target === panel && motion.phase == MediaPanelPhase.REST &&
        app.daiyu.android.ui.navigation.LocalPageInputOwned.current
    if (interactive && panel.picker.showModels) panel.picker.catalog?.let { models ->
        SubAgentModelPickerDialog(models, true, panel.picker::dismiss, panel::select, "选择查询模型")
    }
    if (interactive && panel.picker.thinking) panel.agent?.let { model ->
        SubAgentThinkingEffortPickerDialog(show = true, mainChat = true, effort = panel.effort,
            options = ReasoningEffort.textChoices(model.apiModelId), onDismiss = panel.picker::dismiss,
            onEffortChange = { panel.changeEffort(model, it) })
    }
    return remember(panel, interactive, motion) { MediaParameterLayer(panel, interactive, motion) }
}

/** Measure both endpoints once per size change. The bottom edge stays anchored while the
 * expanded controls disappear and the outgoing model's compact summary takes their place. */
@Composable
internal fun MediaFold(motion: MediaParameterMotion, modifier: Modifier,
    content: @Composable (compact: Boolean) -> Unit) {
    Layout(content = { content(false); content(true) }, modifier = modifier) { children, constraints ->
        val panel = children[0].measure(constraints)
        val bar = children[1].measure(constraints)
        val progress = motion.fold.value.coerceIn(0f, 1f)
        val height = (panel.height + (bar.height - panel.height) * progress).roundToInt()
        layout(panel.width, height) {
            panel.placeWithLayer(0, 0) { alpha = (1f - progress * 1.65f).coerceIn(0f, 1f) }
            bar.placeWithLayer(0, height - bar.height) { alpha = ((progress - .32f) / .68f).coerceIn(0f, 1f) }
        }
    }
}
