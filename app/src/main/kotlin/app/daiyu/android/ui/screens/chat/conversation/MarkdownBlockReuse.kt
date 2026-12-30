package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.MarkdownBlock

/** Reuse immutable, detached blocks only after the current whole document has been parsed. */
internal fun reuseMarkdownBlocks(previous: List<MarkdownBlock>?, parsed: List<MarkdownBlock>): List<MarkdownBlock> {
    if (previous == null || previous === parsed) return parsed
    var unchanged = previous.size == parsed.size
    val blocks = List(parsed.size) { index ->
        val block = parsed[index]
        val old = previous.getOrNull(index)
        val reused = if (old is MarkdownBlock.Table && block is MarkdownBlock.Table &&
            old !== block && block.rows.size <= 127 && block.header.size <= 32 &&
            old.headerVisible == block.headerVisible && old.widthHeader == block.widthHeader &&
            old.header == block.header && old.alignment == block.alignment) {
            var shared = 0
            while (shared < minOf(old.rows.size, block.rows.size) && old.rows[shared] == block.rows[shared]) shared++
            if (shared == old.rows.size && shared == block.rows.size) old
            else block.copy(header = old.header, alignment = old.alignment,
                rows = List(block.rows.size) { if (it < shared) old.rows[it] else block.rows[it] })
        } else old?.takeIf { it == block } ?: block
        if (reused !== old) unchanged = false
        reused
    }
    return if (unchanged) previous else blocks
}

// No cache shared between messages. Only the previous applied table can lend
// immutable integer budgets. A new start offset never inherits old coordinates.
internal class TableRevealRows(val table: MarkdownBlock.Table, val lengths: List<List<Int>>, val offsets: List<List<Int>>)

internal fun tableRevealRows(table: MarkdownBlock.Table, old: TableRevealRows?): TableRevealRows {
    val previous = old?.takeIf { it.table.headerVisible == table.headerVisible }
    if (previous == null) {
        val lengths = markdownTableCellLengths(table)
        return TableRevealRows(table, lengths, markdownTableCellOffsets(table, lengths))
    }
    val lengths = ArrayList<List<Int>>(table.rows.size + 1)
    val offsets = ArrayList<List<Int>>(table.rows.size + 1)
    var start = 0L
    for (i in 0..table.rows.size) {
        val cells = if (i == 0) table.header else table.rows[i - 1]
        val prior = if (i == 0) previous.table.header else previous.table.rows.getOrNull(i - 1)
        val same = cells === prior
        val sizes = if (same) previous.lengths[i] else cells.map { markdownInlineLength(it).coerceAtLeast(1) }
        lengths.add(sizes)
        val positioned = same && previous.offsets[i].firstOrNull()?.toLong() == start
        if (positioned) {
            val row = previous.offsets[i]
            offsets.add(row)
            if (i != 0 || table.headerVisible) start = row.last().toLong() + sizes.last()
        } else offsets.add(sizes.map { length ->
            val offset = start.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            if (i != 0 || table.headerVisible) start += length
            offset
        })
    }
    return TableRevealRows(table, lengths, offsets)
}

internal class AppliedTableRows { var latest: TableRevealRows? = null }
