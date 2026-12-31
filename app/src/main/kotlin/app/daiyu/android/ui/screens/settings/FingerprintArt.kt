package app.daiyu.android.ui.screens.settings

import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.daiyu.android.ui.components.usagePalette
import app.daiyu.android.ui.layout.appWindowSize
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random
import top.yukonga.miuix.kmp.basic.Text

@Composable
internal fun FingerprintHero(title: String, manual: Boolean = false, busy: Boolean = false) {
    val height = appWindowSize().height
    val artHeight = when {
        height < 560.dp -> 82.dp
        busy -> (height * .24f).coerceIn(125.dp, 206.dp)
        manual -> (height * .15f).coerceIn(98.dp, 142.dp)
        height <= 710.dp -> (height - 575.dp).coerceIn(78.dp, 115.dp)
        height <= 760.dp -> (height - 623.dp).coerceIn(98.dp, 140.dp)
        else -> (height - 654.dp).coerceIn(135.dp, 206.dp)
    }
    Column(Modifier.fillMaxWidth().padding(top = if (busy) 24.dp else 3.dp, bottom = if (busy) 26.dp else 15.dp),
        horizontalAlignment = Alignment.CenterHorizontally) {
        FingerprintWaves(busy, Modifier.fillMaxWidth().height(artHeight))
        Text(title, Modifier.padding(top = 3.dp), fontSize = if (manual || height < 710.dp) 18.sp else 20.sp,
            lineHeight = 28.sp, fontWeight = FontWeight.SemiBold, color = usagePalette().text)
    }
}

// Paths are in the prototype's 400 x 180 coordinate system, centered on the disc.
private fun ridges() = Path().apply {
    moveTo(-32f, 11f); cubicTo(-32.7f, 4f, -31.8f, -5f, -33f, -10f)
    moveTo(-31f, -19f); cubicTo(-20f, -51f, 32f, -45f, 34f, -7f)
    cubicTo(34.3f, -3f, 34.4f, 5f, 34f, 10f)
    moveTo(-25f, 22f); cubicTo(-22f, 8f, -27f, -1f, -24f, -13f)
    cubicTo(-18f, -37f, 19f, -38f, 24f, -11f)
    moveTo(25f, -2f); cubicTo(25.9f, 7f, 26.5f, 15f, 24.9f, 23f)
    moveTo(-18f, 28f); cubicTo(-16.7f, 24f, -15.8f, 19f, -16f, 13f)
    moveTo(-16f, 4f); cubicTo(-16f, -4f, -19f, -18f, -5f, -21f)
    cubicTo(7f, -24f, 16f, -15f, 16f, -4f); cubicTo(16.7f, 9f, 18f, 20f, 16f, 30f)
    moveTo(-11f, 34f); cubicTo(-4f, 21f, -10f, 3f, -7f, -7f)
    cubicTo(-5.5f, -13f, 2f, -15f, 6f, -9f)
    moveTo(7f, -1f); cubicTo(7f, 10f, 10f, 24f, 6.5f, 35f)
    moveTo(0f, -3.5f); cubicTo(-1f, 6f, 3f, 23f, -2f, 36f)
}

@Composable
private fun FingerprintWaves(busy: Boolean, modifier: Modifier) {
    val dark = usagePalette().dark
    val print = remember { ridges() }
    val dash = remember { PathEffect.dashPathEffect(floatArrayOf(2f, 6f)) }
    val ink = remember(dark) {
        val shades = if (dark) listOf(Color(0xffa99bcb), Color(0xffe2d0ff), Color(0xffbda5d4))
            else listOf(Color(0xffb3a1c9), Color(0xff806897), Color(0xff9f8bb7))
        Brush.linearGradient(shades, Offset(-32f, -38f), Offset(32f, 36f))
    }
    val disc = remember(dark) {
        Brush.linearGradient(if (dark) listOf(Color(0xff41384e), Color(0xff292237))
            else listOf(Color.White, Color(0xfff1eafa)), Offset(-45f, -62f), Offset(45f, 62f))
    }
    val halo = remember(dark) {
        val glow = Color(0xff9972bd).copy(alpha = if (dark) .23f else .16f)
        Brush.radialGradient(0f to glow, .64f to glow, 1f to glow.copy(alpha = 0f), center = Offset(0f, 5f), radius = 92f)
    }
    val beam = remember {
        val violet = Color(0xff9660c7)
        Brush.horizontalGradient(listOf(violet.copy(alpha = 0f), violet, violet.copy(alpha = 0f)), -66f, 66f)
    }
    val waves = remember {
        FloatArray(44) { i ->
            val k = minOf(i, 43 - i)
            ((.3 + k / 25.0) * (2.3 + abs(cos(k * .34 + i * .035)) * 14 + abs(sin(k * 1.56)) * 11)).toFloat()
        }
    }
    // The static setup screen has no running animation clock. Animated values are read only in draw.
    val clock = if (busy) rememberInfiniteTransition(label = "fingerprint") else null
    val angle = clock?.animateFloat(0f, 360f, infiniteRepeatable(tween(7000, easing = LinearEasing)), label = "orbit")
    val beat = clock?.animateFloat(0f, 6.283185f, infiniteRepeatable(tween(1600, easing = LinearEasing)), label = "wave")
    val scan = clock?.animateFloat(-37f, 37f, infiniteRepeatable(tween(2200), RepeatMode.Reverse), label = "beam")
    Canvas(modifier) {
        val origin = center
        val factor = minOf(size.width / 400f, size.height / 180f)
        val rim = if (dark) Color(0xff66577f) else Color.White
        val lilac = if (dark) Color(0xffbca1df) else Color(0xffaf96c9)
        withTransform({ translate(origin.x, origin.y); scale(factor, factor, Offset.Zero) }) {
            drawCircle(halo, 92f, Offset(0f, 5f))
            val phase = beat?.value
            for (i in waves.indices) {
                val k = minOf(i, 43 - i)
                val x = if (i < 22) -190f + 5f * i else 85f + 5f * (i - 22)
                val h = waves[i] * if (phase == null) 1f else .78f + .22f * cos(phase + k * .43f)
                drawLine(lilac.copy(alpha = .14f + k * .026f), Offset(x, -h), Offset(x, h), 2.1f, StrokeCap.Round)
            }
            rotate(angle?.value ?: 0f, Offset.Zero) { orbit(lilac, rim, dash) }
            drawCircle(disc, 62f, Offset.Zero)
            drawCircle(rim, 62f, Offset.Zero, style = Stroke(2f))
            rotate(12f, Offset.Zero) { drawPath(print, ink, style = Stroke(4.4f, cap = StrokeCap.Round)) }
            if (scan != null) {
                val y = scan.value
                drawLine(beam, Offset(-66f, y), Offset(66f, y), 9f, alpha = .23f)
                drawLine(beam, Offset(-66f, y), Offset(66f, y), 4f)
                drawLine(Color.White, Offset(-54f, y), Offset(54f, y), 1f)
            }
        }
    }
}

private fun DrawScope.orbit(tint: Color, rim: Color, dash: PathEffect) {
    drawCircle(tint.copy(alpha = .32f), 82f, Offset.Zero, style = Stroke(1f, pathEffect = dash))
    drawCircle(tint.copy(alpha = .42f), 73f, Offset.Zero, style = Stroke(.9f))
    repeat(2) { i ->
        drawArc(tint, 22.5f + i * 180f, 45f, false, Offset(-73f, -73f), Size(146f, 146f),
            style = Stroke(1.8f, cap = StrokeCap.Round))
        val point = if (i == 0) Offset(-56.9f, -45.8f) else Offset(64.3f, 34.5f)
        drawCircle(rim, 4.9f, point)
        drawCircle(tint, 3.8f, point)
    }
    drawCircle(tint.copy(alpha = .65f), 2.4f, Offset(27.4f, -67.7f))
    drawCircle(tint.copy(alpha = .65f), 2.2f, Offset(-35.4f, 63.8f))
}

@Composable
internal fun FingerprintScanIcon(tint: Color) {
    Canvas(Modifier.size(21.dp)) {
        val s = size.width / 24f
        repeat(4) { quarter ->
            rotate(90f * quarter) {
                drawLine(tint, Offset(3 * s, 8 * s), Offset(3 * s, 5 * s), 2 * s, StrokeCap.Round)
                drawArc(tint, 180f, 90f, false, Offset(3 * s, 3 * s), Size(4 * s, 4 * s), style = Stroke(2 * s))
                drawLine(tint, Offset(5 * s, 3 * s), Offset(8 * s, 3 * s), 2 * s, StrokeCap.Round)
            }
        }
        drawLine(tint, Offset(3 * s, 12 * s), Offset(21 * s, 12 * s), 2 * s, StrokeCap.Round)
    }
}

private val mosaicPalette = listOf(Color(0xffc8b8dc), Color(0xff927eac), Color(0xffbaaccd), Color(0xffe0d7ec),
    Color(0xffa2b8c8), Color(0xff92c0bc), Color(0xffd9bbcc), Color(0xff88759e), Color(0xffe7dff0))

/** Decorative model swatch, consistent between the library and the report. */
@Composable
internal fun FingerprintMosaic(name: String, rows: Int, modifier: Modifier = Modifier, columns: Int = 24) {
    val tiles = remember(name, rows, columns) {
        val random = Random(name.hashCode())
        List(rows * columns) { mosaicPalette.random(random) }
    }
    val opacity = if (usagePalette().dark) .83f else 1f
    Canvas(modifier.aspectRatio(columns.toFloat() / rows)) {
        val step = size.width / columns
        val side = step * .78f
        val corner = CornerRadius(side * .29f)
        tiles.forEachIndexed { i, color ->
            drawRoundRect(color, Offset(i % columns * step, i / columns * step), Size(side, side), corner, alpha = opacity)
        }
    }
}
