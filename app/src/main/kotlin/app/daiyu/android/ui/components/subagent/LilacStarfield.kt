package app.daiyu.android.ui.components.subagent

import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** One slider's reusable drawing resources. All artwork below is in the preview's 28-unit strip. */
internal class LilacStarfield(dark: Boolean) {
    private val faint = Color(if (dark) 0xffcdb8e8 else 0xffa38db9)
    private val rim = Color(if (dark) 0x40ffffff else 0x40a99aba)
    private val moon = Brush.radialGradient(
        0f to Color(if (dark) 0xfffcfaff else 0xffffffff), .55f to Color.White, 1f to Color(0xffe5dceb),
        center = Offset(-2.5f, -2.5f), radius = 12f,
    )
    private val halo = Brush.radialGradient(
        .5f to Color(0x77ffffff), 1f to Color(0x00ffffff), center = Offset.Zero, radius = 18f,
    )
    private val tail = Brush.linearGradient(listOf(Color(0x00ffffff), Color.White), Offset(-38f, -4f), Offset.Zero)
    private val outline = Stroke(1f)
    private val line = Stroke(1.2f)
    private val fillClip = Path()
    private val path = Path()

    fun drawSky(scope: DrawScope, phase: Float, thumbX: Float?) = with(scope) {
        val unit = size.height / 28f
        if (unit <= 0f || size.width <= 0f) return@with
        val width = size.width / unit
        val end = thumbX?.div(unit)
        scale(unit, pivot = Offset.Zero) {
            if (end != null) drawSilk(end, phase)
            for (star in stars) {
                // Whole trips and whole pulses make the loop seamless, including on wider screens.
                val trips = (180f * (2.5f + 6.3f * star.depth) / width).roundToInt().coerceAtLeast(1)
                val x = ((star.x + phase * trips) % 1f) * width
                val dy = star.y + .85f * sin(star.angle + phase * TAU * 20f)
                val pulse = .5f + .5f * sin(star.angle + phase * TAU * star.pulses)
                val lit = end != null && x <= end + sqrt(196f - dy * dy)
                val tint = if (lit) Color.White else faint
                val fade = (if (lit) .95f else .49f) * (min(x, width - x) / 12f).coerceIn(0f, 1f)
                if (star.glint) {
                    sparkle(x, 14f + dy, 1.5f + 2.3f * pulse, tint, fade * (.42f + .58f * pulse))
                } else {
                    drawCircle(tint, .33f + .53f * star.depth, Offset(x, 14f + dy), fade * (.26f + .65f * pulse))
                }
            }
            val flight = ((phase * 180f + 5.9f) % 9f) / 1.28f
            if (flight < 1f) translate((width + 39f) * flight, 5f + 16f * flight) {
                val alpha = .87f * sin(flight * PI.toFloat())
                drawLine(tail, Offset(-38f, -4f), Offset.Zero, strokeWidth = 1f, alpha = alpha)
                sparkle(0f, 0f, 2.55f, Color.White, alpha)
            }
        }
    }

    private fun DrawScope.drawSilk(end: Float, phase: Float) {
        fillClip.reset()
        fillClip.addRoundRect(RoundRect(0f, 0f, end + 14f, 28f, CornerRadius(14f)))
        clipPath(fillClip) {
            repeat(8) { strand ->
                path.reset()
                var x = 0f
                while (x < end + 18f) {
                    val y = 14f + 5f * sin(x * .031f - phase * TAU * 15f + strand * .075f) +
                        2.8f * sin(x * .014f + phase * TAU * 17f) + (strand - 3.5f) * .8f
                    if (x == 0f) path.moveTo(x, y) else path.lineTo(x, y)
                    x += 3f
                }
                drawPath(path, Color.White, alpha = .008f + .03f * (1f - abs(strand - 3.5f) / 4f), style = line)
            }
        }
    }

    private fun DrawScope.sparkle(x: Float, y: Float, r: Float, color: Color, alpha: Float) {
        path.reset()
        path.moveTo(x, y - r)
        path.quadraticTo(x + .25f, y - .3f, x + .8f * r, y)
        path.quadraticTo(x + .25f, y + .3f, x, y + r)
        path.quadraticTo(x - .25f, y + .3f, x - .8f * r, y)
        path.quadraticTo(x - .25f, y - .3f, x, y - r)
        drawPath(path, color, alpha)
    }

    fun drawMoon(scope: DrawScope, x: Float, radius: Float) = with(scope) {
        translate(x, size.height / 2f) {
            scale(radius / 11f, pivot = Offset.Zero) {
                drawCircle(halo, 18f, Offset.Zero)
                drawCircle(Color.White, 11f, Offset.Zero)
                drawCircle(rim, 11f, Offset.Zero, style = outline)
                drawCircle(moon, 10.5f, Offset.Zero)
                drawCircle(faint, 1.8f, Offset(3.4f, 2.5f), .16f)
                drawCircle(faint, 1.05f, Offset(.1f, 4.5f), .13f)
                drawCircle(faint, .8f, Offset(5.8f, -.9f), .16f)
            }
        }
    }
}

private const val TAU = 6.2831855f
private class Star(val x: Float, val y: Float, val angle: Float, val depth: Float, val glint: Boolean) {
    val pulses = ((1.3f + depth * 1.15f) * 180f / TAU).roundToInt()
}

// Same deterministic distribution as the approved HTML. Never randomize on recomposition.
private val stars = run {
    var seed = 317
    fun next(): Float {
        seed = seed * 1664525 + 1013904223
        return seed.toUInt().toFloat() / 4294967296f
    }
    Array(62) { i ->
        Star((i + .7f * next()) / 62f, (if (i % 2 == 0) -1 else 1) * (5.7f + 5.9f * next()),
            next() * TAU, next(), i % 11 == 0)
    }
}
