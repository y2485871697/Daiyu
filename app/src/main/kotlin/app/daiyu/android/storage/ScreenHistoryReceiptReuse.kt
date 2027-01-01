package app.daiyu.android.storage

import app.daiyu.android.domain.MessageBlock
import app.daiyu.android.diagnostics.RuntimeDiagnostics
import app.daiyu.android.memory.Dmr

/** 当前租约内缓存屏幕历史回执的纯校验结果，SQL、所有者和外部视频校验每次重做。 */
internal class ScreenHistoryReceiptReuse(
    private val maxCharacters: Long = 16L * 1024 * 1024,
    private val maxEntries: Int = 8,
    private val maxIndices: Int = 128,
) {
    init { require(maxCharacters >= 0 && maxEntries >= 0 && maxIndices >= 0) }
    // Only the serialized commit writer binds a run. Context reads still use an
    // independent, unbound proof. Never retain a Message or an execution handle.
    private data class Scope(val conversation: String, val run: String)
    private var scope: Scope? = null
    internal fun bind(conversation: String, run: String) {
        forgetPrefix()
        scope = Scope(conversation, run)
    }
    internal fun retire(conversation: String, run: String) {
        for (i in entries.lastIndex downTo 0) {
            val owner = entries[i].scope ?: continue
            if (owner.conversation == conversation && owner.run == run)
                retainedCharacters -= entries.removeAt(i).characters
        }
        if (scope?.conversation == conversation && scope?.run == run) {
            scope = null
            forgetPrefix()
        }
    }
    private data class Entry(val items: List<String>, val tools: List<MessageBlock.Tool>,
        val indices: MutableSet<Int>, val characters: Long, val scope: Scope? = null)
    private val entries = ArrayList<Entry>()
    internal var retainedCharacters = 0L
        private set
    internal val retainedEntries: Int get() = entries.size
    internal var validationCalls = 0L
        private set
    internal var hits = 0L
        private set

    // Keep the ordinary list equality for unowned lists. A packed input can
    // prove every field against the other spelling one page at a time, without
    // restoring a second whole receipt. Shared slots are private and immutable.
    private fun matches(entry: Entry, items: List<String>, tools: List<MessageBlock.Tool>): Boolean {
        if (entry.scope != scope || items.size != entry.items.size || tools.size != entry.tools.size) return false
        if (entry.items !is ColdHistoryList<*> && entry.tools !is ColdHistoryList<*> &&
            items !is ColdHistoryList<*> && tools !is ColdHistoryList<*>) return entry.items == items && entry.tools == tools
        val compare = ColdHistoryList.Comparison()
        fun <T> same(a: List<T>, b: List<T>, match: (List<T>, Int, T) -> Boolean): Boolean {
            if (a === b) return true
            if (a !is ColdHistoryList<*> && b !is ColdHistoryList<*>) return a == b
            val left: List<T> = if (a is ColdHistoryList<*>) a else b
            val right = if (left === a) b else a
            return left.indices.all { i ->
                (left is ColdHistoryList<*> && right is ColdHistoryList<*> && left.sameSlot(i, right)) ||
                    match(left, i, right[i])
            }
        }
        return same(entry.items, items, compare::item) && same(entry.tools, tools) { expected, i, actual ->
            compare.block(expected, i, actual)
        }
    }

    fun validate(items: List<String>, blocks: List<MessageBlock>, index: Int, proof: () -> Boolean): Boolean {
        val tools = ColdHistoryList.toolKeys(blocks)
        val context = entries.firstOrNull { matches(it, items, tools) }
        if (context != null && index in context.indices) {
            hits++
            RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.HISTORY_RECEIPT, RuntimeDiagnostics.Code.CACHE_HIT)
            return true
        }
        validationCalls++
        val valid = RuntimeDiagnostics.measure(RuntimeDiagnostics.Stage.HISTORY_RECEIPT) { proof() }
        if (!valid) return false
        if (context != null) {
            if (context.indices.size < maxIndices) context.indices += index
            return true
        }
        val protocolSize = (items as? ColdHistoryList<*>)?.let { cold ->
            cold.indices.sumOf { cold.protocolUnits(it).toLong() }
        } ?: items.sumOf { it.length.toLong() }
        val toolSize = (tools as? ColdHistoryList<*>)?.toolCharacters() ?: tools.sumOf {
            it.invocation.id.value.length.toLong() + it.invocation.name.length +
                it.invocation.arguments.length + (it.result?.length ?: 0)
        }
        val size = protocolSize + toolSize
        if (maxEntries > 0 && maxIndices > 0 && size <= maxCharacters) {
            // Pressure changes only optional reuse of past proofs, never the
            // receipt predicate, its character limit or the decoded history.
            val keep = if (maxEntries <= 1 || size < 1_000_000) maxEntries else when (Dmr.pressure()) {
                0 -> maxEntries
                1 -> minOf(maxEntries, 2)
                else -> 1
            }
            while (entries.isNotEmpty() && (entries.size >= keep || retainedCharacters > maxCharacters - size)) {
                retainedCharacters -= entries.removeAt(0).characters
            }
            val saved: List<String> = if (items is ColdHistoryList<*>) items else ArrayList(items)
            entries += Entry(saved, tools, mutableSetOf(index), size, scope)
            retainedCharacters += size
        }
        return true
    }

    // Rebind only a successful, pure receipt check to immutable lossless lists.
    // Never retain a caller-provided list, or infer a hit from the SQL key.
    internal fun compactCopy(segment: app.daiyu.android.domain.MessageHistorySegment): ScreenHistoryReceiptReuse? {
        val items = segment.protocolItems as? app.daiyu.android.context.SharedReceiptProtocol ?: return null
        val tools = segment.blocks as? app.daiyu.android.context.SharedReceiptProtocol.ToolList ?: return null
        val known = entries.singleOrNull { it.scope == scope && it.items == items && it.tools == tools } ?: return null
        if (known.indices.isEmpty()) return null
        val copy = ScreenHistoryReceiptReuse(maxEntries = 1)
        copy.entries.add(Entry(items, tools, known.indices.toMutableSet(), known.characters))
        copy.retainedCharacters = known.characters
        return copy
    }
    // The two concrete lists are immutable, private lossless projections. Only
    // the original receipt index already proved for this exact pair is eligible.
    internal fun provesSecond(segment: app.daiyu.android.domain.MessageHistorySegment): Boolean {
        val items = segment.protocolItems as? app.daiyu.android.context.SharedReceiptProtocol ?: return false
        val tools = segment.blocks as? app.daiyu.android.context.SharedReceiptProtocol.ToolList ?: return false
        if (items.outputLength !in 1_000_001..(4 * 1024 * 1024 / 3) || items[0].length > 4096) return false
        val entry = entries.singleOrNull() ?: return false
        if (entry.scope != scope || entry.items !== items || entry.tools !== tools || 1 !in entry.indices) return false
        hits++
        RuntimeDiagnostics.event(RuntimeDiagnostics.Stage.HISTORY_RECEIPT, RuntimeDiagnostics.Code.CACHE_HIT)
        return true
    }
    // Limited to the serialized encoding pass. A verified lossless spelling
    // ends on a code point boundary. No caller lists or SQL proofs are cached.
    private var extended: String? = null
    private var validUnits = 0
    internal fun rememberPrefix(proof: CheckpointJsonWriter.Accepted) {
        extended = proof.next
        validUnits = proof.old.source.length
    }
    internal fun checkedUnits(text: String): Int = if (text === extended) validUnits else 0
    internal fun forgetPrefix() { extended = null; validUnits = 0 }
    fun clear() {
        scope = null
        forgetPrefix()
        entries.clear()
        retainedCharacters = 0
    }
}
