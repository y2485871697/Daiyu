package app.daiyu.android.domain.appearance

/** Zero means inherit the palette. Explicit colors are opaque, including black. */
data class TerminalDesign(
    val dayBase: Int = 0, val dayInk: Int = 0,
    val nightBase: Int = 0, val nightInk: Int = 0,
    val scale: Int = 100, val angle: Int = 12, val dots: Boolean = true,
) {
    fun normalized() = TerminalDesign(opaque(dayBase), opaque(dayInk), opaque(nightBase), opaque(nightInk),
        scale.coerceIn(78, 112), angle.coerceIn(0, 20), dots)

    fun colors(dark: Boolean, palette: Int): Pair<Int, Int> {
        val defaults = preset(dark, palette)
        return (if (dark) nightBase else dayBase).takeUnless { it == 0 }.let { it ?: defaults.first } to
            ((if (dark) nightInk else dayInk).takeUnless { it == 0 } ?: defaults.second)
    }

    fun hasColors(dark: Boolean) = if (dark) nightBase != 0 || nightInk != 0 else dayBase != 0 || dayInk != 0

    fun withColors(dark: Boolean, base: Int = 0, ink: Int = 0) = if (dark) copy(nightBase = base, nightInk = ink)
        else copy(dayBase = base, dayInk = ink)

    fun closest(dark: Boolean, base: Int, ink: Int): Int = (0..5).minBy { i ->
        val (bg, fg) = preset(dark, i)
        distance(bg, base) + 2 * distance(fg, ink)
    }

    fun systemDetail() = when {
        !dots -> 2
        scale < 93 || (scale == 93 && angle >= 15) -> 1
        else -> 0
    }

    companion object {
        private fun opaque(value: Int) = if (value == 0) 0 else value or -0x1000000
        private fun distance(a: Int, b: Int) = (0..16 step 8).sumOf { shift ->
            val delta = ((a shr shift) and 255) - ((b shr shift) and 255)
            delta * delta
        }
        fun legacy(detail: Int) = when (detail) {
            1 -> TerminalDesign(scale = 86, angle = 18)
            2 -> TerminalDesign(dots = false)
            else -> TerminalDesign()
        }
        private val tones = listOf(
            intArrayOf(0xf2f0ff, 0x795bdb, 0x242039, 0xb69aff), intArrayOf(0xe5f4ff, 0x247bc8, 0x10263f, 0x79c8ff),
            intArrayOf(0xe1f7f0, 0x148776, 0x102f30, 0x6ce2be), intArrayOf(0xfff0d8, 0xce761e, 0x372516, 0xffc273),
            intArrayOf(0xffe9f0, 0xd95886, 0x392131, 0xff9dbb), intArrayOf(0xf1f2f5, 0x484c59, 0x1c1d22, 0xe3e4ec),
        )
        fun preset(dark: Boolean, palette: Int): Pair<Int, Int> {
            val row = tones[palette.coerceIn(0, 5)]
            val start = if (dark) 2 else 0
            return opaque(row[start]) to opaque(row[start + 1])
        }
    }
}
