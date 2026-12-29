package app.daiyu.android.storage

import app.daiyu.android.diagnostics.HeapSite
import app.daiyu.android.diagnostics.heapSite
import app.daiyu.android.domain.*
import app.daiyu.android.domain.HistoryLeafList.PackedText
import app.daiyu.android.domain.HistoryLeafList.PackedTool
import app.daiyu.android.domain.context.ContextRevision
import java.lang.ref.WeakReference
import java.util.concurrent.CancellationException

/** Private to one traversal, never retained by an immutable list or its getters. */
internal class ColdTextScratch {
    // At most one traversal's previous row. A weak source can only nominate
    // immutable, already verified pages; no owner, row or SQL verdict is shared.
    private val previous = ArrayList<Pair<WeakReference<String>, ColdText>>(4)
    fun prior(value: String): ColdText? {
        for ((source, packed) in previous) if (source.get() == value) return packed
        return null
    }
    fun rotate(folded: Map<String, ColdText?>) {
        previous.clear()
        for ((source, packed) in folded) {
            if (packed != null) previous.add(WeakReference(source) to packed)
            if (previous.size == 4) break
        }
    }
    val slab by lazy(LazyThreadSafetyMode.NONE) { ByteArray(2 * (ColdText.CHUNK + ColdText.MIN)) }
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
        private val buffer by lazy(LazyThreadSafetyMode.NONE) { ByteArray(2 * (ColdText.CHUNK + ColdText.MIN)) }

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

    // These are exact lengths of individual immutable fields, not bodyUnits,
    // compressed charges, or evidence that two strings or two SQL rows match.
    internal fun shortBlockFields(limit: Int): Boolean {
        fun fits(cold: (() -> String)?, plain: String?) = when (cold) {
            null -> (plain?.length ?: 0) <= limit
            is ColdText -> cold.units <= limit
            else -> false
        }
        return indices.all { i -> when (val leaf = slot(i)) {
            is PackedText -> fits(leaf.body, null)
            is PackedTool -> fits(leaf.args, leaf.base.invocation.arguments) && fits(leaf.output, leaf.base.result)
            else -> when (val block = leaf()) {
                is MessageBlock.Text -> block.text.length <= limit
                is MessageBlock.Tool -> block.invocation.arguments.length <= limit && (block.result?.length ?: 0) <= limit
                is MessageBlock.Video, is MessageBlock.Image -> true
                else -> false
            }
        } }
    }

    internal fun shortProtocolFields(limit: Int) = indices.all { i -> when (val leaf = slot(i)) {
        is ColdText -> leaf.units <= limit
        is ColdReceiptWire -> leaf.units <= limit
        else -> (leaf() as String).length <= limit
    } }

    companion object {
        private fun <T> fixed(value: T): () -> T = { value }
        private fun <T> replace(values: List<T>, transform: (T) -> (() -> T)?): List<T> {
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
            // Only after validating the complete row. Equal independent spellings share
            // one compressed representation. The lookup itself never escapes.
            val folded = HashMap<String, ColdText?>()
            fun leaf(value: String): ColdText? {
                if (value.length < ColdText.MIN) return null
                if (!folded.containsKey(value)) {
                    folded[value] = scratch.prior(value) ?: ColdText.make(value, encoder, scratch.slab)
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
                else wires[raw] ?: ColdReceiptWire.match(raw, results, ::leaf)?.also { wires[raw] = it } ?: leaf(raw)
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
            scratch.rotate(folded)
            return if (wires.isEmpty() && folded.values.none { it != null }) row else row.copy(blocks = body,
                protocolItems = wire, reportedReasoning = reported, historySegments = segments)
        }
    }
}

/** Exact UTF-16 units, including NUL and unpaired surrogates. Never normalize text,
 * parse protocol JSON or treat a compressed size as a SQL revision witness. */
internal class ColdText private constructor(internal val units: Int, private val pages: List<PackedSqlBytes>,
    original: String, private val ascii: Boolean) : ContextRevision.PagedText(original) {
    internal val pageCapacity = pages.maxOf { it.size }
    override fun emitRevision(sink: ContextRevision.PageSink) {
        val buffer = sink.scratch(pageCapacity)
        if (ascii) {
            for (page in pages) {
                SendHistoryRead.checkInterrupted()
                page.restorePrefix(buffer)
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
            page.restorePrefix(buffer)
            if (ascii) {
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

    private fun restore(): String {
        app.daiyu.android.diagnostics.RuntimeDiagnostics.checkpointPressure?.sendWindow?.restoration(units, wire = false)
        if (ascii) {
            val bytes = heapSite(HeapSite.NEW_COLD_BYTES, units) { ByteArray(units) }
            var offset = 0
            for (page in pages) {
                page.restoreAt(bytes, offset)
                offset += page.size
            }
            check(offset == units)
            return heapSite(HeapSite.WORK_COLD_STRING, units) { String(bytes, Charsets.US_ASCII) }
        }
        val chars = heapSite(HeapSite.NEW_COLD_CHARS, units * 2) { CharArray(units) }
        val size = pageCapacity
        val buffer = heapSite(HeapSite.NEW_COLD_BYTES, size) { ByteArray(size) }
        var at = 0
        for (page in pages) {
            page.restorePrefix(buffer)
            for (i in 0 until page.size step 2) {
                chars[at++] = ((buffer[i].toInt() and 255) or (buffer[i + 1].toInt() shl 8)).toChar()
            }
        }
        check(at == units)
        return heapSite(HeapSite.WORK_COLD_STRING, units * 2) { String(chars) }
    }

    companion object {
        const val MIN = 16 * 1024
        const val CHUNK = 128 * 1024
        fun make(value: String, encoder: PackedSqlBytes.Encoder, bytes: ByteArray): ColdText? {
            // Only exact ASCII (including NUL) can use one byte per unit. All
            // other inputs keep the original UTF-16 path, including lone surrogates.
            val ascii = value.all { it.code < 128 }
            val width = if (ascii) 1 else 2
            val pages = ArrayList<PackedSqlBytes>()
            var total = 160L
            var pos = 0
            while (pos < value.length) {
                if (Thread.currentThread().isInterrupted) throw CancellationException()
                val left = value.length - pos
                val count = if (left < CHUNK + MIN) left else CHUNK
                if (ascii) {
                    for (i in 0 until count) bytes[i] = value[pos + i].code.toByte()
                } else for (i in 0 until count) {
                    val code = value[pos + i].code
                    bytes[2 * i] = code.toByte()
                    bytes[2 * i + 1] = (code ushr 8).toByte()
                }
                val packed = encoder.packColdPrefix(bytes, count * width, count * width * 7 / 8) ?: return null
                total += packed.charge + 64L
                if (total >= value.length.toLong() * width) return null
                // Verify one chunk at a time; never require another whole string to verify it.
                packed.restorePrefix(bytes)
                for (i in 0 until count) {
                    val code = if (ascii) (bytes[i].toInt() and 255).toChar()
                        else ((bytes[2 * i].toInt() and 255) or (bytes[2 * i + 1].toInt() shl 8)).toChar()
                    check(code == value[pos + i]) { "历史文本压缩回读不一致" }
                }
                pages.add(packed)
                pos += count
            }
            return ColdText(value.length, pages, value, ascii)
        }
    }
}
