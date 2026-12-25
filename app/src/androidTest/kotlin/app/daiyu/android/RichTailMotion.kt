package app.daiyu.android

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.daiyu.android.diagnostics.ScrollDrawTiming
import app.daiyu.android.diagnostics.ScrollTextTiming
import app.daiyu.android.domain.RunStatus
import app.daiyu.android.ui.screens.chat.conversation.ChatTurnUi
import app.daiyu.android.ui.screens.chat.conversation.markdownBlocksLength
import app.daiyu.android.ui.screens.chat.conversation.markdownTableCellOffsets
import java.io.File

/** Synthetic-only clock probe. A/B/A compares unchanged, deferred append and unchanged.
 * Measure keys are offsets within one immutable prefix, not message identifiers. No file
 * writes, string formatting or unbounded event collections in the text measurement path. */
internal class RichTailMotion : ScrollTextTiming.MeasureTap {
    private val clock = ScrollTextTiming().also { it.measureTap = this }
    private val fields = 10
    private val calls = LongArray(16_384 * fields)
    private var used = 0
    private var overflow = false
    private var tailMeasures = 0
    private var current: Visit? = null
    private var prefixDraws = 0L
    private var suffixTableDraws = 0L
    private var priorRowDraws = 0L
    private val samples = ArrayList<Pair<String, LongArray>>(128)
    @Volatile var distance = 0f
        private set
    fun scroll(delta: Float) { distance += delta }
    fun start() = ScrollTextTiming.beginReplay(clock)
    override fun drawn(kind: ScrollTextTiming.RowKind, offset: Int, whole: Int) {
        if (kind == ScrollTextTiming.RowKind.TAIL && offset >= 0 && whole > 0) current?.ink(offset, whole)
    }

    override fun record(start: Long, end: Long, path: ScrollTextTiming.MeasurePath, change: ScrollTextTiming.InputChange,
        kind: ScrollTextTiming.RowKind, rowNs: Long, bodyNs: Long, offset: Int, length: Int, width: Int) {
        if (used == calls.size) { overflow = true; return }
        if (kind == ScrollTextTiming.RowKind.TAIL) {
            tailMeasures++
            if (offset >= prefixEnd && length > 0) current?.measureAppend(start)
        }
        calls[used++] = start; calls[used++] = end
        calls[used++] = path.ordinal.toLong(); calls[used++] = change.ordinal.toLong()
        calls[used++] = kind.ordinal.toLong(); calls[used++] = rowNs; calls[used++] = bodyNs
        calls[used++] = offset.toLong(); calls[used++] = length.toLong(); calls[used++] = width.toLong()
    }

    fun mark(name: String) {
        if (samples.size >= 256) { overflow = true; return }
        val tables = clock.tableWorkSnapshot()
        samples.add(name to (longArrayOf(System.nanoTime(), used.toLong() / fields, tailMeasures.toLong(),
            (distance * 1000).toLong()) + tables.copyOfRange(0, 5) + clock.draws.completedWork() +
            longArrayOf(prefixEnd.toLong(), fullEnd.toLong(), current?.appendMeasureNs ?: 0L,
                current?.appendInkNs ?: 0L, current?.lastInkNs ?: 0L,
                prefixDraws, suffixTableDraws, priorRowDraws)))
    }

    private fun section(i: Int) = buildString {
        append("### $i. 首绘与滚动\n\n**分组记录** 中英文并排，比较相邻时间段的变化。\n\n")
        append("|会话|阶段 Stage|样本数|首绘 ms|耗时 P95|内存 MiB|校验结果|备注说明|\n")
        append("|---|---|---:|---:|---:|---:|---|---|\n")
        repeat(12) { j ->
            append("|组$i|第${j + 1}轮|${67+j}|${215+j*3}|${31+j}.6|${154+j*2}|一致|多窗口并行读写与滚动验证|\n")
        }
        append("\n```text\nsample-$i\n```\n\n第 $i 组结束。\n\n")
    }
    private val prefix = (1..8).joinToString("") { section(it) }
    private val full = prefix + section(9)
    // Offsets are in displayed UTF-16 slots, NOT in the raw Markdown input.
    // Fail before measuring if the append rewrites a block in the original prefix.
    private val original = MarkdownParser.parseStreaming(prefix)
    private val prefixEnd = markdownBlocksLength(original)
    private val combined = MarkdownParser.parseStreaming(full)
    private val fullEnd = combined.let { blocks ->
        check(blocks.take(original.size) == original && original.count { it is MarkdownBlock.Table } == 8)
        markdownBlocksLength(blocks).also { check(it > prefixEnd) }
    }
    // Exactly one newly appended table. Map every displayed offset to its row
    // once, before mounting. An old row requires a prior positive draw in a
    // strictly later row, not merely a measurement or a later column.
    private val suffixRow = IntArray(fullEnd - prefixEnd) { -1 }.also { index ->
        val added = combined.drop(original.size)
        val table = added.filterIsInstance<MarkdownBlock.Table>().single()
        val base = markdownBlocksLength(added.takeWhile { it !== table })
        val first = markdownTableCellOffsets(table).map { it.first() }
        val end = markdownBlocksLength(listOf(table))
        first.forEachIndexed { row, offset ->
            index.fill(row, base + offset, base + (first.getOrNull(row + 1) ?: end))
        }
    }
    inner class Visit {
        private var highestRowDrawn = -1
        private val question = ChatTurnUi.User("recent", "Recent")
        private val answer = ChatTurnUi.Assistant("live-table", finalText = prefix,
            status = RunStatus.RUNNING, isStreaming = true)
        var turns by mutableStateOf(listOf<ChatTurnUi>(question, answer))
            private set
        private var pending = false
        private var applied = false
        private var committed = false
        private var prior = 0
        private var prefixInk = false
        var appendMeasureNs = 0L
            private set
        var appendInkNs = 0L
            private set
        var lastInkNs = 0L
            private set
        fun attach() {
            prior = tailMeasures
            current = this
        }
        fun measureAppend(start: Long) {
            check(applied) { "suffix measured before publication" }
            if (appendMeasureNs == 0L) appendMeasureNs = start
        }
        fun ink(offset: Int, whole: Int) {
            if (offset < prefixEnd) {
                prefixDraws++
                if (offset + whole == prefixEnd) prefixInk = true
                return
            }
            check(applied && appendMeasureNs != 0L)
            if (appendInkNs == 0L) appendInkNs = System.nanoTime()
            check(offset < fullEnd && whole <= fullEnd - offset) { "ink outside synthetic display range" }
            val row = suffixRow[offset - prefixEnd]
            if (row >= 0) {
                suffixTableDraws++
                if (row < highestRowDrawn) priorRowDraws++
                if (row > highestRowDrawn) highestRowDrawn = row
            }
            if (offset + whole == fullEnd && lastInkNs == 0L) lastInkNs = System.nanoTime()
        }
        fun prefixDrawn() = prefixInk && tailMeasures > prior
        fun suffixDrawn() = lastInkNs > 0L
        fun commit(name: String) {
            mark(name)
            if (pending) committed = true
        }
        fun queueAppend() {
            check(!pending && !applied)
            pending = true
            mark("queued")
        }
        fun onChatIdle() {
            mark("chat_idle")
            if (!pending) return
            check(committed)
            pending = false
            applied = true
            mark("publish")
            turns = listOf(question, answer.copy(finalText = full))
        }
        fun verify() {
            check(prefixDrawn() && applied && !pending && suffixDrawn())
            check(appendMeasureNs > 0L && appendMeasureNs <= appendInkNs && appendInkNs <= lastInkNs)
            current = null
        }
    }

    fun finish(dir: File) {
        ScrollTextTiming.endReplay(clock)
        check(dir.isDirectory || dir.mkdirs())
        File(dir, "rich-work.csv").bufferedWriter().use { out ->
            out.write("phase,at_ns,measures,tail_measures,scroll_mpx,table_passes,rows,mounted,mismatch,guarded_skips")
            for (k in ScrollDrawTiming.Kind.entries) out.write(",${k.name}_count,${k.name}_ns")
            out.write(",prefix_end,full_end,append_measure_ns,append_ink_ns,last_ink_ns")
            out.write(",prefix_positive_draws,suffix_table_positive_draws,prior_row_positive_draws")
            out.newLine()
            for ((name, values) in samples) {
                check(values.size == 17 + 2 * ScrollDrawTiming.Kind.entries.size)
                out.write("$name,${values.joinToString(",")}"); out.newLine()
            }
        }
        File(dir, "rich-measures.csv").bufferedWriter().use { out ->
            out.write("start_ns,end_ns,path,change,kind,row_ns,body_ns,offset,length,width\n")
            for (i in 0 until used step fields) {
                out.write(calls.copyOfRange(i, i + fields).joinToString(",")); out.newLine()
            }
        }
    }
    fun verify() {
        check(!overflow && used > 0 && used % fields == 0)
        check(prefixDraws > 0 && suffixTableDraws > 0 && priorRowDraws <= suffixTableDraws)
        check(samples.count { it.first == "publish" } == 2)
        check(samples.last().second[4] > 0L) { "no windowed table placement" }
    }
}
