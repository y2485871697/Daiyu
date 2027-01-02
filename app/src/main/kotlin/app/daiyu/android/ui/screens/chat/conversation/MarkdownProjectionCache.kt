package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.MarkdownBlock
import app.daiyu.android.MarkdownSourceWindow
import app.daiyu.android.memory.Dmr
import app.daiyu.android.memory.DmrArea

internal class MarkdownParserIdentity(private val parser: (String) -> List<MarkdownBlock>) {
    override fun equals(other: Any?): Boolean = other is MarkdownParserIdentity && parser === other.parser
    override fun hashCode(): Int = System.identityHashCode(parser)
}

/** CPU-only ASTs survive page disposal; rendered colors, links and selection stay local. */
internal class MarkdownProjectionCache(
    private val maxEntries: Int = 64,
    private val maxSourceChars: Int = app.daiyu.android.storage.ChatCacheBudget.MARKDOWN_CHARS,
    private val memory: ChatCacheWindow = ChatCacheWindow(DmrArea.MARKDOWN),
    // An additional, immediate owner veto. DMR pressure is sampled by the pool.
    private val constrained: () -> Boolean = { false },
) {
    private data class Key(val sources: List<String>, val parser: MarkdownParserIdentity, val windows: List<MarkdownSourceWindow?> = emptyList())

    private data class Entry(val projection: MarkdownProjection, val sourceChars: Long)
    private val entries = LinkedHashMap<Key, Entry>(16, .75f, true)
    private var sourceChars = 0L
    private var slots = 0L

    private fun release(entry: Entry) {
        sourceChars -= entry.sourceChars
        slots -= entry.projection.sources.size
    }

    @Synchronized internal fun clear() {
        entries.clear()
        sourceChars = 0L
        slots = 0L
        memory.clear()
    }
    @Synchronized internal fun sourceCharge(): Long = sourceChars

    @Synchronized
    fun get(sources: List<String>, parser: (String) -> List<MarkdownBlock>,
        windows: List<MarkdownSourceWindow?> = emptyList()): MarkdownProjection? =
        entries[Key(sources, MarkdownParserIdentity(parser), windows.takeIf { it.any { item -> item != null } }.orEmpty())]?.projection

    private fun sourceProjection(source: String, parser: (String) -> List<MarkdownBlock>): MarkdownProjection? {
        val key = entries.entries.lastOrNull {
            it.value.projection.windows.isEmpty() && it.value.projection.parser === parser && it.value.projection.blocks.containsKey(source)
        }?.key ?: return null
        return entries[key]?.projection
    }

    @Synchronized
    fun getBlocks(source: String, parser: (String) -> List<MarkdownBlock>): List<MarkdownBlock>? =
        sourceProjection(source, parser)?.blocks?.get(source)

    @Synchronized
    fun getPrepared(sources: List<String>, parser: (String) -> List<MarkdownBlock>): MarkdownProjection? {
        val blocks = linkedMapOf<String, List<MarkdownBlock>>()
        val displayText = linkedMapOf<String, String>()
        for (source in sources.distinct()) {
            val prepared = sourceProjection(source, parser) ?: return null
            blocks[source] = prepared.blocks.getValue(source)
            displayText[source] = prepared.displayText.getValue(source)
        }
        return MarkdownProjection(sources.toList(), blocks, parser, displayText)
    }

    // A cut between blocks gives previously displayed documents full source windows.
    // Preserve those coordinates for ink and selection; only reuse an exact settled
    // document. A genuine slice needs the original parser's source mapping.
    fun preparedWholeWindows(sources: List<String>, parser: (String) -> List<MarkdownBlock>,
        windows: List<MarkdownSourceWindow?>): MarkdownProjection? {
        if (parser !== defaultMarkdownParser || windows.isEmpty() || windows.size != sources.size) return null
        if (windows.indices.any { index ->
                val window = windows[index]
                window == null || window.streaming || window.displayStart != 0 ||
                    window.displayEnd != window.source.length || window.source != sources[index]
            }) return null
        val prepared = get(sources, parser) ?: getPrepared(sources, parser) ?: return null
        val whole = windows.filterNotNull()
        return MarkdownProjection(prepared.sources, emptyMap(), parser, windows = whole,
            windowBlocks = whole.associateWith { prepared.blocks.getValue(it.source) },
            windowDisplayText = whole.associateWith { prepared.displayText.getValue(it.source) })
    }

    fun preparationSources(sources: List<String>): List<String> =
        preparationSources(sources.asReversed().asSequence())

    // Consume only as far as the newest candidates require. Deduplicating the
    // entire history first would retain even oversized, never-admitted strings.
    fun preparationSources(newestFirst: Sequence<String>): List<String> {
        if (maxEntries <= 0 || constrained() || Dmr.pressure() != 0) {
            clear()
            return emptyList()
        }
        val selected = mutableListOf<String>()
        val seen = HashSet<String>()
        var chars = 0L
        for (source in newestFirst) {
            if (source.length.toLong() + chars > maxSourceChars) continue
            if (!seen.add(source)) continue
            selected += source
            chars += source.length
            if (selected.size >= maxEntries) break
        }
        return selected.asReversed()
    }

    @Synchronized
    fun put(projection: MarkdownProjection) {
        if (constrained() || memory.blocked()) {
            clear()
            return
        }
        val chars = projection.sources.sumOf { it.length.toLong() } +
            projection.windows.filterNotNull().distinct().sumOf { it.source.length.toLong() * 4 + (it.coordinates?.rawLength?.toLong() ?: 0L) * 4 }
        if (chars > maxSourceChars) return
        val snapshot = MarkdownProjection(projection.sources.toList(), projection.blocks, projection.parser, projection.displayText, projection.windows.toList(), projection.windowBlocks, projection.windowDisplayText)
        val key = Key(snapshot.sources, MarkdownParserIdentity(snapshot.parser), snapshot.windows)
        entries.remove(key)?.let(::release)
        entries[key] = Entry(snapshot, chars)
        sourceChars += chars
        slots += snapshot.sources.size
        val iterator = entries.entries.iterator()
        while (entries.size > maxEntries || sourceChars > maxSourceChars) {
            release(iterator.next().value)
            iterator.remove()
        }
        // Source, parser text and display copy (UTF-16); the local weight above
        // also includes window backing text and raw coordinates. Never walk ASTs.
        if (!memory.cover(sourceChars * 6 + slots * 128 + entries.size * 512L)) clear()
    }
}

internal val markdownProjectionCache = MarkdownProjectionCache()
