package app.daiyu.android.context

internal class SummaryCapacityFailure(message: String) : IllegalArgumentException(message)

/** Measure UTF-8 ranges without assembling probe prompts. Only materialize admitted request bodies. */
internal class SummaryChunkPlanner(
    private val budget: Long,
    private val promptPrefix: (String) -> String,
    private val maxChunks: Int,
) {
    private fun bytes(text: String, start: Int = 0, end: Int = text.length): Long =
        Utf8Payload.byteCount(text, Long.MAX_VALUE, start, end)

    fun promptBytes(body: String, task: String): Long = bytes(promptPrefix(task)) + bytes(body)
    fun fits(body: String, task: String): Boolean = promptBytes(body, task) <= budget

    fun source(rows: Sequence<String>, finalTask: String, shardTask: String, check: () -> Unit): List<String> {
        val prefix = bytes(promptPrefix(finalTask))
        val pending = ArrayList<Pair<String, Long>>()
        var cost = 0L
        var sourceIndex = 0
        var grouping: Groups? = null
        val input = rows.iterator()
        while (input.hasNext()) {
            check()
            val row = input.next()
            val size = bytes(row)
            if (grouping == null) {
                if (pending.isNotEmpty()) cost++ // UTF-8 newline
                cost += size
                if (prefix + cost <= budget) {
                    pending += row to size
                    sourceIndex++
                    continue
                }
                val split = Groups(shardTask, check)
                pending.forEachIndexed { index, (body, rowBytes) -> split.add(index, body, rowBytes) }
                grouping = split
                pending.clear()
            }
            checkNotNull(grouping).add(sourceIndex++, row, size)
        }
        return grouping?.finish() ?: listOf(pending.joinToString("\n") { it.first })
    }

    fun groups(rows: List<String>, task: String, check: () -> Unit): List<String> {
        val groups = Groups(task, check)
        rows.forEachIndexed { index, row -> groups.add(index, row, bytes(row)) }
        return groups.finish()
    }

    private inner class Groups(task: String, private val check: () -> Unit) {
        private val prefix = bytes(promptPrefix(task))
        private val chunks = ArrayList<String>()
        private val pending = ArrayList<String>()
        private var pendingBytes = 0L
        private fun fits(bodyBytes: Long) = prefix + bodyBytes <= budget
        private fun emit(body: String) {
            if (chunks.size >= maxChunks) throw SummaryCapacityFailure("摘要分块超过 ${maxChunks} 块")
            chunks += body
        }
        private fun flush() {
            if (pending.isNotEmpty()) emit(pending.joinToString("\n"))
            pending.clear()
            pendingBytes = 0
        }
        fun add(index: Int, row: String, size: Long) {
            check()
            if (fits(size)) {
                // The old join treats an empty leading row as no pending content.
                if (pending.isEmpty() && row.isEmpty()) return
                if (pending.isNotEmpty() && !fits(pendingBytes + 1 + size)) flush()
                pendingBytes += size + if (pending.isEmpty()) 0 else 1
                pending += row
            } else {
                flush()
                var from = 0
                while (from < row.length) {
                    // Each UTF-16 code unit needs at least one byte.
                    var low = from + 1
                    val room = budget.coerceAtMost(Int.MAX_VALUE.toLong())
                    var high = minOf(row.length.toLong(), from + room).toInt()
                    var end = from
                    fun header(to: Int) = "[只读历史分片；源序号 $index，UTF-16 $from..$to / ${row.length}]\n" +
                        "不要从分片边界推测结果；未显示的上下文见相邻分片。\n"
                    while (low <= high) {
                        check()
                        val mid = low + (high - low) / 2
                        if (fits(bytes(header(mid)) + bytes(row, from, mid))) { end = mid; low = mid + 1 }
                        else high = mid - 1
                    }
                    if (end < row.length && end > from && row[end - 1].isHighSurrogate() && row[end].isLowSurrogate()) end--
                    if (end <= from) throw SummaryCapacityFailure("摘要输入字节上限不足以容纳摘要指令")
                    emit(header(end) + row.substring(from, end))
                    from = end
                }
            }
        }
        fun finish(): List<String> { flush(); return chunks }
    }
}
