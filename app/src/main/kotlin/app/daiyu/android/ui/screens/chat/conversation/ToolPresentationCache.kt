package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.domain.Message
import app.daiyu.android.domain.MessageBlock
import java.util.LinkedHashMap
import java.util.IdentityHashMap

/** Activity-owned pure presentation reuse; receipt state and execution authority are never cached. */
class ToolPresentationCache internal constructor(
    private val build: (String, String, String?) -> ToolCardPresentations.Presentation,
    private val maxEntries: Int = 64,
    private val maxSourceChars: Int = 262_144,
    private val maxLargeEntries: Int = 2,
) {
    constructor() : this(ToolCardPresentations::presentForChat)

    private class Key(val name: String, val arguments: String, val result: String?, val large: Boolean) {
        val sourceChars: Long get() = name.length.toLong() + arguments.length + (result?.length ?: 0)
        override fun hashCode(): Int = if (large) 31 * (31 * name.hashCode() +
            System.identityHashCode(arguments)) + System.identityHashCode(result)
            else 31 * (31 * name.hashCode() + arguments.hashCode()) + (result?.hashCode() ?: 0)
        override fun equals(other: Any?): Boolean = other is Key && name == other.name && large == other.large &&
            if (large) arguments === other.arguments && result === other.result
            else arguments == other.arguments && result == other.result
    }

    private val entries = LinkedHashMap<Key, ToolCardPresentations.Presentation>(16, 0.75f, true)
    private val mounted = IdentityHashMap<MessageBlock.Tool, ToolCardPresentations.Presentation?>()
    private var sourceChars = 0L
    private var largeEntries = 0
    private var conversation: String? = null

    // Main-thread diagnostic only. Mounted sources may overlap the LRU.
    internal fun sourceCharge(): Long = entries.keys.sumOf { it.sourceChars }
    internal fun mountedCount(): Int = mounted.size

    internal fun present(block: MessageBlock.Tool): ToolCardPresentations.Presentation {
        mounted[block]?.let { return it }
        val key = key(block)
        entries[key]?.let {
            if (mounted.containsKey(block)) mounted[block] = it
            return it
        }
        val presentation = build(key.name, key.arguments, key.result)
        if (mounted.containsKey(block)) mounted[block] = presentation
        if (maxEntries <= 0 || (key.large && (maxLargeEntries <= 0 ||
                key.sourceChars > app.daiyu.android.media.NativeScreenImage.MAX_RESULT_CHARS))) return presentation
        entries[key] = presentation
        if (key.large) largeEntries++ else sourceChars += key.sourceChars
        val oldest = entries.entries.iterator()
        while (entries.size > maxEntries || sourceChars > maxSourceChars || largeEntries > maxLargeEntries) {
            release(oldest.next().key)
            oldest.remove()
        }
        return presentation
    }

    private fun release(key: Key) {
        if (key.large) largeEntries-- else sourceChars -= key.sourceChars
    }

    internal fun retain(messages: List<Message>) {
        // Mounted rows already own these projections. Do not let the smaller off-window
        // LRU evict them in scan order and reparse every result on each streaming update.
        retainBlocks(messages.asSequence().flatMap { it.blocks.asSequence() })
    }

    internal fun retainBlocks(blocks: Sequence<MessageBlock>) {
        val sources = IdentityHashMap<MessageBlock.Tool, Boolean>()
        blocks.forEach { block -> if (block is MessageBlock.Tool) sources[block] = true }
        mounted.keys.retainAll(sources.keys)
        sources.keys.forEach { if (!mounted.containsKey(it)) mounted[it] = null }
        if (entries.isEmpty()) return
        val retained = sources.keys.mapTo(HashSet(), ::key)
        val existing = entries.entries.iterator()
        while (existing.hasNext()) {
            val entry = existing.next()
            if (entry.key !in retained) {
                release(entry.key)
                existing.remove()
            }
        }
    }

    // The worker owns this cache until publication. Merge by block identity so existing
    // rows keep their projections and the mapper need not parse the incoming tool results.
    internal fun adoptPrepared(page: ToolPresentationCache) {
        if (conversation != page.conversation) return
        page.mounted.forEach { (block, presentation) ->
            if (presentation != null && mounted[block] == null) mounted[block] = presentation
        }
    }

    // The refreshed range isn't known until IO completes. Copy references, not the source
    // strings or the LRU; prepareHistoryPresentations drops rows outside the new range.
    internal fun copyForRefresh(): ToolPresentationCache = ToolPresentationCache().also { page ->
        page.scope(conversation)
        page.mounted.putAll(mounted)
    }

    internal fun copyForHistoryPage(window: app.daiyu.android.storage.MessageDisplayWindow): ToolPresentationCache =
        copyForHistoryPage(window.rows.asSequence().flatMap { (_, row) ->
            if (row.segments.isEmpty()) row.blocks.asSequence() else row.segments.asSequence().flatMap { it.blocks.asSequence() }
        })

    internal fun copyForHistoryPage(blocks: Sequence<MessageBlock>): ToolPresentationCache =
        ToolPresentationCache().also { page ->
            page.scope(conversation)
            blocks.filterIsInstance<MessageBlock.Tool>().forEach { block ->
                mounted[block]?.let { page.mounted[block] = it }
            }
        }

    internal fun scope(conversation: String?) {
        if (this.conversation == conversation) return
        clear()
        this.conversation = conversation
    }

    fun clear() {
        entries.clear()
        mounted.clear()
        sourceChars = 0L
        largeEntries = 0
    }

    private fun key(block: MessageBlock.Tool) = Key(block.invocation.name, block.invocation.arguments, block.result,
        block.invocation.name.length.toLong() + block.invocation.arguments.length + (block.result?.length ?: 0) > maxSourceChars)
}
