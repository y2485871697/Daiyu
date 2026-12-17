package app.daiyu.android.appearance

import android.graphics.*
import androidx.core.graphics.ColorUtils
import app.daiyu.android.domain.appearance.IconAppearance

/** Same 200-unit artwork as scripts/terminal_artwork.py, also used for transparent chat marks. */
internal fun IconAppearance.artwork(dark: Boolean, transparent: Boolean = false, pixels: Int = 256): Bitmap {
    val image = Bitmap.createBitmap(pixels, pixels, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(image)
    canvas.scale(pixels / 200f, pixels / 200f)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    val (base, accent) = colors(dark)
    val white = Color.WHITE
    val black = 0xff121026.toInt()
    fun mix(a: Int, b: Int, f: Float) = ColorUtils.blendARGB(a, b, f)
    val ink = if (dark) mix(accent, white, .64f) else mix(accent, black, .41f)
    fun rect(x: Float, y: Float, w: Float, h: Float, r: Float, color: Int, end: Int = color, width: Float = 0f) {
        paint.style = if (width > 0) Paint.Style.STROKE else Paint.Style.FILL
        paint.strokeWidth = width
        paint.color = color
        if (end != color) paint.shader = LinearGradient(x + .1f * w, y, x + .9f * w, y + h, color, end, Shader.TileMode.CLAMP)
        canvas.drawRoundRect(x, y, x + w, y + h, r, r, paint)
        paint.shader = null
    }
    fun dots(x: Float, y: Float, gap: Float, radius: Float, color: Int) {
        if (!design.dots) return
        paint.style = Paint.Style.FILL
        paint.color = color
        repeat(3) { canvas.drawCircle(x + gap * it, y, radius, paint) }
    }
    fun prompt(x: Float, y: Float, dx: Float, dy: Float, start: Float, length: Float, width: Float) {
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = width
        paint.color = ink
        canvas.drawPath(Path().apply { moveTo(x, y); rLineTo(dx, dy); rLineTo(-dx, dy) }, paint)
        paint.color = accent
        canvas.drawLine(start, y + 2 * dy, start + length, y + 2 * dy, paint)
    }
    if (!transparent) rect(0f, 0f, 200f, 200f, 46f, mix(base, white, if (dark) .05f else .53f),
        mix(base, accent, if (dark) .065f else .18f))
    canvas.scale(design.scale / 100f, design.scale / 100f, 100f, 100f)
    when (style) {
        0 -> {
            canvas.save()
            canvas.rotate(-design.angle.toFloat(), 94f, 94f)
            rect(35f, 49f, 119f, 93f, 19f, mix(accent, white, .34f), mix(accent, black, .15f))
            canvas.restore()
            val shadow = if (dark) 0xff090722.toInt() else mix(accent, black, .4f)
            listOf(11, 19, 23).forEachIndexed { i, alpha ->
                rect(47f, 70f - i, 124f, 95f - i * 2, 20f, ColorUtils.setAlphaComponent(shadow, alpha))
            }
            val front = if (dark) mix(0xff27253b.toInt(), accent, .16f) else mix(white, accent, .05f)
            rect(47f, 66f, 124f, 91f, 19f, if (dark) mix(front, white, .09f) else white,
                if (dark) mix(front, black, .21f) else mix(front, accent, .10f))
            rect(47f, 66f, 124f, 91f, 19f, if (dark) mix(accent, black, .42f) else mix(accent, white, .70f), width = 1.7f)
            dots(65f, 82f, 11f, 3.1f, ColorUtils.setAlphaComponent(accent, 184))
            prompt(80f, if (design.dots) 104f else 97f, 16f, 14f, 111f, 26f, 8.2f)
        }
        1 -> prompt(53f, 68f, 34f, 32f, 105f, 44f, 16f)
        else -> {
            rect(33f, 46f, 134f, 108f, 23f, accent, width = 8f)
            paint.strokeWidth = 5f
            canvas.drawLine(35f, 76f, 165f, 76f, paint)
            dots(54f, 62f, 12f, 3.5f, accent)
            prompt(68f, 100f, 17f, 15f, 103f, 29f, 8f)
        }
    }
    return image
}
