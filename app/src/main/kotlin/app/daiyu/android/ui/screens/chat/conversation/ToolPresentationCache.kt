package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.domain.Message
import app.daiyu.android.domain.MessageBlock
import app.daiyu.android.memory.Dmr
import app.daiyu.android.memory.DmrArea
import app.daiyu.android.memory.DmrLease
import app.daiyu.android.ui.ChatCacheTrims
import app.daiyu.android.ui.ChatTrimTarget
import app.daiyu.android.timeline.ChatTimelineRows
import app.daiyu.android.timeline.TimelinePrefix
import java.lang.ref.WeakReference
import java.util.IdentityHashMap
import java.util.LinkedHashMap

/** Activity-owned pure presentation reuse; receipt state and execution authority are never cached. */
class ToolPresentationCache internal constructor(
    private val build: (String, String, String?) -> ToolCardPresentations.Presentation,
    private val maxEntries: Int = 64,
    private val maxSourceChars: Int = 262_144,
    private val maxLargeEntries: Int = 2,
) {
    constructor() : this(ToolCardPresentations::presentForChat) { fullChat = true }
    // Never transfer a header-only or custom builder's projection by value.
    private var fullChat = false
    private var refreshSeed = false

    private class Key(val name: String, val arguments: String, val result: String?, val large: Boolean) {
        // Only installed LRU keys own a lease. Lookup and mounted identity slots
        // never keep a discarded key alive.
        var lease: DmrLease? = null
        val sourceChars: Long get() = name.length.toLong() + arguments.length + (result?.length ?: 0)
        override fun hashCode(): Int = if (large) 31 * (31 * name.hashCode() +
            System.identityHashCode(arguments)) + System.identityHashCode(result)
            else 31 * (31 * name.hashCode() + arguments.hashCode()) + (result?.hashCode() ?: 0)
        override fun equals(other: Any?): Boolean = other is Key && large == other.large &&
            matches(other.name, other.arguments, other.result)

        // The source budget is fixed for this cache. An exact match has the same
        // charge, so a prefix lookup needn't construct another Key per LRU entry.
        fun matches(block: MessageBlock.Tool) = matches(block.invocation.name, block.invocation.arguments, block.result)
        private fun matches(tool: String, args: String, output: String?): Boolean = name == tool &&
            if (large) arguments === args && result === output
            else arguments == args && result == output
    }

    // Trims may cross a worker's preparation. Lock only the small source
    // index, never the mounted slots, source scan or presentation builder.
    private val trimTarget: ChatTrimTarget = object : ChatTrimTarget {
        override fun trimOptional() = clearEntries()
    }
    private var generation = 0L
    private val owner = Dmr.owner()
    private val entries = LinkedHashMap<Key, ToolCardPresentations.Presentation>(16, 0.75f, true)
    // The active window owns the blocks. Keep its pure projections available even when
    // the LRU is full, but don't pin the source JSON of a discarded window or IO seed.
    // WeakHashMap would use data-class equality (and hash the entire result). A hash here
    // only chooses a bucket; distinct, even equal-valued blocks have independent slots.
    private class Slot(block: MessageBlock.Tool) : WeakReference<MessageBlock.Tool>(block) {
        val identity = System.identityHashCode(block)
        var presentation: ToolCardPresentations.Presentation? = null
    }

    private class MountedTools {
        private val buckets = HashMap<Int, MutableList<Slot>>()

        operator fun get(block: MessageBlock.Tool): Slot? =
            buckets[System.identityHashCode(block)]?.firstOrNull { it.get() === block }

        fun mount(block: MessageBlock.Tool): Slot {
            val bucket = buckets.getOrPut(System.identityHashCode(block)) { ArrayList(1) }
            return bucket.firstOrNull { it.get() === block } ?: Slot(block).also { bucket.add(it) }
        }

        fun remove(slot: Slot) {
            val bucket = buckets[slot.identity] ?: return
            bucket.remove(slot)
            if (bucket.isEmpty()) buckets.remove(slot.identity)
        }

        fun retain(keep: (MessageBlock.Tool) -> Boolean) {
            val iterator = buckets.values.iterator()
            while (iterator.hasNext()) {
                val bucket = iterator.next()
                for (index in bucket.lastIndex downTo 0) {
                    if (bucket[index].get()?.let(keep) != true) bucket.removeAt(index)
                }
                if (bucket.isEmpty()) iterator.remove()
            }
        }

        // Refresh and adoption must never share mutable slots across threads.
        fun copyInto(target: MountedTools, includeUnprepared: Boolean) {
            for (bucket in buckets.values) for (slot in bucket) {
                val block = slot.get() ?: continue
                if (includeUnprepared || slot.presentation != null) {
                    val copy = target.mount(block)
                    if (copy.presentation == null) copy.presentation = slot.presentation
                }
            }
        }

        // Worker-local lookup. An invocation id only selects a candidate: exact
        // sources below are mandatory, even for a collision or a running result.
        fun candidates(checkActive: () -> Unit): Map<String, Slot> {
            val result = HashMap<String, Slot>()
            for (bucket in buckets.values) for (slot in bucket) {
                checkActive()
                if (slot.presentation == null) continue
                val block = slot.get() ?: continue
                result[block.invocation.id.value] = slot
            }
            return result
        }

        fun count(): Int = buckets.values.sumOf { bucket -> bucket.count { it.get() != null } }
        fun clear() = buckets.clear()
    }

    private val mounted = MountedTools()
    // A second strong Set<Key> here would retain precisely the large strings the weak
    // slots avoid. The prefix and suffix indexes borrow the same identity slots.
    private class StreamMount(prefix: TimelinePrefix, val fixed: Map<Int, List<Slot>>, val live: List<Slot>) {
        val prefix = WeakReference(prefix)
    }
    private var stream: StreamMount? = null
    private var sourceChars = 0L
    private var largeEntries = 0
    private var conversation: String? = null

    // Main-thread diagnostic only. Mounted sources may overlap the LRU.
    internal fun sourceCharge(): Long = synchronized(entries) { entries.keys.sumOf { it.sourceChars } }
    private fun hasEntries() = synchronized(entries) { entries.isNotEmpty() }
    internal fun mountedCount(): Int = mounted.count()

    internal fun present(block: MessageBlock.Tool): ToolCardPresentations.Presentation {
        val slot = mounted[block]
        slot?.presentation?.let { return it }
        val key = key(block)
        val stamp = synchronized(entries) {
            entries[key]?.let {
                slot?.presentation = it
                return it
            }
            generation
        }
        val presentation = build(key.name, key.arguments, key.result)
        slot?.presentation = presentation
        if (maxEntries <= 0 || (key.large && (maxLargeEntries <= 0 ||
                key.sourceChars > app.daiyu.android.media.NativeScreenImage.MAX_RESULT_CHARS))) return presentation
        // The mounted slot above is independent of optional source retention.
        // Charge large identity keys too, not just the ordinary source budget.
        key.lease = Dmr.cache(DmrArea.PAGE, 512L + key.sourceChars * 2, owner)
        if (key.lease == null) {
            if (Dmr.pressure() != 0) clearEntries()
            return presentation
        }
        synchronized(entries) {
            // A trim or owner switch may have happened during the build. The
            // caller still gets its result, but no stale source can refill the LRU.
            if (stamp != generation || entries.containsKey(key)) {
                key.lease?.close()
                return presentation
            }
            if (entries.isEmpty()) ChatCacheTrims.watch(trimTarget)
            entries[key] = presentation
            if (key.large) largeEntries++ else sourceChars += key.sourceChars
            val oldest = entries.entries.iterator()
            while (entries.size > maxEntries || sourceChars > maxSourceChars || largeEntries > maxLargeEntries) {
                release(oldest.next().key)
                oldest.remove()
            }
        }
        return presentation
    }

    private fun release(key: Key) {
        key.lease?.close()
        if (key.large) largeEntries-- else sourceChars -= key.sourceChars
    }

    internal fun retain(messages: List<Message>) {
        // Mounted rows already own these projections. Do not let the smaller off-window
        // LRU evict them in scan order and reparse every result on each streaming update.
        if (messages !is ChatTimelineRows.StreamHistory) {
            retainBlocks(messages.asSequence().flatMap { it.blocks.asSequence() })
            return
        }
        // This is still one full-window retain. Only a proven unchanged prefix can
        // skip rebuilding its identity membership and its value-based LRU keys.
        val earlier = messages.prefix.tools
        val live = IdentityHashMap<MessageBlock.Tool, Boolean>()
        for (row in messages.current) for (block in row.blocks) if (block is MessageBlock.Tool) live[block] = true
        val previous = stream?.takeIf { it.prefix.get() === messages.prefix }
        stream = null
        val fixed = if (previous == null) {
            mounted.retain { it in earlier || live.containsKey(it) }
            earlier.groupBy({ key(it).hashCode() }, { mounted.mount(it) })
        } else {
            // A block can be aliased on both sides even when the mapper refuses a
            // turn cut. Dropping it from the suffix must not evict the prefix.
            for (slot in previous.live) {
                val block = slot.get()
                if (block == null || (block !in earlier && !live.containsKey(block))) mounted.remove(slot)
            }
            previous.fixed
        }
        val suffix = live.keys.map { mounted.mount(it) }
        if (hasEntries()) {
            val liveKeys = live.keys.mapTo(HashSet(), ::key)
            retainEntries { candidate ->
                candidate in liveKeys || fixed[candidate.hashCode()]?.any { slot ->
                    slot.get()?.let { candidate.matches(it) } == true
                } == true
            }
        }
        stream = StreamMount(messages.prefix, fixed, suffix)
    }

    // A display read and its subsequent SQL hydration create different block
    // identities. Borrow the pure presentation once, before pruning the weak
    // seed. No strings, rows, outcomes or native handles enter an extra cache.
    internal fun matchRefresh(tools: List<MessageBlock.Tool>, checkActive: () -> Unit): Int {
        if (!refreshSeed) return 0
        refreshSeed = false
        if (tools.isEmpty()) return 0
        val candidates = mounted.candidates(checkActive)
        if (candidates.isEmpty()) return 0
        var reused = 0
        for (block in tools) {
            checkActive()
            if (mounted[block]?.presentation != null) continue
            val slot = candidates[block.invocation.id.value] ?: continue
            val old = slot.get() ?: continue
            if (!key(old).matches(block)) continue
            mounted.mount(block).presentation = slot.presentation
            reused++
        }
        return reused
    }

    internal fun retainBlocks(blocks: Sequence<MessageBlock>) {
        stream = null
        val sources = IdentityHashMap<MessageBlock.Tool, Boolean>()
        blocks.forEach { block -> if (block is MessageBlock.Tool) sources[block] = true }
        mounted.retain { sources.containsKey(it) }
        for (block in sources.keys) mounted.mount(block)
        if (hasEntries()) {
            val retained = sources.keys.mapTo(HashSet(), ::key)
            retainEntries { it in retained }
        }
    }

    private inline fun retainEntries(keep: (Key) -> Boolean) = synchronized(entries) {
        val existing = entries.entries.iterator()
        while (existing.hasNext()) {
            val entry = existing.next()
            if (!keep(entry.key)) {
                release(entry.key)
                existing.remove()
            }
        }
    }

    // The worker owns this cache until publication. Merge by block identity so existing
    // rows keep their projections and the mapper need not parse the incoming tool results.
    internal fun adoptPrepared(page: ToolPresentationCache) {
        if (conversation != page.conversation) return
        stream = null
        page.mounted.copyInto(mounted, includeUnprepared = false)
    }

    // The refreshed range isn't known until IO completes. Copy references, not the source
    // strings or the LRU; prepareHistoryPresentations drops rows outside the new range.
    internal fun copyForRefresh(): ToolPresentationCache = ToolPresentationCache().also { page ->
        page.scope(conversation)
        mounted.copyInto(page.mounted, includeUnprepared = true)
        page.fullChat = fullChat
        page.refreshSeed = fullChat
    }

    internal fun copyForHistoryPage(window: app.daiyu.android.storage.MessageDisplayWindow): ToolPresentationCache =
        copyForHistoryPage(window.rows.asSequence().flatMap { (_, row) ->
            if (row.segments.isEmpty()) row.blocks.asSequence() else row.segments.asSequence().flatMap { it.blocks.asSequence() }
        })

    internal fun copyForHistoryPage(blocks: Sequence<MessageBlock>): ToolPresentationCache =
        ToolPresentationCache().also { page ->
            page.scope(conversation)
            blocks.filterIsInstance<MessageBlock.Tool>().forEach { block ->
                mounted[block]?.presentation?.let { page.mounted.mount(block).presentation = it }
            }
        }

    internal fun scope(conversation: String?) {
        if (this.conversation == conversation) return
        clear()
        this.conversation = conversation
    }

    fun clear() {
        refreshSeed = false
        stream = null
        clearEntries()
        mounted.clear()
    }

    private fun clearEntries(): Unit = synchronized(entries) {
        generation++
        ChatCacheTrims.forget(trimTarget)
        for (key in entries.keys) key.lease?.close()
        entries.clear()
        sourceChars = 0L
        largeEntries = 0
    }

    private fun key(block: MessageBlock.Tool) = Key(block.invocation.name, block.invocation.arguments, block.result,
        block.invocation.name.length.toLong() + block.invocation.arguments.length + (block.result?.length ?: 0) > maxSourceChars)
}
