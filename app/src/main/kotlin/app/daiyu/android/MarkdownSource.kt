package app.daiyu.android

import java.util.IdentityHashMap

/** A display window in the original UTF-16 source, never a persisted-coordinate replacement. */
class MarkdownSourceCoordinates private constructor(private val offsets: IntArray) {
    val rawLength: Int get() = offsets.size - 1
    private val hash = offsets.contentHashCode()
    fun at(boundary: Int): Int = offsets[boundary]
    internal fun values(): List<Int> = offsets.toList()
    override fun hashCode(): Int = hash
    override fun equals(other: Any?): Boolean = this === other || other is MarkdownSourceCoordinates && offsets.contentEquals(other.offsets)
    companion object {
        /** Compose sorted, disjoint display omissions with an existing full-source projection. */
        internal fun removing(window: MarkdownSourceWindow, hidden: List<IntRange>): MarkdownSourceCoordinates {
            var next = 0
            var removed = 0
            return MarkdownSourceCoordinates(IntArray((window.coordinates?.rawLength ?: window.source.length) + 1) { raw ->
                val at = window.coordinates?.at(raw) ?: raw
                while (next < hidden.size && hidden[next].last < at) {
                    val range = hidden[next++]
                    removed += range.last - range.first + 1
                }
                minOf(at, hidden.getOrNull(next)?.first ?: at) - removed
            })
        }

        internal fun from(values: List<Int>, sourceLength: Int): MarkdownSourceCoordinates {
            require(values.isNotEmpty() && values.first() == 0 && values.last() == sourceLength)
            val offsets = values.toIntArray()
            for (i in 1 until offsets.size) require(offsets[i - 1] <= offsets[i])
            return MarkdownSourceCoordinates(offsets)
        }
    }
}

data class MarkdownSourceWindow(val source: String, val start: Int, val end: Int, val streaming: Boolean = false,
    val coordinates: MarkdownSourceCoordinates? = null) {
    init { require(start in 0..end && end <= (coordinates?.rawLength ?: source.length)) }
    val displayStart: Int get() = coordinates?.at(start) ?: start
    val displayEnd: Int get() = coordinates?.at(end) ?: end
    fun displaySource(): String {
        fun boundary(at: Int) = if (at in 1 until source.length && source[at - 1].isHighSurrogate() && source[at].isLowSurrogate()) at - 1 else at
        return source.substring(boundary(displayStart), boundary(displayEnd))
    }
}

// Rule and Break are singletons. Restart their traversal-order cursors with the block index.
internal class MarkdownBlockCheckpoint(val offset: Int, val block: Int, val rules: Int, val breaks: Int)

internal class MarkdownSourceDocument(
    val source: String,
    val blocks: List<MarkdownBlock>,
    private val origins: IdentityHashMap<Any, MarkdownOrigins>,
    private val rules: List<Int>,
    private val breaks: List<Int>,
    private val checkpoints: List<MarkdownBlockCheckpoint>,
) {
    fun window(start: Int, end: Int): List<MarkdownBlock> {
        require(start in 0..end && end <= source.length)
        if (start == 0 && end == source.length) return blocks
        if (start == end) return emptyList()
        val from = start
        val until = end
        // Only the first and last groups may include unrelated top-level blocks.
        fun groupAt(offset: Int): Int {
            val index = checkpoints.binarySearch { it.offset.compareTo(offset) }
            return if (index >= 0) index else -index - 2
        }
        val first = checkpoints.getOrNull(groupAt(from))
        val lastExclusive = checkpoints.getOrNull(groupAt(until - 1) + 1)?.block ?: blocks.size
        var rule = first?.rules ?: 0
        var hardBreak = first?.breaks ?: 0
        fun owns(position: Int) = position >= from && position < until
        fun range(node: Any, text: String): String {
            val positions = checkNotNull(origins[node]) { "Missing Markdown source origins" }
            return positions.slice(text, from, until)
        }
        fun inline(nodes: List<MarkdownInline>): List<MarkdownInline> = nodes.mapNotNull { node -> when (node) {
            is MarkdownInline.Text -> range(node, node.text).takeIf { it.isNotEmpty() }?.let { MarkdownInline.Text(it) }
            is MarkdownInline.Code -> range(node, node.text).takeIf { it.isNotEmpty() }?.let { MarkdownInline.Code(it) }
            is MarkdownInline.Emphasis -> inline(node.content).takeIf { it.isNotEmpty() }?.let { node.copy(content = it) }
            is MarkdownInline.Strike -> inline(node.content).takeIf { it.isNotEmpty() }?.let { node.copy(content = it) }
            is MarkdownInline.Link -> inline(node.content).takeIf { it.isNotEmpty() }?.let { node.copy(content = it) }
            MarkdownInline.Break -> if (owns(breaks[hardBreak++])) node else null
        } }
        fun hasSource(nodes: List<MarkdownInline>): Boolean = origins[nodes]?.overlaps(from, until) == true
        fun crop(nodes: List<MarkdownBlock>): List<MarkdownBlock> = nodes.mapNotNull { node -> when (node) {
            is MarkdownBlock.Paragraph -> inline(node.content).takeIf { it.isNotEmpty() }?.let { node.copy(content = it) }
            is MarkdownBlock.Heading -> inline(node.content).takeIf { it.isNotEmpty() }?.let { node.copy(content = it) }
            is MarkdownBlock.Code -> range(node, node.text).takeIf { it.isNotEmpty() }?.let {
                node.copy(text = it, exportText = node.text, windowEnd = origins[node]?.lastOrNull()?.let { last -> last < until } != false)
            }
            is MarkdownBlock.Quote -> crop(node.blocks).takeIf { it.isNotEmpty() }?.let { node.copy(blocks = it) }
            is MarkdownBlock.Items -> {
                val items = node.items.mapIndexedNotNull { index, item ->
                    val content = crop(item.blocks)
                    val marker = origins[item]?.overlaps(from, until) == true
                    if (content.isEmpty() && !marker) null else index to item.copy(blocks = content, showMarker = marker)
                }
                items.takeIf { it.isNotEmpty() }?.let { node.copy(start = node.start + it.first().first, items = it.map { pair -> pair.second }) }
            }
            is MarkdownBlock.Table -> {
                val header = node.header.map(::inline)
                val rows = node.rows.mapNotNull { row ->
                    val cells = row.map(::inline)
                    cells.takeIf { row.any(::hasSource) || cells.any { it.isNotEmpty() } }
                }
                val headerVisible = node.header.any(::hasSource) || header.any { it.isNotEmpty() }
                if (!headerVisible && rows.isEmpty()) null else node.copy(header = header, rows = rows,
                    headerVisible = headerVisible, widthHeader = node.header)
            }
            MarkdownBlock.Rule -> if (owns(rules[rule++])) node else null
        } }
        val candidates = if (first == null && lastExclusive == blocks.size) blocks
            else blocks.subList(first?.block ?: 0, lastExclusive)
        return crop(candidates)
    }
}

/** Optional tracing for the existing parser. String transformations retain exact source origins. */
internal class MarkdownSourceTrace(private val source: String) {
    // With no array, offset is the first source unit. End stays separate:
    // a CRLF boundary belongs to the LF even for an otherwise linear line.
    private class Text(val origins: IntArray?, val end: Int, val offset: Int) {
        fun unit(index: Int): Int = origins?.get(offset + index) ?: (offset + index)
        fun copyTo(target: IntArray, start: Int, length: Int) {
            if (origins == null) for (i in 0 until length) target[start + i] = offset + i
            else origins.copyInto(target, start, offset, offset + length)
        }
    }
    private val texts = IdentityHashMap<String, Text>()
    private val nodes = IdentityHashMap<Any, MarkdownOrigins>()
    private val rules = mutableListOf<Int>()
    private val breaks = mutableListOf<Int>()
    private val checkpoints = mutableListOf<MarkdownBlockCheckpoint>()

    // Root blocks consume disjoint lines in source order. Keep a sparse index only for
    // mapped documents. The first group starts implicitly at zero.
    fun rootBlock(index: Int, line: String) {
        if (index != 0 && index % 8 == 0) {
            checkpoints += MarkdownBlockCheckpoint(at(line, 0), index, rules.size, breaks.size)
        }
    }

    private fun remember(value: String, origins: IntArray?, end: Int, offset: Int = 0): String {
        // Equal text can have different coordinates. Only duplicate reused identities
        // (notably the empty substring), never overwrite an earlier mapping.
        val key = if (value.isEmpty() || texts.containsKey(value)) String(value.toCharArray()) else value
        texts[key] = Text(origins, end, offset)
        return key
    }

    fun lines(): List<String> {
        // A supplementary character maps both halves to its low unit.
        val result = mutableListOf<String>()
        var start = 0
        while (true) {
            var end = start
            var mayHavePair = false
            while (end < source.length) {
                val c = source[end]
                if (c == '\n' || c == '\r') break
                if (c.isHighSurrogate()) mayHavePair = true
                end++
            }
            val boundary = if (source.getOrNull(end) == '\r' && source.getOrNull(end + 1) == '\n') end + 1 else end
            val positions = if (!mayHavePair && end - start >= 32) null else IntArray(end - start) { offset ->
                val at = start + offset
                if (source[at].isHighSurrogate() && at + 1 < end && source[at + 1].isLowSurrogate()) at + 1 else at
            }
            result += remember(source.substring(start, end), positions, boundary, if (positions == null) start else 0)
            if (end == source.length) break
            start = boundary + 1
        }
        return result
    }

    fun slice(text: String, start: Int, end: Int = text.length): String {
        val mapped = checkNotNull(texts[text]) { "Untracked Markdown source transformation" }
        if (start == 0 && end == text.length) return text
        // Slices borrow the immutable map only while parsing. A nested slice ending
        // at its parent boundary must inherit that boundary, including CRLF.
        val boundary = if (end == text.length) mapped.end else mapped.unit(end)
        val value = text.substring(start, end)
        // Short table cells often need the same dense map for both the leaf and cell.
        if (value.length < 32) {
            val first = mapped.offset + start
            val positions = mapped.origins?.copyOfRange(first, first + value.length) ?: IntArray(value.length) { first + it }
            return remember(value, positions, boundary)
        }
        return remember(value, mapped.origins, boundary, mapped.offset + start)
    }

    fun join(lines: List<String>): String {
        if (lines.isEmpty()) return remember("", intArrayOf(), 0)
        if (lines.size == 1) return lines.single()
        val length = lines.fold(lines.size - 1) { total, line -> Math.addExact(total, line.length) }
        val value = StringBuilder(length)
        val first = checkNotNull(texts[lines.first()]).offset
        var origins: IntArray? = null
        var lastEnd = 0
        for ((index, line) in lines.withIndex()) {
            val mapped = checkNotNull(texts[line])
            val position = value.length
            // Materialize the prefix only once, at the first gap or dense line.
            if (origins == null && (mapped.origins != null ||
                    index > 0 && (lastEnd != first + position || mapped.offset != lastEnd + 1))) {
                origins = IntArray(length)
                for (i in 0 until position) origins[i] = first + i
            }
            if (index > 0) { origins?.set(position, lastEnd); value.append('\n') }
            if (origins != null) mapped.copyTo(origins, value.length, line.length)
            value.append(line)
            lastEnd = mapped.end
        }
        return remember(value.toString(), origins, lastEnd, if (origins == null) first else 0)
    }

    // A retained leaf must not pin its parent's entire coordinate array.
    fun positions(text: String): IntArray {
        val mapped = checkNotNull(texts[text])
        return if (text.length == mapped.origins?.size) mapped.origins
        else IntArray(text.length).also { mapped.copyTo(it, 0, text.length) }
    }
    // Delimiter tokens need coordinates but will never use the sliced text.
    fun delimiterPositions(text: String, start: Int, end: Int): IntArray {
        val mapped = checkNotNull(texts[text])
        return IntArray(end - start) { mapped.unit(start + it) }
    }
    fun at(text: String, index: Int): Int {
        val mapped = checkNotNull(texts[text])
        return if (index in text.indices) mapped.unit(index) else mapped.end
    }
    fun record(node: Any, origins: IntArray) { nodes[node] = MarkdownOrigins.take(origins) }
    fun record(node: Any, text: String) {
        val mapped = checkNotNull(texts[text])
        val origins = mapped.origins
        nodes[node] = when {
            origins == null -> MarkdownOrigins.linear(mapped.offset, text.length)
            origins.size == text.length -> MarkdownOrigins.take(origins)
            else -> MarkdownOrigins.take(origins.copyOfRange(mapped.offset, mapped.offset + text.length))
        }
    }
    fun rule(line: String) { rules += at(line, line.indexOfFirst { !it.isWhitespace() }.coerceAtLeast(0)) }
    fun lineBreak(text: String, at: Int) { breaks += this.at(text, at) }
    fun document(blocks: List<MarkdownBlock>) = MarkdownSourceDocument(
        source, blocks, nodes, rules.toList(), breaks.toList(), checkpoints.toList(),
    )
}
