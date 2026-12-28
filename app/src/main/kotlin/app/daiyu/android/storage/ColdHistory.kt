package app.daiyu.android.storage

import app.daiyu.android.domain.*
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
internal class ColdHistoryList<T> private constructor(private val entries: List<() -> T>,
    internal val bodyUnits: Long) :
    AbstractList<T>(), java.util.RandomAccess {
    override val size get() = entries.size
    internal fun linkedReceipts() = entries.count { it is ColdReceiptWire }
    override fun get(index: Int): T = entries[index]()

    // Metadata-only consumers must not call get() just to discard a multi-MiB
    // body. Only these two private, final leaf types can skip materialization;
    // images, videos and ordinary entries still go through their actual values.
    private sealed interface PackedBlock : () -> MessageBlock {
        fun position(): MessageBlock
    }
    private class PackedText(val id: String, val body: ColdText) : PackedBlock {
        override fun invoke() = MessageBlock.Text(id, body())
        override fun position() = MessageBlock.Text(id, "")
    }
    private class PackedTool(val base: MessageBlock.Tool, val args: ColdText?, val output: ColdText?) : PackedBlock {
        private fun call() = if (args == null) base.invocation else base.invocation.copy(arguments = args())
        override fun invoke() = MessageBlock.Tool(call(), output?.invoke() ?: base.result)
        override fun position() = MessageBlock.Tool(call(), null)
    }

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
            return cold.entries.mapIndexed { i, leaf ->
                if (leaf is PackedBlock) leaf.position() else strip(blocks[i])
            }
        }

        fun videos(blocks: List<MessageBlock>): List<MessageBlock.Video> {
            if (blocks !is ColdHistoryList<*>) return blocks.filterIsInstance<MessageBlock.Video>()
            return blocks.entries.mapIndexedNotNull { i, leaf ->
                if (leaf is PackedBlock) null else blocks[i] as? MessageBlock.Video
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
internal class ColdText private constructor(private val units: Int, private val pages: List<PackedSqlBytes>,
    original: String, private val ascii: Boolean) : () -> String {
    private var recent = WeakReference(original)
    @Synchronized override fun invoke(): String = recent.get() ?: restore().also { recent = WeakReference(it) }

    private fun restore(): String {
        app.daiyu.android.diagnostics.RuntimeDiagnostics.checkpointPressure?.sendWindow?.restoration(units, wire = false)
        if (ascii) {
            val bytes = ByteArray(units)
            var offset = 0
            for (page in pages) {
                page.restoreAt(bytes, offset)
                offset += page.size
            }
            check(offset == units)
            return String(bytes, Charsets.US_ASCII)
        }
        val chars = CharArray(units)
        val buffer = ByteArray(pages.maxOf { it.size })
        var at = 0
        for (page in pages) {
            page.restorePrefix(buffer)
            for (i in 0 until page.size step 2) {
                chars[at++] = ((buffer[i].toInt() and 255) or (buffer[i + 1].toInt() shl 8)).toChar()
            }
        }
        check(at == units)
        return String(chars)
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
