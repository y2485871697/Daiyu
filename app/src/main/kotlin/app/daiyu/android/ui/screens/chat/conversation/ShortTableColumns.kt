package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.foundation.ScrollState
import androidx.compose.runtime.State
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf

// Bits in logical column order. The scroll origin and Row start at the same edge,
// including RTL. -1 always means mount everything (also for a 32-column table).
internal val LocalNativeColumns = compositionLocalOf { -1 }

internal class ShortTableColumns(val scroll: ScrollState, val outerWidth: Int, val paint: TablePaint)

// Heights and the cells that actually determine them must be from one snapshot.
// A font change can alter the tallest cell without changing the row height.
internal class ShortNativeEdges(count: Int, compute: (IntArray) -> IntArray) : State<IntArray> {
    private class Result(val edges: IntArray, val tallest: IntArray)
    private val current = derivedStateOf {
        val tallest = IntArray(count)
        Result(compute(tallest), tallest)
    }
    override val value: IntArray get() = current.value.edges
    fun witnesses(edges: IntArray): IntArray? = current.value.takeIf { it.edges === edges }?.tallest
}

// Include both partial edge cells. The bound deliberately includes the outer
// frame, so rounding the clip inward cannot drop visible text. Invalid inputs
// fall back to the original entire row, never a guessed set of columns.
internal fun visibleTableColumns(widths: IntArray, scroll: Int, viewport: Int): Int {
    if (widths.size !in 4..32) return -1
    return movingColumnMask(widths, scroll, viewport)
}

// A moving strip shapes ALL cells when there is no tallest-cell witness. Its
// paint mask is separate: even a two-column table can be wider than the clip.
internal fun movingColumnMask(widths: IntArray, scroll: Int, viewport: Int): Int {
    if (widths.size !in 1..32 || viewport <= 0 || scroll < 0) return -1
    val end = scroll.toLong() + viewport
    var x = 0L
    var mask = 0
    for (i in widths.indices) {
        if (widths[i] <= 0) return -1
        val next = x + widths[i]
        if (x < end && next > scroll) mask = mask or (1 shl i)
        x = next
    }
    return if (mask == 0 || mask.countOneBits() == widths.size) -1 else mask
}

// The exact height probe alone never stands in for a native row. Always mount
// a tallest cell, preferring one already inside the clip; check the row again
// after measurement. Partial rows cannot publish a verified geometry entry.
internal fun nativeTableColumns(visible: Int, tallest: Int, count: Int): Int {
    if (visible == -1 || visible == 0 || tallest == 0 || count !in 4..32) return -1
    val valid = -1 ushr (32 - count)
    if (((visible or tallest) and valid.inv()) != 0) return -1
    val mask = if ((visible and tallest) != 0) visible else visible or tallest.takeLowestOneBit()
    return if (mask == valid) -1 else mask
}
