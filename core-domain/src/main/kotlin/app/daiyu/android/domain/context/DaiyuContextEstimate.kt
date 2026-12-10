package app.daiyu.android.domain.context

import kotlin.math.ceil

/** Local-only price of visible input. Provider occupancy is never inferred from this value. */
object DaiyuContextEstimate {
    const val MESSAGE_OVERHEAD = 3L

    fun text(value: String): Long = if (value.isEmpty()) 0 else ((textUnits(value, 0, value.length) + 2) / 4).coerceAtLeast(1)

    /** Quarter-token units for a range; an unpaired surrogate is priced as one ordinary code unit. */
    fun textUnits(value: String, start: Int, end: Int): Long {
        var units = 0L
        var offset = start
        while (offset < end) {
            val first = value[offset++]
            val code = if (first.isHighSurrogate() && offset < end && value[offset].isLowSurrogate())
                Character.toCodePoint(first, value[offset++]) else first.code
            units += when (code) {
                in 0x3400..0x4DBF, in 0x4E00..0x9FFF, in 0xF900..0xFAFF,
                in 0x3040..0x30FF, in 0xAC00..0xD7AF, in 0x3000..0x303F,
                in 0xFF00..0xFFEF, in 0x20000..0x2A6DF -> 6
                else -> 1
            }
        }
        return units
    }

    fun image(width: Int, height: Int): Long {
        val edge = maxOf(width, height)
        val scale = if (edge > 2048) 2048f / edge else 1f
        return maxOf(85L, (ceil(width * scale / 32) * ceil(height * scale / 32)).toLong())
    }

    fun summaryOutputLimit(window: Long): Int =
        minOf(16_384L, maxOf(8192L, window / 8), maxOf(1024L, window / 4)).toInt()

    fun summaryRetryLimit(current: Int, window: Long, input: Long, providerRoom: Long = Long.MAX_VALUE): Int? {
        if (current <= 0 || window <= 0 || input < 0) return null
        val realInputCeiling = window - maxOf(512L, window / 20)
        val limit = minOf(2L * current, 32_768L, realInputCeiling.coerceAtLeast(0) - input, providerRoom)
        return limit.takeIf { it >= current.toLong() + minOf(current, 4096) }?.toInt()
    }

    fun summaryInputLimit(window: Long, output: Int): Long {
        val planningWindow = minOf(window, 128_000L)
        return (planningWindow - output - maxOf(512L, planningWindow / 20)).coerceAtLeast(0)
    }
}
