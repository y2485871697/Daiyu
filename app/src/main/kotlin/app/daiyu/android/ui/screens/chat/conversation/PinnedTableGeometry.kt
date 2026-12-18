package app.daiyu.android.ui.screens.chat.conversation

import android.content.res.Configuration
import androidx.compose.runtime.State
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import app.daiyu.android.MarkdownBlock
import app.daiyu.android.MarkdownInline

internal data class TableCellMetrics(val width: Int, val header: TextStyle, val body: TextStyle)

// Snapshot the values as well as checking provider identity. A new resolver or a
// custom density implementation need not resolve identical nominal inputs alike.
internal class TableEnvironment(val density: Density, val resolver: Any, val direction: LayoutDirection,
    configuration: Configuration,
) {
    private val scale = density.fontScale
    private val pixels = density.density
    private val config = Configuration(configuration)
    fun matches(other: TableEnvironment) = density === other.density && resolver === other.resolver &&
        direction == other.direction && scale == other.scale && pixels == other.pixels && config == other.config
}

/** No table/row tree, modifiers, placeables, text layouts or UI callbacks. */
internal class PinnedTableInput private constructor(val cells: List<String>, val columns: List<TableCellMetrics>,
    val inset: Int, private val environment: TableEnvironment,
) {
    fun matches(other: PinnedTableInput) = inset == other.inset && environment.matches(other.environment) &&
        columns == other.columns && cells == other.cells

    companion object {
        // Caller has already checked plainWindowRows, including row shape and cell type.
        fun freeze(table: MarkdownBlock.Table, columns: List<MarkdownTableColumn>, inset: Int,
            environment: TableEnvironment,
        ): PinnedTableInput? {
            val size = (table.rows.size + 1) * columns.size
            if (size !in 1..4096) return null
            val cells = ArrayList<String>(size)
            var left = 65536
            for (i in 0..table.rows.size) {
                val row = if (i == 0) table.header else table.rows[i - 1]
                for (cell in row) {
                    val text = (cell.single() as MarkdownInline.Text).text
                    left -= text.length
                    if (left < 0) return null
                    cells.add(text)
                }
            }
            return PinnedTableInput(cells, columns.map { TableCellMetrics(checkNotNull(it.innerPx), it.header, it.body) },
                inset, environment)
        }
    }
}

/** One slot in this list's viewport. Publish only after native placement agrees.
 * Reuse the observable computation, not its last array: font state changes must
 * still invalidate measurements even if the row was disposed while offscreen. */
internal class PinnedTableGeometry {
    class Entry(val input: PinnedTableInput, val edges: State<IntArray>)
    private var last: Entry? = null
    fun find(input: PinnedTableInput) = last?.takeIf { it.input.matches(input) }
    fun placed(entry: Entry, mismatch: Boolean) {
        if (!mismatch) last = entry else if (last === entry) last = null
    }
}
