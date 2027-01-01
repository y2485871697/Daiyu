package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.daiyu.android.model.generation.MediaCapabilities
import app.daiyu.android.model.generation.MediaOption
import app.daiyu.android.ui.app.resolveAppearanceActions
import app.daiyu.android.ui.components.usagePalette
import app.daiyu.android.ui.haptics.clickable
import app.daiyu.android.ui.haptics.material.Slider
import app.daiyu.android.ui.icons.ChatPreviewIcons
import app.daiyu.android.ui.icons.DaiyuIcons
import app.daiyu.android.ui.screens.chat.attachments.ImageAttachmentItem
import app.daiyu.android.ui.screens.chat.attachments.HoldDraftImage
import app.daiyu.android.ui.screens.chat.attachments.ImageAttachmentPreviewLoader
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Text

@Composable
internal fun MediaParameterControls(s: MediaParameterState, caps: MediaCapabilities, interactive: Boolean) {
    val axes = caps.parameters
    val enabled = interactive && !s.querying && !caps.viewOnly
    if (axes.ratios.isNotEmpty()) RatioGrid(s, caps, enabled, interactive)
    if (axes.resolutions.isNotEmpty()) ResolutionGroup(s, caps, enabled)
    if (s.target.video && axes.durations.isNotEmpty()) {
        val times = remember(caps, s.ratio, s.resolution) {
            axes.durations.filter { caps.viewOnly || caps.available(s.ratio, s.resolution, it) }.sorted()
        }
        if (caps.viewOnly) {
            AxisLabel("时长")
            Text(times.joinToString("、", postfix = " 秒"), color = usagePalette().toolbar, fontSize = 14.sp, lineHeight = 20.sp)
        } else if (times.isNotEmpty()) DurationMeter(times, s.duration, enabled) { s.choose(duration = it) }
    }
}

@Composable
private fun AxisLabel(label: String, modifier: Modifier = Modifier) {
    Text(label, modifier, color = usagePalette().text, fontSize = 15.sp, lineHeight = 21.sp, fontWeight = FontWeight.Medium)
}

@Composable
private fun RatioGrid(s: MediaParameterState, caps: MediaCapabilities, enabled: Boolean, interactive: Boolean) {
    val colors = usagePalette()
    val ratios = caps.parameters.ratios
    var all by remember(caps) { mutableStateOf(false) }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val density = LocalDensity.current
        val measurer = rememberTextMeasurer()
        val cell = remember(ratios, measurer, density) {
            val style = TextStyle(fontSize = 13.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.sp)
            val widest = ratios.maxOf { measurer.measure(it, style, softWrap = false).size.width }
            with(density) { maxOf(48.dp, widest.toDp() + 8.dp) }
        }
        val gap = if (maxWidth < 286.dp) 5.dp else 6.dp
        val columns = ((maxWidth + gap) / (cell + gap)).toInt().coerceIn(1, 5).coerceAtMost(ratios.size)
        val current = s.ratio
        val visible = if (all || ratios.size <= columns) ratios else {
            val first = ratios.take(columns)
            if (current == null || current in first) first else first.dropLast(1) + current
        }
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(Modifier.fillMaxWidth().heightIn(min = 30.dp), verticalAlignment = Alignment.CenterVertically) {
                AxisLabel("画面比例", Modifier.weight(1f))
                if (ratios.size > columns) Row(Modifier.heightIn(min = 32.dp).testTag("media-ratios-all")
                    .clickable(interactive && !s.querying, role = Role.Button) { all = !all }.padding(horizontal = 5.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(if (all) "收起" else "全部", color = colors.toolbar, fontSize = 13.sp, lineHeight = 18.sp)
                    Icon(if (all) ChatPreviewIcons.ChevronUp else ChatPreviewIcons.Chevron, null, Modifier.size(14.dp), tint = colors.toolbar)
                }
            }
            visible.chunked(columns).forEach { line ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(gap)) {
                    for (ratio in line) {
                        val active = current == ratio
                        val allowed = caps.available(ratio, s.resolution, s.duration)
                        val choose = { s.choose(ratio = ratio.takeUnless { active }) }
                        if (ratio == MediaOption.FOLLOW_IMAGE && columns == 1) {
                            FollowImage(s.reference, active, interactive, enabled && allowed, Modifier.weight(1f), choose)
                        } else RatioCard(ratio, s.reference, active, allowed || caps.viewOnly,
                            enabled && allowed, Modifier.weight(1f), choose)
                    }
                    repeat(columns - line.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }
}

internal class MediaReference(val item: ImageAttachmentItem.Ready, val load: ImageAttachmentPreviewLoader, val preview: () -> Unit)

@Composable
private fun ReferenceImage(reference: MediaReference?, modifier: Modifier) {
    val accent = usagePalette().accent
    Box(modifier.clip(RoundedCornerShape(9.dp)), contentAlignment = Alignment.Center) {
        // Restart from an empty image on replacement, even if both photos have the same dimensions.
        key(reference) {
            val thumbnail by produceState<ImageBitmap?>(null) {
                if (reference != null) value = try {
                    withContext(Dispatchers.IO) { reference.load(reference.item.attachment, 256) }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { null }
            }
            val bitmap = thumbnail
            if (bitmap != null && reference != null) HoldDraftImage(reference.load, reference.item.attachment, bitmap)
            if (bitmap != null) Image(bitmap, "参考图", Modifier.fillMaxSize().testTag("media-reference-photo"), contentScale = ContentScale.Crop)
            else Icon(DaiyuIcons.Image, null, Modifier.size(24.dp), tint = accent)
        }
    }
}

@Composable
private fun FollowImage(reference: MediaReference?, active: Boolean, interactive: Boolean, enabled: Boolean, modifier: Modifier, choose: () -> Unit) {
    val colors = usagePalette()
    val shape = RoundedCornerShape(16.dp)
    val value = MediaOption.FOLLOW_IMAGE
    Row(modifier.clip(shape).background(if (active) colors.selectionContainer else colors.bubble)
        .then(if (active) Modifier.border(1.5.dp, colors.accent, shape) else Modifier)
        .padding(horizontal = 11.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        val open = if (reference == null) Modifier else Modifier.clickable(interactive, onClickLabel = "预览参考图", role = Role.Button, onClick = reference.preview)
        ReferenceImage(reference, Modifier.size(55.dp, 42.dp).then(open))
        Row(Modifier.weight(1f).heightIn(min = 42.dp).testTag("media-ratio:$value").semantics { selected = active }
            .clickable(enabled, role = Role.Button, onClick = choose).padding(start = 12.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text(value, Modifier.weight(1f), fontSize = 14.sp, lineHeight = 20.sp, color = colors.text)
            if (active) Icon(DaiyuIcons.Check, null, Modifier.size(18.dp), tint = colors.accent)
        }
    }
}

@Composable
private fun RatioCard(value: String, reference: MediaReference?, active: Boolean, available: Boolean, enabled: Boolean,
    modifier: Modifier, onClick: () -> Unit) {
    val colors = usagePalette()
    val action = resolveAppearanceActions(colors.dark)
    val shape = RoundedCornerShape(14.dp)
    Box(modifier.heightIn(min = 66.dp).alpha(if (available) 1f else .42f).clip(shape)
        .background(if (active) colors.selectionContainer else colors.bubble)
        .then(if (active) Modifier.border(1.5.dp, action.primary, shape) else Modifier)
        .testTag("media-ratio:$value").semantics { selected = active }
        .clickable(enabled, role = Role.Button, onClick = onClick), contentAlignment = Alignment.Center) {
        Column(Modifier.padding(vertical = 6.dp), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Box(Modifier.height(28.dp), contentAlignment = Alignment.Center) {
                if (value == MediaOption.FOLLOW_IMAGE) ReferenceImage(reference, Modifier.size(34.dp, 28.dp))
                else Landscape(value, active)
            }
            Text(value, color = if (active) colors.onSecondaryContainer else colors.toolbar,
                fontSize = 13.sp, style = TextStyle(letterSpacing = 0.sp), lineHeight = 18.sp, fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium)
        }
        if (active) Box(Modifier.align(Alignment.TopEnd).padding(5.dp).size(14.dp).background(action.primary, CircleShape),
            contentAlignment = Alignment.Center) {
            Icon(DaiyuIcons.Check, null, Modifier.size(11.dp), tint = action.onPrimary)
        }
    }
}

/** Paint the actual aspect, not a preselected set of portrait and landscape icons. */
@Composable
private fun Landscape(ratio: String, active: Boolean) {
    val colors = usagePalette()
    val aspect = ratio.substringBefore(':').toFloat() / ratio.substringAfter(':').toFloat()
    val width = minOf(34f, 28f * aspect)
    val height = width / aspect
    val sky = if (active) Brush.linearGradient(listOf(Color(0xffa9c2f8), Color(0xffffd2ba)))
        else Brush.linearGradient(listOf(colors.muted.copy(alpha = .36f), colors.muted.copy(alpha = .55f)))
    val slope = if (active) colors.accent else colors.muted
    Canvas(Modifier.size(width.dp, height.dp).clip(RoundedCornerShape(3.dp)).background(sky)) {
        val w = size.width
        val h = size.height
        drawCircle(Color.White, minOf(w, h) * .106f, Offset(.72f * w, .27f * h))
        drawPath(Path().apply {
            moveTo(0f, .78f * h); lineTo(.34f * w, .36f * h); lineTo(.62f * w, .68f * h)
            lineTo(.81f * w, .51f * h); lineTo(w, .72f * h); lineTo(w, h); lineTo(0f, h); close()
        }, slope)
    }
}

@Composable
private fun ResolutionGroup(s: MediaParameterState, caps: MediaCapabilities, enabled: Boolean) {
    val colors = usagePalette()
    val values = caps.parameters.resolutions
    val label = if (caps.namedSizes) "图片尺寸" else if (caps.fixedSizeOnly) s.choice?.let { "图片尺寸 · ${it.ratio}" } ?: "图片尺寸" else "分辨率"
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val font = LocalDensity.current.fontScale
        val minCell = maxOf(56f, (values.maxOf { it.length } * 8.5f + 14f) * font)
        val across = !caps.fixedSizeOnly && (maxWidth.value - 66f * font - 6f) >= values.size * minCell
        val columns = if (across) values.size else ((maxWidth.value - 6f) / minCell).toInt().coerceIn(1, values.size)
        Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
            if (!across) AxisLabel(label)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                if (across) AxisLabel(label, Modifier.width(66.dp * font))
                Column(Modifier.weight(1f).clip(RoundedCornerShape(14.dp)).background(colors.bubble).padding(3.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    values.chunked(columns).forEach { group ->
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                            for (value in group) {
                                val active = value == s.resolution
                                val allowed = caps.available(s.ratio, value, s.duration)
                                val shape = RoundedCornerShape(11.dp)
                                Box(Modifier.weight(1f).heightIn(min = 36.dp)
                                    .then(if (active) Modifier.shadow(2.dp, shape).border(1.dp, colors.line, shape) else Modifier)
                                    .clip(shape)
                                    .background(if (active) colors.card else Color.Transparent)
                                    .alpha(if (allowed || caps.viewOnly) 1f else .42f)
                                    .testTag("media-resolution:$value").semantics { selected = active }
                                    .clickable(enabled && allowed, role = Role.Button) {
                                        s.choose(resolution = value.takeUnless { active })
                                    }.padding(vertical = 5.dp), contentAlignment = Alignment.Center) {
                                    Text(value.replace('x', '×'), color = if (active) colors.onSecondaryContainer else colors.toolbar,
                                        fontSize = 14.sp, lineHeight = 20.sp, fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal)
                                }
                            }
                            repeat(columns - group.size) { Spacer(Modifier.weight(1f)) }
                        }
                    }
                }
            }
        }
    }
}

/** Index zero means unset, not a synthetic zero-second option. Gaps in the table are not selectable. */
@Composable
private fun DurationMeter(times: List<Int>, seconds: Int?, enabled: Boolean, choose: (Int?) -> Unit) {
    val colors = usagePalette()
    val index = seconds?.let { times.indexOf(it) + 1 } ?: 0
    val caption = seconds?.let { "$it 秒" } ?: "— 秒"
    fun pick(step: Int) { choose(times.getOrNull(step - 1)) }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val font = LocalDensity.current.fontScale
        val stacked = maxWidth.value < 250f * font
        Column {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                AxisLabel("时长", Modifier.width(66.dp * font))
                if (stacked) Spacer(Modifier.weight(1f))
                else TimeSlider(index, times.size, caption, enabled, Modifier.weight(1f).padding(end = 9.dp), ::pick)
                Row(Modifier.clip(RoundedCornerShape(13.dp)).background(colors.bubble), verticalAlignment = Alignment.CenterVertically) {
                    StepButton("缩短时长", "−", enabled && index > 1) { pick(index - 1) }
                    Box(Modifier.widthIn(min = 48.dp).heightIn(min = 40.dp).testTag("media-duration")
                        .clickable(enabled && seconds != null, onClickLabel = "清除时长", role = Role.Button) { choose(null) },
                        contentAlignment = Alignment.Center) {
                        Text(caption, color = colors.text, fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium)
                    }
                    StepButton("延长时长", "+", enabled && index < times.size) { pick(index + 1) }
                }
            }
            if (stacked) TimeSlider(index, times.size, caption, enabled, Modifier.fillMaxWidth(), ::pick)
        }
    }
}

@Composable
private fun TimeSlider(index: Int, count: Int, caption: String, enabled: Boolean, modifier: Modifier, pick: (Int) -> Unit) {
    val colors = usagePalette()
    val action = resolveAppearanceActions(colors.dark)
    Slider(value = index.toFloat(), onValueChange = { step ->
        val next = step.roundToInt().coerceIn(0, count)
        if (next != index) pick(next)
    }, valueRange = 0f..count.toFloat(), steps = count - 1, enabled = enabled,
        modifier = modifier.testTag("media-time-slider").semantics { stateDescription = caption; contentDescription = "视频时长" },
        thumb = {
            Box(Modifier.size(21.dp).alpha(if (enabled) 1f else .5f).shadow(3.dp, CircleShape)
                .background(Color.White, CircleShape).padding(4.dp).background(action.primary, CircleShape))
        },
        track = {
            Box(Modifier.fillMaxWidth().height(5.dp).clip(CircleShape).background(colors.line)) {
                Box(Modifier.fillMaxHeight().fillMaxWidth(index.toFloat() / count).alpha(if (enabled) 1f else .5f)
                    .background(action.primary, CircleShape))
            }
        })
}

@Composable
private fun StepButton(label: String, symbol: String, enabled: Boolean, onClick: () -> Unit) {
    val colors = usagePalette()
    Box(Modifier.size(40.dp).semantics { contentDescription = label }.clickable(enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center) {
        Text(symbol, color = if (enabled) colors.onSecondaryContainer else colors.muted.copy(alpha = .5f), fontSize = 20.sp, lineHeight = 24.sp)
    }
}
