package app.daiyu.android.storage

import app.daiyu.android.diagnostics.HeapSite
import app.daiyu.android.diagnostics.heapSite
import app.daiyu.android.domain.*
import app.daiyu.android.domain.HistoryLeafList.PackedText
import app.daiyu.android.domain.HistoryLeafList.PackedTool
import app.daiyu.android.domain.context.ContextRevision
import app.daiyu.android.memory.Dmr
import app.daiyu.android.memory.DmrArea
import java.lang.ref.WeakReference

/** Private to one traversal, never retained by an immutable list or its getters. */
internal class ColdTextScratch(val active: () -> Unit = SendHistoryRead::checkInterrupted) {
    // At most one traversal's previous row. A weak source can only nominate
    // immutable, already verified pages; no owner, row or SQL verdict is shared.
    private val previous = ArrayList<Pair<WeakReference<String>, WeakReference<ColdText>>>(4)
    fun prior(value: String): ColdText? {
        for ((source, packed) in previous) if (source.get() == value) return packed.get()
        return null
    }
    fun rotate(folded: Map<String, ColdText?>) {
        previous.clear()
        for ((source, packed) in folded) {
            if (packed != null) previous.add(WeakReference(source) to WeakReference(packed))
            if (previous.size == 4) break
        }
    }
    private var pool: DmrHistoryPage.Pool? = null
    fun pages() = pool ?: DmrHistoryPage.Pool(active).also { pool = it }
    fun release() { pool?.release() }
}

/** Immutable, transaction-independent leaves. No closures over the source row, SQL
 * connection or builder. A frozen send must not expand these lists into ArrayLists. */
internal class ColdHistoryList<T> private constructor(entries: List<() -> T>,
    internal val bodyUnits: Long) : HistoryLeafList<T>(entries) {
    private fun slot(index: Int): () -> Any? = leafAt(index)
    internal fun linkedReceipts() = indices.count { slot(it) is ColdReceiptWire }

    // One scratch per SQL traversal. Neither a hit nor any row, call, string or
    // SQL verdict survives a comparison. The SQL side is always decoded first.
    internal class Comparison {
        private val buffer by lazy(LazyThreadSafetyMode.NONE) { ByteArray(DmrHistoryPage.MAX_BYTES) }

        private fun equal(packed: (() -> String)?, original: String?, actual: String?): Boolean = when (packed) {
            null -> original == actual
            is ColdText -> actual != null && packed.matches(actual, buffer)
            else -> packed() == actual
        }

        fun block(expected: List<MessageBlock>, index: Int, actual: MessageBlock): Boolean {
            val leaf = (expected as? ColdHistoryList<*>)?.slot(index)
            return when (leaf) {
                is PackedText -> actual is MessageBlock.Text && leaf.id == actual.itemId &&
                    equal(leaf.body, null, actual.text)
                is PackedTool -> actual is MessageBlock.Tool && leaf.base.invocation.id == actual.invocation.id &&
                    leaf.base.invocation.name == actual.invocation.name &&
                    equal(leaf.args, leaf.base.invocation.arguments, actual.invocation.arguments) &&
                    equal(leaf.output, leaf.base.result, actual.result)
                else -> expected[index] == actual
            }
        }

        fun item(expected: List<String>, index: Int, actual: String): Boolean =
            when (val leaf = (expected as? ColdHistoryList<*>)?.slot(index)) {
                is ColdText -> leaf.matches(actual, buffer)
                is ColdReceiptWire -> leaf.matches(actual, buffer)
                else -> expected[index] == actual
            }

        fun segment(expected: MessageHistorySegment, actual: MessageHistorySegment): Boolean {
            // Compare every other data-class field (including reasoning and time)
            // by the original equality implementation, not a second schema.
            if (expected.blocks.size != actual.blocks.size || expected.protocolItems.size != actual.protocolItems.size ||
                expected.copy(blocks = actual.blocks, protocolItems = actual.protocolItems) != actual) return false
            return actual.blocks.indices.all { block(expected.blocks, it, actual.blocks[it]) } &&
                actual.protocolItems.indices.all { item(expected.protocolItems, it, actual.protocolItems[it]) }
        }
    }

    // Only the final private slot types can supply premeasured fields. A
    // caller-defined list or callback must still go through the ordinary checks.
    internal fun validateBlocks(field: (String) -> Unit) {
        fun validate(cold: (() -> String)?, plain: String?) {
            when (cold) {
                null -> plain?.let(field)
                is ColdText -> MessageHistoryCodec.checkFieldBytes(cold.fieldBytes)
                else -> field(cold())
            }
        }
        for (i in indices) when (val leaf = slot(i)) {
            is PackedText -> validate(leaf.body, null)
            is PackedTool -> {
                validate(leaf.args, leaf.base.invocation.arguments)
                validate(leaf.output, leaf.base.result)
            }
            else -> when (val block = leaf() as MessageBlock) {
                is MessageBlock.Text -> field(block.text)
                is MessageBlock.Tool -> { field(block.invocation.arguments); block.result?.let(field) }
                is MessageBlock.Video, is MessageBlock.Image -> Unit
            }
        }
    }

    internal fun protocolUnits(i: Int): Int = when (val leaf = slot(i)) {
        is ColdText -> leaf.units
        is ColdReceiptWire -> leaf.units
        else -> (leaf() as String).length
    }

    internal fun validateProtocol(field: (String) -> Unit) {
        for (i in indices) when (val leaf = slot(i)) {
            is ColdText -> MessageHistoryCodec.checkFieldBytes(leaf.fieldBytes)
            is ColdReceiptWire -> MessageHistoryCodec.checkFieldBytes(leaf.fieldBytes)
            else -> field(leaf() as String)
        }
    }

    internal fun sameSlot(index: Int, other: ColdHistoryList<*>) = slot(index) === other.slot(index)

    internal fun toolCharacters(): Long = indices.sumOf { index ->
        val leaf = slot(index)
        val packed = leaf as? PackedTool
        val tool = packed?.base ?: (leaf() as MessageBlock.Tool)
        fun units(cold: (() -> String)?, plain: String?) = when (cold) {
            null -> plain?.length ?: 0
            is ColdText -> cold.units
            else -> cold().length
        }
        tool.invocation.id.value.length.toLong() + tool.invocation.name.length +
            units(packed?.args, tool.invocation.arguments) + units(packed?.output, tool.result)
    }

    companion object {
        private fun <T> fixed(value: T): () -> T = { value }
        private fun <T> replace(values: List<T>, transform: (T) -> (() -> T)?): List<T> {
            if (values is ColdHistoryList<*>) return values
            var result: ArrayList<() -> T>? = null
            var units = 0L
            values.forEachIndexed { index, value ->
                // Metadata for the diagnostic only; never use as a storage size or revision.
                if (value is MessageBlock.Text) units += value.text.length
                else if (value is MessageBlock.Tool) units += value.result?.length ?: 0
                val getter = transform(value)
                if (getter != null && result == null) {
                    val prefix = ArrayList<() -> T>(values.size)
                    for (i in 0 until index) prefix.add(fixed(values[i]))
                    result = prefix
                }
                result?.add(getter ?: fixed(value))
            }
            return result?.let { ColdHistoryList(it, units) } ?: values
        }

        // Receipt proofs depend on the ordered tools, never text blocks.
        // Snapshot the immutable slots, not their restored values or a caller list.
        fun toolKeys(blocks: List<MessageBlock>): List<MessageBlock.Tool> {
            val cold = blocks as? ColdHistoryList<*> ?: return blocks.filterIsInstance<MessageBlock.Tool>()
            val tools = ArrayList<() -> MessageBlock.Tool>()
            var units = 0L
            for (index in cold.indices) when (val leaf = cold.slot(index)) {
                is PackedText -> Unit
                is PackedTool -> {
                    tools.add(leaf)
                    units += (leaf.output as? ColdText)?.units ?: leaf.base.result?.length ?: 0
                }
                else -> (leaf() as? MessageBlock.Tool)?.let { tool ->
                    tools.add(fixed(tool))
                    units += tool.result?.length ?: 0
                }
            }
            return ColdHistoryList(tools, units)
        }

        // A position is only for the reference index, never a validation or send row.
        fun positions(blocks: List<MessageBlock>, strip: (MessageBlock) -> MessageBlock): List<MessageBlock> {
            val cold = blocks as? ColdHistoryList<*> ?: return blocks.map(strip)
            return cold.indices.map { i ->
                when (val leaf = cold.slot(i)) {
                    is PackedText -> MessageBlock.Text(leaf.id, "")
                    is PackedTool -> leaf.position()
                    else -> strip(blocks[i])
                }
            }
        }

        // A non-null packed output is a completed result, even if base.result
        // is null. Unknown slots always use the full block, never its position.
        fun unresolved(blocks: List<MessageBlock>): Boolean {
            if (blocks is app.daiyu.android.context.SharedReceiptProtocol.ToolList) return false
            if (blocks !is ColdHistoryList<*>) return blocks.any { it is MessageBlock.Tool && it.result == null }
            return blocks.indices.any { i -> when (val leaf = blocks.slot(i)) {
                is PackedText -> false
                is PackedTool -> leaf.output == null && leaf.base.result == null
                else -> (blocks[i] as? MessageBlock.Tool)?.let { it.result == null } == true
            } }
        }

        fun videos(blocks: List<MessageBlock>): List<MessageBlock.Video> {
            if (blocks !is ColdHistoryList<*>) return blocks.filterIsInstance<MessageBlock.Video>()
            return blocks.indices.mapNotNull { i ->
                when (blocks.slot(i)) {
                    is PackedText, is PackedTool -> null
                    else -> blocks[i] as? MessageBlock.Video
                }
            }
        }

        private fun reason(base: ReportedReasoning, body: ColdText): () -> ReportedReasoning = { base.copy(text = body()) }

        fun pack(row: Message, encoder: PackedSqlBytes.Encoder, scratch: ColdTextScratch): Message {
            return try { packRow(row, encoder, scratch) } finally { scratch.release() }
        }

        private fun packRow(row: Message, encoder: PackedSqlBytes.Encoder, scratch: ColdTextScratch): Message {
            // Only after validating the complete row. Equal independent spellings share
            // one compressed representation. The lookup itself never escapes.
            val folded = HashMap<String, ColdText?>()
            fun leaf(value: String): ColdText? {
                if (value.length < ColdText.MIN) return null
                scratch.active()
                if (!folded.containsKey(value)) {
                    folded[value] = scratch.prior(value) ?: ColdText.make(value, encoder, scratch.pages())
                }
                return folded[value]
            }
            // Only this row owns the candidate index. A block and its protocol
            // spelling can occur in both columns, or in the segment alone.
            val results = HashMap<String, String>()
            val wires = HashMap<String, ColdReceiptWire>()
            fun blocks(values: List<MessageBlock>) = replace(values) { block ->
                when (block) {
                    is MessageBlock.Text -> leaf(block.text)?.let { PackedText(block.itemId, it) }
                    is MessageBlock.Tool -> {
                        val result = block.result
                        if (result != null && result.length >= ColdReceiptWire.MIN) results[block.invocation.id.value] = result
                        val args = leaf(block.invocation.arguments)
                        val output = block.result?.let { leaf(it) }
                        if (args == null && output == null) null else {
                            val call = if (args == null) block.invocation else block.invocation.copy(arguments = "")
                            PackedTool(MessageBlock.Tool(call, if (output == null) block.result else null), args, output)
                        }
                    }
                    else -> null
                }
            }
            fun protocol(values: List<String>) = replace(values) { raw ->
                if (results.isEmpty() || raw.length < ColdReceiptWire.MIN) leaf(raw)
                else wires[raw] ?: ColdReceiptWire.match(raw, results, scratch.active, ::leaf)
                    ?.also { wires[raw] = it } ?: leaf(raw)
            }
            fun reasons(values: List<ReportedReasoning>) = replace(values) { item ->
                leaf(item.text)?.let { reason(item.copy(text = ""), it) }
            }
            val body = blocks(row.blocks)
            val wire = protocol(row.protocolItems)
            val reported = reasons(row.reportedReasoning)
            val segments = row.historySegments.map { segment ->
                val b = blocks(segment.blocks)
                val p = protocol(segment.protocolItems)
                val r = reasons(segment.reportedReasoning)
                if (b === segment.blocks && p === segment.protocolItems && r === segment.reportedReasoning) segment
                else segment.copy(blocks = b, protocolItems = p, reportedReasoning = r)
            }
            scratch.active()
            scratch.rotate(folded)
            return if (wires.isEmpty() && folded.values.none { it != null }) row else row.copy(blocks = body,
                protocolItems = wire, reportedReasoning = reported, historySegments = segments)
        }
    }
}

/** Exact UTF-16 units, including NUL and unpaired surrogates. Never normalize text,
 * parse protocol JSON or treat a compressed size as a SQL revision witness. */
internal class ColdText private constructor(internal val units: Int, private val pages: List<DmrHistoryPage>,
    original: String) : ContextRevision.PagedText(original) {
    private val ascii = pages.all { it.ascii }
    internal val pageCapacity = pages.maxOf { it.size }
    internal val fieldBytes = MessageHistoryCodec.longFieldBytes(original)

    override fun emitRevision(sink: ContextRevision.PageSink) {
        val buffer = sink.scratch(pageCapacity)
        if (ascii) {
            for (page in pages) {
                SendHistoryRead.checkInterrupted()
                page.restoreAt(buffer, 0)
                sink.ascii(buffer, page.size)
            }
        } else visitUnits(buffer, comparing = false) { sink.put(it) }
        app.daiyu.android.diagnostics.RuntimeDiagnostics.checkpointPressure?.sendWindow?.revisionPages(units)
    }

    private var recent = WeakReference(original)
    @Synchronized override fun invoke(): String = recent.get() ?: restore().also { recent = WeakReference(it) }

    // Compare the actual page contents without allocating a second full
    // String/CharArray. Keep this count separate from materialized units.
    internal inline fun visitUnits(buffer: ByteArray, comparing: Boolean = true, visit: (Char) -> Unit) {
        if (comparing) app.daiyu.android.diagnostics.RuntimeDiagnostics.checkpointPressure?.sendWindow?.compared(units)
        var count = 0
        for (page in pages) {
            SendHistoryRead.checkInterrupted()
            page.restoreAt(buffer, 0)
            if (page.ascii) {
                for (i in 0 until page.size) visit((buffer[i].toInt() and 255).toChar())
                count += page.size
            } else {
                check(page.size % 2 == 0)
                for (i in 0 until page.size step 2) {
                    visit(((buffer[i].toInt() and 255) or (buffer[i + 1].toInt() shl 8)).toChar())
                }
                count += page.size / 2
            }
        }
        check(count == units)
    }

    internal fun matches(actual: String, buffer: ByteArray): Boolean {
        if (actual.length != units) return false
        var offset = 0
        visitUnits(buffer) { if (actual[offset++] != it) return false }
        return offset == units
    }

    internal fun restore(): String {
        SendHistoryRead.checkInterrupted()
        app.daiyu.android.diagnostics.RuntimeDiagnostics.checkpointPressure?.sendWindow?.restoration(units, wire = false)
        val work = if (ascii) units.toLong() else units * 2L + pageCapacity
        val owner = Dmr.owner()
        return Dmr.track(DmrArea.HISTORY, work, owner).use {
            val text = if (ascii) {
                val bytes = heapSite(HeapSite.NEW_COLD_BYTES, units) { ByteArray(units) }
                var offset = 0
                for (page in pages) {
                    SendHistoryRead.checkInterrupted()
                    page.restoreAt(bytes, offset)
                    offset += page.size
                }
                check(offset == units)
                SendHistoryRead.checkInterrupted()
                heapSite(HeapSite.WORK_COLD_STRING, units) { String(bytes, Charsets.US_ASCII) }
            } else {
                val size = (units * 2L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                val chars = heapSite(HeapSite.NEW_COLD_CHARS, size) { CharArray(units) }
                val buffer = heapSite(HeapSite.NEW_COLD_BYTES, pageCapacity) { ByteArray(pageCapacity) }
                var at = 0
                visitUnits(buffer, comparing = false) { chars[at++] = it }
                check(at == units)
                SendHistoryRead.checkInterrupted()
                heapSite(HeapSite.WORK_COLD_STRING, size) { String(chars) }
            }
            Dmr.observe(DmrArea.HISTORY, if (ascii) units.toLong() else units * 2L, owner)
            SendHistoryRead.checkInterrupted()
            text
        }
    }

    companion object {
        const val MIN = 16 * 1024
        // Historical revision-probe span. Actual pages are smaller divisors
        // so the fixture still crosses a page with the same workload.
        const val CHUNK = 128 * 1024
        fun make(value: String, encoder: PackedSqlBytes.Encoder, pool: DmrHistoryPage.Pool): ColdText? {
            if (value.length < MIN) return null
            return ColdText(value.length, pool.pages(value, encoder) ?: return null, value)
        }
    }
}
