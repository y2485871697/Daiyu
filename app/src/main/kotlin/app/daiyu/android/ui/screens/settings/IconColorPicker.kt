package app.daiyu.android.ui.screens.settings

import android.graphics.Color as AndroidColor
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.daiyu.android.domain.appearance.IconAppearance
import app.daiyu.android.domain.appearance.TerminalDesign
import app.daiyu.android.ui.components.PreviewDialog
import app.daiyu.android.ui.haptics.clickable
import app.daiyu.android.ui.screens.assistants.assistantPreviewPalette

internal fun iconHex(rgb: Int) = (rgb and 0xffffff).toString(16).padStart(6, '0').uppercase()

private fun Modifier.pickPoint(onPoint: (Float, Float) -> Unit): Modifier = pointerInput(Unit) {
    awaitEachGesture {
        val down = awaitFirstDown()
        fun select(pos: Offset) = onPoint((pos.x / size.width).coerceIn(0f, 1f), (pos.y / size.height).coerceIn(0f, 1f))
        down.consume()
        select(down.position)
        do {
            val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
            change.consume()
            select(change.position)
        } while (change.pressed)
    }
}

/** Staged within the detail draft. Dismissing this window never commits an intermediate color. */
@Composable internal fun IconColorPicker(original: IconAppearance, dark: Boolean, editingInk: Boolean,
    cancel: () -> Unit, accept: (IconAppearance) -> Unit) {
    val c = assistantPreviewPalette()
    val (base, ink) = original.colors(dark)
    val initial = if (editingInk) ink else base
    val start = remember(initial) { FloatArray(3).also { AndroidColor.colorToHSV(initial, it) } }
    var hue by rememberSaveable { mutableFloatStateOf(start[0]) }
    var sat by rememberSaveable { mutableFloatStateOf(start[1]) }
    var brightness by rememberSaveable { mutableFloatStateOf(start[2]) }
    var hex by rememberSaveable { mutableStateOf(iconHex(initial)) }
    fun hsvColor() = AndroidColor.HSVToColor(floatArrayOf(hue, sat, brightness))
    fun setColor(rgb: Int) {
        val components = FloatArray(3)
        AndroidColor.colorToHSV(rgb, components)
        if (components[1] > 0f) hue = components[0]
        sat = components[1]; brightness = components[2]; hex = iconHex(rgb)
    }
    val valid = hex.length == 6
    val rgb = if (valid) hex.toInt(16) or -0x1000000 else hsvColor()
    val preview = original.withColors(dark, if (editingInk) base else rgb, if (editingInk) rgb else ink)
    val name = if (editingInk) "主题色" else "背景色"
    PreviewDialog(cancel, scrimColor = Color.Black.copy(alpha = .24f)) {
        Column(Modifier.align(Alignment.Center).padding(horizontal = 18.dp).widthIn(max = 370.dp).fillMaxWidth()
            .heightIn(max = maxHeight * .95f).testTag("icon-color-dialog").clip(RoundedCornerShape(25.dp))
            .background(settingsCardColor()).pointerInput(Unit) { detectTapGestures(onTap = {}) }
            .padding(horizontal = 18.dp, vertical = 12.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text((if (dark) "深色" else "浅色") + " · $name", Modifier.weight(1f), color = c.text, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                IconSample(preview, dark, Modifier.size(48.dp))
            }
            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(top = 12.dp)) {
                val hueColor = Color(AndroidColor.HSVToColor(floatArrayOf(hue, 1f, 1f)))
                Canvas(Modifier.fillMaxWidth().height(134.dp).clip(RoundedCornerShape(15.dp)).testTag("color-field")
                    .semantics { contentDescription = "饱和度与明度" }
                    .pickPoint { x, y -> sat = x; brightness = 1f - y; hex = iconHex(hsvColor()) }) {
                    drawRect(Brush.horizontalGradient(listOf(Color.White, hueColor)))
                    drawRect(Brush.verticalGradient(listOf(Color.Transparent, Color.Black)))
                    val r = 9.dp.toPx()
                    val point = Offset((sat * size.width).coerceIn(r, size.width - r), ((1 - brightness) * size.height).coerceIn(r, size.height - r))
                    drawCircle(Color.Black.copy(.25f), r, point)
                    drawCircle(Color(rgb), r - 1.dp.toPx(), point)
                    drawCircle(Color.White, r - 2.dp.toPx(), point, style = Stroke(2.dp.toPx()))
                }
                val spectrum = remember { (0..6).map { Color(AndroidColor.HSVToColor(floatArrayOf(60f * it, 1f, 1f))) } }
                Canvas(Modifier.fillMaxWidth().height(44.dp).testTag("color-hue").semantics { contentDescription = "色相" }
                    .pickPoint { x, _ -> hue = x * 359.99f; hex = iconHex(hsvColor()) }) {
                    val r = 6.dp.toPx()
                    drawRoundRect(Brush.horizontalGradient(spectrum), Offset(0f, center.y - r),
                        androidx.compose.ui.geometry.Size(size.width, r * 2), androidx.compose.ui.geometry.CornerRadius(r, r))
                    val point = Offset(10.dp.toPx() + (size.width - 20.dp.toPx()) * hue / 360f, center.y)
                    drawCircle(Color.Black.copy(.16f), 11.dp.toPx(), point)
                    drawCircle(Color.White, 10.dp.toPx(), point)
                    drawCircle(hueColor, 7.dp.toPx(), point)
                }
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(c.soft).padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(24.dp).background(Color(rgb), CircleShape).border(1.dp, c.line, CircleShape))
                    Text("  #", color = c.toolbar, fontSize = 15.sp)
                    BasicTextField(hex, { text ->
                        val next = text.trim().removePrefix("#").uppercase()
                        if (next.length <= 6 && next.all { it in "0123456789ABCDEF" }) {
                            hex = next
                            if (next.length == 6) setColor(next.toInt(16) or -0x1000000)
                        }
                    }, Modifier.weight(1f).testTag("color-hex").semantics { contentDescription = "六位十六进制色值" }.padding(vertical = 12.dp),
                        textStyle = TextStyle(color = c.text, fontSize = 15.sp, fontWeight = FontWeight.Medium), singleLine = true,
                        cursorBrush = SolidColor(c.accent), keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters, keyboardType = KeyboardType.Ascii))
                    Text("还原", Modifier.clickable { setColor(initial) }.padding(vertical = 10.dp), color = c.accent, fontSize = 13.sp)
                }
                if (!valid) Text("请输入 6 位色值", color = c.danger, fontSize = 12.sp)
                Row(Modifier.fillMaxWidth().padding(vertical = 9.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                    repeat(6) { i ->
                        val preset = TerminalDesign.preset(dark, i)
                        val color = if (editingInk) preset.second else preset.first
                        Box(Modifier.weight(1f).height(42.dp).testTag("color-preset:$i").semantics { contentDescription = "#${iconHex(color)}" }
                            .clickable { setColor(color) }, contentAlignment = Alignment.Center) {
                            Box(Modifier.size(34.dp).border(1.5.dp, if (valid && rgb == color) c.accent else Color.Transparent, CircleShape)
                                .padding(4.dp).background(Color(color), CircleShape).border(1.dp, c.line, CircleShape))
                        }
                    }
                }
            }
            Row(Modifier.fillMaxWidth().padding(bottom = 3.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                listOf(false, true).forEach { apply ->
                    val enabled = !apply || valid
                    Box(Modifier.weight(1f).heightIn(min = 45.dp).clip(RoundedCornerShape(14.dp))
                        .background(if (apply && enabled) c.primary else c.soft).testTag(if (apply) "color-apply" else "color-cancel")
                        .clickable(enabled = enabled) { if (apply) accept(preview) else cancel() }, contentAlignment = Alignment.Center) {
                        Text(if (apply) "确定" else "取消", fontSize = 14.sp, color = if (!enabled) c.toolbar else if (apply) c.onPrimary else c.accent)
                    }
                }
            }
        }
    }
}
