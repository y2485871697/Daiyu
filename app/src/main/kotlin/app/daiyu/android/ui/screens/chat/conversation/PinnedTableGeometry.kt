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

/** Two independent publications in one list. Never publish a skipped or partially
 * mounted table. The array identity is only a validation stamp; layout always
 * reads the observable state, including on the first measure after remount. */
internal class ShortTableGeometry {
    class Entry(val input: PinnedTableInput, val edges: State<IntArray>)
    class Verified(val entry: Entry, private val generation: IntArray) {
        fun agrees(edges: IntArray) = generation === edges
    }
    private var recent: Verified? = null
    private var previous: Verified? = null

    fun find(input: PinnedTableInput): Verified? = recent?.takeIf { it.entry.input.matches(input) }
        ?: previous?.takeIf { it.entry.input.matches(input) }

    fun placed(entry: Entry, edges: IntArray, mounted: Int, mismatch: Boolean) {
        // Placement-only scroll normally needs no key comparison or allocation.
        val current = when {
            recent?.entry === entry -> recent
            previous?.entry === entry -> previous
            else -> null
        }
        if (!mismatch && mounted != edges.lastIndex && (current == null || current.agrees(edges))) return
        val old = current ?: find(entry.input)
        if (mismatch || mounted != edges.lastIndex) {
            // A font change can invalidate a publication while the table is detached.
            if (old == null) return
            if (old === recent) recent = previous
            previous = null
            return
        }
        if (old != null && old.agrees(edges)) {
            if (old === recent) return
            previous = recent
            recent = old
        } else {
            if (old == null || old !== recent) previous = recent
            recent = Verified(entry, edges)
        }
    }

    companion object {
        // Called only for plainWindowRows with resolved positive inner widths.
        fun freeze(table: MarkdownBlock.Table, columns: List<MarkdownTableColumn>, inset: Int,
            environment: TableEnvironment,
        ): PinnedTableInput? {
            if (table.rows.size !in 3..127 || (table.rows.size + 1) * columns.size !in 1..512) return null
            return PinnedTableInput.freeze(table, columns, inset, environment)
                ?.takeIf { input -> input.cells.sumOf { it.length } <= 8192 }
        }
    }
}
