package app.daiyu.android.model.generation

/** A named choice promises geometry, not a fixed output size. Never parse a translated UI label. */
internal data class ImagePreset private constructor(val label: String, val width: Int, val height: Int, val hd: Boolean = false) {
    val ratio get() = "$width:$height"

    companion object {
        private val shape = Regex("(portrait|landscape)_([1-9][0-9]?)_([1-9][0-9]?)")
        fun parse(code: String): ImagePreset? {
            if (code == "square") return ImagePreset("正方形", 1, 1)
            if (code == "square_hd") return ImagePreset("高清正方形", 1, 1, hd = true)
            val (kind, major, minor) = shape.matchEntire(code)?.destructured ?: return null
            val a = major.toInt()
            val b = minor.toInt()
            if (a <= b || a > b * 10) return null
            return if (kind == "portrait") ImagePreset("竖版 $b:$a", b, a)
                else ImagePreset("横版 $a:$b", a, b)
        }
    }
}

/** Encode an aspect as an exact, 16-aligned canvas. This is a wire hint only, not a new
 * inventory option or an output pixel guarantee. Reject unrepresentable shapes before send. */
internal fun ImagePreset.canvas(): String {
    val long = maxOf(width, height)
    require(long <= 3 * minOf(width, height))
    val limit = if (width == height && !hd) 1024 else 1536
    for (edge in limit downTo 16 step 16) {
        if (edge * width % long != 0 || edge * height % long != 0) continue
        val w = edge * width / long
        val h = edge * height / long
        if (w % 16 == 0 && h % 16 == 0 && w * h >= 655_360) return "${w}x${h}"
    }
    throw IllegalArgumentException("No exact aligned canvas")
}
