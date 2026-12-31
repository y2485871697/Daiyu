package app.daiyu.android.ui.screens.chat.conversation

import app.daiyu.android.MarkdownBlock
import app.daiyu.android.MarkdownInline
import java.text.BreakIterator
import java.util.Locale
import kotlin.math.exp

internal fun markdownInlineLength(nodes: List<MarkdownInline>): Int = nodes.sumOf { node ->
    when (node) {
        is MarkdownInline.Text -> node.text.length.toLong()
        is MarkdownInline.Code -> node.text.length.toLong()
        is MarkdownInline.Emphasis -> markdownInlineLength(node.content).toLong()
        is MarkdownInline.Strike -> markdownInlineLength(node.content).toLong()
        is MarkdownInline.Link -> markdownInlineLength(node.content).toLong()
        MarkdownInline.Break -> 1L
    }
}.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

internal fun markdownBlocksLength(blocks: List<MarkdownBlock>): Int = blocks.sumOf {
    markdownBlockLength(it).toLong()
}.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

internal fun markdownBlockLength(block: MarkdownBlock): Int = when (block) {
    is MarkdownBlock.Paragraph -> markdownInlineLength(block.content)
    is MarkdownBlock.Heading -> markdownInlineLength(block.content)
    is MarkdownBlock.Code -> block.text.length
    is MarkdownBlock.Quote -> markdownBlocksLength(block.blocks)
    is MarkdownBlock.Items -> block.items.sumOf { markdownBlocksLength(it.blocks).coerceAtLeast(1).toLong() }
        .coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    is MarkdownBlock.Table -> ((if (block.headerVisible) sequenceOf(block.header) else emptySequence()) + block.rows.asSequence()).sumOf { row ->
        row.sumOf { markdownInlineLength(it).coerceAtLeast(1).toLong() }
    }.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    MarkdownBlock.Rule -> 1
}.coerceAtLeast(1)

/** Stop at each native text leaf so the following leaf cannot outrun its draw receipt. */
internal fun markdownLeafEnds(blocks: List<MarkdownBlock>): List<Int> = collectLeafEnds(blocks, null, null)

// Immutable root slots and leaf stops are produced by the same visit. Reuse
// only an identical leading AST, never a length match or a source prefix.
// A group is a restart scope, not an extra layout node. Fixed boundaries keep
// slot keys, hit targets, selection and spacing unchanged when a tail seals.
// Copy the small group; a view into an earlier document would pin its full tail.
internal class BodyBlockGroup(val slots: List<Triple<MarkdownBlock, Int, Int>>)
internal class BodyRevealPlan(val slots: List<Triple<MarkdownBlock, Int, Int>>, val ends: List<Int>,
    previous: BodyRevealPlan? = null) {
    private companion object { const val GROUP = 8 }
    val groups: List<BodyBlockGroup> = List((slots.size + GROUP - 1) / GROUP) { index ->
        val start = index * GROUP
        val count = minOf(slots.size - start, GROUP)
        // collectLeafEnds only lends slot identities through the first changed
        // root. Matching the last identity therefore certifies the entire group.
        val old = previous?.groups?.getOrNull(index)
        if (old != null && old.slots.size == count && old.slots.last() === slots[start + count - 1]) old
        else BodyBlockGroup(List(count) { slots[start + it] })
    }
}
internal class AppliedBodyPlan { var latest: BodyRevealPlan? = null }

internal fun bodyRevealPlan(blocks: List<MarkdownBlock>, previous: BodyRevealPlan?): BodyRevealPlan {
    val slots = ArrayList<Triple<MarkdownBlock, Int, Int>>(blocks.size)
    return BodyRevealPlan(slots, collectLeafEnds(blocks, slots, previous), previous)
}

private fun collectLeafEnds(blocks: List<MarkdownBlock>, slots: MutableList<Triple<MarkdownBlock, Int, Int>>?,
    previous: BodyRevealPlan?,
): List<Int> = buildList {
    var offset = 0
    var shared = 0
    if (slots != null && previous != null) {
        while (shared < minOf(previous.slots.size, blocks.size)) {
            val slot = previous.slots[shared]
            val block = blocks[shared]
            // Re-parsing an appended stream can allocate a fresh but identical
            // grid. Only lend an immutable table after exact value equality
            // (all cells, alignment, header and continuation metadata). A
            // different root still cuts off reuse for every following slot.
            if (slot.first !== block && (block !is MarkdownBlock.Table || slot.first != block)) break
            slots.add(slot)
            offset += slot.third
            shared++
        }
        if (shared != 0) {
            // Copy references, not a subList retaining a succession of old bodies.
            val stop = previous.ends.binarySearch(offset)
            check(stop >= 0)
            for (i in 0..stop) add(previous.ends[i])
        }
    }
    fun leaf(length: Int) {
        offset += length.coerceAtLeast(1)
        add(offset)
    }
    fun visit(block: MarkdownBlock) {
        val before = offset
        when (block) {
            is MarkdownBlock.Quote -> block.blocks.forEach(::visit)
            is MarkdownBlock.Items -> block.items.forEach { item ->
                val start = offset
                item.blocks.forEach(::visit)
                if (offset == start) leaf(1)
            }
            is MarkdownBlock.Table -> ((if (block.headerVisible) sequenceOf(block.header) else emptySequence()) +
                block.rows.asSequence()).forEach { row -> row.forEach { leaf(markdownInlineLength(it)) } }
            else -> leaf(markdownBlockLength(block))
        }
        if (offset == before) leaf(1)
    }
    for (i in shared until blocks.size) {
        val start = offset
        val block = blocks[i]
        visit(block)
        slots?.add(Triple(block, start, offset - start))
    }
}

/** Cell offsets stay row-major even when the renderer splits a wide table into groups. */
internal fun markdownTableCellOffsets(table: MarkdownBlock.Table,
    lengths: List<List<Int>> = markdownTableCellLengths(table),
): List<List<Int>> {
    var offset = 0L
    return lengths.mapIndexed { rowIndex, row -> row.map { length ->
        val start = offset.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        if (rowIndex != 0 || table.headerVisible) offset += length
        start
    } }
}

internal fun markdownTableCellLengths(table: MarkdownBlock.Table): List<List<Int>> =
    List(table.rows.size + 1) { index ->
        val row = if (index == 0) table.header else table.rows[index - 1]
        row.map { markdownInlineLength(it).coerceAtLeast(1) }
    }

/** The same display coordinate space as the leaf budgets; empty structures consume one slot. */
internal fun markdownBlocksDisplayText(blocks: List<MarkdownBlock>): String = buildString {
    fun inlines(nodes: List<MarkdownInline>) {
        nodes.forEach { node -> when (node) {
            is MarkdownInline.Text -> append(node.text)
            is MarkdownInline.Code -> append(node.text)
            is MarkdownInline.Emphasis -> inlines(node.content)
            is MarkdownInline.Strike -> inlines(node.content)
            is MarkdownInline.Link -> inlines(node.content)
            MarkdownInline.Break -> append('\n')
        } }
    }
    fun block(node: MarkdownBlock) {
        val start = length
        when (node) {
            is MarkdownBlock.Paragraph -> inlines(node.content)
            is MarkdownBlock.Heading -> inlines(node.content)
            is MarkdownBlock.Code -> append(node.text)
            is MarkdownBlock.Quote -> node.blocks.forEach(::block)
            is MarkdownBlock.Items -> node.items.forEach { item ->
                val before = length
                item.blocks.forEach(::block)
                if (length == before) append('\uFFFC')
            }
            is MarkdownBlock.Table -> ((if (node.headerVisible) sequenceOf(node.header) else emptySequence()) + node.rows.asSequence()).forEach { row ->
                row.forEach { cell ->
                    val before = length
                    inlines(cell)
                    if (length == before) append('\uFFFC')
                }
            }
            MarkdownBlock.Rule -> append('\uFFFC')
        }
        if (length == start) append('\uFFFC')
    }
    blocks.forEach(::block)
}

internal fun mappedMarkdownFrontier(old: MarkdownTypingPart, next: MarkdownTypingPart, visible: Int): Int {
    val before = old.displayed
    val after = next.displayed
    if (before == after) return visible.coerceAtMost(next.length)
    var prefix = 0
    while (prefix < minOf(before.length, after.length) && before[prefix] == after[prefix]) prefix++
    if (visible <= prefix) return visible
    var suffix = 0
    while (suffix < minOf(before.length, after.length) - prefix &&
        before[before.lastIndex - suffix] == after[after.lastIndex - suffix]) suffix++
    return if (old.source.text == next.source.text && suffix > 0 && visible >= before.length - suffix)
        (after.length - (before.length - visible)).coerceIn(0, next.length)
    else prefix.coerceAtMost(next.length)
}

private fun mappedMarkdownPosition(previous: MarkdownTypingTarget, next: List<MarkdownTypingPart>, position: Double): Double {
    var remaining = position.toInt()
    var mapped = 0
    for (index in previous.parts.indices) {
        val before = previous.parts[index]
        val after = next.getOrNull(index) ?: return mapped.toDouble()
        if (before.source.id != after.source.id) return mapped.toDouble()
        val visible = minOf(remaining, before.length)
        val frontier = mappedMarkdownFrontier(before, after, visible)
        mapped += frontier
        if (remaining <= before.length || frontier < after.length) {
            return mapped.toDouble() + if (frontier == visible) position % 1.0 else 0.0
        }
        remaining -= before.length
    }
    return mapped.toDouble()
}

internal class MarkdownTextBoundaries(private val text: String) {
    // Restored, fully visible parts need offsets but no interior grapheme lookup.
    private val characters by lazy(LazyThreadSafetyMode.NONE) {
        BreakIterator.getCharacterInstance(Locale.ROOT).apply { setText(this@MarkdownTextBoundaries.text) }
    }

    /** Locate a short suffix without walking the (possibly very long) received prefix. */
    fun tailStart(graphemes: Int): Int {
        if (graphemes >= text.length) return 0
        characters.last()
        return characters.next(-graphemes).coerceAtLeast(0)
    }

    fun floor(limit: Int): Int {
        val end = limit.coerceIn(0, text.length)
        if (end == 0 || end == text.length) return end
        return if (characters.isBoundary(end)) end else characters.preceding(end).coerceAtLeast(0)
    }

    fun next(limit: Int): Int = if (limit >= text.length) text.length else end(limit + 1)

    fun end(limit: Int): Int {
        if (limit >= text.length) return text.length
        if (limit <= 0) return 0
        var end = if (characters.isBoundary(limit)) limit else characters.following(limit)
        if (end > 0 && end < text.length && text[end - 1].isHighSurrogate() && text[end].isLowSurrogate()) end++
        return end.coerceAtLeast(0)
    }
}

internal data class MarkdownTypingSource(val id: String, val text: String,
    val window: app.daiyu.android.MarkdownSourceWindow? = null)
internal data class MarkdownTypingPart(val source: MarkdownTypingSource, val length: Int,
    val displayed: String = source.text,
)

internal fun markdownTypingAppends(previous: List<MarkdownTypingSource>, next: List<MarkdownTypingSource>): Boolean {
    if (previous.isEmpty() || previous === next) return true
    // Most route rebindings have no mapped windows. Do not allocate two lists
    // of nulls (or copy settled windows) just to establish compatibility.
    if (previous.any { it.window != null } || next.any { it.window != null }) {
        fun windows(items: List<MarkdownTypingSource>) = items.map { item ->
            item.window?.let { if (it.streaming) it.copy(streaming = false) else it }
        }.takeIf { it.any { window -> window != null } }.orEmpty()
        if (!markdownWindowsAppend(windows(previous), windows(next))) return false
    }
    if (previous.all { it.text.isEmpty() }) return true
    if (next.size < previous.size) return false
    return previous.indices.all { index ->
        previous[index].id == next[index].id && if (index == previous.lastIndex) {
            next[index].text.startsWith(previous[index].text)
        } else next[index].text == previous[index].text
    }
}

internal class MarkdownTypingTarget(
    val parts: List<MarkdownTypingPart>,
    val start: Int,
    val streaming: Boolean,
    val terminal: Boolean,
    val paceTerminal: Boolean = false,
) {
    val total = parts.sumOf { it.length.toLong() }.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    private data class PartRange(val start: Long, val length: Int, val boundaries: MarkdownTextBoundaries)
    private val orderedRanges = buildList {
        var offset = 0L
        for (part in parts) {
            add(PartRange(offset, part.length, MarkdownTextBoundaries(part.displayed)))
            offset += part.length
        }
    }
    private val ranges = buildMap<String, PartRange> {
        parts.forEachIndexed { index, part -> putIfAbsent(part.source.id, orderedRanges[index]) }
    }

    private fun rangeAt(position: Int): PartRange? {
        var low = 0
        var high = orderedRanges.size
        while (low < high) {
            val middle = (low + high) ushr 1
            val range = orderedRanges[middle]
            if (range.start + range.length <= position.toLong()) low = middle + 1 else high = middle
        }
        return orderedRanges.getOrNull(low)
    }

    fun boundary(limit: Int): Int {
        val end = limit.coerceIn(0, total)
        val range = rangeAt(end) ?: return end
        return (range.start + range.boundaries.floor((end.toLong() - range.start).toInt())).toInt()
    }

    fun next(position: Int): Int {
        val range = rangeAt(position) ?: return total
        val local = (position.toLong() - range.start).toInt()
        return (range.start + range.boundaries.next(local)).coerceAtMost(total.toLong()).toInt()
    }

    fun limit(id: String, visible: Int): Int {
        val range = ranges[id] ?: return 0
        return (visible.toLong() - range.start).coerceIn(0L, range.length.toLong()).toInt()
    }
}

/** Display progress only. Sources and ASTs remain complete and never enter a per-frame parser. */
internal class MarkdownTypingState(private val baseline: List<MarkdownTypingSource>) {
    var target: MarkdownTypingTarget? = null
        private set
    private var position = 0.0
    private var lastFrame = 0L
    private var lastAdvanceFrame = Long.MIN_VALUE
    private var receivedEnd = 0
    private var arrivalFrame = 0L
    private var arrivalSeconds = .12
    private var receivedSources = baseline.toList()
    private var receiptNanos = 0L
    private var activeReceiptNanos: Long? = null
    private var receiptRate = baseline.sumOf { it.text.length.toLong() } / .12
    private var observesReceipts = false
    private var receiptPaused = false
    private var receiptReanchoring = false
    private var receiptHasLiveRate = false
    private var rate = 0.0
    private var desiredRate = 0.0
    private var resuming = false

    fun receive(sources: List<MarkdownTypingSource>, nowNanos: Long, paused: Boolean = false) {
        observesReceipts = true
        val previous = receivedSources
        // Retain the immutable snapshot on cover/return. Identical receipts
        // still have to pause or reanchor the clock even with no new text.
        val same = previous == sources
        if (!same) receivedSources = sources.toList()
        if (!same && !markdownTypingAppends(previous, sources)) {
            activeReceiptNanos = null
            receiptNanos = 0L
            receiptRate = sources.sumOf { it.text.length.toLong() } / .12
            receiptPaused = paused
            receiptReanchoring = false
            receiptHasLiveRate = false
            return
        }
        val added = if (same) 0L else sources.sumOf { it.text.length.toLong() } - previous.sumOf { it.text.length.toLong() }
        if (paused) {
            activeReceiptNanos = null
            receiptPaused = true
            receiptNanos = 0L
            if (rate > 0.0) {
                receiptRate = rate
                receiptHasLiveRate = true
            } else if (!receiptHasLiveRate && added > 0) {
                receiptRate = added / .12
                receiptHasLiveRate = true
            }
            return
        }
        if (receiptPaused) { receiptPaused = false; receiptNanos = 0L; receiptReanchoring = receiptHasLiveRate }
        if (added <= 0) return
        if (activeReceiptNanos == null && target?.let { position >= it.total } == true)
            activeReceiptNanos = nowNanos
        // A new narration block starts after tool/model waiting, not a slow text receipt.
        val newBlock = sources.indexOfLast { it.text.isNotEmpty() } > previous.indexOfLast { it.text.isNotEmpty() } &&
            previous.indices.all { previous[it].text.isEmpty() ||
                sources[it].id == previous[it].id && sources[it].text == previous[it].text }
        val seconds = if (!newBlock && receiptNanos != 0L && nowNanos > receiptNanos)
            ((nowNanos - receiptNanos) / 1_000_000_000.0).coerceAtLeast(.001) else .12
        if (!receiptReanchoring || receiptRate == 0.0) receiptRate = added / seconds
        receiptHasLiveRate = true
        receiptReanchoring = false
        receiptNanos = nowNanos
    }

    fun update(parts: List<MarkdownTypingPart>?, baselineLength: Int?, streaming: Boolean, terminal: Boolean,
        live: Boolean = streaming, paceTerminal: Boolean = false, reopenedPrefix: Int = 0): MarkdownTypingTarget? {
        if (parts == null || baselineLength == null) return target
        val previous = target
        // A retained lane may be rebound on page activation. Identical projected parts
        // already use the current coordinate space, including window and display text.
        if (previous != null && previous.parts == parts) {
            val start = maxOf(position.toInt(), reopenedPrefix).coerceIn(0, previous.total)
            if (position >= previous.total) lastFrame = 0L
            position = position.coerceIn(start.toDouble(), previous.total.toDouble())
            receivedEnd = receivedEnd.coerceIn(start, previous.total)
            if (previous.start == start && previous.streaming == streaming && previous.terminal == terminal &&
                previous.paceTerminal == paceTerminal) return previous
            return MarkdownTypingTarget(parts, start, streaming, terminal, paceTerminal).also { target = it }
        }
        val sources = parts.map { it.source }
        val total = parts.sumOf { it.length.toLong() }.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val previousSources = previous?.parts?.map { it.source }
        // A lagging parse is not a rollback of the received source or its painted frontier.
        if (previousSources != null && observesReceipts &&
            markdownTypingAppends(previousSources, receivedSources) && !markdownTypingAppends(previousSources, sources) &&
            markdownTypingAppends(sources, previousSources)) return previous
        val appending = markdownTypingAppends(previousSources ?: baseline, sources)
        val mapped = if (previous != null && appending) mappedMarkdownPosition(previous, parts, position) else position
        val start = maxOf(reopenedPrefix.coerceIn(0, total), when {
            !appending -> total
            previous == null -> baselineLength.coerceAtMost(total)
            else -> mapped.toInt().coerceAtMost(total)
        })
        if (previous == null || position >= previous.total || !appending) lastFrame = 0L
        position = if (previous != null && appending && start < total)
            mapped.coerceIn(start.toDouble(), total.toDouble()) else start.toDouble()
        receivedEnd = if (previous != null && appending) {
            mappedMarkdownPosition(previous, parts, receivedEnd.toDouble()).toInt().coerceIn(start, total)
        } else start
        if (!appending) {
            activeReceiptNanos = null
            rate = 0.0
            desiredRate = 0.0
            arrivalFrame = 0L
        }
        val next = MarkdownTypingTarget(parts, start, streaming, terminal, paceTerminal)
        target = next
        return next
    }

    fun visible(expected: MarkdownTypingTarget): Int =
        if (target === expected) position.toInt().coerceIn(0, expected.total) else expected.start

    fun hold(expected: MarkdownTypingTarget, frameNanos: Long) {
        if (target !== expected) return
        // Backpressure freezes elapsed time, not the active rate or fractional frontier.
        if (activeReceiptNanos != null) activeReceiptNanos = frameNanos
        if (lastFrame != 0L) lastFrame = frameNanos
        arrivalFrame = 0L
    }

    fun pause(expected: MarkdownTypingTarget) {
        if (target !== expected) return
        activeReceiptNanos = null
        lastFrame = 0L
        arrivalFrame = 0L
        desiredRate = rate
        resuming = true
    }

    fun detach(expected: MarkdownTypingTarget) {
        if (target !== expected) return
        pause(expected)
        receiptPaused = true
        receiptNanos = 0L
    }

    // Workflow prose has no MarkdownInk. Spend only the admitted prefix; finishing
    // it silently still leaves the publication/draw barrier in charge of the next step.
    var narration = false
    private var drainingPart: String? = null
    private var drainingSince = 0L
    fun narrationDue(expected: MarkdownTypingTarget, end: Int, sealed: Boolean, now: Long): Boolean {
        if (target !== expected || !sealed) { drainingPart = null; return false }
        val id = expected.parts.firstOrNull { expected.limit(it.source.id, end) >
            expected.limit(it.source.id, visible(expected)) }?.source?.id ?: return false
        if (drainingPart != id) { drainingPart = id; drainingSince = now }
        return now - drainingSince >= REPLY_DRAIN_MS * 1_000_000L
    }

    fun finish(expected: MarkdownTypingTarget, limit: Int = expected.total): Int {
        if (target !== expected) return expected.start
        val end = maxOf(visible(expected), expected.boundary(limit))
        position = end.toDouble()
        pause(expected)
        return end
    }

    fun advance(expected: MarkdownTypingTarget, frameNanos: Long, limit: Int = expected.total, onAdvance: () -> Unit = {}): Int {
        return advance(expected, frameNanos, limit, streamSnapshot = false, onAdvance = onAdvance)
    }

    fun advance(expected: MarkdownTypingTarget, frameNanos: Long, limit: Int, streamSnapshot: Boolean,
        onAdvance: () -> Unit = {}): Int {
        if (target !== expected) return expected.start
        val previous = position.toInt()
        if (lastAdvanceFrame == frameNanos) return previous
        val end = maxOf(previous, expected.boundary(limit))
        if (end <= previous) {
            activeReceiptNanos = null
            lastFrame = 0L
            return previous
        }
        if (streamSnapshot) {
            // Ink-backed lanes use MarkdownInk for both live and terminal pacing. Admission
            // must not run a second clock that can trail the same cursor after viewport handoff.
            position = end.toDouble()
            lastAdvanceFrame = frameNanos
            onAdvance()
            return end
        }
        if (narration && narrationDue(expected, end, expected.terminal || end < expected.total, System.nanoTime()))
            return finish(expected, end)
        val arrived = (end - receivedEnd).coerceAtLeast(0)
        if (arrived > 0) {
            if (!resuming && arrivalFrame != 0L && frameNanos > arrivalFrame) {
                val interval = ((frameNanos - arrivalFrame) / 1_000_000_000.0).coerceIn(.03, .3)
                arrivalSeconds += (interval - arrivalSeconds) * .25
            }
            // Parsing can merge arrivals; its backlog must not become a new speed sample.
            if (observesReceipts) desiredRate = receiptRate.takeIf { it > 0.0 } ?: rate
            else if (!resuming || rate == 0.0) desiredRate = arrived / arrivalSeconds
            if (rate == 0.0 || lastFrame == 0L && !resuming) rate = desiredRate
            receivedEnd = end
            arrivalFrame = frameNanos
        }
        val next = expected.next(previous)
        val width = next - previous
        check(width > 0 && next <= end)
        val step = if (lastFrame == 0L) {
            // Only active receipt time contributes a fractional first-step phase.
            val seconds = activeReceiptNanos?.let {
                (frameNanos - it).coerceIn(0L, 50_000_000L) / 1_000_000_000.0
            } ?: 0.0
            1.0 + (seconds * rate / width) % 1.0
        } else {
            val seconds = ((frameNanos - lastFrame).coerceIn(0L, 50_000_000L)) / 1_000_000_000.0
            rate += (desiredRate - rate) * (1.0 - exp(-seconds / .12))
            (rate * seconds / width).coerceIn(0.0, 1.0)
        }
        activeReceiptNanos = null
        // Keep subcharacter phase, never whole-character catch-up credit.
        val phase = position % 1.0 + step
        position = if (phase >= 1.0) {
            next.toDouble() + if (next < end) phase - 1.0 else 0.0
        } else previous.toDouble() + phase
        lastFrame = frameNanos
        resuming = false
        val shown = position.toInt().coerceIn(0, expected.total)
        lastAdvanceFrame = frameNanos
        if (shown > previous) onAdvance()
        return shown
    }
}
