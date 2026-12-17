package app.daiyu.android.context

import app.daiyu.android.domain.context.DaiyuContextEstimate

internal class SummaryCapacityFailure(message: String) : IllegalArgumentException(message)

/** Price ranges without assembling probe prompts. Only materialize admitted request bodies. */
internal class SummaryChunkPlanner(
    private val daiyu: Boolean,
    private val budget: Long,
    private val promptPrefix: (String) -> String,
    private val maxChunks: Int,
) {
    private fun units(text: String, start: Int = 0, end: Int = text.length): Long =
        if (daiyu) DaiyuContextEstimate.textUnits(text, start, end) else (end - start).toLong()

    // Every complete request has a non-empty prefix. Round once, exactly as for a joined prompt.
    private fun tokens(units: Long): Long = if (daiyu) ((units + 2) / 4).coerceAtLeast(1) else (units + 3) / 4
    fun price(body: String, task: String): Long = tokens(units(promptPrefix(task)) + units(body))
    fun fits(body: String, task: String): Boolean = price(body, task) + 16 <= budget

    fun source(rows: Sequence<String>, finalTask: String, shardTask: String, check: () -> Unit): List<String> {
        val prefix = units(promptPrefix(finalTask))
        val pending = ArrayList<Pair<String, Long>>()
        var cost = 0L
        var sourceIndex = 0
        var grouping: Groups? = null
        val input = rows.iterator()
        while (input.hasNext()) {
            check()
            val row = input.next()
            val size = units(row)
            if (grouping == null) {
                if (pending.isNotEmpty()) cost++ // newline has one unit for both estimators
                cost += size
                if (tokens(prefix + cost) + 16 <= budget) {
                    pending += row to size
                    sourceIndex++
                    continue
                }
                val split = Groups(shardTask, check)
                pending.forEachIndexed { index, (body, rowUnits) -> split.add(index, body, rowUnits) }
                grouping = split
                pending.clear()
            }
            checkNotNull(grouping).add(sourceIndex++, row, size)
        }
        return grouping?.finish() ?: listOf(pending.joinToString("\n") { it.first })
    }

    fun groups(rows: List<String>, task: String, check: () -> Unit): List<String> {
        val groups = Groups(task, check)
        rows.forEachIndexed { index, row -> groups.add(index, row, units(row)) }
        return groups.finish()
    }

    private inner class Groups(task: String, private val check: () -> Unit) {
        private val prefix = units(promptPrefix(task))
        private val chunks = ArrayList<String>()
        private val pending = ArrayList<String>()
        private var pendingUnits = 0L
        private fun fits(bodyUnits: Long) = tokens(prefix + bodyUnits) + 16 <= budget
        private fun emit(body: String) {
            if (chunks.size >= maxChunks) throw SummaryCapacityFailure("摘要分块超过 ${maxChunks} 块")
            chunks += body
        }
        private fun flush() {
            if (pending.isNotEmpty()) emit(pending.joinToString("\n"))
            pending.clear()
            pendingUnits = 0
        }
        fun add(index: Int, row: String, size: Long) {
            check()
            if (fits(size)) {
                // The old join treats an empty leading row as no pending content.
                if (pending.isEmpty() && row.isEmpty()) return
                if (pending.isNotEmpty() && !fits(pendingUnits + 1 + size)) flush()
                pendingUnits += size + if (pending.isEmpty()) 0 else 1
                pending += row
            } else {
                flush()
                var from = 0
                while (from < row.length) {
                    // Prefix cost depends on the end offset. A fitting body cannot exceed
                    // 8 UTF-16 units per token (two units per supplementary code point).
                    var low = from + 1
                    val room = (budget - 16).coerceIn(0, Int.MAX_VALUE.toLong()) * 8 + 8
                    var high = minOf(row.length.toLong(), from + room).toInt()
                    var end = from
                    fun header(to: Int) = "[只读历史分片；源序号 $index，UTF-16 $from..$to / ${row.length}]\n" +
                        "不要从分片边界推测结果；未显示的上下文见相邻分片。\n"
                    while (low <= high) {
                        check()
                        val mid = low + (high - low) / 2
                        if (fits(units(header(mid)) + units(row, from, mid))) { end = mid; low = mid + 1 }
                        else high = mid - 1
                    }
                    if (end < row.length && end > from && Character.isHighSurrogate(row[end - 1])) end--
                    if (end <= from) throw SummaryCapacityFailure("摘要模型窗口不足以容纳摘要指令")
                    emit(header(end) + row.substring(from, end))
                    from = end
                }
            }
        }
        fun finish(): List<String> { flush(); return chunks }
    }
}
